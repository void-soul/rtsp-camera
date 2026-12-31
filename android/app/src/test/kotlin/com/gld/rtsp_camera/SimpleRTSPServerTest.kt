package com.gld.rtsp_camera

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Drives the real server over a loopback socket. */
class SimpleRTSPServerTest {
    private var port = 0
    private lateinit var server: SimpleRTSPServer
    private val sockets = ArrayList<Socket>()
    private val plays = LinkedBlockingQueue<Triple<Boolean, Int, Int>>() // TCP, video channel, audio channel
    private val losses = LinkedBlockingQueue<Int>()

    private inner class Client(private val route: String = "/live") {
        val socket = Socket().also { sockets.add(it) }
        val input: BufferedInputStream
        private var cseq = 0

        init {
            val deadline = System.currentTimeMillis() + 5000
            socket.connect(InetSocketAddress("127.0.0.1", port), 2000)
            socket.soTimeout = maxOf(1000, (deadline - System.currentTimeMillis()).toInt())
            input = BufferedInputStream(socket.getInputStream())
        }

        fun response(): Pair<String, Map<String, String>> {
            val status = SimpleRTSPServer.readLine(input) ?: error("connection closed")
            val headers = HashMap<String, String>()
            while (true) {
                val line = SimpleRTSPServer.readLine(input) ?: error("connection closed")
                if (line.isEmpty()) break
                headers[line.substringBefore(":").lowercase()] = line.substringAfter(":").trim()
            }
            return status.substringAfter(" ") to headers
        }

        fun request(method: String, path: String = "", vararg headers: String): Pair<String, Map<String, String>> {
            cseq++
            val text = "$method rtsp://127.0.0.1:$port$route$path RTSP/1.0\r\nCSeq: $cseq\r\n" +
                headers.joinToString("") { "$it\r\n" } + "\r\n"
            socket.getOutputStream().write(text.toByteArray())
            return response().also { assertEquals("$cseq", it.second["cseq"]) }
        }
    }

    @Before
    fun setUp() {
        // Let the listener reserve its own ephemeral port on every restart.
        server = SimpleRTSPServer(0, "/live", H264FrameProvider(), AudioFrameProvider(), true, "h264", "127.0.0.1", "CAM-1")
        server.onPacketLoss = { losses.add(it) }
        server.setSessionCallback { _, _, _, vS, aS, vR, aR, out, vCh, aCh ->
            listOf(vS, aS, vR, aR).forEach { it?.close() }
            plays.add(Triple(out != null, vCh, aCh))
        }
        startAndWait()
    }

    private fun startAndWait() {
        val bound = LinkedBlockingQueue<Int>()
        server.start { bound.add(it) }
        port = bound.poll(5, TimeUnit.SECONDS) ?: error("RTSP listener did not bind")
        assertTrue(port > 0)
    }

    @After
    fun tearDown() {
        SyncClock.synced = false
        sockets.forEach { it.close() }
        server.stop()
    }

    @Test
    fun `a failed bind never signals readiness`() {
        val events = LinkedBlockingQueue<String>()
        ServerSocket().use { occupied ->
            occupied.reuseAddress = false
            occupied.bind(InetSocketAddress("127.0.0.1", 0))
            val contender = SimpleRTSPServer(occupied.localPort, "/live", H264FrameProvider(),
                AudioFrameProvider(), false, bindAddress = "127.0.0.1")
            try {
                contender.setErrorCallback { events.add("failed") }
                contender.start { events.add("ready") }
                assertEquals("failed", events.poll(5, TimeUnit.SECONDS))
                assertTrue(events.isEmpty())
            } finally {
                contender.stop()
            }
        }
    }

