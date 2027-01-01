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
    private var matchName = ""
    private var controlsOnly = false
    private lateinit var viewMode: TextView
    private var discovery: NsdManager.DiscoveryListener? = null
    private val green by lazy { getColor(R.color.live_green) }
    private val red by lazy { getColor(R.color.live_red) }
    private val gold by lazy { getColor(R.color.colorAccent) }
    private val ink = Color.rgb(19,19,19)
    private lateinit var count: TextView
    private var panel: ConsolePanel? = null
    private var batteryDialog: AlertDialog? = null
    private val batteryRows = mutableMapOf<Tile, TextView>()
    private lateinit var recordAll: TextView
    private lateinit var stopAll: TextView
    private lateinit var footer: LinearLayout
    private lateinit var pageButton: TextView
    private var page = 0
    private val compact by lazy { resources.configuration.screenWidthDp < 760 }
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
    private fun updateViewMode() {
        viewMode.text = if (controlsOnly) tr("恢复取景","Show feeds") else tr("纯控制","Controls only")
        viewMode.icon(if (controlsOnly) R.drawable.ic_eye else R.drawable.ic_eye_off)
        viewMode.setTextColor(if (controlsOnly) gold else Color.WHITE)
        viewMode.isSelected = controlsOnly
        peers.values.forEach { it.applyPreview() }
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
        message = text("",12).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.LTGRAY)
            setOnClickListener { AlertDialog.Builder(this@ConsoleActivity)
                .setTitle(tr("控制台地址","Console addresses")).setMessage(addresses())
                .setPositiveButton(android.R.string.ok,null).show() }
        }
        grid = row()
        val header = row().apply { setBackgroundResource(R.drawable.bg_scrim_top) }
        header.add(text(if (compact) "" else tr("多机控制台", "Console"),16,true).apply { icon(R.drawable.ic_console,20) })
        count = button("",true) { showBatteries() }
        header.add(count)
        header.add(message,1f)
        controlsOnly = prefs.getBoolean("controlsOnly", false)
        viewMode = button("") {
            controlsOnly = !controlsOnly
            prefs.edit().putBoolean("controlsOnly", controlsOnly).apply()
            updateViewMode()
        }
        updateViewMode()
        header.add(button("✓",true) { checkCameras() }.apply {
            contentDescription = tr("拍摄预检","Preflight")
        })
        header.add(viewMode)
        header.add(button(if (compact) "＋" else tr("＋ 添加机位", "+ Add"),true) { addDialog() }.apply {
            contentDescription = tr("添加机位","Add camera"); minWidth = dp(40)
        })
        header.add(button(tr("相机模式", "Camera"),icon = R.drawable.ic_flip_camera) {
            if (peers.values.none { it.active() || it.live() }) switchRole(false)
            else AlertDialog.Builder(this).setMessage(tr("离开控制台？机位将继续推流或录制。","Leave console? Cameras will keep running."))
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(android.R.string.ok) { _,_ -> switchRole(false) }.show()
        })
        root.add(header)
        root.add(grid,1f)
        footer = row().apply { setBackgroundResource(R.drawable.bg_scrim_bottom) }
        footer.add(button(tr("统一参数","Adjust all"),icon = R.drawable.ic_adjust) { parameters(peers.values.toList()) })
        footer.add(button(tr("同步校时","Sync"),icon = R.drawable.ic_console_sync) { sync(false) })
        val matchTitle = tr("比赛名称", "Match name")
        lateinit var matchButton: TextView
        matchButton = button(matchTitle) {
            editRecordingName(matchTitle, matchName, tr("留空使用默认文件名", "Leave blank for default names")) {
                matchName = it
                matchButton.text = it.ifEmpty { matchTitle }
            }
        }.apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        footer.add(matchButton, 2f)
        pageButton = button("",true) { page = (page+1) % ((peers.size+1)/2); layoutTiles() }
        footer.add(pageButton)
        footer.add(Space(this),1f)
        recordAll = button(tr("全部录制","Record all")) { sync(true) }.apply {
            background = null; icon(R.drawable.ic_shutter_pro,40); textSize = 16f
        }
        stopAll = button(tr("停止录制","Stop recordings")) {
            stop(peers.values.filter { it.active() })
        }.apply { background = null; icon(R.drawable.ic_shutter_stop,40); setTextColor(red) }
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
        panel?.dismiss()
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
        panel.add(text(tr("在同一可信局域网内选择机位或输入相机地址。同步录制需选择 MP4。","Select a camera on the same trusted LAN or enter its address. Use MP4 for synced recording."),13))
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
        tile.applyPreview()
        tile.client.run(tile::poll, tile::pollPreview)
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
        batteryDialog = AlertDialog.Builder(this).setTitle(tr("电量与温度","Power and temperature"))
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
        val recording = peers.values.any { it.active() }
        stopAll.enabled(!working && recording)
        recordAll.visibility = if (recording) View.GONE else View.VISIBLE
        stopAll.visibility = if (recording) View.VISIBLE else View.GONE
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

    private fun lensLabels(camera: JSONObject): Map<String, String> {
        val list = camera.optJSONArray("lenses") ?: return emptyMap()
        val chinese = resources.configuration.locales[0].language == "zh"
        return ConsoleLens.labels((0 until list.length()).mapNotNull { i ->
            val item = list.optJSONObject(i) ?: return@mapNotNull null
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ConsoleLens(id, item.optString("kind"), item.optString(if (chinese) "name" else "nameEn"),
                item.optDouble("equivalentFocalLengthMm"))
        }, chinese)
    }

    private inner class Tile(val client: ConsoleClient) {
        @Volatile var rendered = 0L
        private var choice = prefs.getInt("preview."+client.ip,1).coerceIn(0,2)
        private var heatLabel = "—"
        @Volatile private var lensState = JSONObject()
        @Volatile var nextLens = 0.0
        @Volatile var saveFailed = false
        private val small = resources.configuration.screenWidthDp < 720
        private val enabledControls = mutableListOf<LinearLayout>()
        var formatSnapshot = JSONObject()
        @Volatile var shown = false
        var ready = false
        var battery: Int? = null
        var charging = false
        private fun powerLabel() = (battery?.let { "$it%" } ?: "—") + if (charging) " ⚡" else ""
        fun powerText() = displayName()+"     "+client.ip+"     "+
            if (client.online) powerLabel()+"   "+heatLabel else tr("离线","Offline")
        private fun title(): String {
            val camera = lensState
            val lens = lensLabels(camera)[camera.optString("lens")]
            return if (lens == null || !client.online) displayName() else displayName()+"  ·  "+lens
        }
        fun displayName() = prefs.getString("alias."+client.identity,"").orEmpty()
            .ifBlank { client.last.optString("cameraName").ifBlank { client.identity.ifEmpty { client.ip } } }
        val root = row(true)
        val name = text(client.ip,13,true).apply {
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            maxLines = 1
        }
        val recordBadge = text(tr("连接中","Connecting"),12,true)
        val view = ImageView(this@ConsoleActivity).apply {
            // The JPEG is already upright. Fit its own aspect ratio into the tile.
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val placeholder = text(client.ip,14).apply { setTextColor(Color.LTGRAY) }
        // Keep the camera screen's shutter, scrims and white label / gold value controls.
        private val rec = ImageButton(this@ConsoleActivity).apply {
            background = null
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(4),dp(4),dp(4),dp(4))
            setImageResource(R.drawable.ic_shutter_pro)
            isEnabled = false
            setOnClickListener { if (!working && client.online) shutter() }
        }
        private val status = text("",if (small) 11 else 12, true).apply {
            maxLines = 1
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        private val info = text("",if (small) 10 else 11).apply {
            maxLines = 1
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(Color.LTGRAY)
        }
        private val alert = text("",12,true).apply {
            setBackgroundResource(R.drawable.bg_hud)
            setTextColor(gold)
            visibility = View.GONE
        }
        private val controls = row().apply { setBackgroundResource(R.drawable.bg_scrim_bottom) }
        private fun control(title: String, offline: Boolean = false, action: () -> Unit): TextView {
            val value = text("—",11).apply { maxLines = 1; setTextColor(gold) }
            val block = row(true).apply {
                isFocusable = true
                minimumHeight = dp(44)
                setBackgroundResource(android.R.drawable.list_selector_background)
                addView(text(title,12,true).apply { maxLines = 1 })
                addView(value)
                setOnClickListener { if (!working) action() }
            }
            if (!offline) { block.isEnabled = false; enabledControls.add(block) }
            controls.add(block,1f)
            return value
        }
        private val adjust = control(tr("参数","Settings")) { parameters(listOf(this)) }
        private val zoom = control(tr("变焦","Zoom")) { parameters(listOf(this), "zoom") }
        private val focus = control(tr("对焦","Focus")) { parameters(listOf(this), "focus") }
        private val preview = control(tr("取景","View"), true) { viewOptions() }

        init {
            root.background = GradientDrawable().apply { setColor(ink); cornerRadius = dp(10).toFloat() }
            root.clipToOutline = true
            val area = FrameLayout(this@ConsoleActivity)
            area.setBackgroundColor(Color.BLACK)
            area.addView(view,-1,-1)
            area.addView(placeholder, FrameLayout.LayoutParams(-1,-1).apply { marginEnd = dp(50) })
            val top = row().apply {
                setBackgroundResource(R.drawable.bg_scrim_top)
                add(name,1f)
                add(recordBadge)
                setPadding(dp(4),0,dp(4),dp(8))
                recordBadge.setShadowLayer(dp(4).toFloat(),0f,1f,Color.BLACK)
                name.setShadowLayer(dp(4).toFloat(),0f,1f,Color.BLACK)
            }
            area.addView(top,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
            area.addView(rec,FrameLayout.LayoutParams(dp(54),dp(54),Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dp(6)
            })
            val stats = row(true).apply {
                setBackgroundResource(R.drawable.bg_scrim_bottom)
                status.setShadowLayer(dp(4).toFloat(),0f,1f,Color.BLACK)
                info.setShadowLayer(dp(4).toFloat(),0f,1f,Color.BLACK)
                setPadding(dp(5),dp(13),dp(4),dp(3))
                addView(status, -1, -2)
                addView(info, -1, -2)
                setOnClickListener { status.performClick() }
            }
            area.addView(stats,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
            area.addView(alert,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply {
                marginStart = dp(8); topMargin = dp(28)
            })
            area.setOnClickListener { expanded = if (expanded == null) this else null; layoutTiles() }
            name.setOnClickListener { if (client.online) parameters(listOf(this), "lens") }
            root.addView(area,LinearLayout.LayoutParams(-1,0,1f))
            root.addView(controls,-1,-2)
        }

        fun applyPreview() {
            client.preview = if (controlsOnly) 0 else choice
            client.stamp = Double.NaN
            client.fresh = 0.0
            client.nextStatus = 0.0
            view.setImageDrawable(null)
            view.visibility = if (client.preview == 0) View.GONE else View.VISIBLE
            preview.text = when (client.preview) { 1 -> "320 px"; 2 -> "640 px"; else -> tr("关闭","Off") }
            placeholder.textSize = 14f
            placeholder.setTextColor(Color.LTGRAY)
            placeholder.text = if (!client.online) client.ip else if (client.preview == 0) tr("纯控制","Controls only")
                else tr("等待画面","Waiting for preview")
        }

        private fun viewOptions() {
            val choices = arrayOf(tr("关闭取景","Off"),tr("低 · 320 px","Low · 320 px"),
                tr("高 · 640 px","High · 640 px"),tr("移除机位","Remove camera"))
            AlertDialog.Builder(this@ConsoleActivity).setSingleChoiceItems(choices,choice) { dialog,n ->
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
                    choice = n
                    prefs.edit().putInt("preview."+client.ip,choice).apply()
                    if (controlsOnly && n != 0) note(tr("已记住档位，点「恢复取景」启用","Saved. Tap Show feeds to resume."))
                    applyPreview()
                }
            }.show()
        }

        private fun shutter() {
            val rtsp = formatSnapshot.optString("output") == "rtsp"
            when {
                active() -> stop(listOf(this))
                rtsp && live() -> AlertDialog.Builder(this@ConsoleActivity)
                    .setMessage(displayName()+" · "+tr("停止 RTSP 推流？","Stop RTSP streaming?"))
                    .setNegativeButton(android.R.string.cancel,null)
                    .setPositiveButton(android.R.string.ok) { _,_ -> send(listOf(this),"stream","streaming",false) }.show()
                rtsp -> send(listOf(this),"stream","streaming",true)
                ready -> send(listOf(this),"recording","recording",true)
            }
        }
        fun live() = formatSnapshot.optString("output") == "rtsp" &&
            (formatSnapshot.optBoolean("streaming") || formatSnapshot.optBoolean("starting"))
        fun active() = client.last.optBoolean("starting") || client.last.optBoolean("recording")
        // A thumbnail failure must never disable the shutter or mark the camera offline.
        fun pollPreview() {
            val c = client
            val now = ConsoleClock.now()
            val requested = c.preview
            if (!shown || !c.online || requested == 0 || (requested == 1 && now-c.fresh < 195)) return
            try {
                val p = c.request("preview")
                if (!shown || !c.online || c.preview != requested || c.paused) return
                val jpg = p.optString("jpeg")
                val stamp = p.optDouble("stamp")
                if (jpg.isEmpty() || c.stamp == stamp || !stamp.isFinite()) return
                val bytes = Base64.decode(jpg,Base64.DEFAULT)
                val bitmap = BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return
                runOnUiThread {
                    if (!c.closed && visible && shown && c.online && c.preview == requested) {
                        c.stamp = stamp
                        c.fresh = ConsoleClock.now()
                        view.setImageBitmap(bitmap)
                        placeholder.text = ""
                        rendered++
                    }
                }
            } catch (_: Exception) { /* retry when the next preview is due */ }
        }

        fun poll() {
            val c = client
            val now = ConsoleClock.now()
            try {
                if (now >= c.nextStatus) {
                    c.nextStatus = now + 1200
                    val d = c.verify()
                    val recording = c.request("recording")
                    val settings = c.request("stream")
                    check(recording.optString("cameraID") == c.identity && settings.optString("cameraID") == c.identity)
                    if (shown && now >= nextLens) {
                        nextLens = now + 4000
                        runCatching { c.request("camera") }.getOrNull()?.let { lensState = it }
                    }
                    // Leave room for user commands even when Wi-Fi latency
                    // exceeds the normal 1.2 s poll period. Keep forced refreshes.
                    if (c.nextStatus == now + 1200) c.nextStatus = maxOf(c.nextStatus,ConsoleClock.now() + 350)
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
            } catch (e: Exception) {
                c.online = false
                c.nextStatus = ConsoleClock.now() + 1200
                runOnUiThread {
                    if (!c.closed) {
                        view.setImageDrawable(null)
                        border(true)
                        battery = null
                        heatLabel = "—"
                        name.text = title()
                        recordBadge.text = tr("离线 · 重连中","Offline · retrying")
                        recordBadge.setTextColor(gold)
                        placeholder.textSize = 14f
                        placeholder.setTextColor(Color.LTGRAY)
                        placeholder.text = c.ip
                        status.text = when (e.message) {
                            "HTTP 403", "Camera ID changed" -> explain(e)
                            else -> tr("请在相机确认录制状态","Check recording on camera")
                        }
                        info.text = ""
                        rec.isEnabled = false
                        rec.alpha = 0.38f
                        status.setTextColor(gold)
                        status.setOnClickListener(null)
                        ready = false
                        alert.visibility = View.GONE
                        enabledControls.forEach { it.isEnabled = false; it.alpha = 0.38f }
                        adjust.text = "—"; zoom.text = "—"; focus.text = "—"
                        updateControls()
                    }
                }
            }
        }

        private var borderColor = 0
        private fun border(fault: Boolean, running: Boolean = false) {
            // Draw the stroke outside the camera image so it stays visible over bright video.
            val color = when { fault -> red; running -> green; else -> getColor(R.color.hairline) }
            if (color == borderColor) return
            borderColor = color
            root.foreground = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setStroke(dp(if (fault || running) 2 else 1), color)
            }
        }

        fun render(d: JSONObject, s: JSONObject, format: JSONObject) {
            val c = client
            formatSnapshot = format
            panel?.onStreamStatus(client, format)
            val movieRate = s.optDouble("writeMbps").takeIf { it > 0 } ?: format.optInt("recordingBitrate", format.optInt("bitrate",1)).toDouble()
            val displayRate = if (format.optString("output") == "file") movieRate else format.optInt("bitrate")
            val rtsp = format.optString("output") == "rtsp"
            val heat = d.optInt("heat",-1)
            val hot = heat >= 2
            val bytes = s.optLong("freeBytes",-1)
            val diskFull = !rtsp && bytes == 0L
            val error = if (rtsp) "" else s.optString("error")
            val stale = shown && c.preview > 0 && c.fresh > 0 && ConsoleClock.now() - c.fresh > 2500
            val secs = s.optInt("seconds")
            val starting = s.optBoolean("starting") || format.optBoolean("starting")
            val saving = s.optBoolean("stopping") || format.optBoolean("stopping")
            val running = if (rtsp) format.optBoolean("streaming") else s.optBoolean("recording")
            val main = format.optJSONObject("main")
            val sub = format.optJSONObject("preview")
            val playing = main?.optBoolean("playing") == true || sub?.optBoolean("playing") == true
            val unavailable = !rtsp && !s.optBoolean("folderAvailable", true)
            if (rtsp) saveFailed = false
            val fault = unavailable || error.isNotBlank() || heat >= 3 || diskFull || saveFailed
            ready = s.optBoolean("ready") && format.optString("output") == "file" && !unavailable
            val time = String.format(Locale.US,"%02d:%02d",secs/60,secs%60)
            recordBadge.text = when {
                starting -> tr("准备中","Starting")
                saving -> if (rtsp) tr("停止中","Stopping") else tr("保存中","Saving")
                running && rtsp && main == null -> "RTSP"
                running && rtsp && !playing -> tr("等待收流","Listening")
                running && rtsp && main?.optBoolean("playing") != true -> tr("仅预览流","Preview only")
                running && rtsp -> "● LIVE"
                running -> "● REC $time #"+s.optInt("part")
                rtsp -> "RTSP"
                saveFailed -> tr("未确认","Unconfirmed")
                error.isNotBlank() && ready -> tr("上次录制失败","Last take failed")
                ready -> tr("● 就绪","● Ready")
                else -> tr("未就绪","Not ready")
            }
            val sync = c.calibration?.let { String.format(Locale.US,"   ±%.1f ms", it.uncertainty) }.orEmpty()
            name.text = title()
            recordBadge.setTextColor(when {
                fault -> red
                running && (!rtsp || playing) -> green
                starting || saving -> gold
                else -> Color.WHITE
            })
            border(fault,running && (!rtsp || playing))
            val space = when {
                bytes < 0 -> if (rtsp) "RTSP" else "— GB"
                rtsp || small -> String.format(Locale.US,"%.1f GB",bytes/1e9)
                else -> String.format(Locale.US,"%.1f GB  ≈%.1fh",bytes/1e9,bytes/450e6/movieRate.coerceAtLeast(0.1))
            }
            val thermal = when (heat) {
                0 -> tr("正常","Normal")
                1 -> tr("温热","Warm")
                2 -> tr("高温","Hot")
                3 -> tr("严重","Critical")
                else -> "—"
            }
            val temp = (d.opt("batteryTempC") as? Number)?.toDouble()?.takeIf { it in -50.0..100.0 }
            heatLabel = if (temp == null) tr("热状态 ","Thermal ")+thermal else
                tr("电池 ","Battery ")+String.format(Locale.US,"%.1f°C",temp)+" · "+thermal
            battery = d.optInt("battery",-1).takeIf { it in 0..100 }
            charging = d.optBoolean("charging")
            val warning = when {
                saveFailed -> tr("停止或保存未确认","Stop or save unconfirmed")
                diskFull -> tr("存储已满","Disk full")
                unavailable || error == "disk_error" -> tr("检查存储和目录权限","Check storage access")
                error == "disk_slow" -> tr("写入过慢","Slow storage")
                error == "disk_empty" -> tr("未写入视频","No video saved")
                error.isNotBlank() -> error
                hot -> tr("请注意散热","Check cooling")
                !rtsp && bytes in 0..2_000_000_000 -> tr("空间不足","Low disk")
                (battery ?: 100) <= 15 -> tr("低电量","Low battery")
                stale -> tr("取景暂停","View paused")
                else -> ""
            }
            alert.text = warning
            alert.visibility = if (warning.isEmpty()) View.GONE else View.VISIBLE
            alert.setTextColor(if (fault) red else gold)
            status.text = listOf(powerLabel(),heatLabel,space)
                .joinToString("    ")+"  ›"
            status.setTextColor(if (hot || (battery ?: 100) <= 15) gold else Color.WHITE)
            val width = format.optInt("outputWidth")
            val height = format.optInt("outputHeight")
            val dimensions = if (width > 0 && height > 0) "${width}×${height}"
                else format.optString("resolution").replace('x', '×')
            val resolution = when (dimensions) {
                "3840×2160" -> "4K"
                "1920×1080" -> "1080p"
                "1280×720" -> "720p"
                else -> dimensions
            }
            val label = if (rtsp && running && main != null) streamText(format, short = true) else if (running) {
                String.format(Locale.US,"%.1f fps   %.1f Mb/s",d.optDouble("actualFps",0.0),d.optDouble("mbps",0.0)) +
                    if (rtsp) "" else "   Δ"+d.optLong("gaps")
            } else "$resolution   "+format.optInt("fps")+" fps   $displayRate Mb/s   K:"+format.optInt("gop")
            info.text = label+sync
            if (c.preview == 0) {
                info.text = if (running) "$resolution   "+format.optInt("fps")+" fps   $displayRate Mb/s   K:"+format.optInt("gop") else c.ip+sync
                placeholder.textSize = if (small) 18f else 23f
                placeholder.setTextColor(if (running) green else Color.WHITE)
                placeholder.text = when {
                    running && !rtsp -> time
                    running -> String.format(Locale.US,"%.1f Mb/s", d.optDouble("mbps",0.0))
                    rtsp -> "RTSP · $displayRate Mb/s"
                    else -> "MP4 · $displayRate Mb/s"
                }
            } else {
                placeholder.textSize = 13f
                placeholder.setTextColor(Color.LTGRAY)
                if (stale || view.drawable == null) {
                    view.setImageDrawable(null)
                    placeholder.text = if (rtsp && running) tr("等待关键帧","Waiting for keyframe") else tr("等待取景","Waiting for preview")
                }
            }
            adjust.text = resolution
            zoom.text = lensState.optDouble("zoom").takeIf { it.isFinite() }?.let { String.format(Locale.US,"%.2f×",it) } ?: "—"
            focus.text = when (val f = lensState.optString("focus","—")) { "auto" -> "AF"; else -> f }
            status.setOnClickListener {
                val details = listOf(
                    powerLabel()+"    "+heatLabel,
                    streamText(format),
                    s.optString("takeID"), recordingMeters(s),
                    if (rtsp) "RTSP" else s.optString("folder")+"   "+s.optString("segment"),
                    if (bytes >= 0 && s.has("totalBytes")) tr("录制空间（可用 / 总计）  ","Recording space (free / total)  ") +
                        String.format(Locale.US,"%.1f / %.1f GB",bytes/1e9,s.optLong("totalBytes")/1e9) else "",
                    if (running) dimensions + "   " + label + "   GOP " + format.optInt("gop") else label,
                    if (rtsp) "" else tr("帧数 / 估算缺帧","Frames / estimated lost")+"  "+d.optLong("frames")+" / "+d.optLong("gaps"),
                    if (rtsp) "" else tr("最大帧间隔","Largest frame gap")+String.format(Locale.US,"  %.2f ms",d.optDouble("maxGapMs",0.0)),
                    if (!rtsp && d.has("startAt") && d.has("firstAt")) tr("首帧与预约时间差","First frame vs target")+
                        String.format(Locale.US,"  %+.2f ms",d.optDouble("firstAt")-d.optDouble("startAt")) else "",
                    if (rtsp) "" else d.optString("sessionID"), if (rtsp) "" else s.optString("file"), error
                )
                AlertDialog.Builder(this@ConsoleActivity).setTitle(c.identity+" · "+c.ip)
                    .setNeutralButton(tr("控制台别名","Console alias")) { _,_ ->
                        val field = EditText(this@ConsoleActivity).apply {
                            isSingleLine = true
                            filters = arrayOf(android.text.InputFilter.LengthFilter(20))
                            hint = tr("如左侧球门","e.g. Left goal")
                            setText(prefs.getString("alias."+c.identity,""))
                            selectAll()
                        }
                        AlertDialog.Builder(this@ConsoleActivity).setTitle(tr("控制台别名","Console alias"))
                            .setMessage(tr("只在本控制台显示，清空可恢复相机名称。","Local to this console. Clear to show the camera name."))
                            .setView(field)
                            .setNegativeButton(android.R.string.cancel,null)
                            .setPositiveButton(android.R.string.ok) { _,_ ->
                                prefs.edit().putString("alias."+c.identity,field.text.toString().trim()).apply()
                                name.text = title()
                            }.show()
                    }
                    .setMessage(details.filter { it.isNotBlank() }.joinToString("\n")).setPositiveButton(android.R.string.ok,null).show()
            }
            val stop = active() || live()
            rec.contentDescription = when {
                rtsp && stop -> tr("停止推流","Stop stream")
                rtsp -> tr("开始推流","Start stream")
                stop -> tr("停止录制","Stop recording")
                else -> tr("开始录制","Start recording")
            }
            rec.setImageResource(if (stop) R.drawable.ic_shutter_stop else R.drawable.ic_shutter_pro)
            rec.isEnabled = !saving && (stop || ready || (rtsp && format.optBoolean("ready")))
            rec.alpha = if (rec.isEnabled) 1f else 0.38f
            enabledControls.forEach { it.isEnabled = true; it.alpha = 1f }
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
        "HTTP 403" -> tr("相机拒绝请求，请检查相机版本","Request denied. Check the camera app version.")
        "Output changed" -> tr("输出方式已改变，请重新确认","Output changed. Check camera.")
        "MP4 not ready" -> tr("请检查 MP4 录制设置","Check MP4 settings")
        "Match name unsupported" -> tr("该机位不支持比赛名称，请更新相机", "Update camera to support match names")
        "Camera ID changed" -> tr("相机已更换，请移除后重加","Camera changed · remove and re-add")
        "RTT > 100 ms", "Clock jitter" -> tr("校时误差过大","Clock jitter")
        else -> tr("未确认，请检查连接","Unconfirmed · check connection")
    }

    private fun send(tiles: List<Tile>, route: String, key: String, value: Any) {
        val match = matchName.takeIf { it.isNotEmpty() && key == "recording" && value == true }
        tiles.forEach { tile ->
            val c = tile.client
            val take = c.last.optString("takeID")
            c.action {
                try {
                    c.verify()
                    if (key == "streaming" || key == "recording") {
                        val expected = if (key == "streaming") "rtsp" else "file"
                        check(c.request("stream").optString("output") == expected) { "Output changed" }
                    }
                    val stopping = key == "recording" && value == false
                    val needsFile = c.last.optBoolean("recording")
                    val payload = JSONObject().put(key,value)
                    if (match != null) payload.put("matchName", match)
                    if (stopping && take.isNotEmpty()) payload.put("takeID",take)
                    c.request(route,payload)
                    if (key == "recording") tile.saveFailed = false
                    if (route == "camera") tile.nextLens = 0.0
                    c.nextStatus = 0.0
                    note(tile.displayName()+" · "+when {
                        key == "streaming" && value == false -> tr("正在停止推流","Stopping stream")
                        key == "streaming" -> tr("正在开始推流","Starting stream")
                        key == "recording" && value == false -> tr("正在保存","Saving")
                        key == "recording" -> tr("准备录制","Starting")
                        else -> tr("参数已发送","Setting sent")
                    })
                    if (stopping) {
                        tile.saveFailed = !c.confirmStop(needsFile,take)
                        c.nextStatus = 0.0
                        if (tile.saveFailed) note(tile.displayName()+" · "+tr("停止或保存未确认","Stop or save unconfirmed"))
                    }
                } catch (e: Exception) {
                    if (key == "recording" && value == false && e.message != "Output changed") tile.saveFailed = true
                    note(c.ip+" "+explain(e))
                }
            }
        }
    }

    private fun stop(tiles: List<Tile>) {
        if (tiles.isEmpty()) return
        AlertDialog.Builder(this).setMessage(tr("停止录制并保存？","Stop and save?")+"\n"+tiles.joinToString(" · ") { it.displayName() })
            .setPositiveButton(android.R.string.ok) { _,_ -> send(tiles,"recording","recording",false) }
            .setNegativeButton(android.R.string.cancel,null).show()
    }

    private fun checkCameras() {
        if (working || peers.isEmpty()) return
        val results = peers.values.map { it.displayName() to it.client }
        val output = Array(results.size) { "…" }
        val dialog = AlertDialog.Builder(this).setTitle(tr("拍摄预检","Preflight"))
            .setMessage(tr("检查中…","Checking…")).setPositiveButton(android.R.string.ok,null).show()
        results.forEachIndexed { n, (_, client) ->
            client.action {
                val result = try {
                    client.verify()
                    val status = client.request("preflight")
                    check(status.optString("cameraID") == client.identity)
                    preflightText(status)
                } catch (_: Exception) { tr("无法确认，请检查连接和版本","Unavailable · check connection and version") }
                runOnUiThread {
                    output[n] = result
                    if (dialog.isShowing) dialog.setMessage(results.indices.joinToString("\n\n") { results[it].first+"\n"+output[it] })
                }
            }
        }
    }

    private fun sync(record: Boolean) {
        if (working || peers.isEmpty()) return
        val match = matchName.takeIf { it.isNotEmpty() }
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
                        check(match == null || s.has("matchName")) { "Match name unsupported" }
                        val format = c.request("stream")
                        if (format.has("main")) {
                            val status = c.request("preflight")
                            check(status.optString("cameraID") == c.identity && status.optBoolean("ready")) { "MP4 not ready" }
                        }
                        check(s.optBoolean("ready") && format.optString("output") == "file") { "MP4 not ready" }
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
                            .put("offsetMs",utc-anchor+sync.offset).put("uncertaintyMs",sync.uncertainty)
                            .apply { if (match != null) put("matchName", match) })
                        runOnUiThread { peers[c.ip]?.saveFailed = false }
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

    internal fun showPresets(clients: List<ConsoleClient>) {
        if (!working && clients.isNotEmpty() && clients.all { it.online && !it.closed }) {
            CapturePresets(this, clients).show()
        } else note(tr("请先连接所有选中的机位", "Connect all selected cameras first"))
    }

    private fun parameters(tiles: List<Tile>, quick: String? = null) {
        if (tiles.isEmpty() || working || panel != null) return
        if (tiles.any { !it.client.online }) {
            note(tr("请先连接所有选中的机位", "Connect all selected cameras first"))
            return
        }
        val single = tiles.singleOrNull()
        val title = single?.displayName() ?: tr("统一参数", "Adjust all") + " · " + tiles.size
        val left = single != null && grid.indexOfChild(single.root) > 0 && expanded == null
        panel = ConsolePanel(this, tiles.map { it.client }, title, left, quick,
            ::lensLabels, ::explain) { tiles.forEach { it.nextLens = 0.0 } }
        panel?.setOnDismissListener { panel = null }
        panel?.show()
    }
}
