package com.gld.rtsp_camera

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputFilter
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import org.json.JSONObject
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread

/** A portable recipe contains settings only. Never send imported JSON directly to a camera. */
internal data class CapturePreset(
    val name: String, val resolution: String, val fps: Int, val bitrate: Int,
    val recordingBitrate: Int, val gop: Int, val adaptiveBitrate: Boolean,
    val shutter: Int, val stabilization: Boolean, val codec: String? = null, val orientation: String? = null
) {
    fun stream() = JSONObject().put("resolution", resolution).put("fps", fps).put("bitrate", bitrate)
        .put("recordingBitrate", recordingBitrate).put("gop", gop).put("adaptiveBitrate", adaptiveBitrate)

    fun json() = stream().put("version", 1).put("name", name).put("shutter", shutter)
        .put("stabilization", stabilization).put("codec", codec).put("orientation", orientation).toString()

    fun matches(s: JSONObject) = s.optString("resolution") == resolution && s.optInt("fps") == fps &&
        s.optInt("bitrate") == bitrate && s.optInt("recordingBitrate") == recordingBitrate &&
        s.optInt("gop") == gop && s.opt("adaptiveBitrate") == adaptiveBitrate

    fun matchesImage(d: JSONObject) = d.optInt("shutterDenominator",-1) == shutter && d.opt("stabilization") == stabilization

    fun issue(s: JSONObject, d: JSONObject): String? {
        if (!idle(s)) return "busy"
        if (codec != null && s.optString("codec") != codec) return "codec"
        if (orientation != null && s.optString("orientation") != orientation) return "orientation"
        val rows = s.optJSONArray("formats") ?: return "format"
        if ((0 until rows.length()).none { index ->
                val row = rows.optJSONObject(index)
                row?.optString("resolution") == resolution && row.optJSONArray("fps").containsInt(fps)
            }) return "format"
        // The advertised rate limits apply only to the current format. PUT /stream
        // validates the target's encoder limits before changing any video settings.
        if (s.optString("resolution") == resolution && s.optInt("fps") == fps &&
            (s.optInt("maxBitrate",60) < bitrate || s.optInt("maxRecordingBitrate") < recordingBitrate)) return "bitrate"
        if (!s.has("recordingBitrate")) return "format"
        if (!d.optJSONArray("shutterOptions").containsInt(shutter)) return "shutter"
        if (stabilization && !d.optBoolean("stabilizationSupported",d.optBoolean("stabilization"))) return "stabilization"
        return null
    }

    companion object {
        private fun org.json.JSONArray?.containsInt(n: Int) = this != null && (0 until length()).any { opt(it) == n }
        fun idle(s: JSONObject) = s.optBoolean("ready") && listOf("starting","streaming","recording","stopping")
            .all { s.opt(it) == false }
        fun builtins(chinese: Boolean) = listOf(
            CapturePreset(if (chinese) "足球" else "Football", "1920x1080",60,25,60,5,true,500,false),
            CapturePreset(if (chinese) "室内" else "Indoor", "1920x1080",30,12,30,15,false,100,false),
            CapturePreset(if (chinese) "直播" else "Live", "1920x1080",30,6,20,30,true,0,false),
            CapturePreset(if (chinese) "长时间" else "Long session", "1280x720",30,3,10,30,true,0,false)
        )

        fun snapshot(name: String, s: JSONObject, d: JSONObject): CapturePreset {
            fun JSONObject.optional(key: String) = opt(key)?.let { it as String }
            return CapturePreset(name, s.get("resolution") as String, s.get("fps") as Int,
                s.get("bitrate") as Int, s.get("recordingBitrate") as Int, s.get("gop") as Int,
                s.get("adaptiveBitrate") as Boolean, d.get("shutterDenominator") as Int,
                d.get("stabilization") as Boolean, s.optional("codec"), s.optional("orientation"))
        }

        fun parse(text: String): CapturePreset? = runCatching {
            require(text.length <= 4096)
            val obj = JSONObject(text)
            require(obj.opt("version") == 1)
            val p = snapshot((obj.get("name") as String).trim(),obj,
                JSONObject().put("shutterDenominator",obj.get("shutter")).put("stabilization",obj.get("stabilization")))
            require(p.name.length in 1..40 && !p.name.any { it.isISOControl() })
            require(p.resolution.matches(Regex("[1-9][0-9]{0,4}x[1-9][0-9]{0,4}")) && p.fps in 1..240)
            require(p.shutter == 0 || p.shutter in p.fps..8000)
            require(p.codec == null || p.codec in listOf("h264","h265"))
            require(p.orientation == null || ShootingOrientation.parse(p.orientation) != null)
            require(StreamUpdate.parse(p.stream().toString().toByteArray())?.valid() == true)
            p
        }.getOrNull()
    }
}

