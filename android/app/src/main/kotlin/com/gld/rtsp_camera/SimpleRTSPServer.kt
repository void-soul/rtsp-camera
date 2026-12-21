package com.gld.rtsp_camera

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.DatagramSocket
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
    private val videoCodec: String = "h264"
) {
    companion object {
        /** A session with no RTSP request, RTCP report or successful TCP write for this long is considered dead. */
        const val STALE_SESSION_MS = 60_000L
        /** Advertised in the Session header so clients send keep-alives in time (RFC 2326 §12.37). */
        const val SESSION_TIMEOUT_S = 60
    }

    private val tag = "SimpleRTSPServer"
    @Volatile private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val clients = ConcurrentHashMap<String, RTSPSession>()

    // 动态端口分配计数器，从 50000 开始
    private val nextRtpPort = AtomicInteger(50000)

    // Session 回调: 包含预创建的 RTP/RTCP Socket 及协商后的 TCP 通道号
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
                    bind(InetSocketAddress(port))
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
                val reader = client.getInputStream().bufferedReader()
                var cseq = "0"
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("CSeq:", ignoreCase = true)) cseq = line.substring(5).trim()
                }
                val out = client.getOutputStream()
                out.write("RTSP/1.0 453 Not Enough Bandwidth\r\nCSeq: $cseq\r\n\r\n".toByteArray())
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
        private var videoTcpChannel = 0
        private var audioTcpChannel = 2

        /** Work that must run only after the current response has been written (PLAY). */
        private var afterResponse: (() -> Unit)? = null

        fun handle() {
            try {
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val output = socket.getOutputStream()
                while (running.get() && !socket.isClosed) {
                    val request = readRequest(reader) ?: break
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

        private fun readRequest(reader: BufferedReader): String? {
            val lines = mutableListOf<String>()
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: return null
                if (line.isEmpty()) {
                    if (lines.isEmpty()) continue // tolerate stray CRLF between requests
                    break
                }
                lines.add(line)
                if (line.startsWith("CSeq:", ignoreCase = true)) {
                    cSeq = line.substringAfter(":").trim().toIntOrNull() ?: 0
                } else if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            // Consume a request body (e.g. GET_PARAMETER/SET_PARAMETER) so it is not parsed as the next request
            if (contentLength > 0) {
                val body = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(body, read, contentLength - read)
                    if (n < 0) return null
                    read += n
                }
            }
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
                "SETUP" -> {
                    val transport = lines.find { it.startsWith("Transport:", true) } ?: ""
                    val isTcpRequest = transport.contains("TCP", ignoreCase = true) || transport.contains("interleaved", ignoreCase = true)
                    val portMatch = Regex("client_port=(\\d+)(?:-(\\d+))?").find(transport)
                    val rtpPort = portMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

                    if (isTcpRequest) {
                        if (!useTcp) {
                            useTcp = true
                            onTransportNegotiated?.invoke("TCP")
                        }
                        // If we were already playing over UDP, allow re-PLAY with new transport
                        if (isPlaying) isPlaying = false
                        // Parse interleaved channels from Transport header, default to 0-1 for video, 2-3 for audio
                        val interleavedMatch = Regex("interleaved=(\\d+)(?:-(\\d+))?").find(transport)
                        if (interleavedMatch != null && url.contains("track0")) {
                            videoTcpChannel = interleavedMatch.groupValues[1].toInt()
                        } else if (interleavedMatch != null && url.contains("track1")) {
                            audioTcpChannel = interleavedMatch.groupValues[1].toInt()
                        }
                    } else if (!useTcp) {
                        // Only invoke UDP callback if we haven't already negotiated TCP
                        onTransportNegotiated?.invoke("UDP")
                    }

                    var serverPortRange: String? = null
                    if (url.contains("track0")) {
                        clientVideoPort = rtpPort
                        if (!useTcp) {
                            // A repeated SETUP replaces the previous sockets instead of leaking them
                            closeQuietly(videoRtpSocket, videoRtcpSocket)
                            val pair = openRtpSocketPair()
                            videoRtpSocket = pair?.first
                            videoRtcpSocket = pair?.second
                            if (pair != null) {
                                serverPortRange = "${pair.first.localPort}-${pair.second.localPort}"
                                Log.d(tag, "Video SETUP: client port $rtpPort, server port $serverPortRange")
                            }
                        }
                    } else if (url.contains("track1")) {
                        clientAudioPort = rtpPort
                        if (!useTcp) {
                            closeQuietly(audioRtpSocket, audioRtcpSocket)
                            val pair = openRtpSocketPair()
                            audioRtpSocket = pair?.first
                            audioRtcpSocket = pair?.second
                            if (pair != null) {
                                serverPortRange = "${pair.first.localPort}-${pair.second.localPort}"
                                Log.d(tag, "Audio SETUP: client port $rtpPort, server port $serverPortRange")
                            }
                        }
                    }

                    if (useTcp) {
                        val ch = if (url.contains("track0")) videoTcpChannel else audioTcpChannel
                        buildResponse("200 OK", "Transport: RTP/AVP/TCP;unicast;interleaved=$ch-${ch+1}\r\nSession: $rtspSessionId;timeout=$SESSION_TIMEOUT_S")
                    } else if (serverPortRange == null) {
                        Log.e(tag, "No free UDP port pair for SETUP $url")
                        buildResponse("500 Internal Server Error", "Session: $rtspSessionId")
                    } else {
                        buildResponse("200 OK", "Transport: RTP/AVP;unicast;client_port=$rtpPort-${rtpPort+1};server_port=$serverPortRange\r\nSession: $rtspSessionId;timeout=$SESSION_TIMEOUT_S")
                    }
                }
                "PLAY" -> {
                    if (!isPlaying) {
                        isPlaying = true
                        val address = socket.inetAddress
                        if (useTcp) {
                            Log.d(tag, "PLAY TCP: videoCh=$videoTcpChannel, audioCh=$audioTcpChannel")
                            val out = socket.getOutputStream()
                            val vCh = videoTcpChannel
                            val aCh = audioTcpChannel
                            afterResponse = { onSessionPlay?.invoke(address, 0, 0, null, null, null, null, out, vCh, aCh) }
                        } else {
                            Log.d(tag, "PLAY UDP: vPort=$clientVideoPort, aPort=$clientAudioPort")
                            // Ownership of the UDP sockets passes to the RTP senders from here on
                            val vS = videoRtpSocket; val aS = audioRtpSocket
                            val vR = videoRtcpSocket; val aR = audioRtcpSocket
                            val vP = clientVideoPort; val aP = clientAudioPort
                            videoRtpSocket = null; audioRtpSocket = null
                            videoRtcpSocket = null; audioRtcpSocket = null
                            afterResponse = { onSessionPlay?.invoke(address, vP, aP, vS, aS, vR, aR, null, 0, 2) }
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

            return "v=0\r\n" +
                   "o=- 0 0 IN IP4 $ip\r\ns=RTSP Camera\r\nc=IN IP4 0.0.0.0\r\nt=0 0\r\n" +
                   "a=range:npt=now-\r\n" +
                   videoSection +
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
            return "RTSP/1.0 $s\r\nCSeq: $cSeq\r\n$h\r\n\r\n$b"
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
