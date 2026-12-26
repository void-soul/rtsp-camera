package com.gld.rtsp_camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.AttributeSet
import android.view.Surface
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2

/** Display-only roll guide. No registration while paused, hidden or detached. */
class HorizonView(context: Context, attrs: AttributeSet) : View(context, attrs), SensorEventListener {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    val available get() = sensor != null
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = resources.displayMetrics.density * 2 }
    private var roll = Float.NaN
    private var listening = false

    fun sample(active: Boolean) {
        val enable = active && isShown && sensor != null
        if (enable == listening) return
        if (enable) listening = sensors.registerListener(this, sensor, 50_000)
        else {
            sensors.unregisterListener(this)
            listening = false
            roll = Float.NaN
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        sample(false)
        super.onDetachedFromWindow()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onSensorChanged(event: SensorEvent) {
        if (!listening) return
        val x = event.values[0]
        val y = event.values[1]
        val landscape = display?.rotation == Surface.ROTATION_90 || display?.rotation == Surface.ROTATION_270
        val raw = if (landscape) atan2(y, -x) else atan2(x, y)
        val angle = (Math.toDegrees(raw.toDouble()) + 270).toFloat() % 180f - 90f
        roll = when {
            x*x + y*y < 4 -> Float.NaN
            !roll.isFinite() || abs(angle - roll) > 30 -> angle
            else -> roll + 0.3f * (angle - roll)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!roll.isFinite()) return
        val r = width * 0.15f
        canvas.translate(width / 2f, height / 2f)
        pen.color = Color.WHITE
        canvas.drawLine(-r, 0f, -0.7f*r, 0f, pen)
        canvas.drawLine(0.7f*r, 0f, r, 0f, pen)
        pen.color = if (abs(roll) <= 0.5f) Color.GREEN else Color.YELLOW
        canvas.rotate(roll)
        canvas.drawLine(-0.65f*r, 0f, 0.65f*r, 0f, pen)
    }
}
