package com.gld.rtsp_camera

import android.util.Log
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val IDLE_BYTE_LIMIT = 4 * 1024 * 1024
private val EMPTY_BUFFER = ByteArray(0)

/**
 * Holder for a frame buffer to allow zero-allocation passing.
 */
class NativeFrame(buffer: ByteArray, var length: Int = 0, var presentationTimeUs: Long = 0) {
    var buffer: ByteArray = buffer
        private set

    /** Decodable on its own (IDR). */
    var isKeyFrame = false

    /**
     * Grows the buffer to hold [size] bytes (with headroom, so later frames rarely grow it
     * again). Large 4K / high-bitrate keyframes used to be dropped, which made the encoder
     * send keyframe after keyframe. Returns false only above [MAX_FRAME_BYTES].
     */
    fun ensureCapacity(size: Int): Boolean {
        if (size <= buffer.size) return true
        if (size > MAX_FRAME_BYTES) return false
        // Headroom must not make a reusable large IDR exceed the entire idle budget.
        // Leave space for small delta frames, and never pad a one-off oversized frame.
        val spare = minOf(size / 4, 256 * 1024, (IDLE_BYTE_LIMIT - size).coerceAtLeast(0) / 2)
        buffer = ByteArray(size + spare)
        return true
    }

    internal fun releaseBuffer() { buffer = EMPTY_BUFFER }

    companion object {
        const val MAX_FRAME_BYTES = 16 * 1024 * 1024
    }
}

/** Published as a unit, so a DESCRIBE cannot mix generations while reading the sets. */
data class CodecParameters(val sps: ByteArray? = null, val pps: ByteArray? = null, val vps: ByteArray? = null) {
    fun profileLevelId(): String? {
        val data = sps ?: return null
        val start = when {
            data.size >= 4 && data[2] == 1.toByte() -> 3
            data.size >= 4 && data[3] == 1.toByte() -> 4
            else -> 0
        }
        if (data.size < start + 4) return null
        return String.format("%02X%02X%02X", data[start + 1].toInt() and 255,
            data[start + 2].toInt() and 255, data[start + 3].toInt() and 255)
    }
}

class H264FrameProvider {
    private val tag = "H264FrameProvider"
    // Sorted by capacity, with unallocated slots at the front. Only the drain thread grows arrays.
    private val framePool = ArrayDeque<NativeFrame>()
    private var pooledBytes = 0
    private val clock = VideoTimestampMapper()
    @Volatile private var parameters = CodecParameters()

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val filled = ArrayDeque<NativeFrame>()
    private var filledBytes = 0L
    @Volatile private var queueCapacity = 5
    @Volatile private var burstCapacity = 0
    @Volatile private var consumerActive = true
    private var waitingForKeyframe = false
    /** False until the first frame of a session is queued: the wait for it is not a loss. */
    private var started = false

    /** Frames handed over since the last [resetStats]; lets a watchdog see a silent encoder. */
    @Volatile
    var totalEncodedFrames = 0L
        private set

    private var expectedFps = 0
    private var previousPts = 0L
    @Volatile var missingFrames = 0L
        private set

    fun setExpectedFps(fps: Int) = lock.withLock {
        expectedFps = fps
        previousPts = 0L
    }

    @Volatile
    var totalDroppedFrames = 0L
        private set

    fun setQueueCapacity(capacity: Int) {
        val size = capacity.coerceIn(2, 30)
        val request = lock.withLock {
            if (size == queueCapacity) return
            queueCapacity = size
            if (isPrepared) resizePoolLocked()
            enforceCapacityLocked()
        }
        request?.invoke()
    }

    private fun resizePoolLocked() {
        val target = queueCapacity + SPARE_FRAMES
        while (framePool.size > target) pooledBytes -= framePool.removeFirst().buffer.size
        repeat(target - framePool.size) { framePool.addFirst(NativeFrame(EMPTY_BUFFER)) }
    }