    @Test
    fun `setup retries keep negotiated channels and reject overlapping pairs`() {
        val client = Client()
        val tcp = "Transport: RTP/AVP/TCP;unicast"
        assertEquals("200 OK", client.request("SETUP", "/track0", "$tcp;interleaved=2-3").first)
        assertEquals("200 OK", client.request("SETUP", "/track1", "$tcp;interleaved=4-5").first)
        for (pair in listOf("1-2", "2-3", "3-4", "4-6")) {
            assertTrue(client.request("SETUP", "/track1", "$tcp;interleaved=$pair").first.startsWith("461"))
        }
        val retry = client.request("SETUP", "/track1", tcp)
        assertEquals("200 OK", retry.first)
        assertTrue(retry.second.getValue("transport").contains("interleaved=4-5"))
        assertEquals("200 OK", client.request("PLAY").first)
        assertEquals(Triple(true, 2, 4), plays.poll(3, TimeUnit.SECONDS))
    }

    @Test
    fun `implicit audio channels avoid the negotiated video pair`() {
        val client = Client()
        val tcp = "Transport: RTP/AVP/TCP;unicast"
        assertEquals("200 OK", client.request("SETUP", "/track0", "$tcp;Interleaved=2-3").first)
        assertEquals("200 OK", client.request("SETUP", "/track1", tcp).first)
        assertEquals("200 OK", client.request("PLAY").first)
        assertEquals(Triple(true, 2, 0), plays.poll(3, TimeUnit.SECONDS))
    }

    @Test
    fun `rapid restart cancels listeners that have not bound yet`() {
        val errors = LinkedBlockingQueue<String>()
        server.setErrorCallback { errors.add(it) }
        server.stop()
        repeat(10) {
            server.start()
            server.stop()
        }
        startAndWait()
        assertEquals("200 OK", Client().request("OPTIONS").first)
        assertTrue(errors.toString(), errors.isEmpty())
    }

    @Test
    fun `describe announces capture times once the PC has set the clock`() {
        val client = Client()
        fun describe(): String {
            val (status, headers) = client.request("DESCRIBE")
            assertEquals("200 OK", status)
            return String(SimpleRTSPServer.readBytes(client.input, headers["content-length"]!!.toInt())!!)
        }
        assertFalse(describe().contains("ntp-64"))
        assertFalse(server.captureTime)
        SyncClock.synced = true
        val sdp = describe()
        assertTrue(server.captureTime)
        val video = sdp.substringAfter("m=video").substringBefore("m=audio")
        assertTrue(sdp, video.contains("a=extmap:1 urn:ietf:params:rtp-hdrext:ntp-64\r\n"))
        assertTrue(sdp, video.contains("a=x-camera-id:CAM-1\r\n"))
        assertTrue(sdp, sdp.contains("m=audio"))
    }

    @Test
    fun `RTCP on the TCP connection reaches ABR and does not disturb requests`() {
        val client = Client()
        assertEquals("200 OK", client.request("SETUP", "/track0", "Transport: RTP/AVP/TCP;unicast;interleaved=4-5").first)
        assertEquals("200 OK", client.request("PLAY").first)
        assertEquals("video only", Triple(true, 4, -1), plays.poll(3, TimeUnit.SECONDS))

        val report = ByteArray(32)
        report[0] = 0x81.toByte(); report[1] = 201.toByte(); report[3] = 7
        report[12] = 64
        report[20] = '\n'.code.toByte() // binary data may look like a line end
        client.socket.getOutputStream().write(byteArrayOf('$'.code.toByte(), 5, 0, 32) + report)
        assertEquals("200 OK", client.request("GET_PARAMETER").first)
        assertEquals(64, losses.poll(3, TimeUnit.SECONDS))
    }

    @Test
    fun `unusable requests are refused`() {
        val client = Client()
        assertTrue(client.request("PLAY").first.startsWith("455"))
        assertTrue("no port", client.request("SETUP", "/track0", "Transport: RTP/AVP;unicast").first.startsWith("461"))
        assertTrue("channel", client.request("SETUP", "/track0", "Transport: RTP/AVP/TCP;interleaved=255-256").first.startsWith("461"))
        assertEquals("200 OK", client.request("SETUP", "/track0", "Transport: RTP/AVP/TCP;interleaved=0-1").first)
        assertTrue("mixed", client.request("SETUP", "/track1", "Transport: RTP/AVP;client_port=5000-5001").first.startsWith("461"))
        assertEquals("200 OK", client.request("SETUP", "/track1", "Transport: RTP/AVP/TCP;interleaved=2-3").first)
        assertEquals("200 OK", client.request("PLAY").first)
        assertEquals(Triple(true, 0, 2), plays.poll(3, TimeUnit.SECONDS))
    }

