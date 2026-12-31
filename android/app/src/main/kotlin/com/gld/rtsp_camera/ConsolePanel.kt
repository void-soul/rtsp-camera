package com.gld.rtsp_camera

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.*
import android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN
import android.widget.*
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

// One tick is one wire increment. In particular, Android EV uses integer
// indices, while iOS accepts a fractional EV value directly.
internal data class ConsoleScale(val low: Int, val high: Int, val unit: Int = 1) {
    fun wire(tick: Int): Number {
        val x = tick.coerceIn(low, high)
        return if (unit == 1) x else x.toDouble() / unit
    }
    fun tick(value: Double) = (value * unit).roundToInt().coerceIn(low, high)
    fun presets(values: List<Int>) = values.filter { it in low..high }.distinct()
}

private fun JSONObject.items(key: String): List<Any> {
    val array = optJSONArray(key) ?: return emptyList()
    return List(array.length()) { array.get(it) }
}
private fun List<JSONObject>.common(key: String) =
    map { it.items(key) }.reduce { a,b -> a.filter { it in b } }

private data class PanelState(val camera: JSONObject, val director: JSONObject,
                              val stream: JSONObject, val recording: JSONObject) {
    fun field(key: String): Any? = when (key) {
        "orientation", "effectiveOrientation" -> stream.opt(key) ?: camera.opt(key)
        "shutter" -> {
            val raw = director.optString("shutter")
            when {
                raw.startsWith("≤") || raw.contains("EV") -> raw
                raw == "AUTO" -> 0
                else -> director.opt("shutterDenominator") ?: raw.removePrefix("1/").toIntOrNull()
            }
        }
        else -> camera.opt(key) ?: director.opt(key) ?: stream.opt(key) ?: recording.opt(key)
    }
}

