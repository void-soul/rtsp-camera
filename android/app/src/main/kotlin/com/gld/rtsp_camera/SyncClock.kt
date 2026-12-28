package com.gld.rtsp_camera

import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** 64-bit NTP timestamps: seconds since 1900 in the high word, binary fraction in the low word. */
object NetworkTime {
    private const val UNIX_TO_NTP = 2_208_988_800L
    private const val ERA = 4_294_967_296.0 // 2^32

    /** Size of the RTP header extension that carries the capture time. */
    const val EXTENSION_BYTES = 16

    fun pack(unix: Double): Long {
        val seconds = floor(unix)
        val high = (seconds.toLong() + UNIX_TO_NTP) and 0xFFFFFFFFL
        return (high shl 32) or ((unix - seconds) * ERA).toLong()
    }

    /** NTP seconds wrap in 2036: pick the era closest to [near]. */
    fun unpack(value: Long, near: Double): Double {
        val raw = (value ushr 32).toDouble() - UNIX_TO_NTP + (value and 0xFFFFFFFFL).toDouble() / ERA
        return raw + round((near - raw) / ERA) * ERA
    }

    fun read(data: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        return v
    }

    /** Writes the low [bytes] bytes of [value], big-endian. */
    fun write(data: ByteArray, offset: Int, value: Long, bytes: Int = 8) {
        for (i in 0 until bytes) data[offset + i] = (value ushr ((bytes - 1 - i) * 8)).toByte()
    }

    /** RFC 8285 one-byte header, local ID 1, eight-byte RFC 6051 capture time, padded to 16 bytes. */
    fun writeExtension(data: ByteArray, offset: Int, stamp: Long) {
        data[offset] = 0xBE.toByte()
        data[offset + 1] = 0xDE.toByte()
        data[offset + 2] = 0
        data[offset + 3] = 3
        data[offset + 4] = 0x17
        write(data, offset + 5, stamp)
        for (i in 13 until EXTENSION_BYTES) data[offset + i] = 0
    }
}

/** One NTP exchange. Times are seconds; [offset] is server time minus phone time. */
class ClockSample(val time: Double, val offset: Double, val delay: Double) {
    companion object {
        /** Checks an NTP reply to a request whose transmit timestamp was [cookie]; null if unusable. */
        fun parse(
            data: ByteArray, length: Int, sent: Double, received: Double, cookie: Long, base: Double
        ): ClockSample? {
            if (length < 48) return null
            val first = data[0].toInt() and 0xFF
            val stratum = data[1].toInt() and 0xFF
            if (first and 7 != 4 || first shr 6 == 3 || (first shr 3) and 7 !in 3..4) return null
            if (stratum !in 1..15 || NetworkTime.read(data, 24) != cookie) return null
            val rx = NetworkTime.read(data, 32)
            val tx = NetworkTime.read(data, 40)
            if (rx == 0L || tx == 0L) return null
            val t2 = NetworkTime.unpack(rx, base + sent)
            val t3 = NetworkTime.unpack(tx, base + sent)
            val delay = received - sent - (t3 - t2)
            val offset = ((t2 - (base + sent)) + (t3 - (base + received))) / 2
            if (t3 < t2 || delay < -0.00001 || delay >= 0.15 || abs(offset) >= 86_400) return null
            return ClockSample((sent + received) / 2, offset, max(delay, 0.0))
        }
    }
}

/**
 * Affine mapping from the phone clock to the PC clock. While a stream is live the offset never
 * steps: corrections are slewed at 1 ms per second.
 */
class ClockFit {
    private val samples = ArrayList<ClockSample>()
    val points: List<ClockSample> get() = samples
    var drift = 0.0
        private set
    var jitter = 0.0
        private set
    private var anchor = 0.0
    private var origin = 0.0
    private var correction = 0.0
    private var candidate: ClockSample? = null
    private var confirmations = 0
    var rejectedBatches = 0
        private set

    fun offset(t: Double): Double {
        val elapsed = t - anchor
        val slew = min(abs(correction), max(0.0, elapsed) * 0.001)
        return origin + elapsed * drift + if (correction < 0) -slew else slew
    }

    fun reset() {
        samples.clear()
        candidate = null
        confirmations = 0
        rejectedBatches = 0
        drift = 0.0; jitter = 0.0; anchor = 0.0; origin = 0.0; correction = 0.0
    }

