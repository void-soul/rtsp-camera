package com.gld.rtsp_camera

import android.content.Context
import java.util.Locale

/** Clock state while the PC controls it. Read-only: the PC does the configuring. */
object SyncBadge {
    /** One-line state such as "CAM-1A2B3C · locked ~1.2ms"; null while sync is off. */
    fun badge(context: Context, s: SyncStatus): String? {
        val state = when (s.state) {
            "manual" -> R.string.sync_state_manual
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
