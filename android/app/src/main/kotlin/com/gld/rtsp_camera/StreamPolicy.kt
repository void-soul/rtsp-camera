package com.gld.rtsp_camera

import android.os.PowerManager
import kotlin.math.max
import kotlin.math.min

enum class StreamMode {
    MANUAL, ENDURANCE, BALANCED, SPORTS;

    fun shutter(fps: Int) = if (this == SPORTS) (if (fps > 60) 1000 else 500) else 0

    companion object {
        fun saved(name: String?, legacy: Boolean): StreamMode =
            entries.firstOrNull { it.name == name } ?: if (name == null && legacy) BALANCED else MANUAL
    }
}

/** Recommended settings in Mbps. H.264 fallback has extra headroom. */
class StreamProfile(width: Int, height: Int, fps: Int, hevc: Boolean = true,
                    mode: StreamMode = StreamMode.BALANCED, hdr: Boolean = false) {
    val bitrate: Int
    val gop = when (mode) {
        StreamMode.ENDURANCE -> min(fps, 60)
        StreamMode.SPORTS -> 5
        else -> min(fps, 30)
    }
    val shutter = mode.shutter(fps)
    val codec: String = if (hevc) "h265" else "h264"
    /** Send queue in frames: five slots up to 30 fps, and about the same time at higher rates. */
    val queue: Int = (fps / 6).coerceIn(5, 10)

    init {
        val pixels = width * height
        val rates = when {
            pixels <= 640 * 480 -> intArrayOf(1, 2, 4)
            pixels <= 1280 * 720 -> intArrayOf(3, 5, 10)
            pixels <= 1280 * 960 -> intArrayOf(4, 7, 14)
            pixels <= 1920 * 1080 -> intArrayOf(6, 10, 20)
            pixels <= 2560 * 1440 -> intArrayOf(10, 15, 30)
            pixels <= 2560 * 1920 -> intArrayOf(12, 20, 40)
            else -> intArrayOf(15, 25, 50)
        }
        val base = if (fps <= 30) rates[0] else if (fps <= 60) rates[1] else rates[2]
        val target = when (mode) {
            StreamMode.ENDURANCE -> (base * 4 + 2) / 5
            StreamMode.SPORTS -> (base * 8 + 2) / 5
            StreamMode.BALANCED -> base
            StreamMode.MANUAL -> error("Manual mode keeps the selected settings")
        }
        bitrate = when {
            !hevc -> min(60, (target * 3 + 1) / 2)
            hdr -> min(if (mode == StreamMode.SPORTS && fps <= 60) 45 else 60, (target * 6 + 4) / 5)
            else -> min(60, target)
        }
    }
}

enum class Heat { NORMAL, SERIOUS, CRITICAL }

/** One sample per second on the main thread. An intentionally paused input cannot stall. */
internal class VideoWatchdog {
    enum class Action { WAIT, DETACH_INPUT, RESTART, STOP }

    // Set by codec configuration or by the first actual frame, read by the GL relay.
    @Volatile var primed = false
    private var idleTicks = 0
    private var silentTicks = 0
    private var attemptedRecovery = false

    fun resetTimers() {
        silentTicks = 0
        idleTicks = 0
    }

    /** A reconnect alone says nothing about the health of the running encoder. */
    fun onPlay(resumingInput: Boolean) {
        idleTicks = 0
        if (resumingInput) silentTicks = 0
    }

    fun failure(): Action {
        if (attemptedRecovery) return Action.STOP
        attemptedRecovery = true
        resetTimers()
        return Action.RESTART
    }

    fun tick(expecting: Boolean, delivered: Boolean, starting: Boolean, canDetach: Boolean,
             inputEnabled: Boolean = expecting): Action {
        if (delivered) {
            primed = true
            attemptedRecovery = false
        }
        // A stopped lifecycle suppresses stall detection, but a disconnected
        // player must still let go of its input and put the drain thread to sleep.
        val idle = inputEnabled && primed && canDetach
        silentTicks = if (expecting && !idle && !delivered) silentTicks + 1 else 0
        if (silentTicks >= (if (starting) 10 else 4)) return failure()

        // A primed GL relay already suppresses the main output while idle. Count
        // the reconnect grace period even if it produces no more frames.
        idleTicks = if (idle) idleTicks + 1 else 0
        if (idleTicks < 2) return Action.WAIT
        idleTicks = 0
        return Action.DETACH_INPUT
    }
}

/**
 * Bitrate share allowed at the current temperature. Heat alone changes nothing; heat plus missed
 * frames lowers the ceiling in steps, and it is restored step by step. 0 means stop.
 */
class ThermalPolicy {
    var factor = 1.0
        private set
    private var stressedSince: Double? = null
    private var stableSince: Double? = null

    fun update(heat: Heat, stressed: Boolean, now: Double) {
        if (heat == Heat.CRITICAL) {
            factor = 0.0
            return
        }
        if (heat == Heat.SERIOUS && stressed) {
            stableSince = null
            val start = stressedSince ?: now
            stressedSince = start
            if (now - start >= 45) factor = 0.5
            else if (now - start >= 10) factor = min(factor, 0.75)
        } else {
            stressedSince = null
            val start = stableSince ?: now
            stableSince = start
            if (heat == Heat.NORMAL) factor = 1.0
            else if (now - start >= 30) {
                factor = min(1.0, factor + 0.25)
                stableSince = now
            }
        }
    }

