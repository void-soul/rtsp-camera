package com.gld.rtsp_camera

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class AudioFrameProvider {
    private val framePool = LinkedBlockingQueue<NativeFrame>()
    private val filledQueue = LinkedBlockingQueue<NativeFrame>(100)
    
    init {
        // Audio frames are small, we can pre-allocate more
        for (i in 0 until 50) {
            framePool.offer(NativeFrame(ByteArray(4096)))
        }
    }

    /**
     * Longest queue, in AAC packets of 23 ms. Kept short during a session so a viewer that fell
     * behind does not hear old audio; synchronized TCP sessions allow about two seconds.
     */
    @Volatile
    var limit = 100

    fun obtainEmptyFrame(): NativeFrame? =
        framePool.poll() ?: if (limit in 51..99) NativeFrame(ByteArray(4096)) else null
    
    fun addFrame(frame: NativeFrame) {
        while (filledQueue.size >= limit) filledQueue.poll()?.let { recycleFrame(it) }
        if (!filledQueue.offer(frame)) recycleFrame(frame)
    }

    fun getFrameBlocking(timeoutMs: Long): NativeFrame? = filledQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun recycleFrame(frame: NativeFrame) {
        frame.length = 0
        if (framePool.size < 50) framePool.offer(frame)
    }

    fun clear() {
        var frame = filledQueue.poll()
        while (frame != null) {
            recycleFrame(frame)
            frame = filledQueue.poll()
        }
    }
}
