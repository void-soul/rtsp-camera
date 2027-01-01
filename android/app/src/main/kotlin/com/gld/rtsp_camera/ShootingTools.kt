package com.gld.rtsp_camera

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.*
import android.widget.TextView
import androidx.camera.view.PreviewView
import org.json.JSONObject
import java.util.Locale

internal fun Context.preflightText(state: JSONObject): String {
    fun title(key: String) = when (key) {
        "format" -> tr("格式或方向不兼容","Format or orientation")
        "camera" -> tr("相机未就绪","Camera unavailable")
        "storage" -> tr("存储不可用","Storage unavailable")
        "storageUnknown" -> tr("存储待确认","Check storage")
        "microphone" -> tr("麦克风权限","Microphone permission")
        "overheat","hot" -> tr("过热","Hot")
        "busy" -> tr("机位使用中","Camera in use")
        "network" -> tr("网络接口不可用","Network unavailable")
        "lowBattery" -> tr("电量低","Low battery")
        "lowStorage" -> tr("空间不足","Low storage")
        "clock" -> tr("检查校时","Check clock")
        "mainBusy" -> tr("主流使用中","Main in use")
        "previewBusy" -> tr("预览流使用中","Preview in use")
        else -> key
    }
    val lines = mutableListOf(if (state.optBoolean("ready")) tr("✓ 就绪","✓ Ready") else tr("✕ 未就绪","✕ Not ready"))
    for (key in listOf("errors","warnings")) {
        val items = state.optJSONArray(key) ?: continue
        for (i in 0 until items.length()) lines.add((if (key == "errors") "✕ " else "△ ")+title(items.getString(i)))
    }
    val level = state.optInt("battery",-1).takeIf { it in 0..100 }?.let { "$it%" } ?: "—"
    lines.add(level + (if (state.optBoolean("charging")) " +" else "") + "   ·   " +
        tr("热状态 ","Heat ")+state.optInt("heat")+"   ·   "+state.optString("clockState")+
        (state.optDouble("estimateMS").takeIf { it.isFinite() }?.let { String.format(Locale.US," ±%.1f ms",it) } ?: ""))
    if (state.has("remainingSeconds")) lines.add(tr("约可录 ","Est. recording ")+state.optLong("remainingSeconds")/60+" min")
    return lines.joinToString("\n")
}

internal fun Context.streamText(state: JSONObject, short: Boolean = false): String =
    listOf("main","preview").mapNotNull { key ->
        val side = state.optJSONObject(key) ?: return@mapNotNull null
        val name = if (key=="main") tr("主流","Main") else tr("预览流","Preview")
        val playing = side.optBoolean("playing")
        val value = when {
            side.optBoolean("paused") -> tr("暂停","Paused")
            playing -> String.format(Locale.US,"%.1f fps · %.1f Mb/s",side.optDouble("fps",0.0),side.optDouble("mbps",0.0))
            !side.optBoolean("enabled") -> tr("关闭","Off")
            !side.optBoolean("available") -> side.optString("reason").ifEmpty { tr("不可用","Unavailable") }
            side.optBoolean("encoding") -> tr("预热","Priming")
            else -> tr("待机","Idle")
        }
        val more = if (short) "" else "\n" + listOf(side.optString("client"),side.optString("transport"),
            if (side.optBoolean("encoding")) tr("编码中","Encoding") else tr("未编码","Idle"),
            tr("队列 ","Queue ")+side.optInt("queue"),tr("丢帧 ","Drops ")+side.optLong("droppedFrames"))
            .filter { it.isNotBlank() }.joinToString("  ")
        "$name  $value$more"
    }.joinToString(if (short) "    " else "\n\n")

internal fun recordingMeters(state: JSONObject) = listOfNotNull(
    state.optDouble("writeMbps").takeIf { it.isFinite() }?.let { String.format(Locale.US,"MP4 %.1f Mb/s", it) },
    state.optDouble("audioPeakDb").takeIf { it.isFinite() }?.let { String.format(Locale.US,"MIC %.1f dBFS", it) }
).joinToString("    ")

internal class ShootingTools(private val activity: MainActivity, private val stream: StreamManager) {
    private val preview = activity.findViewById<PreviewView>(R.id.surfaceView)
    private val container get() = preview.parent as ViewGroup
    private val overlay = ShootingOverlay(activity)
    private var lock: View? = null
    private var last = ""
    private val events = ArrayDeque<String>()
    private var lastDrops = 0L
    private var silent = 0
    private var lastActive = false

