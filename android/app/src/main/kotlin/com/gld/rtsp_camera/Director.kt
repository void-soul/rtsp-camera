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

internal data class TakePlan(val id: String, val startAt: Long, val offset: Double, val uncertainty: Double) {
    val deadline get() = startAt - offset
    fun valid(now: Double) = id.matches(Regex("[A-Za-z0-9_-]{1,40}")) &&
        startAt in 1_500_000_000_000..4_000_000_000_000 && uncertainty in 0.0..100.0 && deadline-now in 100.0..5000.0
    companion object {
        fun parse(o: JSONObject): TakePlan? {
            if (o.length()!=4) return null
            val id = o.opt("sessionID") as? String ?: return null
            val start = o.opt("startAt") as? Long ?: return null
            val offset = o.opt("offsetMs") as? Number ?: return null
            val error = o.opt("uncertaintyMs") as? Number ?: return null
            return TakePlan(id,start,offset.toDouble(),error.toDouble()).takeIf { it.valid(ConsoleClock.now()) }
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

// Keep at most the newest viewfinder sample. Reading the cache never rebinds CameraX.
internal class DirectorFinder {
    private data class Frame(val stamp: Double, val jpeg: String)
    @Volatile private var latest = Frame(0.0,"")
    @Volatile private var since = 0.0
    @Volatile private var requested = Double.NEGATIVE_INFINITY
    @Volatile private var low = true
    @Volatile var hot = false
    private var lastReport = 0.0
    private var lastSent = 0.0
    private var sent = 0L
    private val interval get() = if (hot) 500 else if (low) 190 else 63
    @Volatile private var suspendedUntil = 0.0
    fun suspendPreview() { suspendedUntil = ConsoleClock.now() + 15_000 }
    // Discard cached and in-flight frames when the camera leaves the foreground.
    @Synchronized fun clear() {
        since = ConsoleClock.now()
        requested = Double.NEGATIVE_INFINITY
        latest = Frame(0.0, "")
    }

    fun isCurrent(stamp: Double) = stamp >= since
    fun wanted(now: Double) = now >= suspendedUntil && now - requested < 1200
    fun due(now: Double) = wanted(now) && now - latest.stamp >= interval

    @Synchronized private fun publish(stamp: Double, jpeg: String) {
        if (stamp > latest.stamp && isCurrent(stamp) && wanted(ConsoleClock.now()))
            latest = Frame(stamp, jpeg)
    }

    fun decoded(image: android.media.Image, stamp: Double) {
        val planes = image.planes
        val crop = image.cropRect
        val jpeg = compress(crop.width(), crop.height()) { i ->
            val p = planes[i]
            val sub = if (i == 0) 1 else 2
            val offset = crop.top / sub * p.rowStride + crop.left / sub * p.pixelStride
            Plane(p.buffer, p.rowStride, p.pixelStride, offset)
        }
        publish(stamp, jpeg)
    }

    fun read(small: Boolean): CameraReply {
        low = small
        requested = ConsoleClock.now()
        val frame = latest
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
    fun analysis(configure: (ImageAnalysis.Builder) -> Unit): ImageAnalysis =
        ImageAnalysis.Builder().also(configure).setTargetResolution(Size(640,360))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()

    val analyzer = ImageAnalysis.Analyzer { image ->
        try {
            val now = ConsoleClock.now()
            if (due(now)) {
                val jpeg = compress(image.width, image.height) { i ->
                    val p = image.planes[i]
                    Plane(p.buffer, p.rowStride, p.pixelStride)
                }
                publish(now, jpeg)
            }
        } catch (_: Exception) {
            // Losing a thumbnail should never stop the encoder.
        } finally { image.close() }
    }

    private class Plane(val buffer: java.nio.ByteBuffer, val rowStride: Int, val pixelStride: Int, val offset: Int = 0)

    private inline fun compress(width: Int, height: Int, read: (Int) -> Plane): String {
        val w = minOf(if (low || hot) 320 else 640, width) and -2
        val h = (height * w / width) and -2
        val nv21 = ByteArray(w*h*3/2)
        for (index in 0..2) {
            val plane = read(index)
            val step = if (index==0) 1 else 2
            val offset = if (index==0) 0 else w*h + (2-index)
            val planeData = plane.buffer
            for (y in 0 until h/step) {
                val base = planeData.position() + plane.offset + (y*height/h)*plane.rowStride
                for (x in 0 until w/step) {
                    nv21[offset+y*w+x*step] = planeData[base+(x*width/w)*plane.pixelStride]
                }
            }
        }
        val bytes = ByteArrayOutputStream()
        check(YuvImage(nv21,ImageFormat.NV21,w,h,null).compressToJpeg(Rect(0,0,w,h),48,bytes))
        return Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP)
    }
}
