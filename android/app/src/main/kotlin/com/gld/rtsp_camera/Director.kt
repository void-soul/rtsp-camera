package com.gld.rtsp_camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.BatteryManager
import android.util.Base64
import android.util.Size
import androidx.camera.core.ImageAnalysis
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal class CameraAdvertisement(context: Context) : NsdManager.RegistrationListener {
    private val nsd = context.getSystemService(NsdManager::class.java)
    fun start() {
        val info = NsdServiceInfo().apply { serviceType = SERVICE; serviceName = SyncService.cameraID; port = 9124 }
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, this) }
    }
    fun stop() { runCatching { nsd.unregisterService(this) } }
    override fun onServiceRegistered(info: NsdServiceInfo) {}
    override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {}
    override fun onServiceUnregistered(info: NsdServiceInfo) {}
    override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
}

internal data class TakePlan(val id: String, val startAt: Long, val offset: Double, val uncertainty: Double,
                            val matchName: String? = null) {
    val deadline get() = startAt - offset
    fun valid(now: Double) = id.matches(Regex("[A-Za-z0-9_-]{1,40}")) &&
        startAt in 1_500_000_000_000..4_000_000_000_000 && uncertainty in 0.0..100.0 && deadline-now in 100.0..5000.0
    companion object {
        fun parse(o: JSONObject): TakePlan? {
            val match = if (o.has("matchName")) RecordingNames.parse(o.opt("matchName")) ?: return null else null
            if (o.length() != (if (match == null) 4 else 5)) return null
            val id = o.opt("sessionID") as? String ?: return null
            val start = o.opt("startAt") as? Long ?: return null
            val offset = o.opt("offsetMs") as? Number ?: return null
            val error = o.opt("uncertaintyMs") as? Number ?: return null
            return TakePlan(id,start,offset.toDouble(),error.toDouble(),match).takeIf { it.valid(ConsoleClock.now()) }
        }
    }
}

// A camera surface can already have several frames in flight when the encoder
// gets a sync request. Prime only the short window around a scheduled start.
internal class StartKeyframes(private val deadline: Double, fps: Int) {
    private val frameUs = 1_000_000.0 / fps.coerceAtLeast(1)
    private var remaining = 6

    fun request(ptsUs: Long, key: Boolean): Boolean {
        val until = deadline * 1000.0 - ptsUs
        if (until <= 0 && (key || until < -2 * frameUs)) remaining = 0
        if (remaining == 0 || until > 4 * frameUs) return false
        remaining--
        return true
    }
}

internal class TakeStats(val plan: TakePlan? = null, private val fps: Int = 60) {
    val startKeys = plan?.let { StartKeyframes(it.deadline, fps) }
    private var count = 0L
    private var first = 0L
    private var previous = 0L
    private var partStart = 0L
    private var gaps = 0L
    private var longest = 0L
    @Synchronized fun append(pts: Long, newPart: Boolean) {
        if (newPart) partStart = pts
        if (count++ == 0L) first = pts else {
            val delta = pts - previous
            longest = maxOf(longest,delta)
            gaps += maxOf(0,(delta * fps / 1e6).roundToInt() - 1)
        }
        previous = pts
    }
    @Synchronized fun snapshot(): JSONObject {
        val data = JSONObject().put("frames",count).put("gaps",gaps).put("maxGapMs",longest/1000.0)
        plan?.let {
            data.put("sessionID",it.id).put("startAt",it.startAt).put("uncertaintyMs",it.uncertainty)
            if (count>0) data.put("firstAt",first/1000.0+it.offset).put("partAt",partStart/1000.0+it.offset)
        }
        return data
    }
}

// K80 Pro 4K60 MP4 and active RTSP use existing keyframes instead of requesting
// an additional camera surface. A listening RTSP server needs no encoder input.
internal fun useAnalysisForFinder(encoderBound: Boolean, recording: Boolean, uhd60: Boolean) =
    !encoderBound || (recording && !uhd60)

/** Sample one Y/U/V plane directly into the final, upright NV21 thumbnail. */
internal class FinderPlane(private val data: ByteBuffer, private val rowStride: Int, private val pixelStride: Int) {
    fun copyTo(nv21: ByteArray, index: Int, input: VideoSize, output: VideoSize,
               left: Int, top: Int, rotation: Int) {
        val step = if (index == 0) 1 else 2
        val offset = if (index == 0) 0 else output.width * output.height + (2 - index)
        sample(step, input, output, left, top, rotation) { x, y, value ->
            nv21[offset + y * output.width + x * step] = value
        }
    }

    fun copyTo(target: FinderPlane, index: Int, input: VideoSize, output: VideoSize,
               left: Int, top: Int, rotation: Int) {
        val offset = target.data.position()
        sample(if (index == 0) 1 else 2, input, output, left, top, rotation) { x, y, value ->
            target.data.put(offset + y * target.rowStride + x * target.pixelStride, value)
        }
    }

    private inline fun sample(step: Int, input: VideoSize, output: VideoSize,
                              left: Int, top: Int, rotation: Int, put: (Int, Int, Byte) -> Unit) {
        val width = input.width / step
        val height = input.height / step
        var start = data.position() + top / step * rowStride + left / step * pixelStride
        val dx: Int
        val dy: Int
        when (rotation) {
            90 -> {
                start += (height - 1) * rowStride
                dx = -rowStride
                dy = pixelStride
            }
            180 -> {
                start += (height - 1) * rowStride + (width - 1) * pixelStride
                dx = -pixelStride
                dy = -rowStride
            }
            270 -> {
                start += (width - 1) * pixelStride
                dx = rowStride
                dy = -pixelStride
            }
            else -> {
                dx = pixelStride
                dy = rowStride
            }
        }
        val w = output.width / step
        val h = output.height / step
        val sourceWidth = if (rotation % 180 == 0) width else height
        val sourceHeight = if (rotation % 180 == 0) height else width
        for (y in 0 until h) {
            val base = start + y * sourceHeight / h * dy
            for (x in 0 until w) {
                put(x, y, data[base + x * sourceWidth / w * dx])
            }
        }
    }
}

