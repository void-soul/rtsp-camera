package com.gld.rtsp_camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

internal data class VideoSize(val width: Int, val height: Int) {
    fun rotated(degrees: Int) = if (degrees % 180 == 0) this else VideoSize(height, width)

    fun oriented(portrait: Boolean) =
        if ((width < height) == portrait) this else VideoSize(height, width)

    /** CameraX may substitute a different aspect for the optional YUV output. */
    fun cropTo(target: VideoSize): VideoSize = VideoSize(
        minOf(width, height * target.width / target.height) and -2,
        minOf(height, width * target.height / target.width) and -2
    )

    /** Limit the long edge in either orientation. Both dimensions must be even for YUV 4:2:0. */
    fun scaled(limit: Int): VideoSize {
        val edge = maxOf(width, height)
        val size = minOf(edge, limit)
        return VideoSize((width * size / edge) and -2, (height * size / edge) and -2)
    }
}

/**
 * A camera SurfaceTexture normally includes the sensor's quarter-turn into the
 * phone's natural portrait orientation. In that case only undo the target display
 * rotation. For raw buffers, use CameraX's full sensor-to-target rotation.
 * Compose in normalized UVs so producer crop, vertical flip and mirror survive.
 */
internal fun alignCameraTexture(matrix: FloatArray, targetRotation: Int, sensorDegrees: Int) {
    val degrees = if (abs(matrix[0]) < abs(matrix[1])) (360 - targetRotation * 90) % 360 else sensorDegrees
    if (degrees == 0) return
    // Column-major M * rotation about (0.5, 0.5). Only the UV rows are sampled.
    for (row in 0..1) {
        val x = matrix[row]
        val y = matrix[4 + row]
        when (degrees) {
            90 -> {
                matrix[row] = y
                matrix[4 + row] = -x
                matrix[12 + row] += x
            }
            180 -> {
                matrix[row] = -x
                matrix[4 + row] = -y
                matrix[12 + row] += x + y
            }
            270 -> {
                matrix[row] = -y
                matrix[4 + row] = x
                matrix[12 + row] += y
            }
        }
    }
}

/**
 * One SDR camera input, two independently timed codec outputs. CameraX never needs to
 * reconfigure the capture session when a preview client arrives or leaves. All EGL
 * resources live on one thread. SurfaceTexture coalesces frames under backpressure.
 */
