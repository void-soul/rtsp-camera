package com.gld.rtsp_camera

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

/** Multi-camera sync settings. The clock settings are locked while streaming; the PC can still
 *  change the server over HTTP. */
class SyncDialog(private val activity: AppCompatActivity, private val streaming: Boolean) {
    private val handler = Handler(Looper.getMainLooper())
    private val dp = activity.resources.displayMetrics.density
    private val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), (8 * dp).toInt())
    }

    private fun label(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Color.parseColor("#88FFFFFF"))
        textSize = 12f
        container.addView(this)
    }

    private fun field(title: Int, value: String, type: Int): EditText {
        label(activity.getString(title))
        return EditText(activity).apply {
            inputType = type
            setSingleLine()
            setText(value)
            isEnabled = !streaming
            container.addView(this)
        }
    }

    private fun button(title: Int, action: () -> Unit): Button = Button(activity).apply {
        setText(title)
        setOnClickListener { action() }
        container.addView(this)
    }

    fun show() {
        val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val enabled = CheckBox(activity).apply {
            setText(R.string.sync_enable)
            isChecked = SyncService.enabled
            isEnabled = !streaming
            container.addView(this)
        }
        val id = field(R.string.sync_id, SyncService.cameraID, plain)
        val source = field(R.string.sync_source, SyncService.source, plain)
        val port = field(R.string.sync_port, SyncService.port.toString(), InputType.TYPE_CLASS_NUMBER)
        val http = CheckBox(activity).apply {
            setText(R.string.sync_http)
            isChecked = SyncService.token.isNotEmpty()
            container.addView(this)
        }
        label(activity.getString(R.string.sync_http_note))
        val copy = button(R.string.sync_copy_token) { copyToken() }
        val now = button(R.string.sync_now) { SyncService.resync() }
        val status = label("").apply { setTextColor(Color.WHITE); typeface = android.graphics.Typeface.MONOSPACE }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.sync_title)
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton(R.string.sync_apply, null)
            .setNegativeButton(R.string.sync_close, null)
            .create()

        var server = SyncService.source to SyncService.port
        val refresh = object : Runnable {
            override fun run() {
                val s = SyncService.status()
                status.text = describe(s)
                copy.visibility = if (SyncService.token.isEmpty()) View.GONE else View.VISIBLE
                now.visibility = if (SyncService.enabled) View.VISIBLE else View.GONE
                // Changed over HTTP while the dialog is open
                val current = SyncService.source to SyncService.port
                if (current != server) {
                    server = current
                    source.setText(current.first)
                    port.setText(current.second.toString())
                }
                handler.postDelayed(this, 1000)
            }
        }
        dialog.setOnShowListener {
            // Set here so that Apply leaves the dialog open: the token appears after it
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ok = if (streaming) {
                    SyncService.configure(SyncService.cameraID, SyncService.enabled, SyncService.source, SyncService.port, http.isChecked)
                } else {
                    val host = source.text.toString().trim()
                    val number = port.text.toString().toIntOrNull() ?: if (host.isEmpty()) SyncService.port else 0
                    SyncService.configure(id.text.toString().trim(), enabled.isChecked, host, number, http.isChecked)
                }
                if (ok) {
                    server = SyncService.source to SyncService.port
                    Toast.makeText(activity, R.string.sync_applied, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(activity, R.string.sync_invalid, Toast.LENGTH_LONG).show()
                }
                handler.removeCallbacks(refresh)
                refresh.run()
            }
            refresh.run()
        }
        dialog.setOnDismissListener { handler.removeCallbacks(refresh) }
        dialog.show()
    }

    private fun describe(s: SyncStatus): String {
        val lines = ArrayList<String>()
        lines.add(badge(activity, s) ?: activity.getString(R.string.sync_state_off))
        if (s.offsetMS != null) {
            lines.add(String.format(Locale.US, "Δ %+.2f ms · RTT %.2f ms · %+.1f ppm · %.1f s",
                s.offsetMS, s.rttMS ?: 0.0, s.driftPPM ?: 0.0, s.ageSeconds ?: 0.0))
        }
        if (SyncService.token.isNotEmpty()) lines.add(if (s.httpReady) "HTTP :${SyncService.HTTP_PORT}" else "HTTP …")
        s.error?.let { lines.add(it) }
        return lines.joinToString("\n")
    }

    private fun copyToken() {
        val clip = ClipData.newPlainText("token", SyncService.token)
        // Android 13+ hides sensitive clips in its clipboard preview
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
        Toast.makeText(activity, R.string.sync_token_copied, Toast.LENGTH_SHORT).show()
    }

    companion object {
        /** One-line state such as "CAM-1A2B3C · locked ~1.2ms"; null while sync is off. */
        fun badge(context: Context, s: SyncStatus): String? {
            val state = when (s.state) {
                "waiting" -> R.string.sync_state_waiting
                "locked" -> R.string.sync_state_locked
                "fair" -> R.string.sync_state_fair
                "poor" -> R.string.sync_state_poor
                "holdover" -> R.string.sync_state_holdover
                else -> return null
            }
            val metric = if (s.state == "holdover") s.ageSeconds?.let { String.format(Locale.US, " %.0fs", it) }
                else s.estimateMS?.let { String.format(Locale.US, " ~%.1fms", it) }
            return "${s.cameraID} · ${context.getString(state)}${metric ?: ""}"
        }
    }
}
