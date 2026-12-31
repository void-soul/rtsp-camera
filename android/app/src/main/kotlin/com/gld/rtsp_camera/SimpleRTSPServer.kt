package com.gld.rtsp_camera

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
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
    val captureTime: Boolean get() = activeSession?.includeCaptureTime == true
    val clientIP: String get() = activeSession?.socket?.inetAddress?.hostAddress.orEmpty()
    val transport: String get() = activeSession?.transport.orEmpty()
    val sessionState: String get() = activeSession?.state ?: "idle"

    companion object {
        /** A new player can replace a session this quiet. A passive UDP player can still be alive. */
        const val STALE_SESSION_MS = 60_000L
        /** Advertised in the Session header so clients send keep-alives in time (RFC 2326 §12.37). */
        const val SESSION_TIMEOUT_S = 60
        private const val METHODS = "OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER"
        // Linux UAPI (linux/tcp.h), absent from Android's public OsConstants.
        private const val TCP_KEEPIDLE = 4
        private const val TCP_KEEPINTVL = 5
        private const val TCP_KEEPCNT = 6
        private const val MAX_LINE = 8192
        private const val MAX_BODY = 64 * 1024
        private val interleavedField = Regex("""(?:^|;)\s*interleaved\s*=\s*([^;]*)""", RegexOption.IGNORE_CASE)
        private val channelPair = Regex("""(\d+)(?:\s*-\s*(\d+))?""")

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
    @Volatile private var listener: Thread? = null
    private var serverSocket: ServerSocket? = null // sessionLock
    // Serialize changes of client ownership with PLAY/stop callbacks. Never hold this
    // lock across a socket read or write: a slow peer must not prevent close().
    private val sessionLock = Any()
    @Volatile private var activeSession: RTSPSession? = null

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
        activeSession?.lastActivityMs = nowMs()
    }

    // Capture ownership during PLAY. A delayed callback from an old sender cannot
    // disconnect the next player or keep that player's session alive.
    fun currentSessionDisconnect(): () -> Unit {
        val owner = activeSession ?: return {}
        val play = owner.playback ?: return {}
        return { synchronized(sessionLock) { if (owner.playback === play) owner.close() } }
    }

    fun currentSessionActivity(): () -> Unit {
        val owner = activeSession ?: return {}
        val play = owner.playback ?: return {}
        return { if (owner.playback === play) owner.lastActivityMs = nowMs() }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000

    /** Called once after a successful bind, before the first client is accepted. */
    fun start(onListening: (Int) -> Unit = {}) {
        synchronized(sessionLock) {
            if (listener != null) return
            val worker = Thread({ listen(onListening) }, "RTSPServer")
            listener = worker
            worker.start()
        }
    }

    private fun listen(onListening: (Int) -> Unit) {
        // A stop/start can happen before this thread even runs. Publish the unbound
        // socket under the same lock as stop() so it can always cancel a pending bind.
        val worker = Thread.currentThread()
        val ss = try {
            synchronized(sessionLock) {
                if (listener !== worker) return
                ServerSocket().also { serverSocket = it }
            }.apply {
                reuseAddress = true
                bind(if (bindAddress == null) InetSocketAddress(port)
                     else InetSocketAddress(InetAddress.getByName(bindAddress), port))
                synchronized(sessionLock) {
                    if (listener !== worker || serverSocket !== this) return
                    onListening(localPort)
                }
            }
        } catch (e: Exception) {
            synchronized(sessionLock) {
                if (listener !== worker) return
                stop()
                Log.e(tag, "Cannot listen on port $port", e)
                onServerError?.invoke("Port $port: ${e.message}")
            }
            return
        }
        Log.d(tag, "RTSP server started on port $port")
        while (listener === worker) {
            val client = try {
                ss.accept()
            } catch (e: Exception) {
                if (listener !== worker) break
                // Transient accept failure (e.g. too many open files): keep serving
                Log.w(tag, "accept() failed: ${e.message}")
                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                continue
            }
            try {
                acceptClient(client, ss)
            } catch (e: Exception) {
                Log.w(tag, "Failed to set up client: ${e.message}")
                try { client.close() } catch (_: Exception) {}
            }
        }
        Log.d(tag, "RTSP accept loop exited")
    }

    // Classify the first request before claiming a player slot. The buffered input
    // follows the socket, including pipelined SETUP/PLAY and interleaved packets.
    private val pending = HashSet<Socket>()
    private var secondary: SimpleRTSPServer? = null
    @Volatile var available = true

    fun addPreview(server: SimpleRTSPServer) {
        check(listener == null && server !== this && server.path != path)
        secondary = server
    }

    private fun accepts(target: String): Boolean {
        val mount = path.trimEnd('/')
        return target == mount || target == "$mount/track0" || (audioEnabled && target == "$mount/track1")
    }

    private fun acceptClient(client: Socket, source: ServerSocket) {
        client.tcpNoDelay = true
        // Probe the control connection even when media uses UDP and the player
        // sends no RTCP. A failed probe wakes readRequest() and closes only this session.
        try {
            client.keepAlive = true
            // Before Q fromSocket shares the live descriptor. Keep system defaults there.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ParcelFileDescriptor.fromSocket(client)?.use {
                    val fd = it.fileDescriptor
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, 30)
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, 10)
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, 3)
                    // Interleaved RTP can leave unacknowledged writes instead of an idle socket.
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, OsConstants.TCP_USER_TIMEOUT, STALE_SESSION_MS.toInt())
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "RTSP keepalive tuning unavailable: ${e.message}")
        }
        runCatching { client.sendBufferSize = 512 * 1024 }
        synchronized(sessionLock) {
            if (source !== serverSocket || pending.size >= 8) {
                client.close()
                return
            }
            pending.add(client)
        }
        Thread({
            try {
                client.soTimeout = 5000
                val input = BufferedInputStream(client.getInputStream())
                val probe = RTSPSession(client, "handshake")
                var request = probe.readRequest(input) ?: return@Thread
                fun target(): String? = runCatching {
                    java.net.URI(request.substringBefore("\r\n").split(' ')[1]).rawPath?.trimEnd('/')
                }.getOrNull()
                fun reply(status: String, extra: String = "Connection: close") {
                    val output = client.getOutputStream()
                    output.write("RTSP/1.0 $status\r\nCSeq: ${probe.cSeq}\r\n$extra\r\n\r\n".toByteArray())
                    output.flush()
                }
                if (request.startsWith("OPTIONS * ")) {
                    reply("200 OK", "Public: $METHODS")
                    request = probe.readRequest(input) ?: return@Thread
                }
                val url = target().orEmpty()
                val mount = when {
                    accepts(url) -> this
                    secondary?.accepts(url) == true -> secondary!!
                    else -> { reply("404 Not Found"); return@Thread }
                }
                val session = synchronized(sessionLock) {
                    if (serverSocket !== source) return@Thread
                    pending.remove(client)
                    if (mount.available) mount.claim(client) else null
                }
                if (session == null) {
                    reply(if (mount.available) "453 Not Enough Bandwidth" else "503 Service Unavailable")
                    return@Thread
                }
                session.cSeq = probe.cSeq
                session.handle(input, request)
            } catch (e: Exception) {
                Log.d(tag, "RTSP handshake: ${e.message}")
            } finally {
                synchronized(sessionLock) { pending.remove(client) }
                runCatching { client.close() }
            }
        }, "RTSPSession").start()
    }

    private fun claim(client: Socket): RTSPSession? = synchronized(sessionLock) {
        val existing = activeSession
        if (existing != null) {
            if (existing.isPlaying && nowMs() - existing.lastActivityMs <= STALE_SESSION_MS) return null
            existing.close()
        }
        RTSPSession(client, "${client.inetAddress.hostAddress}:${client.port}").also {
            activeSession = it
            onClientChange?.invoke(client.inetAddress.hostAddress)
        }
    }

    fun stop() {
        synchronized(sessionLock) {
            if (listener == null) return
            listener = null
            try { serverSocket?.close() } catch (e: Exception) {}
            serverSocket = null
            pending.forEach { runCatching { it.close() } }
            pending.clear()
            secondary?.disconnectCurrentClient()
            activeSession?.close()
            Log.d(tag, "RTSP server stopped")
        }
    }

    fun disconnectCurrentClient() {
        synchronized(sessionLock) { activeSession?.close() }
    }

    fun disconnectAllClients() = disconnectCurrentClient()

    /**
     * 分配一对连续的 RTP/RTCP 端口并打开对应 Socket。端口被占用时尝试下一对。
     */
    private fun bindPair(port: Int): Pair<DatagramSocket, DatagramSocket>? {
        var rtp: DatagramSocket? = null
        try {
            rtp = DatagramSocket(port)
            rtp.sendBufferSize = 256 * 1024
            return Pair(rtp, DatagramSocket(port + 1))
        } catch (e: Exception) {
            rtp?.close()
            Log.w(tag, "RTP port pair $port-${port + 1} unavailable: ${e.message}")
            return null
        }
    }

    private fun openRtpSocketPair(): Pair<DatagramSocket, DatagramSocket>? {
        repeat(20) {
            var port = nextRtpPort.getAndAdd(2)
            // 确保端口不超过 60000
            if (port > 60000) {
                nextRtpPort.set(50000)
                port = nextRtpPort.getAndAdd(2)
            }
            bindPair(port)?.let { return it }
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
        @Volatile var lastActivityMs = nowMs()
        @Volatile var includeCaptureTime = false
            private set
        internal var cSeq = 0
        private var clientVideoPort = 0
        private var clientAudioPort = 0
        @Volatile internal var playback: Any? = null
            private set
        val isPlaying get() = playback != null
        @Volatile private var paused = false
        internal val state get() = when {
            isPlaying -> "playing"
            paused -> "paused"
            else -> "connected"
        }
        @Volatile internal var transport = ""
            private set
        private var rtspSessionId = generateSessionId()
        private var closed = false // sessionLock

        // 在 SETUP 时预创建 RTP/RTCP Socket，以便在 Transport 头中报告正确的 server_port
        private var videoRtpSocket: DatagramSocket? = null
        private var audioRtpSocket: DatagramSocket? = null
        private var videoRtcpSocket: DatagramSocket? = null
        private var audioRtcpSocket: DatagramSocket? = null
        private var localVideoPort = 0
        private var localAudioPort = 0

        // TCP interleaved 状态
        private var useTcp = false
        private var videoReady = false
        private var audioReady = false
        private var videoTcpChannel = 0
        private var audioTcpChannel = 2

        /** Work that must run only after the current response has been written (PLAY). */
        private var afterResponse: ((OutputStream) -> Unit)? = null

        fun handle(input: BufferedInputStream, firstRequest: String) {
            try {
                var initial: String? = firstRequest
                val output = socket.getOutputStream()
                while (activeSession === this && !socket.isClosed) {
                    val request = initial ?: readRequest(input) ?: break
                    initial = null
                    val response = synchronized(sessionLock) {
                        if (activeSession !== this) return
                        lastActivityMs = nowMs()
                        processRequest(request)
                    }
                    synchronized(output) {
                        output.write(response.toByteArray())
                        output.flush()
                    }
                    // PLAY must be delivered first. A concurrent stop owns unclaimed
                    // UDP sockets and cancels the deferred action.
                    synchronized(sessionLock) {
                        if (activeSession !== this) return
                        afterResponse?.invoke(output)
                        afterResponse = null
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
            synchronized(sessionLock) {
                if (activeSession !== this) return false
                lastActivityMs = nowMs()
                if (isPlaying && useTcp && (header[0].toInt() and 0xFF) == videoTcpChannel + 1) {
                    RTCPSender.fractionLost(data, 0, length)?.let { onPacketLoss?.invoke(it) }
                }
            }
            return true
        }

        internal fun readRequest(input: InputStream): String? {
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
            val target = runCatching { java.net.URI(url).rawPath?.trimEnd('/') }.getOrNull()
            if (url != "*" && !accepts(target.orEmpty())) return buildResponse("404 Not Found", "")
            if (!available) return buildResponse("503 Service Unavailable", "")

            return when (method) {
                "OPTIONS" -> buildResponse("200 OK", "Public: $METHODS")
                "DESCRIBE" -> {
                    onStartStreaming?.invoke()
                    val sdp = buildSDP()
                    buildResponse("200 OK", "Content-Base: rtsp://${socket.localAddress.hostAddress}:${socket.localPort}$path/\r\nContent-Type: application/sdp\r\nContent-Length: ${sdp.toByteArray().size}", sdp)
                }
                "SETUP" -> setup(url.removeSuffix("/").endsWith("/track1"),
                    lines.find { it.startsWith("Transport:", true) } ?: "")
                "PLAY" -> {
                    if (!videoReady) return buildResponse("455 Method Not Valid in This State", "Session: $rtspSessionId")
                    if (!isPlaying) {
                        if (paused && !useTcp && !restoreUdp()) {
                            return buildResponse("503 Service Unavailable", "Session: $rtspSessionId")
                        }
                        socket.soTimeout = 0
                        playback = Any()
                        paused = false
                        afterResponse = ::startPlayback
                    }
                    buildResponse("200 OK", "Session: $rtspSessionId\r\nRange: npt=0.000-")
                }
                "PAUSE" -> {
                    if (!isPlaying) return buildResponse("455 Method Not Valid in This State", "Session: $rtspSessionId")
                    playback = null
                    paused = true
                    onStopStreaming?.invoke()
                    // The preview sender stops on the UI queue. Close its UDP handles
                    // now so the next PLAY can reclaim the exact advertised ports.
                    closeQuietly(videoRtpSocket, audioRtpSocket, videoRtcpSocket, audioRtcpSocket)
                    socket.soTimeout = SESSION_TIMEOUT_S * 1000
                    buildResponse("200 OK", "Session: $rtspSessionId")
                }
                "TEARDOWN" -> {
                    // Reply first; the loop exits because the socket is closed afterwards
                    afterResponse = { close() }
                    buildResponse("200 OK", "Session: $rtspSessionId")
                }
                "GET_PARAMETER", "SET_PARAMETER" -> buildResponse("200 OK", "Session: $rtspSessionId")
                else -> buildResponse("405 Method Not Allowed", "Allow: $METHODS")
            }
        }

        private fun restoreUdp(): Boolean {
            if (videoRtpSocket?.isClosed != false) {
                val pair = bindPair(localVideoPort) ?: return false
                videoRtpSocket = pair.first
                videoRtcpSocket = pair.second
            }
            if (audioReady && audioRtpSocket?.isClosed != false) {
                val pair = bindPair(localAudioPort) ?: return false
                audioRtpSocket = pair.first
                audioRtcpSocket = pair.second
            }
            return true
        }

        private fun startPlayback(output: OutputStream) {
            val play = onSessionPlay ?: return
            if (useTcp) {
                // An asynchronous preview stop must never let a late RTP batch
                // follow the PAUSE reply or spill into another PLAY.
                val owner = playback ?: return
                val media = object : OutputStream() {
                    override fun write(b: Int) = synchronized(output) {
                        if (playback === owner) output.write(b)
                    }
                    override fun write(data: ByteArray, off: Int, len: Int) = synchronized(output) {
                        if (playback === owner) output.write(data, off, len)
                    }
                }
                play(socket.inetAddress, 0, 0, null, null, null, null, media,
                    videoTcpChannel, if (audioReady) audioTcpChannel else -1)
            } else {
                // Retain references so PAUSE can also end a queued preview PLAY.
                play(socket.inetAddress, clientVideoPort, if (audioReady) clientAudioPort else 0,
                    videoRtpSocket, audioRtpSocket, videoRtcpSocket, audioRtcpSocket, null, 0, -1)
            }
        }

        /** Preserve a track's negotiated pair on retry. RTP and RTCP both need a free channel. */
        private fun tcpChannel(audio: Boolean, transport: String): Int? {
            val other = when {
                audio && videoReady -> videoTcpChannel
                !audio && audioReady -> audioTcpChannel
                else -> null
            }
            fun available(ch: Int) = ch in 0..254 && (other == null || kotlin.math.abs(ch - other) >= 2)
            val value = interleavedField.find(transport)?.groupValues?.get(1)
            if (value != null) {
                val pair = channelPair.matchEntire(value.trim()) ?: return null
                val rtp = pair.groupValues[1].toIntOrNull() ?: return null
                if (!available(rtp)) return null
                val rtcp = pair.groups[2]?.value
                return if (rtcp == null || rtcp.toIntOrNull() == rtp + 1) rtp else null
            }
            val preferred = if (audio) audioTcpChannel else videoTcpChannel
            if (available(preferred)) return preferred
            return (0..254 step 2).firstOrNull { available(it) }
        }

        /** Anything that is not the audio track is video, so a SETUP on the bare stream URL works. */
        private fun setup(audio: Boolean, transport: String): String {
            // PLAY handed both tracks to the senders. Changing one in place would leave
            // the other track pointing at stale ports or the wrong transport.
            if (isPlaying) return buildResponse("455 Method Not Valid in This State", "Session: $rtspSessionId")
            if (audio && !audioEnabled) return buildResponse("404 Not Found", "")
            val tcp = transport.contains("TCP", ignoreCase = true) || transport.contains("interleaved", ignoreCase = true)
            // Both tracks of a session have to use the same transport
            if ((if (audio) videoReady else audioReady) && tcp != useTcp) return unsupportedTransport()

            if (tcp) {
                val channel = tcpChannel(audio, transport) ?: return unsupportedTransport()
                closeQuietly(videoRtpSocket, videoRtcpSocket, audioRtpSocket, audioRtcpSocket)
                videoRtpSocket = null; videoRtcpSocket = null; audioRtpSocket = null; audioRtcpSocket = null
                if (audio) { audioTcpChannel = channel; audioReady = true } else { videoTcpChannel = channel; videoReady = true }
                useTcp = true
                this.transport = "TCP"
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
                localAudioPort = pair?.first?.localPort ?: 0
                clientAudioPort = rtpPort; audioReady = pair != null
            } else {
                videoRtpSocket = pair?.first; videoRtcpSocket = pair?.second
                localVideoPort = pair?.first?.localPort ?: 0
                clientVideoPort = rtpPort; videoReady = pair != null
            }
            if (pair == null) {
                Log.e(tag, "No free UDP port pair for SETUP")
                return buildResponse("500 Internal Server Error", "Session: $rtspSessionId")
            }
            useTcp = false
            this.transport = "UDP"
            onTransportNegotiated?.invoke("UDP")
            val serverPorts = "${pair.first.localPort}-${pair.second.localPort}"
            Log.d(tag, "${if (audio) "Audio" else "Video"} SETUP: client port $rtpPort, server ports $serverPorts")
            return buildResponse("200 OK", "Transport: RTP/AVP;unicast;client_port=$rtpPort-${rtpPort + 1};server_port=$serverPorts\r\nSession: $rtspSessionId;timeout=$SESSION_TIMEOUT_S")
        }

        private fun unsupportedTransport(): String = buildResponse("461 Unsupported Transport", "")

        private fun buildSDP(): String {
            val config = videoProvider.parameterSets()
            val sps = config.sps
            val pps = config.pps
            val vps = config.vps
            val isHevc = videoCodec == "h265"
            Log.d(tag, "buildSDP: codec=$videoCodec, VPS=${vps?.size ?: "null"}, SPS=${sps?.size ?: "null"}, PPS=${pps?.size ?: "null"}")
            val ip = socket.localAddress.hostAddress
            val base = "rtsp://$ip:${socket.localPort}$path"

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
                val profileLevelId = config.profileLevelId() ?: "640029"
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

            if (!isPlaying && !paused) includeCaptureTime = SyncClock.synced
            val syncLines = if (!includeCaptureTime) "" else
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
            synchronized(sessionLock) {
                if (closed) return
                closed = true
                val playing = isPlaying
                playback = null
                try { socket.close() } catch (_: Exception) {}
                closeQuietly(videoRtpSocket, audioRtpSocket, videoRtcpSocket, audioRtcpSocket)
                afterResponse = null
                if (activeSession !== this) return
                activeSession = null
                onClientChange?.invoke(null)
                if (playing) onStopStreaming?.invoke()
            }
        }
    }
}
