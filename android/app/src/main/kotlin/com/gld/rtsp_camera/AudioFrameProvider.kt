package com.gld.rtsp_camera

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class AudioFrameProvider {
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val framePool = ArrayDeque<NativeFrame>(50)
    private val filledQueue = ArrayDeque<NativeFrame>(100)
    private var queuedBytes = 0

    init {
        repeat(50) { framePool.addLast(NativeFrame(ByteArray(4096))) }
    }

    /** 12 AAC packets for live viewing, 87 for synchronized TCP. */
    @Volatile var limit = 100

    fun obtainEmptyFrame(): NativeFrame? = lock.withLock {
        framePool.removeFirstOrNull() ?: if (limit in 51..99) NativeFrame(ByteArray(4096)) else null
    }

    private fun take(): NativeFrame = filledQueue.removeFirst().also { queuedBytes -= it.length }

    // Check the producer inside the same lock as clear() during a session change.
    fun addFrame(frame: NativeFrame, producer: AtomicBoolean? = null) = lock.withLock {
        if (producer?.get() == false) return recycleFrame(frame)
        while (filledQueue.isNotEmpty() && (filledQueue.size >= limit || queuedBytes + frame.length > 64 * 1024)) {
            recycleFrame(take())
        }
        filledQueue.addLast(frame)
        queuedBytes += frame.length
        ready.signal()
    }

    fun wakeReaders() = lock.withLock { ready.signalAll() }

    fun getFrameBlocking(timeoutMs: Long): NativeFrame? = getFrameBlocking(timeoutMs) { true }

    fun getFrameBlocking(timeoutMs: Long, active: () -> Boolean): NativeFrame? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (filledQueue.isEmpty() && active()) {
            if (left <= 0) return null
            left = ready.awaitNanos(left)
        }
        if (active()) take() else null
    }

    fun recycleFrame(frame: NativeFrame) = lock.withLock {
        frame.length = 0
        if (framePool.size < 50) framePool.addLast(frame)
    }

    fun clear() = lock.withLock {
        while (filledQueue.isNotEmpty()) recycleFrame(take())
    }
}