    /** Forget the old server's history but keep the current offset. */
    fun changeSource(now: Double) {
        val previous = offset(now)
        reset()
        origin = previous
        anchor = now
    }

    /** One-off setting without a time server. */
    fun set(target: Double, now: Double, live: Boolean) {
        val current = offset(now)
        reset()
        anchor = now
        origin = if (live) current else target
        correction = target - origin
    }

    fun update(batch: List<ClockSample>, now: Double, live: Boolean): Boolean {
        if (accept(batch, now, live)) return true
        rejectedBatches++
        return false
    }

    // A busy uplink can give three consistent but equally late replies. Bound RTT
    // before choosing the tightest low-delay cluster, as on iOS.
    private fun accept(batch: List<ClockSample>, now: Double, live: Boolean): Boolean {
        val floorRtt = samples.filter { now - it.time < 120 }.minOfOrNull { it.delay }
        val limit = floorRtt?.let { (it + 0.012).coerceIn(0.016, 0.035) } ?: 0.035
        val best = batch.filter { it.delay in 0.0..limit }
            .sortedBy { it.offset }.windowed(3)
            .filter { it.last().offset - it.first().offset <= 0.006 }
            .minByOrNull { triple -> triple.sumOf { it.delay } } ?: return false
        val sample = best[1]
        val spread = best[2].offset - best[0].offset
        val current = offset(now)
        val last = samples.lastOrNull()
        if (last != null) {
            val age = sample.time - last.time
            if (age <= 0) return false
            val predicted = origin + correction + drift * (sample.time - anchor)
            val error = abs(sample.offset - predicted)
            if (error > 0.005 + min(age, 120.0) * 0.00008) {
                // Confirm a step in an established clock using three independent polls.
                // A large idle step after sleep must be adopted before PLAY.
                if (samples.size >= 2 && (live || error < 0.2)) {
                    if (sample.delay > min(0.018, (floorRtt ?: 0.012) + 0.006)) return false
                    val prior = candidate
                    if (prior != null && sample.time <= prior.time) return false
                    confirmations = if (prior != null && sample.time - prior.time <= 15 &&
                        abs(prior.offset - sample.offset) < 0.003) confirmations + 1 else 1
                    candidate = sample
                    if (confirmations < 3) return false
                }
                samples.clear()
                drift = 0.0
            } else if (age > 120) {
                samples.clear()
                drift = 0.0
            }
        }
        candidate = null
        confirmations = 0
        samples.add(sample)
        samples.removeAll { now - it.time > 300 }
        if (samples.size > 32) samples.removeAt(0)
        jitter = spread / 2
        val first = samples.firstOrNull()
        if (first != null && sample.time - first.time >= 40) {
            val mx = samples.sumOf { it.time } / samples.size
            val my = samples.sumOf { it.offset } / samples.size
            var xx = 0.0
            var xy = 0.0
            for (p in samples) {
                xx += (p.time - mx) * (p.time - mx)
                xy += (p.time - mx) * (p.offset - my)
            }
            drift = (xy / xx).coerceIn(-0.00015, 0.00015)
        }
        val projected = samples.takeLast(5).map { it.offset + drift * (now - it.time) }.sorted()
        val target = (projected[(projected.size - 1) / 2] + projected[projected.size / 2]) / 2
        anchor = now
        origin = if (live) current else target
        correction = target - origin
        return true
    }
}

/** Classify timestamps on the drain thread, before network buffering.
 * A slow first frame can fit both clocks. Only a frame in the future on MONOTONIC
 * and plausible on BOOTTIME establishes a nonzero offset, which survives stalls.
 */
class VideoTimestampMapper {
    private var bootOffsetUs = 0L
    private var previousUs = 0L
    private var pendingCorrection = false

    fun reset() {
        bootOffsetUs = 0L
        previousUs = 0L
        pendingCorrection = false
    }

    fun normalize(ptsUs: Long, monotonicUs: Long, bootUs: Long): Long {
        if (ptsUs <= 0) return ptsUs
        val mapped = if (bootOffsetUs == 0L && ptsUs > monotonicUs + 1_000L) {
            val normalized = SyncClock.toMonotonicUs(ptsUs, monotonicUs, bootUs) ?: return ptsUs
            // A single outlier on an otherwise monotonic stream must not lock us
            // to a clock many seconds behind. Confirm a backwards correction.
            if (previousUs == 0L || normalized > previousUs || pendingCorrection) {
                bootOffsetUs = ptsUs - normalized
            }
            pendingCorrection = true
            normalized
        } else {
            pendingCorrection = false
            ptsUs - bootOffsetUs
        }
        // Previously published timestamps cannot be retracted. During a correction
        // advance by at least one 90 kHz RTP tick until capture time catches up.
        val output = if (previousUs == 0L) mapped else maxOf(previousUs + 12L, mapped)
        previousUs = output
        return output
    }
}