    private fun event(value: String) {
        if (events.size >= 80) events.removeFirst()
        events.addLast(android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis()).toString()+"  "+value)
    }

    fun tick() {
        val active = stream.isStreaming()
        if (active || lastActive) {
            val status = listOf(if (stream.recording) "REC" else if (active) "RTSP" else "STOP",
                if (stream.mainPlaying && !stream.recording) "MAIN" else "",
                if (stream.previewPlaying) "PREVIEW" else "",
                "heat="+stream.thermalStatus()).filter { it.isNotEmpty() }.joinToString(" ")
            if (status != last) { event(status); last = status }
            val dropped = stream.getDroppedFrames()
            if (dropped > lastDrops) event(activity.tr("丢帧 +","Drops +")+(dropped - lastDrops))
            lastDrops = dropped
            val stalled = stream.mainPlaying && stream.getPushFps() == 0.0
            silent = if (stalled) silent + 1 else 0
            if (silent == 2) {
                event(activity.tr("主路连续无帧","No main frames"))
            }
        }
        lastActive = active
        if (overlay.isShown) overlay.invalidate()
    }

    fun setUiVisible(visible: Boolean) {
        overlay.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun addTools(menu: Menu) = with(activity) {
        menu.option(tr("构图参考线","Rule of thirds"), overlay.grid) { overlay.grid = !overlay.grid; update() }
        menu.option(tr("防误触锁屏","Lock controls")) { shield(false) }
        menu.option(tr("极暗屏幕并锁定","Dim & lock")) { shield(true) }
    }

    fun addMonitoring(menu: Menu) = with(activity) {
        menu.option(tr("拍摄预检与双流状态","Preflight & streams")) { showStatus() }
        menu.option(tr("音频电平和写入速度","Audio and write rate"), overlay.meters) { overlay.meters = !overlay.meters; update() }
        menu.option(tr("近期拍摄事件","Recent events")) {
            AlertDialog.Builder(this).setTitle(tr("近期拍摄事件","Recent events"))
                .setMessage(events.reversed().joinToString("\n").ifEmpty { "—" }).setPositiveButton(android.R.string.ok,null).show()
        }
    }

    private fun showStatus() = with(activity) {
        val dialog = AlertDialog.Builder(this).setTitle(tr("拍摄预检与双流状态","Preflight & streams"))
            .setMessage("…").setPositiveButton(android.R.string.ok,null).show()
        val poll = object : Runnable {
            override fun run() {
                if (!dialog.isShowing || isDestroyed) return
                val report = JSONObject(executeCommand(CameraCommand.Preflight).body)
                dialog.setMessage(preflightText(report)+"\n\n"+streamText(stream.streamDiagnostics())+"\n"+recordingMeters(report))
                preview.postDelayed(this,1000)
            }
        }
        poll.run()
    }

    private fun update() {
        if (!overlay.grid && !overlay.meters) {
            container.removeView(overlay)
        } else if (overlay.parent == null) {
            container.addView(overlay, container.indexOfChild(preview) + 1, ViewGroup.LayoutParams(-1, -1))
        } else {
            overlay.invalidate()
        }
    }

    private var previousBrightness = -1f
    fun unlock() {
        val cover = lock ?: return
        (cover.parent as? ViewGroup)?.removeView(cover)
        activity.window.attributes = activity.window.attributes.apply { screenBrightness = previousBrightness }
        lock = null
    }
    private fun shield(dim: Boolean) {
        if (lock != null) return
        previousBrightness = activity.window.attributes.screenBrightness
        val cover = TextView(activity).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(if (dim) Color.BLACK else 0x30000000)
            setTextColor(if (dim) 0xff888888.toInt() else Color.WHITE)
            text = activity.tr("长按解除锁定","Hold to unlock")
            isClickable = true
            setOnLongClickListener { unlock(); true }
        }
        activity.addContentView(cover, ViewGroup.LayoutParams(-1,-1))
        lock = cover
        if (dim) activity.window.attributes = activity.window.attributes.apply { screenBrightness = 0.01f }
    }

    private inner class ShootingOverlay(context: Context) : View(context) {
        var grid = false
        var meters = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dp = resources.displayMetrics.density

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (grid && preview.isShown) {
                paint.color = 0x99ffffff.toInt()
                for (i in 1..2) {
                    val x = w * i / 3
                    val y = h * i / 3
                    c.drawLine(x, 0f, x, h, paint)
                    c.drawLine(0f, y, w, y, paint)
                }
            }
            if (meters) {
                val line = listOfNotNull(stream.audioPeakDbfs?.let { String.format(Locale.US,"MIC %.1f dBFS",it) },
                    stream.writeMbps?.let { String.format(Locale.US,"MP4 %.1f Mb/s",it) }).joinToString("    ")
                paint.textSize = 13*dp
                paint.color = Color.WHITE
                paint.setShadowLayer(5f,1f,1f,Color.BLACK)
                c.drawText(line.ifEmpty { "MIC —" },16*dp,h*0.78f,paint)
                paint.clearShadowLayer()
            }
        }
    }
}