    companion object {
        /** Android closes cameras at EMERGENCY, so that is where streaming has to end. */
        fun heatFor(status: Int): Heat = when {
            status >= PowerManager.THERMAL_STATUS_EMERGENCY -> Heat.CRITICAL
            status >= PowerManager.THERMAL_STATUS_SEVERE -> Heat.SERIOUS
            else -> Heat.NORMAL
        }
    }
}

/**
 * Encoder target in bit/s: the user's bitrate, lowered by packet loss (ABR) and separately by
 * heat, so cooling down never undoes a network limit and the other way round.
 */
class BitrateController {
    private var user = 0
    private var network = 0
    private var thermal = 1.0
    private var cleanMs = 0L
    private var lastReportMs = 0L
    private var adaptive = true
    private var tcp = false
    private var lastDrops = 0L
    private var lastReduction = 0L
    private var clearSince = 0L
    private var queuedTicks = 0
    private var probing = false

    @get:Synchronized
    val target: Int
        get() = min(network, max(user / 5, (user * thermal).toInt()))

    /** Only adaptive TCP sessions on 2.4 GHz Wi-Fi start with a bandwidth probe. */
    @Synchronized
    fun reset(userBps: Int, adaptive: Boolean, nowMs: Long, tcp: Boolean = false,
              slowBand: Boolean = false, dropped: Long = 0) {
        user = userBps
        this.tcp = tcp
        lastDrops = dropped
        lastReduction = nowMs - 1000
        clearSince = nowMs
        queuedTicks = 0
        probing = adaptive && tcp && slowBand
        network = if (probing) min(userBps, max(userBps / 5, 8_000_000)) else userBps
        this.adaptive = adaptive
        cleanMs = 0
        lastReportMs = nowMs
    }

    @Synchronized
    fun setThermal(factor: Double) { thermal = factor }

    // TCP retransmissions hide loss from RTCP. Only use actual send backlog or
    // queue eviction, not capture timestamp gaps caused by changing lenses.
    @Synchronized
    fun onTcpTick(nowMs: Long, queued: Int, dropped: Long, fps: Int, delivered: Boolean) {
        if (!adaptive || !tcp) return
        val overflow = dropped > lastDrops
        lastDrops = dropped
        val backlogged = queued >= max(2, (fps + 9) / 10)
        queuedTicks = if (backlogged) queuedTicks + 1 else 0
        if (overflow || queuedTicks >= 2 || queued * 4 >= fps) {
            clearSince = nowMs
            if (nowMs - lastReduction >= 1000) {
                // The synchronized TCP queue only holds two seconds. With
                // 750 ms already pending, another 20% step can leave it full
                // before the next one-second rate adjustment.
                val percent = when {
                    fps > 0 && queued * 4 >= fps * 3 -> 50
                    overflow -> 65
                    else -> 80
                }
                network = max(user / 5, (target.toLong() * percent / 100).toInt())
                probing = false
                lastReduction = nowMs
            }
            return
        }
        if (backlogged || !delivered || thermal < 1.0) {
            clearSince = nowMs
            return
        }
        if (network < user && nowMs - clearSince >= (if (probing) 8000 else 15000)) {
            network = min(user.toLong(), network.toLong() * (if (probing) 115 else 110) / 100).toInt()
            clearSince = nowMs
        }
    }

    /** RTCP receiver report. [fractionLost] is in 1/256. */
    @Synchronized
    fun onReport(fractionLost: Int, nowMs: Long) {
        val elapsed = nowMs - lastReportMs
        lastReportMs = nowMs
        if (!adaptive) return
        if (fractionLost > 12) { // more than ~5%
            network = max(user / 5, (target.toLong() * 3 / 4).toInt())
            cleanMs = 0
            lastReduction = nowMs
            clearSince = nowMs
            probing = false
        } else if (tcp) {
            // The tick owns recovery even when clients send clean receiver reports.
            return
        } else if (fractionLost <= 2) {
            cleanMs += min(elapsed, 5_000L)
            if (cleanMs >= 15_000 && network < user) {
                network = min(user.toLong(), network.toLong() * 11 / 10).toInt()
                cleanMs = 0
            }
        } else {
            cleanMs = 0
        }
    }
}

/** Same MP4 format limits as iOS. The selected Android encoder may have a lower ceiling. */
internal object RecordingRate {
    val choices = listOf(1,2,3,4,5,6,8,10,12,15,20,25,30,35,40,45,50,55,60,80,100,120,150,200)
    fun ceiling(width: Int, height: Int, fps: Int, hevc: Boolean, hardware: Int): Int {
        val format = when {
            width * height <= 1_300_000 -> 60
            width * height <= 2_100_000 -> if (fps <= 30) 100 else 120
            width * height <= 5_000_000 -> 150
            hevc -> 200
            else -> 150
        }
        return min(format, hardware)
    }

    // Older peers only publish a ceiling. Every integer up to it remains writable.
    fun options(maximum: Int, current: Int = 0, presets: List<List<Int>> = emptyList()): List<Int> {
        val common = presets.reduceOrNull { a, b -> a.filter { it in b } } ?: choices
        return (common + maximum + current).filter { it in 1..maximum }.distinct().sorted()
    }
}