/**
 * PC time for camera frames. The phone clock is [System.nanoTime] (CLOCK_MONOTONIC), the clock
 * MediaCodec input surfaces stamp frames with.
 */
object SyncClock {
    private val fit = ClockFit()
    private var live = false

    fun now(): Double = System.nanoTime() / 1e9

    /** Unix time minus phone clock, fixed at launch so a later wall-clock change moves nothing. */
    val base: Double = System.currentTimeMillis() / 1000.0 - now()

    /** The PC has set the time or an NTP server. New players then get capture times. */
    @Volatile var synced = false

    @Synchronized fun set(unix: Double, host: Double) { fit.set(unix - base - host, host, live) }
    @Synchronized fun setLive(value: Boolean) { live = value }
    @Synchronized fun changeSource() { fit.changeSource(now()) }
    @Synchronized fun reset() { if (!live) fit.reset() }
    @Synchronized fun update(batch: List<ClockSample>) = fit.update(batch, now(), live)
    @Synchronized fun <T> read(block: (ClockFit) -> T): T = block(fit)

    /** NTP timestamp of the instant [host] (seconds on the phone clock). */
    @Synchronized fun stamp(host: Double): Long = NetworkTime.pack(base + host + fit.offset(host))

    /** Phone-clock seconds at which a frame was captured, or null if its timestamp is unusable. */
    fun monotonicCaptureTime(ptsUs: Long): Double? =
        if (ptsUs > 0 && System.nanoTime() / 1000 - ptsUs in -1_000L..60_000_000L) ptsUs / 1e6 else null

    /**
     * Encoder surfaces use the monotonic clock, but some devices leave the sensor's boot-time
     * clock (which also runs during sleep) on the frame. Recognise either by the frame's age.
     */
    fun toMonotonicUs(ptsUs: Long, monotonicUs: Long, bootUs: Long): Long? {
        val plausible = -1_000L..60_000_000L
        return when {
            monotonicUs - ptsUs in plausible -> ptsUs
            bootUs - ptsUs in plausible -> ptsUs - bootUs + monotonicUs
            else -> null
        }
    }
}

/**
 * RTCP Sender Report + SDES for one RTP stream, at most one per second. The RTP and NTP times of
 * a report describe the same instant, which is what players need to line streams up.
 */
class SenderReports(private val ssrc: Long, private val clockRate: Int, cname: String) {
    private val id = cname.toByteArray().let { if (it.size > 255) it.copyOf(255) else it }
    private var packets = 0L
    private var octets = 0L
    private var next = Double.NEGATIVE_INFINITY

    /**
     * Counts a sent frame and returns the report to send with it, if one is due.
     * [payload] excludes RTP headers; [captured] is the frame's capture time on the phone clock.
     */
    fun record(count: Int, payload: Int, timestamp: Long, captured: Double?, now: Double, ntp: (Double) -> Long): ByteArray? {
        packets += count
        octets += payload
        if (now < next) return null
        next = now + 1
        val elapsed = if (captured != null) round((now - captured) * clockRate).toLong() else 0L
        val out = ByteArrayOutputStream(80)
        fun put(value: Long, bytes: Int) {
            val b = ByteArray(bytes)
            NetworkTime.write(b, 0, value, bytes)
            out.write(b, 0, bytes)
        }
        put(0x80C80006L, 4) // V=2, SR, 6 words follow
        put(ssrc, 4)
        put(ntp(now), 8)
        put(timestamp + elapsed, 4)
        put(packets, 4)
        put(octets, 4)

        // SDES chunk: SSRC, CNAME item, then 1-4 zero bytes up to a 32-bit boundary
        val padding = 4 - (id.size + 2) % 4
        val words = 1 + (id.size + 2 + padding) / 4
        put(0x81CA0000L or words.toLong(), 4)
        put(ssrc, 4)
        put(1, 1)
        put(id.size.toLong(), 1)
        out.write(id, 0, id.size)
        for (i in 0 until padding) out.write(0)
        return out.toByteArray()
    }
}
