package com.gld.rtsp_camera

import android.content.pm.ActivityInfo
import android.view.Surface
import kotlin.math.abs

internal fun transposeSize(size: String) = size.substringAfter('x') + "x" + size.substringBefore('x')

internal enum class ShootingOrientation(val key: String) {
    LANDSCAPE("landscape"), AUTO("auto"), PORTRAIT("portrait");

    companion object {
        fun parse(value: String?) = entries.firstOrNull { it.key == value }
    }
}

/** One direction for the entire output session, including periods with no RTSP viewers. */
internal class CaptureOrientation(
    initial: ShootingOrientation,
    private val save: (ShootingOrientation) -> Unit = {}
) {
    constructor(settings: SettingsManager) : this(settings.shootingOrientation, { settings.shootingOrientation = it })

    var mode = initial
        private set
    @Volatile var rotation = if (initial == ShootingOrientation.PORTRAIT) Surface.ROTATION_0 else Surface.ROTATION_90
        private set
    var locked = false
        private set
    val followsGravity get() = mode == ShootingOrientation.AUTO && !locked
    val portrait get() = rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180
    val effective get() = if (portrait) ShootingOrientation.PORTRAIT else ShootingOrientation.LANDSCAPE
    val screenOrientation get() = when (rotation) {
        Surface.ROTATION_0 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        Surface.ROTATION_180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
        Surface.ROTATION_270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }
    var onChange: (rotationChanged: Boolean) -> Unit = {}
    private var pending = -1
    private var sinceNs = 0L

    fun select(value: ShootingOrientation): Boolean {
        if (locked) return false
        if (mode == value) return true
        mode = value
        save(value)
        update(when (value) {
            ShootingOrientation.LANDSCAPE -> Surface.ROTATION_90
            ShootingOrientation.PORTRAIT -> Surface.ROTATION_0
            ShootingOrientation.AUTO -> rotation
        })
        return true
    }

    fun lock() {
        if (locked) return
        locked = true
        update(rotation)
    }

    fun unlock() {
        if (!locked) return
        locked = false
        update(rotation)
    }

    private fun update(target: Int) {
        pending = -1
        val changed = rotation != target
        rotation = target
        onChange(changed)
    }

    fun resetSample() { pending = -1 }

    // Gravity in the phone's natural (portrait) coordinates. Ignore flat mounts,
    // diagonal positions and brief movements between two stable orientations.
    fun sample(x: Float, y: Float, timestampNs: Long) {
        if (!followsGravity) return
        val target = when {
            abs(x) >= 5.5f && abs(x) > abs(y) * 1.4f ->
                if (x > 0) Surface.ROTATION_90 else Surface.ROTATION_270
            abs(y) >= 5.5f && abs(y) > abs(x) * 1.4f ->
                if (y > 0) Surface.ROTATION_0 else Surface.ROTATION_180
            else -> -1
        }
        if (target == -1 || target == rotation) {
            resetSample()
        } else if (target != pending) {
            pending = target
            sinceNs = timestampNs
        } else if (timestampNs - sinceNs >= 300_000_000L) {
            update(target)
        }
    }
}
