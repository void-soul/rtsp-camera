package com.gld.rtsp_camera

import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
        buffer = ByteArray(minOf(MAX_FRAME_BYTES, size + size / 4))
        return true
    }

    companion object {
        const val MAX_FRAME_BYTES = 16 * 1024 * 1024
    }
}

class H264FrameProvider {
    private val tag = "H264FrameProvider"
    private val framePool = LinkedBlockingQueue<NativeFrame>()

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val filled = ArrayDeque<NativeFrame>()
    private var filledBytes = 0L
    @Volatile private var queueCapacity = 5
    @Volatile private var burstCapacity = 0
    private var consumerActive = true
    private var waitingForKeyframe = false
    /** False until the first frame of a session is queued: the wait for it is not a loss. */
    private var started = false

    /** Frames handed over since the last [resetStats]; lets a watchdog see a silent encoder. */
    @Volatile
    var totalEncodedFrames = 0L
        private set

    @Volatile
    var totalDroppedFrames = 0L
        private set

    @Synchronized
    fun setQueueCapacity(capacity: Int) {
        if (capacity == queueCapacity) return
        queueCapacity = capacity
        discardPending()
        Log.d(tag, "Queue capacity updated to: $capacity")

        // Ensure pool has enough frames to avoid exhaustion
        val missing = capacity + SPARE_FRAMES - framePool.size
        if (isPrepared) for (i in 0 until missing) framePool.offer(NativeFrame(ByteArray(POOL_FRAME_BYTES)))
    }

    /**
     * A synchronized TCP recording must survive short network stalls: allow up to [frames] queued
     * frames (0 = off). Nothing is held back; frames only pile up while the sender is blocked.
     */
    fun setRecoveryWindow(frames: Int) {
        burstCapacity = frames.coerceIn(0, 240)
    }

    fun getFilledQueueSize(): Int = lock.withLock { filled.size }
    fun getQueueCapacity(): Int = queueCapacity

    fun resetStats() {
        lock.withLock {
            totalDroppedFrames = 0L
            totalEncodedFrames = 0L
        }
    }

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var vps: ByteArray? = null
    private var isPrepared = false

    // Called when frames were lost, to request a keyframe for recovery
    @Volatile
    var keyframeRequester: (() -> Unit)? = null

    // Cooldown to prevent infinite I-frame request loop during startup
    private var lastKeyframeRequestTime = 0L

    /**
     * Lazy allocation of the buffer pool.
     * This avoids allocating 20-40MB on app startup when not yet streaming.
     */
    @Synchronized
    fun prepare() {
        if (isPrepared) return
        val size = queueCapacity + SPARE_FRAMES
        Log.d(tag, "Allocating frame pool: $size frames")
        try {
            for (i in 0 until size) {
                framePool.offer(NativeFrame(ByteArray(POOL_FRAME_BYTES)))
            }
            isPrepared = true
        } catch (e: OutOfMemoryError) {
            Log.e(tag, "Failed to allocate frame pool - OOM", e)
        }
    }

    /**
     * Get an empty frame from the pool to fill. During a recovery burst extra frames start empty
     * and grow to the size they need, so the queue's byte limit also bounds their memory.
     */
    fun obtainEmptyFrame(): NativeFrame? {
        if (!isPrepared) prepare()
        return framePool.poll() ?: if (burstCapacity > 0) NativeFrame(ByteArray(0)) else null
    }

    /**
     * Start or stop queueing for a client. Without one, encoded frames are recycled at once. Each
     * session starts with an empty queue and its first keyframe.
     */
    fun setConsumerActive(active: Boolean) {
        lock.withLock {
            drainLocked()
            consumerActive = active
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
            val limit = maxOf(queueCapacity, burstCapacity)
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
                // Ask again every second in case the encoder ignored the request
                val now = System.currentTimeMillis()
                if (now - lastKeyframeRequestTime > 1000) {
                    lastKeyframeRequestTime = now
                    request = requester
                }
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
    fun getFrameBlocking(timeoutMs: Long): NativeFrame? {
        lock.withLock {
            var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (filled.isEmpty()) {
                if (left <= 0) return null
                left = notEmpty.awaitNanos(left)
            }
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
        if (framePool.size < queueCapacity + SPARE_FRAMES) framePool.offer(frame)
    }

    /** Free queued frames (memory warning, encoder restart) and continue at the next keyframe. */
    fun discardPending() {
        val request = lock.withLock {
            totalDroppedFrames += drainLocked()
            waitingForKeyframe = keyframeRequester != null
            keyframeRequester
        }
        request?.invoke()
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
        private const val POOL_FRAME_BYTES = 2 * 1024 * 1024
        /** Same bound as iOS. A single frame may exceed it. */
        private const val BYTE_LIMIT = 8L * 1024 * 1024
    }

    fun setSPSPPS(data: ByteArray, length: Int) {
        Log.d(tag, "setSPSPPS: length=$length")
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
                    h264Type == 7 -> sps = nalData
                    h264Type == 8 -> pps = nalData
                    h265Type == 32 -> vps = nalData
                    h265Type == 33 -> sps = nalData
                    h265Type == 34 -> pps = nalData
                }
                i = end
            } else {
                i++
            }
        }
    }

    fun getSPS(): ByteArray? = sps
    fun getPPS(): ByteArray? = pps
    fun getVPS(): ByteArray? = vps

    /**
     * 从 SPS 中提取 profile-level-id（3字节十六进制字符串）。
     * 格式: profile_idc(1B) + constraint_set_flags(1B) + level_idc(1B)
     */
    fun getProfileLevelId(): String? {
        val spsData = sps ?: return null
        var offset = 0
        if (spsData.size >= 4 && spsData[0] == 0.toByte() && spsData[1] == 0.toByte() &&
            spsData[2] == 0.toByte() && spsData[3] == 1.toByte()) {
            offset = 4
        } else if (spsData.size >= 3 && spsData[0] == 0.toByte() && spsData[1] == 0.toByte() &&
            spsData[2] == 1.toByte()) {
            offset = 3
        }
        if (spsData.size < offset + 4) return null
        // Skip NAL header byte at offset, read profile_idc / constraint_set_flags / level_idc
        return String.format("%02X%02X%02X",
            spsData[offset + 1].toInt() and 0xFF,
            spsData[offset + 2].toInt() and 0xFF,
            spsData[offset + 3].toInt() and 0xFF)
    }
}