/** Local commands and console requests follow the same read / validate / write / confirm flow. */
internal class CapturePresets(
    private val host: AppCompatActivity,
    private val clients: List<ConsoleClient> = emptyList()
) {
    private val prefs = host.getSharedPreferences("capturePresets.v1", Context.MODE_PRIVATE)
    private val clipboard = host.getSystemService(ClipboardManager::class.java)
    private fun tr(zh: String, en: String) = host.tr(zh,en)
    private val title get() = tr("拍摄预设","Capture presets")
    private val alive get() = !host.isFinishing && !host.isDestroyed &&
        host.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    private fun notice(text: String) = Toast.makeText(host,text,Toast.LENGTH_LONG).show()
    private fun dialog() = AlertDialog.Builder(host).setNegativeButton(android.R.string.cancel,null)

    fun show() {
        val builtins = CapturePreset.builtins(host.resources.configuration.locales[0].language == "zh")
        val saved = prefs.all.values.mapNotNull { CapturePreset.parse(it.toString()) }.sortedBy { it.name }
        val items = builtins + saved
        val save = if (clients.size <= 1) tr("保存当前设置","Save current settings")
            else tr("保存首台设置 · ","Save first camera · ") + clients.first().ip
        val labels = listOf(save,tr("从剪贴板导入","Import from clipboard")) +
            items.mapIndexed { i,p -> (if (i < builtins.size) "" else "★  ") + p.name + "    " + p.fps + " fps" }
        dialog().setTitle(title).setItems(labels.toTypedArray()) { _, i ->
            when (i) {
                0 -> saveCurrent()
                1 -> {
                    val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    val p = text?.let { CapturePreset.parse(it) }
                    if (p == null) notice(tr("无效的预设 JSON","Invalid preset JSON")) else save(p)
                }
                else -> details(items[i-2],i-2 >= builtins.size)
            }
        }.show()
    }

    private fun describe(p: CapturePreset) = with(p) {
        val auto = tr("自动","Auto")
        val on = tr("开","On")
        val off = tr("关","Off")
        val mode = when (orientation) {
            "landscape" -> tr("横屏","Landscape")
            "portrait" -> tr("竖屏","Portrait")
            "auto" -> auto
            else -> null
        }
        listOfNotNull("$resolution · $fps fps · GOP $gop", "RTSP $bitrate Mbps · MP4 $recordingBitrate Mbps",
            tr("自适应码率 ","Adaptive bitrate ") + if (adaptiveBitrate) on else off,
            tr("快门 ","Shutter ") + if (shutter == 0) auto else "1/$shutter",
            tr("防抖 ","Stabilization ") + if (stabilization) on else off,
            listOfNotNull(codec?.uppercase(), mode).joinToString(" · ").takeIf { it.isNotEmpty() }
                ?.let { tr("需先选择 ","Requires ") + it }).joinToString("\n")
    }

    private fun save(p: CapturePreset) {
        val field = EditText(host).apply {
            isSingleLine = true
            hint = tr("预设名称","Preset name")
            filters = arrayOf(InputFilter.LengthFilter(40))
            setText(p.name)
        }
        val save = tr("保存","Save")
        val box = dialog().setTitle(title).setMessage(describe(p)).setView(field).setPositiveButton(save,null).show()
        box.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = field.text.toString().trim()
            val value = CapturePreset.parse(p.copy(name=name).json())
            if (value == null) {
                field.error = tr("请检查名称和当前参数","Check name and settings")
                return@setOnClickListener
            }
            fun commit() {
                prefs.edit().putString(name,value.json()).apply()
                box.dismiss()
                show()
            }
            if (prefs.contains(name)) dialog().setMessage(tr("覆盖同名预设？","Replace existing preset?"))
                .setPositiveButton(save) { _,_ -> commit() }.show() else commit()
        }
    }

    private fun details(p: CapturePreset, saved: Boolean) {
        val count = clients.size.coerceAtLeast(1)
        val applyTitle = tr("应用到 $count 台","Apply to $count")
        val actions = mutableListOf(applyTitle,tr("复制 JSON","Copy JSON"))
        if (saved) actions.add(tr("删除","Delete"))
        dialog().setTitle(p.name).setItems(actions.toTypedArray()) { _, i ->
            when (i) {
                0 -> dialog().setTitle(p.name).setMessage(describe(p) + "\n\n" +
                    tr("将按机位校验并切换到手动参数。失败后请核对已生效的设置。",
                        "Each camera is checked separately and switches to manual settings. Check for partial changes if a camera fails."))
                    .setPositiveButton(applyTitle) { _,_ -> apply(p) }.show()
                1 -> {
                    clipboard?.setPrimaryClip(ClipData.newPlainText(p.name,p.json()))
                    notice(tr("已复制预设","Preset copied"))
                }
                else -> dialog().setMessage(tr("删除预设？","Delete preset?") + " " + p.name)
                    .setPositiveButton(android.R.string.ok) { _,_ -> prefs.edit().remove(p.name).apply(); show() }.show()
            }
        }.show()
    }

    private fun failure(key: String?) = when (key) {
        "orientation" -> tr("请先切换拍摄方向","Set capture orientation first")
        "codec" -> tr("请先切换编码格式","Set codec first")
        "busy", "HTTP 409" -> tr("相机忙，请先停止推流和录制","Camera busy. Stop streaming and recording first.")
        "format" -> tr("格式不支持或需更新相机","Unsupported format or outdated camera")
        "shutter" -> tr("快门不支持","Unsupported shutter")
        "stabilization" -> tr("防抖不支持","Stabilization unavailable")
        "bitrate" -> tr("码率超出设备上限","Bitrate exceeds camera limit")
        "HTTP 422" -> tr("相机不支持此参数组合","Unsupported settings")
        "Camera ID changed" -> tr("机位已更换","Camera changed")
        else -> tr("未确认，请核对相机设置","Unconfirmed. Check camera settings.")
    }

    private fun saveCurrent() {
        val popup = AlertDialog.Builder(host).setTitle(title).setMessage(tr("读取中","Reading camera"))
            .setCancelable(false).show()
        val target = Target(clients.firstOrNull())
        target.run {
            val result = runCatching { CapturePreset.snapshot("", target.request("stream"), target.request("director")) }
            host.runOnUiThread {
                if (!host.isDestroyed) popup.dismiss()
                if (alive) result.fold(::save) { notice(failure(it.message)) }
            }
        }
    }

    private fun apply(p: CapturePreset) {
        val targets = if (clients.isEmpty()) listOf(Target(null)) else clients.map { Target(it) }
        var pending = targets.size
        val results = mutableListOf<String>()
        val progress = AlertDialog.Builder(host).setTitle(p.name).setMessage(tr("校验并应用中","Checking and applying"))
            .setCancelable(false).show()
        targets.forEach { target ->
            target.run {
                val error = runCatching { target.applyPreset(p) }.exceptionOrNull()
                target.client?.nextStatus = 0.0
                host.runOnUiThread {
                    results.add((target.client?.let { it.ip + " · " } ?: "") +
                        if (error == null) tr("已确认","Confirmed") else failure(error.message))
                    if (--pending == 0 && !host.isDestroyed) {
                        progress.dismiss()
                        if (alive) AlertDialog.Builder(host).setTitle(p.name).setMessage(results.joinToString("\n"))
                            .setPositiveButton(android.R.string.ok,null).show()
                    }
                }
            }
        }
    }

    private inner class Target(val client: ConsoleClient?) {
        fun run(job: () -> Unit) {
            if (client == null) thread(name="CapturePreset") { job() } else client.action(job)
        }

        fun request(path: String, value: JSONObject? = null): JSONObject {
            if (client != null) {
                check(!client.paused && !client.closed && client.identity.isNotEmpty())
                if (value != null) client.verify()
                val response = client.request(path,value)
                if (value == null) check(response.optString("cameraID") == client.identity) { "Camera ID changed" }
                return response
            }
            val command = when (path) {
                "director" -> CameraCommand.Director(value?.toString()?.toByteArray())
                "camera" -> CameraCommand.Snapshot
                else -> CameraCommand.Stream(value?.let { checkNotNull(StreamUpdate.parse(it.toString().toByteArray())) })
            }
            val task = FutureTask {
                if (!alive) CameraReply.busy else (host as MainActivity).executeCommand(command)
            }
            host.runOnUiThread(task)
            val reply = task.get()
            check(reply.code.startsWith("2")) { "HTTP " + reply.code.take(3) }
            return JSONObject(reply.body)
        }

        private fun awaitState(p: CapturePreset, image: Boolean): Pair<JSONObject,JSONObject> {
            repeat(15) {
                Thread.sleep(200)
                val s = request("stream")
                if (CapturePreset.idle(s) && p.matches(s) && request("camera").optBoolean("ready")) {
                    val d = request("director")
                    if (!image || p.matchesImage(d)) return s to d
                }
            }
            error("unconfirmed")
        }

        fun applyPreset(p: CapturePreset) {
            p.issue(request("stream"), request("director"))?.let { error(it) }
            check(request("camera").optBoolean("ready")) { "busy" }
            request("stream", p.stream())
            val (s,d) = awaitState(p, false)
            p.issue(s,d)?.let { error(it) }
            request("director", JSONObject().put("shutter", p.shutter))
            request("director", JSONObject().put("stabilization", p.stabilization))
            awaitState(p, true)
        }
    }
}