    @Test
    fun `one large keyframe crosses TCP batches with one timestamp extension and sender report`() {
        val frames = H264FrameProvider()
        val senders = LinkedBlockingQueue<RTPSender>()
        server.setSessionCallback { host, _, _, _, _, _, _, output, channel, _ ->
            senders.add(RTPSender(host, 0, frames, tcpOutputStream = output, tcpChannel = channel, captureTime = true))
        }
        val client = Client()
        client.request("SETUP", "/track0", "Transport: RTP/AVP/TCP;interleaved=4-5")
        assertEquals("200 OK", client.request("PLAY").first)
        val sender = senders.poll(3, TimeUnit.SECONDS) ?: error("PLAY did not start")
        val worker = thread(isDaemon = true) { sender.start() }
        val data = ByteArray(90_000) { 7 }.apply {
            this[0] = 0; this[1] = 0; this[2] = 1; this[3] = 0x65
        }
        val input = DataInputStream(client.input)
        fun packet(channel: Int): ByteArray {
            assertEquals('$'.code, input.readUnsignedByte())
            assertEquals(channel, input.readUnsignedByte())
            return ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
        }
        try {
            frames.addFrame(NativeFrame(data, data.size, System.nanoTime() / 1000).apply { isKeyFrame = true })
            var received = 0
            do {
                val rtp = packet(4)
                val first = received == 0
                assertEquals(if (first) 0x90 else 0x80, rtp[0].toInt() and 255)
                val header = 12 + if (first) NetworkTime.EXTENSION_BYTES else 0
                assertEquals(28, rtp[header].toInt() and 31) // FU-A
                received += rtp.size - header - 2
            } while (rtp[1].toInt() and 0x80 == 0)
            assertEquals(data.size - 4, received)
            assertEquals(200, packet(5)[1].toInt() and 255)
            assertEquals("200 OK", client.request("GET_PARAMETER").first)
        } finally {
            sender.stop()
            worker.join(2000)
        }
        assertFalse(worker.isAlive)
        assertEquals(1L, sender.totalSentFrames)
        assertEquals(0L, sender.failedFrames)
    }

    @Test
    fun `playing UDP tracks keep their negotiated sockets until teardown`() {
        val client = Client()
        assertEquals("200 OK", client.request("SETUP", "/track0", "Transport: RTP/AVP;client_port=6000-6001").first)
        assertEquals("200 OK", client.request("SETUP", "/track1", "Transport: RTP/AVP;client_port=6002-6003").first)
        assertEquals("200 OK", client.request("PLAY").first)
        assertEquals(Triple(false, 0, -1), plays.poll(3, TimeUnit.SECONDS))
        assertTrue(client.request("SETUP", "/track0", "Transport: RTP/AVP;client_port=6100-6101").first.startsWith("455"))
        assertEquals("200 OK", client.request("PLAY").first)
        assertEquals("200 OK", client.request("GET_PARAMETER").first)
        assertTrue("No second socket handoff", plays.isEmpty())
    }

    @Test
    fun `a delayed sender failure cannot close the next PLAY`() {
        val first = Client()
        val transport = "Transport: RTP/AVP/TCP;interleaved=0-1"
        first.request("SETUP", "/track0", transport)
        assertEquals("200 OK", first.request("PLAY").first)
        assertNotNull(plays.poll(3, TimeUnit.SECONDS))
        val failed = server.currentSessionDisconnect()
        failed()

        val next = Client()
        assertEquals("200 OK", next.request("SETUP", "/track0", transport).first)
        assertEquals("200 OK", next.request("PLAY").first)
        assertNotNull(plays.poll(3, TimeUnit.SECONDS))
        failed()
        assertEquals("200 OK", next.request("GET_PARAMETER").first)
    }

