package com.gld.rtsp_camera

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal const val SERVICE = "_rtspcam._tcp."
internal fun Context.tr(zh: String, en: String) =
    if (resources.configuration.locales[0].language == "zh") zh else en

/** Route before creating MainActivity so a monitor never opens the camera or its HTTP server. */
class RoleActivity : AppCompatActivity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(Utils.applyLanguage(base))
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        val prefs = getSharedPreferences("roles", MODE_PRIVATE)
        fun open(console: Boolean) {
            prefs.edit().putBoolean("console", console).apply()
            startActivity(Intent(this, if (console) ConsoleActivity::class.java else MainActivity::class.java))
            finish()
        }
        if (prefs.contains("console")) open(prefs.getBoolean("console", false))
        else {
            val dp = resources.displayMetrics.density
            fun label(title: String, size: Int) = TextView(this).apply {
                text = title; textSize = size.toFloat(); gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                setPadding(0, (9*dp).toInt(), 0, (9*dp).toInt())
            }
            val options = LinearLayout(this).apply { gravity = Gravity.CENTER }
            fun option(console: Boolean, title: String, detail: String, image: Int) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    background = GradientDrawable().apply { setColor(Color.rgb(26,26,26)); cornerRadius = 16*dp }
                    addView(ImageView(this@RoleActivity).apply {
                        setImageResource(image); setColorFilter(getColor(R.color.colorAccent))
                    }, (32*dp).toInt(), (32*dp).toInt())
                    addView(label(title,18).apply { setTypeface(typeface, Typeface.BOLD) })
                    addView(label(detail,13).apply { setTextColor(Color.LTGRAY) })
                    setOnClickListener { open(console) }
                }
                options.addView(card, LinearLayout.LayoutParams((220*dp).toInt(),(145*dp).toInt()).apply {
                    marginStart = (8*dp).toInt(); marginEnd = marginStart
                })
            }
            option(false,tr("相机","Camera"),tr("推流或录制 MP4","Stream or record MP4"),R.drawable.ic_flip_camera)
            option(true,tr("多机控制台","Multi-camera"),tr("取景、调参和同步录制","Monitor, adjust and record"),R.drawable.ic_console)
            setContentView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(Color.BLACK)
                addView(label(tr("选择工作模式","Choose a mode"),22))
                addView(options)
                addView(label(tr("记住本次选择，可在相机菜单或控制台右上角切换。",
                    "Your choice is saved. Switch modes from the top right."),13).apply { setTextColor(Color.LTGRAY) })
            })
        }
    }
}