    /** First free buffer big enough. The common case with one allocated slot takes O(1). */
    private fun firstFitLocked(bytes: Int): Int {
        var high = framePool.lastIndex
        if (high < 0 || framePool[high].buffer.size < bytes) return framePool.size
        if (high == 0 || framePool[high - 1].buffer.size < bytes) return high
        var low = 0
        while (low < high) {
            val mid = (low + high) ushr 1
            if (framePool[mid].buffer.size < bytes) low = mid + 1 else high = mid
        }
        return low
    }

    /**
     * A synchronized TCP recording must survive short network stalls: allow up to [frames] queued
     * frames (0 = off). Nothing is held back; frames only pile up while the sender is blocked.
     */
    fun setRecoveryWindow(frames: Int) {
        val request = lock.withLock {
            if (burstCapacity == frames) return
            burstCapacity = frames.coerceIn(0, 240)
            enforceCapacityLocked()
        }
        request?.invoke()
    }

    fun updateRecoveryWindow(enabled: Boolean, fps: Int, sportsTcp: Boolean = false, slowWifi: Boolean = false) {
        val rate = fps.coerceIn(1, 120)
        // Grow only while the socket is blocked. No prebuffer or delay in the healthy path.
        setRecoveryWindow(when {
            enabled -> rate * 2
            sportsTcp && slowWifi -> rate // allow one second for the encoder to respond to backpressure
            sportsTcp -> (rate + 1) / 2
            else -> 0
        })
    }

    private fun enforceCapacityLocked(): (() -> Unit)? {
        if (filled.size <= effectiveCapacity()) return null
        return discardLocked()
    }

    fun getFilledQueueSize(): Int = lock.withLock { filled.size }
    fun getQueueCapacity(): Int = queueCapacity
    fun effectiveCapacity(): Int = maxOf(queueCapacity, burstCapacity)
    fun wantsVideo(): Boolean = consumerActive
    fun recordIdleFrame() { lock.withLock { totalEncodedFrames++ } }

    fun normalizeVideoPts(rawUs: Long): Long = clock.normalize(rawUs,
        System.nanoTime() / 1000, android.os.SystemClock.elapsedRealtimeNanos() / 1000)

    /** Called after stopping the previous producer, before starting its replacement. */
    fun resetEncoder() = lock.withLock {
        clock.reset()
        previousPts = 0L
        parameters = CodecParameters()
        lastKeyframeRequestTime = 0L
    }

    fun onFrameLost() {
        val request = lock.withLock {
            if (!consumerActive) return
            totalDroppedFrames++
            previousPts = 0L
            discardLocked()
        }
        request?.invoke()
    }

    fun resetStats() {
        lock.withLock {
            totalDroppedFrames = 0L
            previousPts = 0L
            missingFrames = 0L
            totalEncodedFrames = 0L
        }
    }

    private var isPrepared = false

    // Called when frames were lost, to request a keyframe for recovery
    @Volatile
    var keyframeRequester: (() -> Unit)? = null

    // PLAY, queue changes, memory pressure and in-flight frames share one retry interval.
    private var lastKeyframeRequestTime = 0L

    private fun keyframeRequestLocked(): (() -> Unit)? {
        val requester = keyframeRequester ?: return null
        if (!consumerActive) return null
        val now = System.nanoTime()
        if (lastKeyframeRequestTime != 0L && now - lastKeyframeRequestTime < 1_000_000_000L) return null
        lastKeyframeRequestTime = now
        return requester
    }

    fun requestKeyframe() {
        val request = lock.withLock { keyframeRequestLocked() }
        request?.invoke()
    }

    fun prepare() = lock.withLock {
        if (!isPrepared) {
            resizePoolLocked()
            isPrepared = true
        }
    }