    @Test
    fun `UDP sender reports and bitrate include accepted fragments of a failed frame`() {
        val host = InetAddress.getByName("127.0.0.1")
        val frames = H264FrameProvider()
        val udp = object : DatagramSocket(0, host) {
            var writes = 0
            override fun send(p: DatagramPacket) {
                if (++writes == 2) throw IOException("Drop second FU-A fragment")
            }
        }
        DatagramSocket(0, host).use { reports ->
            reports.soTimeout = 2000
            val sender = RTPSender(host, reports.localPort - 1, frames, preCreatedSocket = udp)
            val worker = thread(isDaemon = true) { sender.start() }
            fun push(size: Int) {
                val data = ByteArray(size) { 7 }.apply {
                    this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1; this[4] = 0x65
                }
                frames.addFrame(NativeFrame(data, size, System.nanoTime() / 1000).apply { isKeyFrame = true })
            }
            try {
                push(5000)
                val deadline = System.nanoTime() + 2_000_000_000L
                while (sender.failedFrames == 0L && System.nanoTime() < deadline) Thread.sleep(5)
                assertEquals(1L, sender.failedFrames)
                assertEquals(0L, sender.totalSentFrames)
                Thread.sleep(1050) // cross the sender's one-second throughput window
                push(8)
                val report = DatagramPacket(ByteArray(512), 512)
                reports.receive(report)
                val sr = ByteBuffer.wrap(report.data)
                assertEquals(200, sr.get(1).toInt() and 255)
                assertEquals(2, sr.getInt(20))
                assertEquals(1400 + 4, sr.getInt(24)) // FU-A payload + complete single NAL
            } finally {
                sender.stop()
                worker.join(2000)
            }
            assertFalse(worker.isAlive)
            assertEquals(1L, sender.totalSentFrames)
            assertEquals(1L, sender.failedFrames)
            assertTrue("Must exceed the 16-byte complete packet alone", sender.currentBitrateBps > 16 * 8L)
        }
    }