internal fun Activity.switchRole(console: Boolean) {
    getSharedPreferences("roles", Context.MODE_PRIVATE).edit().putBoolean("console", console).apply()
    startActivity(Intent(this, if (console) ConsoleActivity::class.java else MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    finish()
}

class ConsoleActivity : AppCompatActivity() {
    private val prefs by lazy { getSharedPreferences("roles", MODE_PRIVATE) }
    private val peers = linkedMapOf<String, Tile>()
    private val nsd by lazy { getSystemService(NsdManager::class.java) }
    private val found = linkedMapOf<String, String>()
    private lateinit var grid: LinearLayout
    private lateinit var message: TextView
    private var expanded: Tile? = null
    @Volatile private var visible = false
    private var working = false
    private var discovery: NsdManager.DiscoveryListener? = null
    private val green by lazy { getColor(R.color.live_green) }
    private val red by lazy { getColor(R.color.live_red) }
    private val gold by lazy { getColor(R.color.colorAccent) }
    private val ink = Color.rgb(19,19,19)
    private lateinit var count: TextView
    private var batteryDialog: AlertDialog? = null
    private val batteryRows = mutableMapOf<Tile, TextView>()
    private lateinit var recordAll: TextView
    private lateinit var stopAll: TextView
    private lateinit var footer: LinearLayout
    private lateinit var pageButton: TextView
    private var page = 0
    private val compact by lazy { resources.configuration.screenWidthDp < 640 }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
    private fun row(vertical: Boolean = false) = LinearLayout(this).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }
    private fun text(s: String, size: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size.toFloat(); setTextColor(Color.WHITE)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(4), dp(2), dp(4), dp(2))
    }
    private fun TextView.icon(res: Int, size: Int = 18) {
        val drawable = androidx.appcompat.content.res.AppCompatResources.getDrawable(context,res)?.mutate()
        drawable?.setBounds(0,0,dp(size),dp(size))
        setCompoundDrawablesRelative(drawable,null,null,null)
        compoundDrawablePadding = dp(6)
    }
    private fun button(title: String, accent: Boolean = false, icon: Int = 0, action: () -> Unit) = text(title,if (compact) 13 else 14,true).apply {
        setBackgroundResource(R.drawable.bg_chip)
        val pad = dp(if (compact) 7 else 11)
        setPadding(pad, dp(5), pad, dp(5))
        if (accent) setTextColor(gold)
        if (icon != 0) icon(icon)
        maxLines = 1
        minHeight = dp(40)
        setOnClickListener { if (!working) action() }
    }
    private fun TextView.enabled(value: Boolean) { isEnabled = value; alpha = if (value) 1f else 0.38f }
    private fun LinearLayout.add(v: View, weight: Float = 0f) {
        val vertical = orientation == LinearLayout.VERTICAL
        addView(v, LinearLayout.LayoutParams(if (vertical) -1 else if (weight > 0) 0 else -2,
            if (weight > 0 && vertical) 0 else if (weight > 0) -1 else -2, weight).apply {
            setMargins(dp(3),dp(2),dp(3),dp(2))
        })
    }

    override fun attachBaseContext(base: Context) = super.attachBaseContext(Utils.applyLanguage(base))
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        val root = row(true)
        root.setBackgroundColor(Color.BLACK)
        root.setPadding(dp(6),dp(2),dp(6),dp(2))
        message = text("",12).apply { maxLines = 2; setTextColor(Color.LTGRAY) }
        grid = row()
        val header = row()
        header.add(text(tr("多机控制台", "Console"),17,true).apply { icon(R.drawable.ic_console,21) })
        count = button("",true) { showBatteries() }
        header.add(count)
        header.add(message,1f)
        header.add(button(tr("＋ 添加机位", "+ Add"),true) { addDialog() })
        header.add(button(tr("相机模式", "Camera"),icon = R.drawable.ic_flip_camera) {
            if (peers.values.none { it.active() }) switchRole(false)
            else AlertDialog.Builder(this).setMessage(tr("离开控制台？机位将继续录制。","Leave console? Cameras will continue recording."))
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(android.R.string.ok) { _,_ -> switchRole(false) }.show()
        })
        root.add(header)
        root.add(grid,1f)
        footer = row()
        footer.add(button(tr("统一参数","Adjust all"),icon = R.drawable.ic_adjust) { parameters(peers.values.toList()) })
        footer.add(button(tr("同步校时","Sync"),icon = R.drawable.ic_console_sync) { sync(false) })
        footer.add(Space(this),1f)
        pageButton = button("",true) { page = (page+1) % ((peers.size+1)/2); layoutTiles() }
        footer.add(pageButton)
        footer.add(Space(this),1f)
        recordAll = button(tr("全部录制","Record all")) { sync(true) }.apply {
            background = null; icon(R.drawable.ic_shutter_pro,40); textSize = 16f
        }
        stopAll = button(tr("■  全部停止","■  Stop all")) { stop(peers.values.toList()) }.apply { setTextColor(red) }
        footer.add(recordAll)
        footer.add(stopAll)
        root.add(footer)
        setContentView(root)
        // Older builds stored an unordered set. Preserve physical positions after the first migration.
        val saved = prefs.getString("cameraOrder",null)?.split(",")
            ?: prefs.getStringSet("cameras", emptySet()).orEmpty().sorted()
        saved.filter(SyncService::isLocal).distinct().take(8).forEach { addCamera(it) }
        layoutTiles()
    }

    private fun addresses() = Utils.addresses().filter { SyncService.isLocal(it.second) && !it.first.startsWith("rmnet") }
        .joinToString("  ") { it.first + "  " + it.second }
    private val refreshIP = object : Runnable {
        override fun run() {
            if (!visible) return
            if (!working && System.nanoTime() - lastNotice > 4_000_000_000L) message.text = addresses()
            message.postDelayed(this,5000)
        }
    }
    private var lastNotice = 0L
    override fun onStart() {
        super.onStart()
        visible = true
        message.text = addresses()
        message.postDelayed(refreshIP,5000)
        peers.values.forEach { it.client.paused = false }
        discover()
    }
    override fun onStop() {
        visible = false
        message.removeCallbacks(refreshIP)
        peers.values.forEach { it.client.paused = true }
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        super.onStop()
    }
    override fun onDestroy() {
        peers.values.forEach { it.client.close() }
        super.onDestroy()
    }

    private fun discover() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) {}
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) { runOnUiThread { found.remove(info.serviceName) } }
            override fun onServiceFound(info: NsdServiceInfo) {
                runCatching {
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(service: NsdServiceInfo, code: Int) {}
                        override fun onServiceResolved(service: NsdServiceInfo) {
                            val ip = service.host?.hostAddress ?: return
                            if (SyncService.isLocal(ip) && service.port == 9124) runOnUiThread {
                                if (visible) found[service.serviceName] = ip
                            }
                        }
                    })
                }
            }
        }
        discovery = listener
        runCatching { nsd.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun addDialog() {
        val panel = row(true).apply { setPadding(dp(16),0,dp(16),0) }
        panel.add(text(addresses(),14,true))
        panel.add(text(tr("在相机端选择 MP4，在菜单中配对上方控制台地址。","Select MP4 and pair this console IP in the camera menu."),13))
        val field = EditText(this).apply {
            hint = tr("相机 IPv4","Camera IPv4")
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789.")
        }
        panel.add(field)
        found.forEach { (name, ip) -> panel.add(button(name + "    " + ip) { field.setText(ip) }) }
        val dialog = AlertDialog.Builder(this).setTitle(tr("添加机位","Add camera")).setView(ScrollView(this).apply { addView(panel) })
            .setPositiveButton(android.R.string.ok,null).setNegativeButton(android.R.string.cancel,null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val ip = field.text.toString().trim()
            if (!SyncService.isLocal(ip) || peers.size >= 8 || ip in peers) field.error = tr("请检查 IP，最多 8 台","Check IP, up to 8 cameras")
            else { addCamera(ip); expanded = null; page = (peers.size-1)/2; save(); dialog.dismiss() }
        }
    }
    private fun save() {
        prefs.edit().putString("cameraOrder",peers.keys.joinToString(",")).remove("cameras").apply()
        layoutTiles()
    }
    private fun addCamera(ip: String) {
        if (!SyncService.isLocal(ip)) return
        val tile = Tile(ConsoleClient(ip))
        peers[ip] = tile
        tile.client.identity = prefs.getString("id."+ip,"").orEmpty()
        tile.client.run { tile.poll() }
    }
    private fun showBatteries() {
        val panel = row(true).apply { setPadding(dp(12),0,dp(12),0) }
        peers.values.forEachIndexed { index,tile ->
            val entry = button(tile.powerText()) {
                expanded = null
                page = index / 2
                layoutTiles()
                batteryDialog?.dismiss()
            }
            batteryRows[tile] = entry
            panel.add(entry)
        }
        batteryDialog = AlertDialog.Builder(this).setTitle(tr("机位电量","Camera batteries"))
            .setView(ScrollView(this).apply { addView(panel) }).setPositiveButton(android.R.string.ok,null)
            .setOnDismissListener { batteryRows.clear(); batteryDialog = null }.show()
        updateControls()
    }
    private fun updateControls() {
        val lowest = peers.values.mapNotNull { it.battery }.minOrNull()
        count.visibility = if (peers.isEmpty()) View.GONE else View.VISIBLE
        count.text = "${peers.values.count { it.client.online }}/${peers.size}" +
            (lowest?.let { tr("   最低 ","   Min ") + "$it%" }.orEmpty()) + "  ⌄"
        count.setTextColor(if (lowest != null && lowest <= 15) red else gold)
        batteryRows.forEach { (tile,label) ->
            label.text = tile.powerText()
            label.setTextColor(if ((tile.battery ?: 100) <= 15) red else Color.WHITE)
        }
        recordAll.enabled(!working && peers.isNotEmpty() && peers.values.all { it.client.online && it.ready })
        stopAll.enabled(!working && peers.values.any { it.active() })
    }
    private fun layoutTiles() {
        grid.removeAllViews()
        page = page.coerceIn(0, maxOf(0,(peers.size-1)/2))
        footer.visibility = if (peers.isEmpty()) View.GONE else View.VISIBLE
        pageButton.visibility = if (expanded == null && peers.size > 2) View.VISIBLE else View.GONE
        pageButton.text = "${page+1} / ${(peers.size+1)/2}  ›"
        if (peers.isEmpty()) {
            val panel = row(true)
            panel.add(text(tr("所有设备连接同一 Wi-Fi 或手机热点","Connect all phones to the same Wi-Fi or hotspot"),16))
            panel.add(text(addresses(),13).apply { setTextColor(Color.LTGRAY) })
            panel.add(button(tr("＋ 添加第一台相机","＋ Add first camera"),true) { addDialog() })
            grid.add(panel)
        }
        val list = expanded?.let { listOf(it) } ?: peers.values.drop(page*2).take(2)
        for (tile in peers.values) {
            tile.shown = tile in list
            if (tile.shown) grid.add(tile.root,1f) else tile.view.setImageDrawable(null)
        }
        updateControls()
    }

    private inner class Tile(val client: ConsoleClient) {
        var rendered = 0L
        var maxRecordingRate = 0
        @Volatile var shown = false
        var ready = false
        var battery: Int? = null
        var charging = false
        private fun powerLabel() = (battery?.let { "$it%" } ?: "—") + if (charging) " ⚡" else ""
        fun powerText() = displayName()+"     "+client.ip+"     "+
            if (client.online) powerLabel() else tr("离线","Offline")
        fun displayName() = prefs.getString("alias."+client.identity,"").orEmpty()
            .ifBlank { client.identity.ifEmpty { client.ip } }
        val root = row(true)
        val name = text(client.ip,13,true).apply { ellipsize = android.text.TextUtils.TruncateAt.END }
        val recordBadge = text(tr("连接中","Connecting"),13,true).apply {
            setShadowLayer(4f,0f,1f,Color.BLACK)
        }
        val view = ImageView(this@ConsoleActivity)
        val placeholder = text(client.ip,14).apply { setTextColor(Color.LTGRAY) }
        val status = text("",12).apply { maxLines = 2 }
        val info = text("",12,true)
        val rec = button(tr("● 录制","● Rec")) {
            if (active()) stop(listOf(this)) else send(listOf(this),"recording","recording",true)
        }.apply { setTextColor(red); enabled(false) }
        val adjust = button(tr("参数","Adjust"),icon = R.drawable.ic_adjust) { parameters(listOf(this)) }
        init {
            root.background = GradientDrawable().apply { setColor(ink); cornerRadius = dp(12).toFloat() }
            root.clipToOutline = true
            val area = FrameLayout(this@ConsoleActivity)
            area.setBackgroundColor(Color.BLACK)
            area.addView(view,-1,-1)
            area.addView(placeholder,-1,-1)
            val top = row().apply {
                setBackgroundColor(0xB3000000.toInt())
                name.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                name.maxLines = 1
                add(name,1f)
                add(recordBadge)
            }
            area.addView(top,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
            info.setBackgroundColor(0x99000000.toInt())
            info.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            info.setPadding(dp(8),dp(5),dp(8),dp(5))
            area.addView(info,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
            area.setOnClickListener { expanded = if (expanded == null) this else null; layoutTiles() }
            root.add(area,1f)
            status.minHeight = dp(24)
            root.add(status)
            val bar = row()
            bar.add(adjust)
            adjust.enabled(false)
            bar.add(button(tr("取景","View"),icon = R.drawable.ic_eye) {
                val choices = arrayOf(tr("关闭取景","Off"),"320 × 180","640 × 360",tr("移除机位","Remove camera"))
                AlertDialog.Builder(this@ConsoleActivity).setSingleChoiceItems(choices,client.preview) { dialog,n ->
                    dialog.dismiss()
                    if (n == 3) {
                        AlertDialog.Builder(this@ConsoleActivity).setTitle(tr("移除机位？","Remove camera?"))
                            .setMessage(client.ip+tr(" 的本地录制不会停止。"," will continue any local recording."))
                            .setNegativeButton(android.R.string.cancel,null)
                            .setPositiveButton(android.R.string.ok) { _,_ ->
                                peers.remove(client.ip)
                                prefs.edit().remove("id."+client.ip).apply()
                                client.close(); expanded = null; save()
                            }.show()
                    } else {
                        client.preview = n
                        if (n == 0) { view.setImageDrawable(null); placeholder.text = tr("取景已关闭","View off") }
                    }
                }.show()
            })
            bar.add(Space(this@ConsoleActivity),1f)
            bar.add(rec)
            root.add(bar)
        }

        fun active() = client.last.optBoolean("starting") || client.last.optBoolean("recording")
        fun poll() {
            val c = client
            val now = ConsoleClock.now()
            try {
                if (now >= c.nextStatus) {
                    c.nextStatus = now + 1200
                    val d = c.verify()
                    val recording = c.request("recording")
                    val settings = c.request("stream")
                    c.last = recording
                    c.online = true
                    if (now - c.lastLog > 4500) {
                        c.lastLog = now
                        Log.i("Director", c.identity+" fps="+d.optDouble("actualFps")+" heat="+d.optInt("heat")+
                            " frames="+d.optLong("frames")+" gaps="+d.optLong("gaps")+" Mbps="+d.optDouble("mbps")+
                            " previewFrames="+rendered+" startDelta="+(d.optDouble("firstAt")-d.optDouble("startAt")))
                    }
                    runOnUiThread {
                        if (!c.closed && visible) {
                            if (!prefs.contains("id."+c.ip)) prefs.edit().putString("id."+c.ip,c.identity).apply()
                            render(d,recording,settings)
                        }
                    }
                }
                if (shown && c.online && c.preview > 0 && (c.preview == 2 || now-c.fresh >= 195)) {
                    val p = c.request("preview")
                    val jpg = p.optString("jpeg")
                    if (jpg.isNotEmpty() && c.stamp != p.optDouble("stamp")) {
                        val bytes = Base64.decode(jpg,Base64.DEFAULT)
                        val bitmap = BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return
                        c.stamp = p.optDouble("stamp")
                        c.fresh = now
                        runOnUiThread { if (!c.closed && visible && shown && c.preview > 0) { view.setImageBitmap(bitmap); placeholder.text = ""; rendered++ } }
                    }
                }
            } catch (e: Exception) {
                c.online = false
                c.nextStatus = ConsoleClock.now() + 1200
                runOnUiThread {
                    if (!c.closed) {
                        view.setImageDrawable(null)
                        battery = null
                        name.text = displayName()
                        recordBadge.text = if (e.message == "HTTP 403") tr("等待相机配对","Pair on camera") else tr("离线 · 重连中","Offline · retrying")
                        recordBadge.setTextColor(gold)
                        placeholder.text = c.ip
                        status.text = when (e.message) {
                            "HTTP 403" -> tr("在相机菜单中配对本机地址","Pair console in camera menu")
                            "Camera ID changed" -> tr("相机已更换，请移除后重加","Camera changed · remove and re-add")
                            else -> tr("请在相机确认录制状态","Check recording on camera")
                        }
                        info.text = ""
                        rec.enabled(false)
                        adjust.enabled(false)
                        updateControls()
                    }
                }
            }
        }

        fun render(d: JSONObject, s: JSONObject, format: JSONObject) {
            val c = client
            maxRecordingRate = if (format.optBoolean("streaming") || s.optBoolean("recording") ||
                s.optBoolean("stopping") || s.optBoolean("starting")) 0 else format.optInt("maxRecordingBitrate")
            val movieRate = format.optInt("recordingBitrate", format.optInt("bitrate", 1))
            val displayRate = if (format.optString("output") == "file") movieRate else format.optInt("bitrate")
            val hot = d.optInt("heat") >= 2
            val bytes = s.optLong("freeBytes",-1)
            val error = s.optString("error")
            val stale = shown && c.preview > 0 && c.fresh > 0 && ConsoleClock.now() - c.fresh > 2500
            val secs = s.optInt("seconds")
            ready = s.optBoolean("ready") && format.optString("output") == "file"
            recordBadge.text = when {
                s.optBoolean("starting") -> tr("准备中","Armed")
                s.optBoolean("recording") -> String.format(Locale.US,"● REC %02d:%02d #%d", secs/60,secs%60,s.optInt("part"))
                s.optBoolean("stopping") -> tr("保存中","Saving")
                format.optString("output") != "file" -> "RTSP"
                ready -> tr("● 就绪","● Ready")
                else -> tr("未就绪","Not ready")
            }
            val sync = c.calibration?.let { String.format(Locale.US,"   ±%.1f ms", it.uncertainty) }.orEmpty()
            name.text = displayName()
            recordBadge.setTextColor(if (active()) red else if (ready) green else gold)
            (root.background as GradientDrawable).setStroke(dp(if (active()) 2 else 1), if (active()) red else 0x28ffffff)
            val space = if (bytes >= 0) String.format(Locale.US,"%.1f GB  ≈%.1fh",bytes/1e9,
                bytes/450e6/movieRate.coerceAtLeast(1)) else "— GB"
            val heat = if (hot) tr("高温","HOT") else if (d.optInt("heat")==1) tr("温热","Warm") else tr("正常","OK")
            battery = d.optInt("battery",-1).takeIf { it in 0..100 }
            charging = d.optBoolean("charging")
            val warning = when {
                error.isNotBlank() -> error
                bytes in 0..2_000_000_000 -> tr("空间不足","Low disk")
                (battery ?: 100) <= 15 -> tr("低电量","Low battery")
                stale -> tr("取景暂停","View paused")
                else -> ""
            }
            status.text = space+"     "+heat+"   "+powerLabel()+"  "+warning+"  ›"
            status.setTextColor(if (warning.isNotEmpty() || hot) gold else Color.LTGRAY)
            if (stale) { view.setImageDrawable(null); placeholder.text = tr("等待画面","Waiting for preview") }
            val label = if (s.optBoolean("recording")) String.format(Locale.US,"%.1f fps   %.1f Mb/s   Δ%d",
                d.optDouble("actualFps"),d.optDouble("mbps"),d.optInt("gaps"))
                else format.optString("resolution").replace("3840x2160","4K")+"   "+format.optInt("fps")+" fps   "+displayRate+" Mb/s"
            info.text = label+sync
            status.setOnClickListener {
                val details = listOf(
                    s.optString("folder")+"   "+s.optString("segment"),
                    if (bytes >= 0) String.format(Locale.US,"%.1f / %.1f GB",bytes/1e9,s.optLong("totalBytes")/1e9) else "",
                    label+"   GOP "+format.optInt("gop"),
                    tr("帧数 / 估算缺帧","Frames / estimated lost")+"  "+d.optLong("frames")+" / "+d.optLong("gaps"),
                    tr("最大帧间隔","Largest frame gap")+String.format(Locale.US,"  %.2f ms",d.optDouble("maxGapMs",0.0)),
                    if (d.has("startAt") && d.has("firstAt")) tr("首帧与预约时间差","First frame vs target")+
                        String.format(Locale.US,"  %+.2f ms",d.optDouble("firstAt")-d.optDouble("startAt")) else "",
                    d.optString("sessionID"), s.optString("file"), error
                )
                AlertDialog.Builder(this@ConsoleActivity).setTitle(c.identity+" · "+c.ip)
                    .setNeutralButton(tr("机位名称","Rename")) { _,_ ->
                        val field = EditText(this@ConsoleActivity).apply {
                            isSingleLine = true
                            filters = arrayOf(android.text.InputFilter.LengthFilter(20))
                            hint = tr("如左侧球门","e.g. Left goal")
                            setText(prefs.getString("alias."+c.identity,""))
                            selectAll()
                        }
                        AlertDialog.Builder(this@ConsoleActivity).setTitle(tr("机位名称","Camera name")).setView(field)
                            .setNegativeButton(android.R.string.cancel,null)
                            .setPositiveButton(android.R.string.ok) { _,_ ->
                                prefs.edit().putString("alias."+c.identity,field.text.toString().trim()).apply()
                                name.text = displayName()
                            }.show()
                    }
                    .setMessage(details.filter { it.isNotBlank() }.joinToString("\n")).setPositiveButton(android.R.string.ok,null).show()
            }
            rec.text = if (active()) tr("■ 停止","■ Stop") else tr("● 录制","● Rec")
            rec.enabled(active() || ready)
            adjust.enabled(true)
            updateControls()
        }
    }

    private fun note(s: String) = runOnUiThread {
        if (visible) {
            message.text = s
            lastNotice = System.nanoTime()
            Toast.makeText(this,s,Toast.LENGTH_SHORT).show()
        }
    }
    private fun explain(e: Exception) = when(e.message) {
        "HTTP 422" -> tr("参数不支持或时钟过期","Unsupported or expired")
        "HTTP 409" -> tr("相机忙","Busy")
        "HTTP 403" -> tr("请先配对","Pair first")
        "MP4 not ready" -> tr("请检查 MP4 录制设置","Check MP4 settings")
        "Camera ID changed" -> tr("相机已更换，请移除后重加","Camera changed · remove and re-add")
        "RTT > 100 ms", "Clock jitter" -> tr("校时误差过大","Clock jitter")
        else -> tr("未确认，请检查连接","Unconfirmed · check connection")
    }

    private fun send(tiles: List<Tile>, route: String, key: String, value: Any) {
        tiles.forEach { tile ->
            val c = tile.client
            c.action {
                try {
                    c.verify()
                    c.request(route,JSONObject().put(key,value))
                    c.nextStatus = 0.0
                    note(tile.displayName()+" · "+when {
                        key == "recording" && value == false -> tr("正在保存","Saving")
                        key == "recording" -> tr("准备录制","Starting")
                        else -> tr("参数已发送","Setting sent")
                    })
                } catch (e: Exception) { note(c.ip+" "+explain(e)) }
            }
        }
    }

    private fun stop(tiles: List<Tile>) {
        if (tiles.isEmpty()) return
        AlertDialog.Builder(this).setMessage(tr("停止录制并保存？","Stop and save?")+"\n"+tiles.joinToString(" · ") { it.displayName() })
            .setPositiveButton(android.R.string.ok) { _,_ -> send(tiles,"recording","recording",false) }
            .setNegativeButton(android.R.string.cancel,null).show()
    }

    private fun sync(record: Boolean) {
        if (working || peers.isEmpty()) return
        val clients = peers.values.map { it.client }
        working = true
        updateControls()
        message.text = tr("校时中…","Measuring…")
        Thread({
            val done = CountDownLatch(clients.size)
            val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
            for (c in clients) c.action {
                try {
                    c.calibrate()
                    if (record) {
                        val s = c.request("recording")
                        check(s.optBoolean("ready") && c.request("stream").optString("output") == "file") { "MP4 not ready" }
                    }
                } catch (e: Exception) { failures.add(c.ip+" "+explain(e)) }
                finally { done.countDown() }
            }
            val ready = done.await(7,TimeUnit.SECONDS)
            if (!ready || failures.isNotEmpty() || clients.any { it.closed } || !visible) {
                note(failures.firstOrNull() ?: tr("校时超时或已取消","Timed out or cancelled"))
            } else if (!record) note(tr("校时完成","Synchronized"))
            else {
                val anchor = ConsoleClock.now()
                val utc = System.currentTimeMillis()
                val start = utc + 3500L
                val ack = CountDownLatch(clients.size)
                for (c in clients) c.action {
                    try {
                        val sync = checkNotNull(c.calibration)
                        c.request("director",JSONObject().put("startAt",start).put("sessionID","M"+utc)
                            .put("offsetMs",utc-anchor+sync.offset).put("uncertaintyMs",sync.uncertainty))
                        c.nextStatus = 0.0
                    } catch (e: Exception) { failures.add(c.ip+" "+explain(e)) }
                    finally { ack.countDown() }
                }
                val complete = ack.await(3,TimeUnit.SECONDS) && failures.isEmpty()
                note(if (complete) tr("已预约，请核对各机位 REC","Armed · check REC per camera")
                    else tr("部分未确认，请检查","Check unconfirmed cameras")+" "+failures.joinToString())
            }
            runOnUiThread { working = false; updateControls() }
        }, "TakeCoordinator").start()
    }

    private fun parameters(tiles: List<Tile>) {
        val first = tiles.firstOrNull()?.client ?: return
        first.action {
            try {
                val d = first.verify()
                val camera = first.request("camera")
                val stream = first.request("stream")
                runOnUiThread {
                    if (!visible) return@runOnUiThread
                    val actions = linkedMapOf<String,()->Unit>()
                    fun choice(label: String, route: String, key: String, options: Map<String,Any>) {
                        if (options.isEmpty()) return
                        val title = label+"   "+ (camera.opt(key) ?: d.opt(key) ?: stream.opt(key) ?: "")
                        actions[title] = {
                            AlertDialog.Builder(this).setTitle(label).setItems(options.keys.toTypedArray()) { _, i ->
                                send(tiles,route,key,options.values.elementAt(i))
                            }.show()
                        }
                    }
                    fun list(label: String, route: String, key: String, options: List<Any>) =
                        choice(label,route,key,options.associateBy { it.toString() })
                    fun number(label: String, route: String, key: String, default: Double, integer: Boolean = false) {
                        actions[label] = {
                            val input = EditText(this).apply {
                                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED or
                                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                                setText(if (integer) default.toInt().toString() else default.toString()); selectAll()
                            }
                            AlertDialog.Builder(this).setTitle(label).setView(input).setPositiveButton(android.R.string.ok) { _, _ ->
                                val v = input.text.toString().replace(',','.').toDoubleOrNull()
                                if (v != null && v.isFinite()) send(tiles,route,key,if (integer) v.toInt() else v)
                            }.show()
                        }
                    }
                    fun values(obj: JSONObject, key: String): List<Any> {
                        val array = obj.optJSONArray(key) ?: return emptyList()
                        return List(array.length()) { array.get(it) }
                    }
                    val lenses = values(camera,"lenses").filterIsInstance<JSONObject>().filter { it.optBoolean("selectable") }
                    if (tiles.size == 1) choice(tr("镜头","Lens"),"camera","lens",lenses.associate {
                        (it.optString("kind")+" · "+it.getString("id")) to it.getString("id")
                    })
                    number(tr("变焦","Zoom")+"  "+camera.optDouble("minZoom")+" – "+camera.optDouble("maxZoom"),
                        "camera","zoom",camera.optDouble("zoom",1.0))
                    list(tr("对焦","Focus"),"camera","focus",listOf("auto")+(0..10).map { it/10.0 })
                    list(tr("白平衡","White balance"),"camera","whiteBalance",values(camera,"whiteBalances"))
                    list(tr("快门 1/s · 0 自动","Shutter 1/s · 0 auto"),"director","shutter",listOf(0,60,100,120,250,500,1000,2000))
                    number("ISO","director","iso",d.optDouble("iso",800.0),true)
                    number(tr("曝光补偿","Exposure bias"),"director","ev",d.optDouble("ev",0.0))
                    choice(tr("滤镜","Filter"),"director","filter",values(d,"filters").associate {
                        (when (it) { 0 -> tr("无","Off"); 1 -> tr("黑白","Mono"); 4 -> tr("怀旧","Sepia"); else -> it.toString() }) to it
                    })
                    for ((key,label) in listOf("stabilization" to tr("防抖","Stabilization"),"hdr" to "HDR","rotated180" to "180°"))
                        choice(label,if (key=="rotated180") "camera" else "director",key,mapOf(tr("开","On") to true,tr("关","Off") to false))
                    val formats = values(stream,"formats").filterIsInstance<JSONObject>()
                    list(tr("分辨率","Resolution"),"stream","resolution",formats.map { it.getString("resolution") })
                    list(tr("帧率","FPS"),"stream","fps",formats.filter { it.getString("resolution") == stream.optString("resolution") }.flatMap { values(it,"fps") })
                    number("RTSP Mbps","stream","bitrate",stream.optDouble("bitrate",20.0),true)
                    val maximum = tiles.minOf { if (it.client.online) it.maxRecordingRate else 0 }
                    if (maximum > 0) list("MP4 Mbps", "stream", "recordingBitrate",
                        RecordingRate.options(maximum, stream.optInt("recordingBitrate")))
                    number("GOP","stream","gop",stream.optDouble("gop",15.0),true)
                    list(tr("录制分段","File split"),"recording","segment",MovieSegment.entries.map { it.code })
                    AlertDialog.Builder(this).setTitle(if (tiles.size==1) tiles.first().displayName() else tr("统一参数","Apply to all"))
                        .setItems(actions.keys.toTypedArray()) { _, idx -> actions.values.elementAt(idx)() }.show()
                }
            } catch (e: Exception) { note(explain(e)) }
        }
    }
}