/** Keep the selected camera visible while the operator adjusts several controls. */
internal class ConsolePanel(
    private val host: ConsoleActivity, private val clients: List<ConsoleClient>,
    private val title: String, private val left: Boolean, private val quick: String?,
    private val lensLabels: (JSONObject) -> Map<String, String>,
    private val explain: (Exception) -> String, private val onCameraChange: () -> Unit
) : Dialog(host, android.R.style.Theme_Material_NoActionBar) {
    private val gold = host.getColor(R.color.colorAccent)
    private val dark = Color.rgb(22,22,24)
    private fun tr(zh: String, en: String) = host.tr(zh,en)
    private fun dp(n: Int) = (n * host.resources.displayMetrics.density).roundToInt()
    private fun row(vertical: Boolean = false) = LinearLayout(host).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun label(s: String, size: Int = 14) = TextView(host).apply {
        text = s; textSize = size.toFloat(); setTextColor(Color.WHITE)
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun LinearLayout.fill(v: View) = addView(v, LinearLayout.LayoutParams(0,-2,1f))
    private fun chip(s: String, selected: Boolean = false, block: () -> Unit) = label(s,13).apply {
        gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
        minWidth = dp(42); minHeight = dp(40)
        setPadding(dp(10),0,dp(10),0)
        background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(if (selected) gold else Color.rgb(51,51,54))
        }
        isSelected = selected
        if (selected) setTextColor(Color.BLACK)
        isFocusable = true
        setOnClickListener { block() }
    }

    private val header = label(title,15)
    private val tabs = row()
    private val body = row(true)
    private val scroll = ScrollView(host).apply { addView(body,-1,-2) }
    private val root = row(true)
    private var page = 0
    private var states = emptyList<PanelState>()
    private var revision = 0
    private var touching = false
    private var cancelled = false
    private val reload = Runnable { if (isShowing) read() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(dark))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(FLAG_FULLSCREEN)
            setGravity(if (left) Gravity.LEFT else Gravity.RIGHT)
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        setCanceledOnTouchOutside(true)
        root.setPadding(dp(12),dp(6),dp(12),0)
        root.addView(row().apply {
            header.maxLines = 1; header.ellipsize = android.text.TextUtils.TruncateAt.END
            header.typeface = Typeface.DEFAULT_BOLD
            fill(header)
            addView(chip(tr("预设","Presets")) { dismiss(); host.showPresets(clients) })
            addView(chip(tr("完成","Done")) { dismiss() }.apply { setTextColor(gold) })
        },-1,-2)
        tabs.setPadding(0,dp(5),0,dp(4))
        root.addView(tabs,-1,-2)
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        body.addView(ProgressBar(host))
        setContentView(root)
        val width = host.resources.configuration.screenWidthDp
        window?.setLayout(dp(minOf(width,(width/2).coerceIn(318,420))),-1)
        root.post(reload)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
        touching = event.actionMasked != MotionEvent.ACTION_UP && event.actionMasked != MotionEvent.ACTION_CANCEL
        return super.dispatchTouchEvent(event)
    }
    override fun onStop() {
        revision++
        root.removeCallbacks(reload)
        super.onStop()
    }

    // Auto can change while this panel is open. Reuse the tile's regular poll
    // and refresh only when the displayed direction or its lock changes.
    fun onStreamStatus(client: ConsoleClient, latest: JSONObject) {
        if (!isShowing || touching || !latest.has("orientation")) return
        val index = clients.indexOf(client)
        val state = states.getOrNull(index) ?: return
        val previous = state.stream
        if (previous.optString("orientation") != latest.optString("orientation") ||
            previous.optString("effectiveOrientation") != latest.optString("effectiveOrientation") ||
            previous.orientationLocked() != latest.orientationLocked()) {
            states = states.toMutableList().apply { this[index] = state.copy(stream = latest) }
            if (page == 2) render()
        }
    }

    // Read the intersection from all cameras on their own action queues. A late
    // read must not replace the slider under the user's finger.
    private fun read() {
        val ticket = ++revision
        val replies = arrayOfNulls<PanelState>(clients.size)
        var leftToRead = clients.size
        clients.forEachIndexed { index, client ->
            client.action {
                try {
                    val d = client.verify()
                    val cam = client.request("camera")
                    val f = client.request("stream")
                    if (!d.has("shutterDenominator")) legacyLimits(client,d,cam)
                    val data = PanelState(cam,d,f,client.last)
                    host.runOnUiThread {
                        if (!isShowing || ticket != revision) return@runOnUiThread
                        replies[index] = data
                        if (--leftToRead == 0) {
                            if (touching) root.postDelayed(reload,250)
                            else {
                                states = replies.requireNoNulls().toList()
                                render()
                            }
                        }
                    }
                } catch (e: Exception) {
                    host.runOnUiThread {
                        if (isShowing && ticket == revision) {
                            revision++
                            body.removeAllViews()
                            body.addView(label(client.ip+" · "+explain(e)))
                            body.addView(chip(tr("重试","Retry")) { read() })
                            tabs.removeAllViews()
                        }
                    }
                }
            }
        }
    }

    // Older cameras only advertised ISO and exposure bounds in /capabilities.
    // That endpoint uses EV units even on Android. PUT /director expects indices.
    private fun legacyLimits(client: ConsoleClient, d: JSONObject, cam: JSONObject) {
        val catalog = runCatching { client.request("capabilities") }.getOrNull() ?: return
        val lens = catalog.items("lenses").filterIsInstance<JSONObject>()
            .firstOrNull { it.optString("id") == cam.optString("lens") } ?: return
        for (key in listOf("minISO","maxISO","evStep")) if (lens.has(key)) d.put(key,lens.get(key))
        val step = lens.optDouble("evStep")
        for (key in listOf("minEV","maxEV")) {
            val x = lens.optDouble(key)
            if (x.isFinite()) d.put(key, if (step > 0) (x / step).roundToInt() else x)
        }
    }

    private fun send(route: String, key: String, value: Any) {
        revision++
        root.removeCallbacks(reload)
        if (route == "camera") onCameraChange()
        clients.forEach { client ->
            client.action {
                try {
                    client.verify()
                    client.request(route,JSONObject().put(key,value))
                    client.nextStatus = 0.0
                } catch (e: Exception) {
                    host.runOnUiThread {
                        if (!host.isDestroyed) Toast.makeText(host,client.ip+" · "+explain(e),Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        root.postDelayed(reload, if (key == "lens") 850 else 400)
    }

    private fun current(key: String): Any? = states.map { it.field(key) }.distinct().singleOrNull()
    private fun subtitle(title: String, value: String): TextView {
        val detail = label(value,13).apply { setTextColor(gold) }
        body.addView(row().apply {
            setPadding(0,dp(10),0,dp(5))
            fill(label(title).apply { typeface = Typeface.DEFAULT_BOLD })
            addView(detail)
        },-1,-2)
        return detail
    }
    private fun hint(message: String) {
        body.addView(label(message,12).apply { setTextColor(Color.LTGRAY); setPadding(0,dp(8),0,0) })
    }
    private val unknown get() = if (clients.size > 1) tr("不同","Mixed") else "—"
    private fun strip(items: List<Any>, selected: Any?, name: (Any)->String, pick: (Any)->Unit) {
        val line = row()
        val list = HorizontalScrollView(host).apply {
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(8))
            isHorizontalScrollBarEnabled = false
            addView(line)
        }
        items.forEach { value ->
            val item = chip(name(value),selected == value) { pick(value) }
            line.addView(item,LinearLayout.LayoutParams(-2,-2).apply { marginEnd = dp(5) })
            if (selected == value) list.post { list.scrollTo(item.left-(list.width-item.width)/2,0) }
        }
        body.addView(list,-1,-2)
    }
    private fun choices(title: String, route: String, key: String, options: List<Any>,
                        name: (Any)->String = { it.toString() }) {
        if (options.isEmpty()) return
        val x = current(key)
        val value = subtitle(title,x?.let(name) ?: unknown)
        strip(options,x,name) { value.text = name(it); send(route,key,it) }
    }

    private fun dial(title: String, route: String, key: String, scale: ConsoleScale,
                     stops: List<Int>, auto: Boolean = false,
                     format: (Number)->String = { it.toString() }) {
        val raw = current(key)
        val n = raw as? Number
        val tick = scale.tick((n ?: states.first().field(key) as? Number)?.toDouble() ?: 0.5)
        val value = subtitle(title,when {
            raw == "auto" -> "AF"
            n != null -> format(n)
            else -> unknown
        })
        val slider = SeekBar(host).apply {
            max = scale.high - scale.low
            progress = tick - scale.low
            thumbTintList = ColorStateList.valueOf(gold)
            progressTintList = ColorStateList.valueOf(gold)
            contentDescription = title
            minimumHeight = dp(42)
        }
        fun commit(pos: Int) {
            val t = pos.coerceIn(scale.low,scale.high)
            slider.progress = t-scale.low
            value.text = format(scale.wire(t))
            send(route,key,scale.wire(t))
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var tracking = false
            override fun onStartTrackingTouch(bar: SeekBar) { tracking = true }
            override fun onProgressChanged(bar: SeekBar, progress: Int, user: Boolean) {
                if (!user) return
                value.text = format(scale.wire(scale.low + progress))
                if (!tracking) commit(scale.low + progress)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                tracking = false
                if (!cancelled) commit(scale.low + bar.progress)
            }
        })
        body.addView(row().apply {
            setPadding(0,0,0,dp(4))
            addView(chip("−") { commit(scale.low+slider.progress-1) }.apply { contentDescription = "$title −" })
            fill(slider)
            addView(chip("+") { commit(scale.low+slider.progress+1) }.apply { contentDescription = "$title +" })
        },-1,-2)
        val presets = (if (auto) listOf<Any>("auto") else emptyList()) + scale.presets(stops)
        strip(presets,if (n == null) raw else tick,
            { if (it=="auto") tr("自动","Auto") else format(scale.wire(it as Int)) }) {
            if (it=="auto") { value.text = "AF"; send(route,key,"auto") } else commit(it as Int)
        }
    }

    private val cameras get() = states.map { it.camera }
    private val directors get() = states.map { it.director }
    private val formats get() = states.map { it.stream }
    private fun JSONObject.recordingOrSwitching() = optBoolean("starting") || optBoolean("stopping") || optBoolean("recording")
    private fun JSONObject.orientationLocked() = recordingOrSwitching() || optBoolean("streaming")
    private val busy get() = formats.any { it.recordingOrSwitching() }
    private val idle get() = formats.none { it.orientationLocked() }

    private fun lens() {
        val cam = cameras.singleOrNull() ?: return
        val names = lensLabels(cam)
        choices(tr("镜头","Lens"),"camera","lens",cam.items("lenses").filterIsInstance<JSONObject>()
            .filter { it.optBoolean("selectable") }.map { it.getString("id") }) { names[it] ?: "—" }
    }
    private fun zoom() {
        val low = cameras.maxOf { kotlin.math.ceil(it.optDouble("minZoom",1.0)*100-0.00001).toInt() }
        val high = cameras.minOf { kotlin.math.floor(it.optDouble("maxZoom",1.0)*100+0.00001).toInt() }
        if (high > low) dial(tr("变焦","Zoom"),"camera","zoom",ConsoleScale(low,high,100),
            listOf(low,100,150,200,300,500,high)) { String.format(Locale.US,"%.2f×",it.toDouble()) }
    }
    private fun focus() {
        val auto = cameras.all { it.optBoolean("autoFocusSupported",true) }
        val title = tr("对焦","Focus")
        if (cameras.all { it.optBoolean("manualFocusSupported",true) }) {
            dial(title,"camera","focus",ConsoleScale(0,100,100),listOf(0,25,50,75,100),auto) {
                String.format(Locale.US,"%.2f",it.toDouble())
            }
        } else if (auto) choices(title,"camera","focus",listOf("auto")) { tr("自动","Auto") }
    }
    private fun optics() {
        if (quick == "lens") lens()
        if (quick == "focus") focus()
        zoom()
        if (quick != "focus") focus()
        if (quick != "lens") lens()
        choices(tr("白平衡","White balance"),"camera","whiteBalance",cameras.common("whiteBalances")) {
            when (it) {
                "AUTO" -> tr("自动","Auto")
                "CLOUDY" -> tr("阴天","Cloudy")
                "DAYLIGHT" -> tr("日光","Daylight")
                "FLUORESCENT" -> tr("荧光灯","Fluorescent")
                "INCANDESCENT" -> tr("白炽灯","Incandescent")
                else -> it.toString()
            }
        }
    }

    private fun toggle(title: String, key: String, route: String = "director") =
        choices(title,route,key,listOf(true,false)) { if (it == true) tr("开","On") else tr("关","Off") }

    private fun image() {
        val speeds = directors.mapIndexed { index, d ->
            d.items("shutterOptions").filterIsInstance<Int>().ifEmpty {
                listOf(0,60,100,120,250,500,1000,2000).filter { it == 0 || it >= formats[index].optInt("fps") }
            }
        }.reduce { a,b -> a.intersect(b.toSet()).toList() }
        val motion = directors.any { it.optString("shutter").startsWith("≤") }
        choices(if (motion) tr("快门 · 运动优先","Shutter · Motion") else tr("快门","Shutter"),
            "director","shutter",speeds) { if (it == 0) tr("自动","Auto") else if (it is Int) "1/$it" else it.toString() }
        val low = directors.maxOf { it.optInt("minISO",50) }
        val high = directors.minOf { it.optInt("maxISO",6400) }
        if (low < high && directors.all { it.optBoolean("isoAdjustable",it.optInt("shutter") > 0 || it.optString("shutter").startsWith("1/")) }) {
            dial("ISO","director","iso",ConsoleScale(low,high),
                listOf(low,100,200,400,800,1600,3200,6400,high))
        } else hint(tr("ISO 需要机位支持并选择固定快门","ISO requires a supported fixed shutter"))
        val steps = directors.map { it.optDouble("evStep",if (it.opt("shutter") is String) 0.0 else 1.0) }
        val step = steps.distinct().singleOrNull()
        if (step == null) hint(tr("曝光补偿步长不同，请分机位调整","Different EV steps. Adjust cameras separately."))
        else if (directors.all { it.optBoolean("evAdjustable",!it.optString("shutter").startsWith("1/")) }) {
            val unit = if (step > 0) 1 else 10
            val min = directors.maxOf { kotlin.math.ceil(it.optDouble("minEV",-3.0)*unit).toInt() }
            val max = directors.minOf { kotlin.math.floor(it.optDouble("maxEV",3.0)*unit).toInt() }
            if (min < max) {
                val ticks = if (step > 0) 1/step else unit.toDouble()
                dial(tr("曝光补偿","Exposure bias"),"director","ev",ConsoleScale(min,max,unit),
                    (-2..2).map { (it*ticks).roundToInt() }) {
                    String.format(Locale.US,"%+.2f EV",it.toDouble() * if (step>0) step else 1.0)
                }
            }
        } else hint(tr("切回自动曝光后可调曝光补偿","Select auto exposure to adjust EV"))
        val filters = listOf(tr("原色","Off"),tr("黑白","Mono"),tr("负片","Negative"),tr("曝光反转","Solarize"),
            tr("怀旧","Sepia"),tr("色调分离","Posterize"),tr("白板","Whiteboard"),tr("黑板","Blackboard"),tr("水色","Aqua"))
        if (directors.none { it.optBoolean("hdr") }) choices(tr("滤镜","Filter"),"director","filter",directors.common("filters")) {
            filters.getOrNull(it as Int) ?: it.toString()
        }
        toggle(tr("防抖","Stabilization"),"stabilization")
        if (idle) toggle("HDR","hdr")
        if (cameras.all { it.has("rotated180") }) toggle(tr("画面翻转 180°","Rotate 180°"),"rotated180","camera")
    }

    private fun bitrate(local: Boolean) {
        val key = if (local) "recordingBitrate" else "bitrate"
        val limit = if (local) "maxRecordingBitrate" else "maxBitrate"
        val maximum = formats.minOf { it.optInt(limit,if (local) 0 else 60) }.coerceAtMost(if (local) 200 else 60)
        if (maximum <= 0) return
        val presets = formats.map { it.items(key + "Options").filterIsInstance<Int>() }.filter { it.isNotEmpty() }
        val common = if (local) listOf(20,40,60,80,100,120,150,200) else listOf(5,10,15,20,25,30,40,60)
        val options = RecordingRate.options(maximum, current(key) as? Int ?: 0, presets)
            .filter { it in common || it == maximum || it == current(key) }
        val title = (if (local) "MP4" else "RTSP") + " · ≤ $maximum Mbps"
        dial(title,"stream",key,ConsoleScale(1,maximum),options)
    }

    private fun captureOrientation() {
        val modes = ShootingOrientation.entries.map { it.key }
        if (cameras.any { it.optString("orientation") !in modes }) return
        fun name(value: Any) = when (ShootingOrientation.parse(value.toString())) {
            ShootingOrientation.LANDSCAPE -> tr("横屏", "Landscape")
            ShootingOrientation.PORTRAIT -> tr("竖屏", "Portrait")
            ShootingOrientation.AUTO -> tr("自动", "Auto")
            null -> unknown
        }
        val selected = current("orientation")
        val mode = selected?.let(::name) ?: unknown
        val effective = current("effectiveOrientation")
        subtitle(tr("拍摄方向", "Capture orientation"),
            if (selected == "auto") mode + " · " + (effective?.let(::name) ?: unknown) else mode)
        if (idle) {
            strip(modes, selected, ::name) { send("camera", "orientation", it) }
        } else if (!busy) {
            hint(tr("停止推流或录制后可更改方向", "Stop streaming or recording to change orientation."))
        }
    }

    private fun video() {
        captureOrientation()
        if (busy) {
            hint(tr("录制或保存中，停止后可调整视频参数","Stop recording and finish saving to change video settings"))
            return
        }
        val sizes = formats.map { it.items("formats").filterIsInstance<JSONObject>() }
        val rates = sizes.mapIndexed { i, rows ->
            rows.firstOrNull { it.optString("resolution") == formats[i].optString("resolution") }?.items("fps").orEmpty()
        }.reduce { a,b -> a.filter { it in b } }
        if (idle) {
            val names = sizes.mapIndexed { index, rows ->
                rows.filter { formats[index].optInt("fps") in it.items("fps") }.map { it.getString("resolution") }
            }.reduce { a,b -> a.filter { it in b } }
            // Keep the landscape format ID on the wire, including in portrait mode.
            val portrait = current("effectiveOrientation") == "portrait"
            choices(tr("分辨率","Resolution"),"stream","resolution",names) {
                val size = it.toString()
                (if (portrait) transposeSize(size) else size).replace('x','×')
            }
        }
        choices(tr("帧率","Frame rate"),"stream","fps",rates) { "$it fps" }
        dial("GOP","stream","gop",ConsoleScale(1,120),listOf(1,5,10,15,30,60,120))
        val files = formats.first().optString("output") == "file"
        if (idle && files) bitrate(true)
        bitrate(false)
        if (idle && !files) bitrate(true)
        if (idle) choices(tr("录制分段","File split"),"recording","segment",MovieSegment.entries.map { it.code }) {
            MovieSegment.parse(it.toString())?.title(host) ?: "—"
        }
    }

    private fun render() {
        val y = scroll.scrollY
        tabs.removeAllViews()
        listOf(tr("镜头","Lens"),tr("画面","Image"),tr("视频","Video")).forEachIndexed { i, name ->
            tabs.addView(chip(name,i==page) {
                if (page != i) { scroll.scrollTo(0,0); page = i; render() }
            },LinearLayout.LayoutParams(0,-2,1f).apply { marginEnd = dp(4) })
        }
        body.removeAllViews()
        when (page) {
            0 -> optics()
            1 -> image()
            else -> video()
        }
        scroll.post { scroll.scrollTo(0,y) }
    }
}