    @Test
    fun `UDP fragment errors fail whole frames and persistent failure disconnects only the player`() {
        val client = Client()
        client.request("SETUP", "/track0", "Transport: RTP/AVP;client_port=6000-6001")
        assertEquals("200 OK", client.request("PLAY").first)
        assertNotNull(plays.poll(3, TimeUnit.SECONDS))

        val host = InetAddress.getByName("127.0.0.1")
        val failed = CountDownLatch(1)
        val udp = object : DatagramSocket(0, host) {
            var writes = 0
            override fun send(p: DatagramPacket) {
                if (++writes > 1) throw IOException("Simulated UDP fragment failure")
            }
        }
        val frames = H264FrameProvider()
        val sender = RTPSender(host, 6000, frames, preCreatedSocket = udp)
        val disconnect = server.currentSessionDisconnect()
        sender.onTransportError = { disconnect(); failed.countDown() }
        val worker = thread(isDaemon = true) { sender.start() }
        fun push() {
            val data = ByteArray(3500) { 7 }.apply {
                this[0] = 0; this[1] = 0; this[2] = 1; this[3] = 0x65
            }
            frames.addFrame(NativeFrame(data, data.size, System.nanoTime() / 1000).apply { isKeyFrame = true })
        }
        try {
            push()
            val deadline = System.nanoTime() + 2_000_000_000L
            while (sender.failedFrames == 0L && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(1L, sender.failedFrames)
            assertEquals(0L, sender.totalSentFrames)
            assertFalse("Allow brief outages", failed.await(2100, TimeUnit.MILLISECONDS))
            push()
            assertTrue("Close after sustained send errors", failed.await(2, TimeUnit.SECONDS))
            assertEquals(2L, sender.failedFrames)
            assertEquals(0L, sender.totalSentFrames)
            assertTrue(udp.isClosed)
            assertEquals("200 OK", Client().request("OPTIONS").first)
        } finally {
            sender.stop()
            worker.join(2000)
        }
    }

    @Test
    fun `a second viewer is told the camera is busy`() {
        val first = Client()
        first.request("SETUP", "/track0", "Transport: RTP/AVP/TCP;interleaved=0-1")
        assertEquals("200 OK", first.request("PLAY").first)
        val (status, headers) = Client().request("OPTIONS")
        assertTrue(status, status.startsWith("453"))
        assertEquals("close", headers["connection"])
        assertEquals("200 OK", first.request("GET_PARAMETER").first)
    }

    @Test
    fun `a lost RTSP connection stops only its own UDP stream and permits immediate replay`() {
        server.stop()
        val preview = SimpleRTSPServer(port, "/small", H264FrameProvider(), AudioFrameProvider(), false)
        val stopped = LinkedBlockingQueue<String>()
        server.setStreamingCallbacks({}, { stopped.add("main") }, {})
        preview.setStreamingCallbacks({}, { stopped.add("preview") }, {})
        server.addPreview(preview)
        startAndWait()
        fun play(path: String): Client {
            val client = Client(path)
            val transport = "Transport: RTP/AVP;client_port=6000-6001"
            assertEquals("200 OK", client.request("SETUP", "/track0", transport).first)
            assertEquals("200 OK", client.request("PLAY").first)
            return client
        }
        fun reset(client: Client, name: String) {
            // Simulate transport loss without TEARDOWN or RTCP.
            client.socket.setSoLinger(true, 0)
            client.socket.close()
            assertEquals(name, stopped.poll(3, TimeUnit.SECONDS))
        }
        val main = play("/live")
        reset(play("/small"), "preview")
        assertEquals("200 OK", main.request("GET_PARAMETER").first)
        val next = play("/small")
        reset(main, "main")
        assertEquals("200 OK", next.request("GET_PARAMETER").first)
        play("/live")
        assertTrue(stopped.isEmpty())
    }

    @Test
    fun tcpPauseAndResumeIsolateLateSenderCallbacks() {
        val stops = LinkedBlockingQueue<Unit>()
        val outputs = LinkedBlockingQueue<java.io.OutputStream>()
        server.setStreamingCallbacks({}, { stops.add(Unit) }, {})
        server.setSessionCallback { _, _, _, _, _, _, _, out, video, audio ->
            outputs.add(out!!)
            plays.add(Triple(true, video, audio))
        }
        val client = Client()
        val tcp = "Transport: RTP/AVP/TCP;interleaved="
        assertTrue(client.request("OPTIONS").second.getValue("public").contains("PAUSE"))
        assertTrue(client.request("PAUSE").first.startsWith("455"))
        client.request("SETUP", "/track0", tcp + "4-5")
        client.request("SETUP", "/track1", tcp + "6-7")
        val session = client.request("PLAY").second.getValue("session")
        assertEquals(Triple(true,4,6), plays.poll(3,TimeUnit.SECONDS))
        val failed = server.currentSessionDisconnect()
        val oldOutput = outputs.remove()
        assertEquals("200 OK", client.request("PAUSE").first)
        assertEquals("paused", server.sessionState)
        assertEquals("127.0.0.1", server.clientIP)
        assertEquals("TCP", server.transport)
        assertTrue(client.request("PAUSE").first.startsWith("455"))
        assertEquals(Unit, stops.remove())
        assertEquals(session, client.request("PLAY").second["session"])
        assertEquals(Triple(true,4,6), plays.poll(3,TimeUnit.SECONDS))
        oldOutput.write(byteArrayOf(1,2,3))
        failed()
        assertEquals("200 OK", client.request("GET_PARAMETER").first)
        assertEquals("playing", server.sessionState)
        assertEquals("200 OK", client.request("TEARDOWN").first)
        assertEquals(Unit, stops.poll(3,TimeUnit.SECONDS))
        assertEquals("idle", server.sessionState)
        assertTrue(stops.isEmpty())
    }

    @Test
    fun udpResumeMustKeepBothAdvertisedPortPairs() {
        val handed = LinkedBlockingQueue<List<DatagramSocket>>()
        server.setSessionCallback { _, _, _, v, a, vr, ar, _, _, _ -> handed.add(listOf(v!!, vr!!, a!!, ar!!)) }
        val client = Client()
        val udp = "Transport: RTP/AVP;client_port="
        client.request("SETUP", "/track0", udp + "6100-6101")
        client.request("SETUP", "/track1", udp + "6102-6103")
        assertEquals("200 OK", client.request("PLAY").first)
        val first = handed.poll(3,TimeUnit.SECONDS) ?: error("no UDP PLAY")
        val ports = first.map { it.localPort }
        assertEquals("UDP", server.transport)
        assertEquals("200 OK", client.request("PAUSE").first)
        assertTrue(first.all { it.isClosed })
        DatagramSocket(ports[3]).use {
            assertTrue(client.request("PLAY").first.startsWith("503"))
            assertEquals("paused", server.sessionState)
            assertTrue(handed.isEmpty())
        }
        assertEquals("200 OK", client.request("PLAY").first)
        assertEquals(ports, handed.poll(3,TimeUnit.SECONDS)?.map { it.localPort })
    }

    @Test
    fun recordingAllowsOnlyPreviewAndPausedViewerCanBeReplaced() {
        server.stop()
        val preview = SimpleRTSPServer(0, "/small", H264FrameProvider(), AudioFrameProvider(), false)
        val stops = LinkedBlockingQueue<Unit>()
        preview.setStreamingCallbacks({}, { stops.add(Unit) }, {})
        server.available = false
        server.addPreview(preview)
        startAndWait()
        assertTrue(Client().request("DESCRIBE").first.startsWith("503"))
        fun play(): Client {
            val client = Client("/small")
            assertEquals("200 OK", client.request("SETUP", "/track0", "Transport: RTP/AVP/TCP").first)
            assertEquals("200 OK", client.request("PLAY").first)
            return client
        }
        val old = play()
        assertEquals("200 OK", old.request("PAUSE").first)
        assertEquals(Unit, stops.remove())
        val next = play()
        assertEquals("200 OK", next.request("GET_PARAMETER").first)
        assertEquals("playing", preview.sessionState)
        assertEquals("idle", server.sessionState)
        assertTrue(stops.isEmpty())
    }

    @Test
    fun independentMountsKeepPrimaryPlaying() {
        server.stop()
        val preview = SimpleRTSPServer(port, "/small", H264FrameProvider(), AudioFrameProvider(), false)
        server.addPreview(preview)
        startAndWait()
        val tcp = "Transport: RTP/AVP/TCP;unicast;interleaved=0-1"
        fun play(client: Client) {
            assertEquals("200 OK", client.request("SETUP", "/track0", tcp).first)
            assertEquals("200 OK", client.request("PLAY").first)
        }
        val main = Client()
        play(main)
        val second = Client("/small")
        play(second)
        assertTrue(Client("/unknown").request("OPTIONS").first.startsWith("404"))
        assertTrue(Client().request("OPTIONS").first.startsWith("453"))
        assertTrue(Client("/small").request("OPTIONS").first.startsWith("453"))
        assertEquals("200 OK", main.request("PAUSE").first)
        assertEquals("playing", preview.sessionState)
        assertEquals("200 OK", main.request("PLAY").first)
        assertEquals("200 OK", second.request("PAUSE").first)
        assertEquals("playing", server.sessionState)
        assertEquals("200 OK", second.request("PLAY").first)
        assertEquals("200 OK", second.request("GET_PARAMETER").first)
        preview.available = false
        preview.disconnectCurrentClient()
        assertTrue(Client("/small").request("OPTIONS").first.startsWith("503"))
        assertEquals("200 OK", main.request("GET_PARAMETER").first)
        preview.available = true
        play(Client("/small"))
        assertEquals("200 OK", main.request("TEARDOWN").first)
    }
}