// Each size has its own demand and newest sample. Alternating two consoles must
// not give a low-bandwidth viewer the other viewer's 640px JPEG.
internal class FinderTier(val edge: Int, private val interval: Int) {
    data class Frame(val stamp: Double, val jpeg: String)
    @Volatile private var latest = Frame(0.0, "")
    @Volatile private var requested = Double.NEGATIVE_INFINITY

    fun read(now: Double): Frame {
        requested = now
        return latest
    }
    fun wanted(now: Double) = now - requested < 1200
    fun due(now: Double, hot: Boolean) = wanted(now) && now - latest.stamp >= if (hot) 500 else interval
    fun publish(stamp: Double, jpeg: String) {
        if (stamp > latest.stamp) latest = Frame(stamp, jpeg)
    }
    fun clear(keepDemand: Boolean) {
        if (!keepDemand) requested = Double.NEGATIVE_INFINITY
        latest = Frame(0.0, "")
    }
}

internal class DirectorFinder {
    private val low = FinderTier(320, 190)
    private val high = FinderTier(640, 63)
    @Volatile private var since = 0.0
    @Volatile var hot = false
    private var lastReport = 0.0
    private var lastSent = 0.0
    private var sent = 0L
    @Volatile private var suspendedUntil = 0.0
    fun suspendPreview() { suspendedUntil = ConsoleClock.now() + 15_000 }
    // A new orientation invalidates the old frames, but existing viewers still
    // want the next one. Leaving the foreground also expires their requests.
    @Synchronized fun clear(keepDemand: Boolean = false) {
        since = ConsoleClock.now()
        low.clear(keepDemand)
        high.clear(keepDemand)
    }

    fun isCurrent(stamp: Double) = stamp >= since
    fun wanted(now: Double) = now >= suspendedUntil && (low.wanted(now) || high.wanted(now))
    fun due(now: Double) = now >= suspendedUntil && (low.due(now, hot) || high.due(now, hot))

    @Synchronized private fun publish(tier: FinderTier, stamp: Double, jpeg: String) {
        val now = ConsoleClock.now()
        if (isCurrent(stamp) && now >= suspendedUntil && tier.wanted(now)) tier.publish(stamp, jpeg)
    }

    private inline fun thumbnails(stamp: Double, render: (Int) -> String) {
        val now = ConsoleClock.now()
        if (now < suspendedUntil || !isCurrent(stamp)) return
        if (low.due(now, hot)) publish(low, stamp, render(low.edge))
        if (high.due(now, hot)) publish(high, stamp, render(high.edge))
    }

    fun decoded(image: android.media.Image, stamp: Double) {
        val planes = image.planes
        // Both RTSP mounts and MP4 carry upright pixels already.
        thumbnails(stamp) { edge ->
            compress(image.cropRect, 0, edge) { i ->
                val p = planes[i]
                FinderPlane(p.buffer, p.rowStride, p.pixelStride)
            }
        }
    }

    fun read(small: Boolean): CameraReply {
        val requested = ConsoleClock.now()
        val frame = (if (small) low else high).read(requested)
        val fresh = isCurrent(frame.stamp) && requested - frame.stamp in 0.0..1000.0 &&
            frame.jpeg.isNotEmpty()
        if (fresh && lastSent != frame.stamp) {
            lastSent = frame.stamp
            sent++
        }
        if (requested - lastReport >= 5000) {
            android.util.Log.d("Director", "Viewfinder frames served=$sent fresh=$fresh")
            lastReport = requested
        }
        return CameraReply("200 OK",JSONObject().put("stamp",frame.stamp)
            .put("jpeg", if (fresh) frame.jpeg else "").toString())
    }
    fun analysis(rotation: Int, size: VideoSize, configure: (ImageAnalysis.Builder) -> Unit): ImageAnalysis =
        ImageAnalysis.Builder().also(configure).setTargetRotation(rotation)
            .setTargetResolution(Size(size.width, size.height))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()

    val analyzer = ImageAnalysis.Analyzer { image ->
        try {
            thumbnails(ConsoleClock.now()) { edge ->
                compress(image.cropRect, image.imageInfo.rotationDegrees, edge) { i ->
                    val p = image.planes[i]
                    FinderPlane(p.buffer, p.rowStride, p.pixelStride)
                }
            }
        } catch (_: Exception) {
            // Losing a thumbnail should never stop the encoder.
        } finally { image.close() }
    }

    private inline fun compress(crop: Rect, rotation: Int, edge: Int, read: (Int) -> FinderPlane): String {
        val input = VideoSize(crop.width(), crop.height())
        val output = input.rotated(rotation).scaled(edge)
        val (w, h) = output
        val nv21 = ByteArray(w*h*3/2)
        for (index in 0..2) {
            read(index).copyTo(nv21, index, input, output, crop.left, crop.top, rotation)
        }
        val bytes = ByteArrayOutputStream()
        check(YuvImage(nv21,ImageFormat.NV21,w,h,null).compressToJpeg(Rect(0,0,w,h),48,bytes))
        return Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP)
    }
}
