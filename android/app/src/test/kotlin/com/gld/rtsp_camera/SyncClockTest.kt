package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class SyncClockTest {
    private val base = 1_800_000_000.0

    /** Server reply for a request sent at phone time [sent], with the server [offset] s ahead. */
    private fun reply(sent: Double, oneWay: Double, offset: Double, cookie: Long): ByteArray {
        val data = ByteArray(48)
        data[0] = 0x24 // LI 0, version 4, server
        data[1] = 2
        NetworkTime.write(data, 24, cookie)
        NetworkTime.write(data, 32, NetworkTime.pack(base + sent + oneWay + offset))
        NetworkTime.write(data, 40, NetworkTime.pack(base + sent + oneWay + offset + 0.0001))
        return data
    }

    private fun parse(data: ByteArray, sent: Double, received: Double, cookie: Long, length: Int = data.size) =
        ClockSample.parse(data, length, sent, received, cookie, base)

    private fun batch(time: Double, offset: Double) = List(5) { ClockSample(time, offset, 0.002 + it * 0.001) }

    @Test
    fun `NTP time survives a round trip and the 2036 era change`() {
        for (t in listOf(0.0, 1_800_000_000.25, 2_085_978_495.5, 2_085_978_496.5, 2_300_000_000.75)) {
            assertEquals(t, NetworkTime.unpack(NetworkTime.pack(t), t + 100), 1e-6)
        }
        // 1970-01-01 is 2208988800 s after 1900-01-01
        assertEquals(2_208_988_800L, NetworkTime.pack(0.0) ushr 32)
        assertEquals(0x80000000L, NetworkTime.pack(0.5) and 0xFFFFFFFFL)
    }

    @Test
    fun `header extension has the RFC 8285 one-byte layout`() {
        val data = ByteArray(28) { 0x55 }
        NetworkTime.writeExtension(data, 12, 0x0102030405060708L)
        val expected = byteArrayOf(0xBE.toByte(), 0xDE.toByte(), 0, 3, 0x17, 1, 2, 3, 4, 5, 6, 7, 8, 0, 0, 0)
        assertArrayEquals(expected, data.copyOfRange(12, 28))
        assertEquals(0x55.toByte(), data[11])
        assertEquals(0x0102030405060708L, NetworkTime.read(data, 17))
    }

    @Test
    fun `NTP reply gives offset and delay`() {
        val cookie = NetworkTime.pack(base + 10)
        val sample = parse(reply(10.0, 0.002, 1.5, cookie), 10.0, 10.0041, cookie)!!
        assertEquals(1.5, sample.offset, 1e-5)
        assertEquals(0.004, sample.delay, 1e-5)
        assertEquals(10.00205, sample.time, 1e-9)
    }

    @Test
    fun `unusable NTP replies are ignored`() {
        val cookie = NetworkTime.pack(base + 10)
        fun changed(index: Int, value: Int) = reply(10.0, 0.002, 1.5, cookie).also { it[index] = value.toByte() }
        assertNull("short", parse(reply(10.0, 0.002, 1.5, cookie), 10.0, 10.0041, cookie, 47))
        assertNull("client mode", parse(changed(0, 0x23), 10.0, 10.0041, cookie))
        assertNull("unsynchronized", parse(changed(0, 0xE4), 10.0, 10.0041, cookie))
        assertNull("kiss of death", parse(changed(1, 0), 10.0, 10.0041, cookie))
        assertNull("other request", parse(reply(10.0, 0.002, 1.5, cookie), 10.0, 10.0041, cookie + 1))
        assertNull("too slow", parse(reply(10.0, 0.002, 1.5, cookie), 10.0, 10.3, cookie))
    }

    @Test
    fun `idle clock jumps to the server, live clock slews`() {
        val fit = ClockFit()
        fit.update(batch(100.0, 0.5), 100.0, live = false)
        assertEquals(0.5, fit.offset(100.0), 1e-9)

        fit.update(batch(110.0, 0.52), 110.0, live = true)
        assertEquals("no step", 0.5, fit.offset(110.0), 1e-9)
        assertEquals("1 ms per second", 0.505, fit.offset(115.0), 1e-9)
        assertEquals("stops at the target", 0.52, fit.offset(200.0), 1e-9)
    }

    @Test
    fun `frequency error is learned`() {
        val fit = ClockFit()
        for (i in 0..12) fit.update(batch(i * 10.0, 0.1 + i * 10 * 50e-6), i * 10.0, live = false)
        assertEquals(50e-6, fit.drift, 1e-7)
        assertEquals(0.1 + 150 * 50e-6, fit.offset(150.0), 1e-5)
    }

    @Test
    fun `a clock step is not mistaken for drift`() {
        val fit = ClockFit()
        for (i in 0..5) fit.update(batch(i * 10.0, 0.0), i * 10.0, live = false)
        fit.update(batch(60.0, 3600.0), 60.0, live = false) // the phone slept for an hour
        assertEquals(0.0, fit.drift, 1e-9)
        assertEquals(3600.0, fit.offset(60.0), 1e-6)
        assertEquals(1, fit.points.size)
    }

    @Test
    fun `scattered or small batches are ignored, a new source keeps the offset`() {
        val fit = ClockFit()
        fit.update(batch(0.0, 0.3), 0.0, live = false)
        fit.update(listOf(ClockSample(10.0, 1.0, 0.01), ClockSample(10.0, 1.0, 0.01)), 10.0, live = false)
        fit.update(listOf(0.0, 0.02, 0.05).map { ClockSample(10.0, it, 0.01) }, 10.0, live = false)
        assertEquals(1, fit.points.size)
        assertEquals(0.3, fit.offset(10.0), 1e-9)
        fit.changeSource(10.0)
        assertEquals(0, fit.points.size)
        assertEquals(0.3, fit.offset(20.0), 1e-9)
    }

    @Test
    fun `frame timestamps from either device clock are recognised`() {
        val mono = 5_000_000_000L
        val boot = mono + 3_600_000_000L // slept for an hour
        assertEquals(mono - 30_000, SyncClock.toMonotonicUs(mono - 30_000, mono, boot))
        assertEquals(mono - 30_000, SyncClock.toMonotonicUs(boot - 30_000, mono, boot))
        assertNull(SyncClock.toMonotonicUs(0, mono, boot))
    }

    @Test
    fun `sender report describes the same instant in both clocks`() {
        val reports = SenderReports(0x11223344L, 90000, "abc")
        val report = reports.record(3, 1000, 9000, captured = 99.9, now = 100.0) { 0x0102030405060708L }!!
        // SR: header, SSRC, NTP, RTP timestamp 0.1 s after the frame's, packets, octets
        assertArrayEquals(byteArrayOf(0x80.toByte(), 200.toByte(), 0, 6, 0x11, 0x22, 0x33, 0x44), report.copyOf(8))
        assertEquals(0x0102030405060708L, NetworkTime.read(report, 8))
        assertEquals((18000L shl 32) or 3, NetworkTime.read(report, 16))
        assertEquals(1000, ((report[26].toInt() and 0xFF) shl 8) or (report[27].toInt() and 0xFF))
        // SDES: one chunk, CNAME "abc", zero-terminated on a 32-bit boundary
        assertArrayEquals(
            byteArrayOf(0x81.toByte(), 202.toByte(), 0, 3, 0x11, 0x22, 0x33, 0x44, 1, 3, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 0, 0, 0),
            report.copyOfRange(28, report.size)
        )
        assertNull("at most once per second", reports.record(1, 10, 12000, 100.4, 100.5) { 0 })
        val next = reports.record(1, 10, 99000, 101.0, 101.0) { 0 }!!
        assertEquals("counts every frame", 5, next[23].toInt())
    }

    @Test
    fun `sender report length matches its header for every CNAME length`() {
        for (n in 1..40) {
            val report = SenderReports(1, 90000, "x".repeat(n)).record(1, 1, 0, null, 0.0) { 0 }!!
            assertEquals(0, report.size % 4)
            assertEquals("CNAME of $n", report.size - 28, (report[31].toInt() + 1) * 4)
            assertEquals(0, report.last().toInt())
        }
    }

    @Test
    fun `only LAN addresses are accepted`() {
        for (ip in listOf("192.168.1.2", "10.0.0.1", "172.16.0.1", "172.31.255.1", "169.254.3.4")) assertTrue(ip, SyncService.isLocal(ip))
        for (ip in listOf("8.8.8.8", "172.32.0.1", "192.168.1", "192.168.1.256", "192.168.1.+2", "pc.local", "")) assertFalse(ip, SyncService.isLocal(ip))
    }

    @Test
    fun `the PC that asks is the NTP server unless it names another`() {
        fun parse(json: String) = NtpRequest.parse(json.toByteArray(), "192.168.1.9")
        val own = parse("{}")!!
        assertEquals(Triple(true, "192.168.1.9", 123), Triple(own.enabled, own.host, own.port))
        val other = parse("""{"host":"10.0.0.5","port":1123}""")!!
        assertEquals(Triple(true, "10.0.0.5", 1123), Triple(other.enabled, other.host, other.port))
        assertFalse(parse("""{"enabled":false}""")!!.enabled)
        for (bad in listOf("", "x", """{"host":"8.8.8.8"}""", """{"port":0}""", """{"port":70000}""")) assertNull(bad, parse(bad))
    }

    @Test
    fun `time set by the PC is validated`() {
        assertEquals(1_800_000_000.125, SyncService.parseTime("""{"unixMS":1800000000125}""".toByteArray())!!, 1e-6)
        for (bad in listOf("", "{}", """{"unixMS":1800000000}""", """{"unixMS":"x"}""")) assertNull(bad, SyncService.parseTime(bad.toByteArray()))
    }

    @Test
    fun `setting the time steps when idle and slews during a stream`() {
        val fit = ClockFit()
        fit.set(5.0, 400.0, live = false)
        assertEquals(5.0, fit.offset(400.0), 1e-9)
        assertEquals(5.0, fit.offset(500.0), 1e-9)
        fit.set(4.0, 500.0, live = true)
        assertEquals(5.0, fit.offset(500.0), 1e-9)
        assertEquals(4.999, fit.offset(501.0), 1e-9)
    }

    private fun http(text: String): ControlRequest? = text.toByteArray().let { ControlRequest.parse(it, it.size) }

    @Test
    fun `HTTP control requests are parsed`() {
        val get = http("GET /v1/status HTTP/1.1\r\nHost: phone\r\n\r\n")!!
        assertEquals("GET /v1/status HTTP/1.1", get.line)

        val put = "PUT /v1/ntp HTTP/1.1\r\ncontent-length: 4\r\n\r\n"
        assertNull("headers incomplete", http("PUT /v1/ntp HTTP/1.1\r\nCont"))
        assertNull("body incomplete", http(put + "ab"))
        assertEquals("abcd", String(http(put + "abcd")!!.body!!))
        assertEquals("abcd", String(http(put.replace("ntp", "time") + "abcd")!!.body!!))
        assertNull("body too long", http(put + "abcde")!!.body)
        assertNull("no length", http("PUT /v1/ntp HTTP/1.1\r\n\r\nabcd")!!.body)
        assertNull("oversized", http("PUT /v1/ntp HTTP/1.1\r\nContent-Length: 513\r\n\r\n")!!.body)
    }

    @Test
    fun rejectsConsistentButLateSamplesAndIgnoresAnAsymmetricOutlier() {
        val fit = ClockFit()
        val delayed = List(5) { ClockSample(5.0, -0.159, 0.058) }
        assertFalse(fit.update(delayed, 5.0, live = true))
        assertTrue(fit.points.isEmpty())
        val good = batch(10.0, -0.165)
        val outlier = ClockSample(10.0, -0.145, 0.001)
        assertTrue(fit.update(good + outlier, 10.0, live = false))
        assertFalse(fit.update(delayed.map { ClockSample(20.0, it.offset, it.delay) }, 20.0, live = true))
        assertEquals(-0.165, fit.offset(30.0), 1e-9)
        assertEquals(2, fit.rejectedBatches)
        fit.changeSource(31.0)
        assertEquals(0, fit.rejectedBatches)
    }

    @Test
    fun confirmsClockStepsFromDistinctBurstsAndKeepsSlewLimit() {
        val fit = ClockFit()
        repeat(6) { fit.update(batch(it * 10.0, 0.0), it * 10.0, live = false) }
        val jump = batch(61.0, 0.025)
        assertFalse(fit.update(jump, 61.0, live = true))
        assertFalse(fit.update(jump, 62.0, live = true))
        assertFalse(fit.update(batch(65.0, 0.025), 65.0, live = true))
        assertTrue(fit.update(batch(69.0, 0.025), 69.0, live = true))
        assertEquals(0.0, fit.offset(69.0), 1e-9)
        assertEquals(0.005, fit.offset(74.0), 1e-9)
        assertEquals(0.025, fit.offset(95.0), 1e-9)
        assertEquals(1, fit.points.size)
    }

    @Test
    fun recentMedianSuppressesOneNoisyBurst() {
        val fit = ClockFit()
        for (t in 0..3) fit.update(batch(t * 5.0, 0.0), t * 5.0, live = false)
        assertTrue(fit.update(batch(20.0, 0.004), 20.0, live = true))
        assertEquals(0.0, fit.offset(24.0), 1e-9)
        assertFalse(fit.update(batch(15.0, 0.0), 25.0, live = true))
    }
}