internal class VideoRelay(
    val primary: Surface, private val inputSize: VideoSize, private val outputSize: VideoSize,
    private val needsMainInput: () -> Boolean, private val onError: () -> Unit
) {
    private val thread = HandlerThread("CameraRelay", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val worker = Handler(thread.looper)
    private val display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
    private var context = EGL_NO_CONTEXT
    private lateinit var config: EGLConfig
    private var output = EGL_NO_SURFACE
    private var small = EGL_NO_SURFACE
    private var input: Surface? = null
    private var texture: SurfaceTexture? = null
    private var program = 0
    private var transform = 0
    private var targetRotation = Surface.ROTATION_0
    private var sensorDegrees = 0
    private val matrix = FloatArray(16)
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f,-1f, 1f,-1f, -1f,1f, 1f,1f)).rewind() }
    private var nextPreview = 0L
    private var secondary: Output? = null
    @Volatile private var closed = false
    private var failed = false

    class Output(val surface: Surface, val width: Int, val height: Int, val onError: () -> Unit)

    fun attach(rotation: Int, sensorRotation: Int, ready: (Surface?) -> Unit) {
        worker.post {
            try {
                targetRotation = rotation
                sensorDegrees = sensorRotation
                if (input == null && !closed && !failed) create()
            } catch (e: Exception) {
                Log.e("VideoRelay", "Cannot initialize video outputs", e)
                failed = true
            }
            ready(if (closed || failed) null else input)
        }
    }

    private fun create() {
        check(eglInitialize(display, null, 0, null, 0))
        val attrs = intArrayOf(EGL_RED_SIZE,8, EGL_GREEN_SIZE,8, EGL_BLUE_SIZE,8,
            EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT, EGL_SURFACE_TYPE,EGL_WINDOW_BIT,
            0x3142,1, EGL_NONE) // EGL_RECORDABLE_ANDROID
        val configs = arrayOfNulls<EGLConfig>(1)
        check(eglChooseConfig(display, attrs, 0, configs, 0, 1, IntArray(1), 0))
        config = checkNotNull(configs[0])
        context = eglCreateContext(display, config, EGL_NO_CONTEXT,
            intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE), 0)
        check(context != EGL_NO_CONTEXT)
        output = window(primary)
        current(output)
        program = glCreateProgram()
        shader(GL_VERTEX_SHADER, """
            attribute vec2 p;
            varying vec2 uv;
            uniform mat4 tex;
            void main() {
                gl_Position = vec4(p,0.,1.);
                uv = (tex * vec4((p+1.)*.5,0.,1.)).xy;
            }
        """)
        shader(GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 uv;
            uniform samplerExternalOES image;
            void main() { gl_FragColor = texture2D(image,uv); }
        """)
        glLinkProgram(program)
        val status = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { glGetProgramInfoLog(program) }
        glUseProgram(program)
        transform = glGetUniformLocation(program, "tex")
        val pos = glGetAttribLocation(program, "p")
        glEnableVertexAttribArray(pos)
        glVertexAttribPointer(pos, 2, GL_FLOAT, false, 0, quad)
        val names = IntArray(1)
        glGenTextures(1, names, 0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, names[0])
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        val source = SurfaceTexture(names[0])
        texture = source
        source.setDefaultBufferSize(inputSize.width, inputSize.height)
        input = Surface(source)
        source.setOnFrameAvailableListener({ frame ->
            if (!closed && !failed) try {
                render(frame)
            } catch (e: Exception) {
                Log.e("VideoRelay", "Primary output stopped", e)
                failed = true
                onError()
            }
        },worker)
    }

    private fun shader(kind: Int, src: String) {
        val shader = glCreateShader(kind)
        glShaderSource(shader, src.trimIndent())
        glCompileShader(shader)
        val status = IntArray(1)
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) { glGetShaderInfoLog(shader) }
        glAttachShader(program, shader)
        glDeleteShader(shader)
    }

    private fun window(surface: Surface) =
        eglCreateWindowSurface(display, config, surface, intArrayOf(EGL_NONE), 0).also {
            check(it != EGL_NO_SURFACE)
        }

    private fun current(target: EGLSurface) {
        check(eglMakeCurrent(display, target, target, context))
    }

    private fun draw(target: EGLSurface, w: Int, h: Int, timestamp: Long) {
        glViewport(0, 0, w, h)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        check(EGLExt.eglPresentationTimeANDROID(display, target, timestamp))
        check(eglSwapBuffers(display, target))
    }

    private fun render(frame: SurfaceTexture) {
        frame.updateTexImage()
        val time = frame.timestamp
        val main = needsMainInput()
        val sub = secondary?.takeIf { time + 2_000_000L >= nextPreview }
        if (!main && sub == null) return
        frame.getTransformMatrix(matrix)
        alignCameraTexture(matrix, targetRotation, sensorDegrees)
        glUniformMatrix4fv(transform, 1, false, matrix, 0)
        // After warmup only a main PLAY or a recording needs a full-size encode.
        // Removing the preview must not restart it during the rebind grace period.
        if (main) draw(output, outputSize.width, outputSize.height, time)
        if (sub == null) return
        nextPreview = time + 1_000_000_000L / 15
        try {
            if (small == EGL_NO_SURFACE) small = window(sub.surface)
            current(small)
            draw(small, sub.width, sub.height, time)
        } catch (e: Exception) {
            Log.w("VideoRelay", "Preview output stopped", e)
            secondary = null
            sub.onError()
        } finally {
            current(output)
        }
    }

    fun setPreview(value: Output?) {
        worker.post {
            if (small != EGL_NO_SURFACE) eglDestroySurface(display, small)
            small = EGL_NO_SURFACE
            secondary = value
            nextPreview = 0
        }
    }

    fun close() {
        closed = true
        worker.post {
            texture?.setOnFrameAvailableListener(null)
            input?.release()
            texture?.release()
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
            if (small != EGL_NO_SURFACE) eglDestroySurface(display, small)
            if (output != EGL_NO_SURFACE) eglDestroySurface(display, output)
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
            eglReleaseThread()
            eglTerminate(display)
            thread.quitSafely()
        }
    }
}