    fun obtainEmptyFrame(minimumSize: Int = INITIAL_BYTES): NativeFrame? {
        if (minimumSize > NativeFrame.MAX_FRAME_BYTES) return null
        val frame = lock.withLock {
            if (!isPrepared) prepare()
            if (framePool.isEmpty()) return@withLock null
            val index = firstFitLocked(minimumSize)
            // Grow an empty slot (or the smallest buffer) only when no free buffer fits.
            framePool.removeAt(if (index == framePool.size) 0 else index).also { pooledBytes -= it.buffer.size }
        } ?: if (burstCapacity > 0) NativeFrame(EMPTY_BUFFER) else return null
        frame.ensureCapacity(minimumSize)
        return frame
    }

    /** Reclaim backing arrays immediately, even if nobody ever dequeues another frame. */
    fun trimPool() = lock.withLock {
        framePool.clear()
        pooledBytes = 0
        isPrepared = false
    }

    /**
     * Start or stop queueing for a client. Without one, encoded frames are recycled at once. Each
     * session starts with an empty queue and its first keyframe.
     */
    fun setConsumerActive(active: Boolean) {
        lock.withLock {
            drainLocked()
            consumerActive = active
            previousPts = 0L
            missingFrames = 0L
            waitingForKeyframe = keyframeRequester != null
            started = false
            totalDroppedFrames = 0L
            lastKeyframeRequestTime = 0L
        }
    }

    /**
     * Add a filled frame to the queue. When it overflows, everything up to the next keyframe is
     * dropped: frames that depend on a lost one would only show up as smeared video.
     */
    fun addFrame(frame: NativeFrame) {
        var request: (() -> Unit)? = null
        lock.withLock {
            totalEncodedFrames++
            if (!consumerActive) {
                recycleFrame(frame)
                return
            }
            // Keep PTS gaps separate from actual queue evictions and failed writes.
            val pts = frame.presentationTimeUs
            if (started && previousPts > 0 && pts > previousPts && expectedFps > 0) {
                val periods = (pts - previousPts) * expectedFps / 1_000_000.0
                if (periods >= 1.5) missingFrames += Math.round(periods) - 1
            }
            previousPts = pts
            val limit = maxOf(queueCapacity, burstCapacity)
            // Preserve a decodable suffix after a short TCP stall.
            // Evict whole GOPs, never keep a delta frame whose reference is gone.
            if (burstCapacity > 0 && keyframeRequester != null &&
                (filled.size >= limit || filledBytes + frame.length > BYTE_LIMIT)) {
                var bytesAfter = filledBytes
                var trim = 0
                for (candidate in filled) {
                    if (candidate.isKeyFrame && filled.size - trim < limit &&
                        bytesAfter + frame.length <= BYTE_LIMIT) break
                    bytesAfter -= candidate.length
                    trim++
                }
                if (trim < filled.size) repeat(trim) {
                    val old = filled.removeFirst()
                    filledBytes -= old.length
                    totalDroppedFrames++
                    recycleFrame(old)
                }
            }
            val full = filled.size >= limit || (filled.isNotEmpty() && filledBytes + frame.length > BYTE_LIMIT)
            val requester = keyframeRequester
            if (full && requester != null) {
                totalDroppedFrames += drainLocked()
                waitingForKeyframe = true
            } else if (full) {
                filled.removeFirstOrNull()?.let {
                    filledBytes -= it.length
                    totalDroppedFrames++
                    recycleFrame(it)
                }
            }
            if (waitingForKeyframe && !frame.isKeyFrame) {
                if (started) totalDroppedFrames++
                recycleFrame(frame)
                request = keyframeRequestLocked()
            } else {
                waitingForKeyframe = false
                started = true
                filled.addLast(frame)
                filledBytes += frame.length
                notEmpty.signal()
            }
        }
        request?.invoke()
    }

    /**
     * Get a filled frame to send. Blocks if empty.
     */
    fun wakeReaders() = lock.withLock { notEmpty.signalAll() }

    fun getFrameBlocking(timeoutMs: Long): NativeFrame? = getFrameBlocking(timeoutMs) { true }

