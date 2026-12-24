package com.gld.rtsp_camera

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Drives the real server over a loopback socket. */
class SimpleRTSPServerTest {
    private var port = 0
    private lateinit var server: SimpleRTSPServer
    private val sockets = ArrayList<Socket>()
    private val plays = LinkedBlockingQueue<Triple<Boolean, Int, Int>>() // TCP, video channel, audio channel
    private val losses = LinkedBlockingQueue<Int>()

    private inner class Client {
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
            val text = "$method rtsp://127.0.0.1:$port/live$path RTSP/1.0\r\nCSeq: $cseq\r\n" +
                headers.joinToString("") { "$it\r\n" } + "\r\n"
            socket.getOutputStream().write(text.toByteArray())
            return response().also { assertEquals("$cseq", it.second["cseq"]) }
        }
    }

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        server = SimpleRTSPServer(port, "/live", H264FrameProvider(), AudioFrameProvider(), true, "h264", null, "CAM-1")
        server.onPacketLoss = { losses.add(it) }
        server.setSessionCallback { _, _, _, vS, aS, vR, aR, out, vCh, aCh ->
            listOf(vS, aS, vR, aR).forEach { it?.close() }
            plays.add(Triple(out != null, vCh, aCh))
        }
        server.start()
        // The accept thread binds asynchronously
        for (i in 0 until 100) {
            try { Socket("127.0.0.1", port).close(); break } catch (e: java.io.IOException) { Thread.sleep(50) }
        }
        Thread.sleep(200)
    }

    @After
    fun tearDown() {
        SyncClock.synced = false
        sockets.forEach { it.close() }
        server.stop()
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
    fun `a second viewer is told the camera is busy`() {
        val first = Client()
        first.request("SETUP", "/track0", "Transport: RTP/AVP/TCP;interleaved=0-1")
        assertEquals("200 OK", first.request("PLAY").first)
        val (status, headers) = Client().request("OPTIONS")
        assertTrue(status, status.startsWith("453"))
        assertEquals("close", headers["connection"])
        assertEquals("200 OK", first.request("GET_PARAMETER").first)
    }
}
