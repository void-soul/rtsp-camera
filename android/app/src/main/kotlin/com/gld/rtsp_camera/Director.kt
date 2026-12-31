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
import androidx.camera.core.ImageProxy
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.math.roundToInt

internal object DirectorAccess {
    @Volatile var peer = ""
    fun permits(caller: String, line: String): Boolean {
        val ip = peer
        if (line.contains("/v1/director ") || line.contains("/v1/preview ") || line.contains("/v1/probe "))
            return ip.isNotEmpty() && ip == caller
        return ip.isEmpty() || !line.startsWith("PUT ") || ip == caller
    }
}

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

internal class TakeStats(val plan: TakePlan? = null, private val fps: Int = 60) {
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

// Keep at most the newest viewfinder sample. Reading the cache never rebinds CameraX.
internal class DirectorFinder {
    private data class Frame(val stamp: Double, val jpeg: String)
    @Volatile private var latest = Frame(0.0,"")
    @Volatile private var requested = 0.0
    @Volatile private var low = true
    @Volatile var hot = false
    private var lastReport = 0.0
    private var lastSent = 0.0
    private var sent = 0L
    fun read(small: Boolean): CameraReply {
        low = small
        requested = ConsoleClock.now()
        val frame = latest
        val fresh = requested - frame.stamp < 1000 && frame.jpeg.isNotEmpty()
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
    fun analysis(executor: Executor): ImageAnalysis =
        ImageAnalysis.Builder().setTargetResolution(Size(640,360))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build().also {
                it.setAnalyzer(executor) { image ->
                    try {
                        val now = ConsoleClock.now()
                        val interval = if (hot) 500 else if (low) 190 else 63
                        if (DirectorAccess.peer.isNotEmpty() && now-requested < 1200 && now-latest.stamp >= interval)
                            latest = Frame(now, compress(image, if (low || hot) 320 else 640))
                    } catch (_: Exception) {
                        // Losing a thumbnail should never stop the encoder.
                    } finally { image.close() }
                }
            }

    private fun compress(image: ImageProxy, width: Int): String {
        val w = minOf(width,image.width) and -2
        val h = (image.height*w/image.width) and -2
        val nv21 = ByteArray(w*h*3/2)
        image.planes.forEachIndexed { index, plane ->
            val step = if (index==0) 1 else 2
            val offset = if (index==0) 0 else w*h + (2-index)
            val planeData = plane.buffer
            for (y in 0 until h/step) {
                val base = planeData.position() + (y*image.height/h)*plane.rowStride
                for (x in 0 until w/step) {
                    nv21[offset+y*w+x*step] = planeData[base+(x*image.width/w)*plane.pixelStride]
                }
            }
        }
        val bytes = ByteArrayOutputStream()
        check(YuvImage(nv21,ImageFormat.NV21,w,h,null).compressToJpeg(Rect(0,0,w,h),48,bytes))
        return Base64.encodeToString(bytes.toByteArray(),Base64.NO_WRAP)
    }
}
