package com.gld.rtsp_camera

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SimpleRTSPServer(
    private val port: Int,
    private val path: String,
    private val videoProvider: H264FrameProvider,
    private val audioProvider: AudioFrameProvider,
    private val audioEnabled: Boolean,
    private val videoCodec: String = "h264",
    /** Listen only on this address; null = all interfaces. */
    private val bindAddress: String? = null,
    /** Announced in the SDP with the capture-time extension once the PC has set this phone's clock. */
    private val cameraID: String = ""
) {
    /** Whether the current player was told about capture times. Decided once per player, at DESCRIBE. */
    @Volatile var captureTime = false
        private set

    companion object {
        /** A session with no RTSP request, RTCP report or successful TCP write for this long is considered dead. */
        const val STALE_SESSION_MS = 60_000L
        /** Advertised in the Session header so clients send keep-alives in time (RFC 2326 §12.37). */
        const val SESSION_TIMEOUT_S = 60
        private const val MAX_LINE = 8192
        private const val MAX_BODY = 64 * 1024

        /** One RTSP header line without its line end; null at end of stream. */
        fun readLine(input: InputStream): String? {
            val line = ByteArrayOutputStream(128)
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) break
                if (line.size() >= MAX_LINE) throw java.io.IOException("RTSP line too long")
                line.write(c)
            }
            return line.toString("UTF-8").removeSuffix("\r")
        }

        /** Reads up to [length] bytes, fewer only at end of stream. */
        fun readBytes(input: InputStream, length: Int): ByteArray? {
            val data = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(data, read, length - read)
                if (n < 0) return null
                read += n
            }
            return data
        }
    }

    private val tag = "SimpleRTSPServer"
    @Volatile private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val clients = ConcurrentHashMap<String, RTSPSession>()

    // 动态端口分配计数器，从 50000 开始
    private val nextRtpPort = AtomicInteger(50000)

    /** Receiver Report of a TCP client, in 1/256 lost. UDP reports arrive at the RTP sender. */
    @Volatile var onPacketLoss: ((fractionLost: Int) -> Unit)? = null

    // Session 回调: 包含预创建的 RTP/RTCP Socket 及协商后的 TCP 通道号 (audioTcpChannel < 0: 无音频)
    private var onSessionPlay: ((address: java.net.InetAddress, videoPort: Int, audioPort: Int, videoSocket: DatagramSocket?, audioSocket: DatagramSocket?, videoRtcpSocket: DatagramSocket?, audioRtcpSocket: DatagramSocket?, tcpOutputStream: OutputStream?, videoTcpChannel: Int, audioTcpChannel: Int) -> Unit)? = null
    private var onStartStreaming: (() -> Unit)? = null
    private var onStopStreaming: (() -> Unit)? = null
    private var onClientChange: ((ip: String?) -> Unit)? = null
    private var onTransportNegotiated: ((transport: String) -> Unit)? = null
    private var onServerError: ((message: String) -> Unit)? = null

    fun setSessionCallback(callback: (java.net.InetAddress, Int, Int, DatagramSocket?, DatagramSocket?, DatagramSocket?, DatagramSocket?, OutputStream?, Int, Int) -> Unit) {
        onSessionPlay = callback
    }

    fun setStreamingCallbacks(start: () -> Unit, stop: () -> Unit, clientChange: (String?) -> Unit) {
        onStartStreaming = start
        onStopStreaming = stop
        onClientChange = clientChange
    }

    fun setTransportCallback(callback: (String) -> Unit) {
        onTransportNegotiated = callback
    }

    /** Called (from a background thread) when the server cannot listen, e.g. the port is taken. */
    fun setErrorCallback(callback: (String) -> Unit) {
        onServerError = callback
    }

    /** Record that the current client is alive (RTCP report received, TCP data delivered). */
    fun markClientAlive() {
        val now = System.currentTimeMillis()
        for (s in clients.values) s.lastActivityMs = now
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({
            val ss = try {
                // SO_REUSEADDR must be set before bind, otherwise a quick stop/start fails with EADDRINUSE
                ServerSocket().apply {
                    reuseAddress = true
                    bind(if (bindAddress == null) InetSocketAddress(port)
                         else InetSocketAddress(InetAddress.getByName(bindAddress), port))
                }
            } catch (e: Exception) {
                Log.e(tag, "Cannot listen on port $port", e)
                running.set(false)
                onServerError?.invoke("Port $port: ${e.message}")
                return@Thread
            }
            serverSocket = ss
            if (!running.get()) { try { ss.close() } catch (_: Exception) {}; return@Thread }
            Log.d(tag, "RTSP server started on port $port")
            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (e: Exception) {
                    if (!running.get()) break
                    // Transient accept failure (e.g. too many open files): keep serving
                    Log.w(tag, "accept() failed: ${e.message}")
                    try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                    continue
                }
                try {
                    acceptClient(client)
                } catch (e: Exception) {
                    Log.w(tag, "Failed to set up client: ${e.message}")
                    try { client.close() } catch (_: Exception) {}
                }
            }
            Log.d(tag, "RTSP accept loop exited")
        }, "RTSPServer").start()
    }

    private fun acceptClient(client: Socket) {
        client.tcpNoDelay = true // Disable Nagle for low-latency TCP interleaved
        try {
            client.sendBufferSize = 512 * 1024 // Enlarge send buffer for high-bitrate video
        } catch (e: Exception) {
            Log.w(tag, "Failed to set TCP send buffer size: ${e.message}")
        }
        val sessionId = "${client.inetAddress.hostAddress}:${client.port}"
        Log.d(tag, "New RTSP connection: $sessionId")

        // Single client: a client that is playing keeps the stream. A session that never got to
        // PLAY (a probe, or a player that dropped mid-handshake and is reconnecting) is replaced
        // at once; a playing client that vanished without TEARDOWN (Wi-Fi dropped, player
        // killed) is replaced once it has been silent for STALE_SESSION_MS.
        val existing = clients.values.firstOrNull()
        if (existing != null) {
            val idleMs = System.currentTimeMillis() - existing.lastActivityMs
            if (!existing.isPlaying || idleMs > STALE_SESSION_MS) {
                Log.w(tag, "Replacing session ${existing.id} (playing=${existing.isPlaying}, idle ${idleMs}ms) with $sessionId")
                existing.close()
            } else {
                Log.w(tag, "Rejecting $sessionId — single client limit reached")
                rejectBusy(client)
                return
            }
        }

        onClientChange?.invoke(client.inetAddress.hostAddress)
        val session = RTSPSession(client, sessionId)
        clients[sessionId] = session
        Thread({ session.handle() }, "RTSPSession").start()
    }

    /** Answers the client's first request with 453, echoing its CSeq so players show the error. */
    private fun rejectBusy(client: Socket) {
        Thread({
            try {
                client.soTimeout = 2000
                val input = BufferedInputStream(client.getInputStream())
                var cseq = "0"
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("CSeq:", ignoreCase = true)) cseq = line.substring(5).trim()
                }
                val out = client.getOutputStream()
                out.write("RTSP/1.0 453 Not Enough Bandwidth\r\nCSeq: $cseq\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
            } catch (_: Exception) {
            } finally {
                try { client.close() } catch (_: Exception) {}
            }
        }, "RTSPReject").start()
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try { serverSocket?.close() } catch (e: Exception) {}
        serverSocket = null
        disconnectAllClients()
        Log.d(tag, "RTSP server stopped")
    }

    /**
     * 断开所有当前连接的客户端，强制其重新连接。
     */
    fun disconnectAllClients() {
        Log.d(tag, "Disconnecting all active RTSP clients")
        val activeSessions = ArrayList(clients.values)
        for (session in activeSessions) {
            session.close()
        }
        clients.clear()
    }

    /**
     * 分配一对连续的 RTP/RTCP 端口并打开对应 Socket。端口被占用时尝试下一对。
     */
    private fun openRtpSocketPair(): Pair<DatagramSocket, DatagramSocket>? {
        repeat(20) {
            var port = nextRtpPort.getAndAdd(2)
            // 确保端口不超过 60000
            if (port > 60000) {
                nextRtpPort.set(50000)
                port = nextRtpPort.getAndAdd(2)
            }
            var rtp: DatagramSocket? = null
            try {
                rtp = DatagramSocket(port).apply { sendBufferSize = 256 * 1024 }
                val rtcp = DatagramSocket(port + 1)
                return Pair(rtp, rtcp)
            } catch (e: Exception) {
                try { rtp?.close() } catch (_: Exception) {}
                Log.w(tag, "RTP port pair $port-${port + 1} unavailable: ${e.message}")
            }
        }
        return null
    }

    /**
     * 生成随机的 8 位十六进制 Session ID
     */
    private fun generateSessionId(): String {
        val chars = "0123456789ABCDEF"
        val rng = java.util.Random()
        return (1..8).map { chars[rng.nextInt(chars.length)] }.joinToString("")
    }

    inner class RTSPSession(val socket: Socket, val id: String) {
        @Volatile var lastActivityMs = System.currentTimeMillis()
        private var cSeq = 0
        private var clientVideoPort = 0
        private var clientAudioPort = 0
        @Volatile var isPlaying = false
            private set
        private var rtspSessionId = generateSessionId()
        private val closed = AtomicBoolean(false)

        // 在 SETUP 时预创建 RTP/RTCP Socket，以便在 Transport 头中报告正确的 server_port
        private var videoRtpSocket: DatagramSocket? = null
        private var audioRtpSocket: DatagramSocket? = null
        private var videoRtcpSocket: DatagramSocket? = null
        private var audioRtcpSocket: DatagramSocket? = null

        // TCP interleaved 状态
        private var useTcp = false
        private var videoReady = false
        private var audioReady = false
        private var videoTcpChannel = 0
        private var audioTcpChannel = 2

        /** Work that must run only after the current response has been written (PLAY). */
        private var afterResponse: (() -> Unit)? = null

        fun handle() {
            try {
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                while (running.get() && !socket.isClosed) {
                    val request = readRequest(input) ?: break
                    lastActivityMs = System.currentTimeMillis()
                    val response = processRequest(request)
                    if (!socket.isClosed) {
                        synchronized(output) {
                            output.write(response.toByteArray())
                            output.flush()
                        }
                    }
                    // Start RTP only once the client has the PLAY response, so interleaved
                    // RTP data can never arrive before it.
                    afterResponse?.let { action ->
                        afterResponse = null
                        action()
                    }
                }
            } catch (e: Exception) {
                Log.d(tag, "Session $id error: ${e.message}")
            } finally {
                close()
            }
        }

        /** Binary RTCP from a TCP client: '$', channel, 16-bit length, packet. */
        private fun readInterleaved(input: InputStream): Boolean {
            val header = readBytes(input, 3) ?: return false
            val length = ((header[1].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
            val data = readBytes(input, length) ?: return false
            lastActivityMs = System.currentTimeMillis()
            if (isPlaying && (header[0].toInt() and 0xFF) == videoTcpChannel + 1) {
                RTCPSender.fractionLost(data, 0, length)?.let { onPacketLoss?.invoke(it) }
            }
            return true
        }

        private fun readRequest(input: InputStream): String? {
            val lines = mutableListOf<String>()
            var contentLength = 0
            while (true) {
                if (lines.isEmpty()) {
                    // RTCP and requests share the connection; only the first byte tells them apart
                    input.mark(1)
                    val first = input.read()
                    if (first < 0) return null
                    if (first == '$'.code) {
                        if (!readInterleaved(input)) return null
                        continue
                    }
                    input.reset()
                }
                val line = readLine(input) ?: return null
                if (line.isEmpty()) {
                    if (lines.isEmpty()) continue // tolerate stray CRLF between requests
                    break
                }
                if (lines.size >= 100) throw java.io.IOException("Too many RTSP headers")
                lines.add(line)
                if (line.startsWith("CSeq:", ignoreCase = true)) {
                    cSeq = line.substringAfter(":").trim().toIntOrNull() ?: 0
                } else if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            // Consume a request body (e.g. GET_PARAMETER/SET_PARAMETER) so it is not parsed as the next request
            if (contentLength > MAX_BODY) throw java.io.IOException("RTSP body too large")
            if (contentLength > 0) readBytes(input, contentLength) ?: return null
            return lines.joinToString("\r\n")
        }

        private fun processRequest(request: String): String {
            val lines = request.split("\r\n")
            val firstLine = lines.firstOrNull() ?: ""
            val parts = firstLine.split(" ")
            val method = parts.getOrNull(0) ?: ""
            val url = parts.getOrNull(1) ?: ""

            Log.d(tag, "RTSP $method for $url")

            return when (method) {
                "OPTIONS" -> buildResponse("200 OK", "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER")
                "DESCRIBE" -> {
                    onStartStreaming?.invoke()
                    val sdp = buildSDP()
                    buildResponse("200 OK", "Content-Base: rtsp://${socket.localAddress.hostAddress}:$port$path/\r\nContent-Type: application/sdp\r\nContent-Length: ${sdp.toByteArray().size}", sdp)
                }
                "SETUP" -> setup(url.removeSuffix("/").endsWith("/track1"),
                    lines.find { it.startsWith("Transport:", true) } ?: "")
                "PLAY" -> {
                    if (!videoReady) return buildResponse("455 Method Not Valid in This State", "Session: $rtspSessionId")
                    if (!isPlaying) {
                        isPlaying = true
                        val address = socket.inetAddress
                        if (useTcp) {
                            val out = socket.getOutputStream()
                            val vCh = videoTcpChannel
                            val aCh = if (audioReady) audioTcpChannel else -1
                            Log.d(tag, "PLAY TCP: videoCh=$vCh, audioCh=$aCh")
                            afterResponse = { onSessionPlay?.invoke(address, 0, 0, null, null, null, null, out, vCh, aCh) }
                        } else {
                            Log.d(tag, "PLAY UDP: vPort=$clientVideoPort, aPort=$clientAudioPort")
                            // Ownership of the UDP sockets passes to the RTP senders from here on
                            val vS = videoRtpSocket; val aS = audioRtpSocket
                            val vR = videoRtcpSocket; val aR = audioRtcpSocket
                            val vP = clientVideoPort; val aP = clientAudioPort
                            videoRtpSocket = null; audioRtpSocket = null
                            videoRtcpSocket = null; audioRtcpSocket = null
                            afterResponse = { onSessionPlay?.invoke(address, vP, aP, vS, aS, vR, aR, null, 0, -1) }
                        }
                    }
                    buildResponse("200 OK", "Session: $rtspSessionId\r\nRange: npt=0.000-")
                }
                "TEARDOWN" -> {
                    // Reply first; the loop exits because the socket is closed afterwards
                    afterResponse = { close() }
                    buildResponse("200 OK", "Session: $rtspSessionId")
                }
                // PAUSE is acknowledged but ignored (live source), as before
                "GET_PARAMETER", "SET_PARAMETER", "PAUSE" -> buildResponse("200 OK", "Session: $rtspSessionId")
                else -> buildResponse("405 Method Not Allowed", "Allow: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER")
            }
        }

        /** Anything that is not the audio track is video, so a SETUP on the bare stream URL works. */
        private fun setup(audio: Boolean, transport: String): String {
            if (audio && !audioEnabled) return buildResponse("404 Not Found", "")
            val tcp = transport.contains("TCP", ignoreCase = true) || transport.contains("interleaved", ignoreCase = true)
            // A new SETUP after PLAY starts over, possibly with another transport
            if (isPlaying) {
                isPlaying = false
                videoReady = false
                audioReady = false
            }
            // Both tracks of a session have to use the same transport
            if ((if (audio) videoReady else audioReady) && tcp != useTcp) return unsupportedTransport()

            if (tcp) {
                val match = Regex("interleaved=(\\d+)").find(transport)
                val channel = if (match != null) match.groupValues[1].toIntOrNull() ?: -1 else if (audio) 2 else 0
                if (channel !in 0..254) return unsupportedTransport()
                closeQuietly(videoRtpSocket, videoRtcpSocket, audioRtpSocket, audioRtcpSocket)
                videoRtpSocket = null; videoRtcpSocket = null; audioRtpSocket = null; audioRtcpSocket = null
                if (audio) { audioTcpChannel = channel; audioReady = true } else { videoTcpChannel = channel; videoReady = true }
                useTcp = true
                onTransportNegotiated?.invoke("TCP")
                return buildResponse("200 OK", "Transport: RTP/AVP/TCP;unicast;interleaved=$channel-${channel + 1}\r\nSession: $rtspSessionId;timeout=$SESSION_TIMEOUT_S")
            }

            val rtpPort = Regex("client_port=(\\d+)").find(transport)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (rtpPort !in 1..65534) return unsupportedTransport()
            // A repeated SETUP replaces the previous sockets instead of leaking them
            if (audio) closeQuietly(audioRtpSocket, audioRtcpSocket) else closeQuietly(videoRtpSocket, videoRtcpSocket)
            val pair = openRtpSocketPair()
            if (audio) {
                audioRtpSocket = pair?.first; audioRtcpSocket = pair?.second
                clientAudioPort = rtpPort; audioReady = pair != null
            } else {
                videoRtpSocket = pair?.first; videoRtcpSocket = pair?.second
                clientVideoPort = rtpPort; videoReady = pair != null
            }
            if (pair == null) {
                Log.e(tag, "No free UDP port pair for SETUP")
                return buildResponse("500 Internal Server Error", "Session: $rtspSessionId")
            }
            useTcp = false
            onTransportNegotiated?.invoke("UDP")
            val serverPorts = "${pair.first.localPort}-${pair.second.localPort}"
            Log.d(tag, "${if (audio) "Audio" else "Video"} SETUP: client port $rtpPort, server ports $serverPorts")
            return buildResponse("200 OK", "Transport: RTP/AVP;unicast;client_port=$rtpPort-${rtpPort + 1};server_port=$serverPorts\r\nSession: $rtspSessionId;timeout=$SESSION_TIMEOUT_S")
        }

        private fun unsupportedTransport(): String = buildResponse("461 Unsupported Transport", "")

        private fun buildSDP(): String {
            val sps = videoProvider.getSPS()
            val pps = videoProvider.getPPS()
            val vps = videoProvider.getVPS()
            val isHevc = videoCodec == "h265"
            Log.d(tag, "buildSDP: codec=$videoCodec, VPS=${vps?.size ?: "null"}, SPS=${sps?.size ?: "null"}, PPS=${pps?.size ?: "null"}")
            val ip = socket.localAddress.hostAddress
            val base = "rtsp://$ip:$port$path"

            val videoSection: String
            if (isHevc) {
                var sprop = ""
                if (vps != null && sps != null && pps != null) {
                    val vpsB64 = android.util.Base64.encodeToString(extract(vps), android.util.Base64.NO_WRAP)
                    val spsB64 = android.util.Base64.encodeToString(extract(sps), android.util.Base64.NO_WRAP)
                    val ppsB64 = android.util.Base64.encodeToString(extract(pps), android.util.Base64.NO_WRAP)
                    sprop = " sprop-vps=$vpsB64;sprop-sps=$spsB64;sprop-pps=$ppsB64"
                }
                videoSection = "m=video 0 RTP/AVP 96\r\n" +
                    "a=rtpmap:96 H265/90000\r\n" +
                    "a=fmtp:96$sprop\r\n" +
                    "a=control:$base/track0\r\n"
            } else {
                var sprop = ""
                if (sps != null && pps != null) {
                    val spsB64 = android.util.Base64.encodeToString(extract(sps), android.util.Base64.NO_WRAP)
                    val ppsB64 = android.util.Base64.encodeToString(extract(pps), android.util.Base64.NO_WRAP)
                    sprop = ";sprop-parameter-sets=$spsB64,$ppsB64"
                }
                val profileLevelId = videoProvider.getProfileLevelId() ?: "640029"
                videoSection = "m=video 0 RTP/AVP 96\r\n" +
                    "a=rtpmap:96 H264/90000\r\n" +
                    "a=fmtp:96 packetization-mode=1;profile-level-id=$profileLevelId$sprop\r\n" +
                    "a=control:$base/track0\r\n"
            }

            val audioSection = if (audioEnabled) {
                "m=audio 0 RTP/AVP 97\r\n" +
                "a=rtpmap:97 mpeg4-generic/44100/1\r\n" +
                "a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=1208\r\n" +
                "a=control:$base/track1\r\n"
            } else {
                ""
            }

            captureTime = SyncClock.synced
            val syncLines = if (!captureTime) "" else
                "a=extmap:1 urn:ietf:params:rtp-hdrext:ntp-64\r\na=x-camera-id:$cameraID\r\n"

            return "v=0\r\n" +
                   "o=- 0 0 IN IP4 $ip\r\ns=RTSP Camera\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\n" +
                   "a=range:npt=now-\r\n" +
                   videoSection +
                   syncLines +
                   audioSection
        }

        private fun extract(d: ByteArray): ByteArray {
            if (d.size < 4) return d
            return if (d[0] == 0.toByte() && d[1] == 0.toByte() && d[2] == 0.toByte() && d[3] == 1.toByte()) {
                d.copyOfRange(4, d.size)
            } else if (d[0] == 0.toByte() && d[1] == 0.toByte() && d[2] == 1.toByte()) {
                d.copyOfRange(3, d.size)
            } else {
                d
            }
        }

        private fun buildResponse(s: String, h: String, b: String = ""): String {
            val headers = if (h.isEmpty()) "" else "$h\r\n"
            return "RTSP/1.0 $s\r\nCSeq: $cSeq\r\n$headers\r\n$b"
        }

        private fun closeQuietly(vararg sockets: DatagramSocket?) {
            for (s in sockets) try { s?.close() } catch (_: Exception) {}
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                if (!socket.isClosed) socket.close()
            } catch (e: Exception) {}
            // Sockets not yet handed to the RTP senders (PLAY never happened) are closed here;
            // after PLAY the senders own and close them.
            closeQuietly(videoRtpSocket, audioRtpSocket, videoRtcpSocket, audioRtcpSocket)
            videoRtpSocket = null; audioRtpSocket = null; videoRtcpSocket = null; audioRtcpSocket = null
            clients.remove(id)
            if (clients.isEmpty()) {
                Log.d(tag, "All clients disconnected, stopping stream")
                onClientChange?.invoke(null)
                onStopStreaming?.invoke()
            } else {
                onClientChange?.invoke(clients.values.firstOrNull()?.socket?.inetAddress?.hostAddress)
            }
        }
    }
}