    fun getFrameBlocking(timeoutMs: Long, active: () -> Boolean): NativeFrame? {
        lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (filled.isEmpty() && active()) {
                if (left <= 0) return null
                left = notEmpty.awaitNanos(left)
            }
            if (!active()) return null
            val frame = filled.removeFirst()
            filledBytes -= frame.length
            return frame
        }
    }

    /**
     * Return a frame to the pool for reuse. Extra frames from a recovery burst are left to the GC.
     */
    fun recycleFrame(frame: NativeFrame) {
        frame.length = 0
        frame.isKeyFrame = false
        lock.withLock {
            if (!isPrepared || framePool.size >= queueCapacity + SPARE_FRAMES) return
            val size = frame.buffer.size
            if (size in 1..IDLE_BYTE_LIMIT && size > (framePool.lastOrNull()?.buffer?.size ?: 0)) {
                // Preserve the largest reusable IDR even after smaller buffers filled the pool.
                while (pooledBytes + size > IDLE_BYTE_LIMIT) {
                    val smaller = framePool.removeLast()
                    pooledBytes -= smaller.buffer.size
                    smaller.releaseBuffer()
                    framePool.addFirst(smaller)
                }
            }
            if (size == 0 || pooledBytes + size > IDLE_BYTE_LIMIT) {
                frame.releaseBuffer()
                framePool.addFirst(frame)
            } else {
                pooledBytes += size
                framePool.add(firstFitLocked(size), frame)
            }
        }
    }

    /** Free queued frames (memory warning, encoder restart) and continue at the next keyframe. */
    fun discardPending() {
        val request = lock.withLock { discardLocked() }
        request?.invoke()
    }

    private fun discardLocked(): (() -> Unit)? {
        totalDroppedFrames += drainLocked()
        waitingForKeyframe = keyframeRequester != null
        return keyframeRequestLocked()
    }

    private fun drainLocked(): Int {
        val count = filled.size
        while (filled.isNotEmpty()) recycleFrame(filled.removeFirst())
        filledBytes = 0
        return count
    }

    fun clear() {
        lock.withLock {
            drainLocked()
            lastKeyframeRequestTime = 0L
        }
        Log.d(tag, "Provider cleared")
    }

    companion object {
        private const val SPARE_FRAMES = 10
        private const val INITIAL_BYTES = 64 * 1024
        /** Same bound as iOS. A single frame may exceed it. */
        private const val BYTE_LIMIT = 8L * 1024 * 1024
    }

    fun setSPSPPS(data: ByteArray, length: Int) {
        if (length !in 1..data.size) return
        var updated = parameters
        var i = 0
        while (i < length - 2) {
            val startCodeSize = if (i < length - 3 && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                4
            } else if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                3
            } else {
                0
            }

            if (startCodeSize > 0) {
                val start = i + startCodeSize
                if (start >= length) break
                // Find next start code (3 or 4 byte)
                var end = length
                for (j in start until length - 2) {
                    if (data[j] == 0.toByte() && data[j + 1] == 0.toByte()) {
                        if ((j < length - 3 && data[j + 2] == 0.toByte() && data[j + 3] == 1.toByte()) ||
                            data[j + 2] == 1.toByte()) {
                            end = j
                            break
                        }
                    }
                }
                val nalData = data.copyOfRange(i, end)
                val rawByte = data[start].toInt() and 0xFF
                val h264Type = rawByte and 0x1F
                val h265Type = (rawByte shr 1) and 0x3F
                when {
                    h264Type == 7 -> updated = updated.copy(sps = nalData)
                    h264Type == 8 -> updated = updated.copy(pps = nalData)
                    h265Type == 32 -> updated = updated.copy(vps = nalData)
                    h265Type == 33 -> updated = updated.copy(sps = nalData)
                    h265Type == 34 -> updated = updated.copy(pps = nalData)
                }
                i = end
            } else {
                i++
            }
        }
        parameters = updated
    }

    fun parameterSets(): CodecParameters = parameters
    fun getSPS(): ByteArray? = parameters.sps
    fun getPPS(): ByteArray? = parameters.pps
    fun getVPS(): ByteArray? = parameters.vps
    fun getProfileLevelId(): String? = parameters.profileLevelId()
}
