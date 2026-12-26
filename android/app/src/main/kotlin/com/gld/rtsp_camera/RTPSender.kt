package com.gld.rtsp_camera

import android.os.Process
import android.util.Log
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

class RTPSender(
    clientAddress: InetAddress,
    clientPort: Int,
    private val frameProvider: H264FrameProvider,
    preCreatedSocket: DatagramSocket? = null,
    tcpOutputStream: OutputStream? = null,
    tcpChannel: Int = 0,
    rtcpSocket: DatagramSocket? = null,
    videoCodec: String = "h264",
    streamStartPtsUs: AtomicLong? = null,
    /** Shared by the audio and video of one PLAY so receivers can tell they belong together. */
    cname: String = "rtsp-camera",
    /** Put the capture time of each frame in its first RTP packet (multi-camera sync). */
    private val captureTime: Boolean = false
) {
    private val tag = "RTPSender"

    private val transport = RtpTransport(tag, clientAddress, clientPort, preCreatedSocket,
        tcpOutputStream, tcpChannel, rtcpSocket, streamStartPtsUs ?: AtomicLong(-1), audio = false)

    var onTransportError: (() -> Unit)?
        get() = transport.onTransportError
        set(value) { transport.onTransportError = value }
    val failedFrames: Long get() = transport.failedFrames
    private val isH265 = videoCodec == "h265"
    private val isUdp = tcpOutputStream == null

    @Volatile
    var totalSentFrames = 0L
        private set

    @Volatile private var lastSuccessNs = 0L
    @Volatile private var lastWriteNs = 0L
    private val stale: Boolean get() = System.nanoTime() - lastSuccessNs > 2_000_000_000L

    @Volatile
    var currentFps = 0.0
        get() = if (stale) 0.0 else field
        private set

    /** RTP bits per second submitted to the socket, headers included. */
    @Volatile
    var currentBitrateBps = 0L
        get() = if (System.nanoTime() - lastWriteNs > 2_000_000_000L) 0L else field
        private set

    /** Capture to socket write in ms, smoothed; negative until known. */
    @Volatile
    var latencyMs = -1.0
        get() = if (stale) -1.0 else field
        private set

    private var windowBytes = 0L
    private var fpsLastTime = 0L
    private var fpsFrameCount = 0

    // RTP state
    private var sequenceNumber = java.util.Random().nextInt(65536)
    private var timestamp = 0L
    private var ssrc = java.util.Random().nextInt().toLong() and 0xFFFFFFFFL

    private val clockRate = 90000
    @Volatile private var frameIntervalTicks = 3000
    private val maxPacketSize = 1400

    private val reports = SenderReports(ssrc, clockRate, cname)
    // Carry accepted UDP fragments across a failed frame until the next sender report update.
    private var pendingPackets = 0
    private var pendingOctets = 0
    private var frameBytes = 0
    /** Capture time for the next packet's header extension; null after a frame's first packet. */
    private var pendingStamp: Long? = null

    // Track whether we've sent codec config (SPS/PPS or VPS/SPS/PPS) for this session
    @Volatile private var sentCodecConfig = false

    // H.265-specific helpers
    private fun getNalType(data: ByteArray, offset: Int): Int {
        val b = data[offset].toInt() and 0xFF
        return if (isH265) (b shr 1) and 0x3F else b and 0x1F
    }
    private fun isIdr(nalType: Int): Boolean =
        if (isH265) nalType in 19..21 else nalType == 5

    private val rtpBuffer = ByteArray(1500)

    fun setFramerate(fps: Int) {
        frameIntervalTicks = if (fps > 0) clockRate / fps else 3000
    }

    fun resetSPSPPS() {
        sentCodecConfig = false
    }

    fun setPacketLossCallback(cb: (Int) -> Unit) {
        transport.onPacketLoss = cb
    }

    var onClientActivity: (() -> Unit)?
        get() = transport.onClientActivity
        set(value) { transport.onClientActivity = value }

    fun start() = transport.run(
        { active -> frameProvider.getFrameBlocking(1000, active) },
        frameProvider::recycleFrame, ::sendH264Frame
    )

    fun stop() {
        transport.stop()
        frameProvider.wakeReaders()
    }

    private var diagFrameCount = 0

    private fun recordDelivery(complete: Boolean) {
        lastWriteNs = System.nanoTime()
        val nowMs = lastWriteNs / 1_000_000
        windowBytes += frameBytes
        if (fpsLastTime == 0L) {
            fpsLastTime = nowMs
        }
        if (complete) {
            lastSuccessNs = lastWriteNs
            fpsFrameCount++
        }
        if (nowMs - fpsLastTime >= 1000) {
            currentFps = fpsFrameCount * 1000.0 / (nowMs - fpsLastTime)
            currentBitrateBps = windowBytes * 8000 / (nowMs - fpsLastTime)
            windowBytes = 0
            fpsFrameCount = 0
            fpsLastTime = nowMs
        }
        if (complete) totalSentFrames++
    }

    private fun sendH264Frame(frame: NativeFrame) {
        // Use capture-based timestamp for sync with player clock
        if (frame.presentationTimeUs > 0) {
            val relativePtsUs = transport.relativePts(frame.presentationTimeUs)
            timestamp = (relativePtsUs * 90000 / 1000000) and 0xFFFFFFFFL
        }

        val captured = SyncClock.monotonicCaptureTime(frame.presentationTimeUs)
        pendingStamp = if (captureTime && captured != null) SyncClock.stamp(captured) else null
        frameBytes = 0

        try {
            packetize(frame.buffer, frame.length)
        } catch (e: Exception) {
            if (isUdp) {
                // sendPacket counts only datagrams accepted by the socket, even on a partial IDR.
                if (frameBytes > 0) recordDelivery(complete = false)
            } else {
                // TCP packets are staged in memory until flush. Discard a failed batch.
                pendingPackets = 0
                pendingOctets = 0
            }
            throw e
        }

        val report = reports.record(pendingPackets, pendingOctets, timestamp, captured, SyncClock.now(), SyncClock::stamp)
        pendingPackets = 0
        pendingOctets = 0
        if (report != null) transport.sendReport(report)
        transport.flush()
        recordDelivery(complete = true)
        if (captured != null) {
            val ms = ((SyncClock.now() - captured) * 1000).coerceAtLeast(0.0)
            latencyMs = if (latencyMs < 0) ms else latencyMs + (ms - latencyMs) * 0.1
        }

        if (frame.presentationTimeUs <= 0) {
            timestamp = (timestamp + frameIntervalTicks) and 0xFFFFFFFFL
        }
    }

    private fun packetize(data: ByteArray, length: Int) {
        var packetCount = 0
        var nalCount = 0
        var i = 0
        while (i < length - 3) {
            var startCodeSize = 0
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    startCodeSize = 3
                } else if (i + 3 < length && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    startCodeSize = 4
                }
            }

            if (startCodeSize > 0) {
                val start = i + startCodeSize
                val end = findNextStartCode(data, start, length)
                val nalSize = end - start

                if (nalSize > 0) {
                    val nalType = getNalType(data, start)
                    // NAL type diagnostic (first 10 frames)
                    if (nalCount == 0 && diagFrameCount < 10) {
                        Log.d(tag, "Frame #${diagFrameCount+1} NAL[0]: type=$nalType, isIDR=${isIdr(nalType)}")
                    }
                    if (isIdr(nalType) && !sentCodecConfig) {
                        // Send VPS/SPS/PPS only once per session to initialize the decoder
                        sentCodecConfig = if (isH265) sendVpsSpsPps() else sendStapA()
                    }
                    val isLastNALU = end == length
                    if (nalSize <= maxPacketSize) {
                        sendSingleNALUPacket(data, start, nalSize, isLastNALU)
                        packetCount++
                    } else {
                        packetCount += sendFUAPackets(data, start, nalSize, isLastNALU)
                    }
                    nalCount++
                }
                i = end
            } else {
                i++
            }
        }

        check(nalCount > 0) { "No Annex B NAL units in video frame" }
        diagFrameCount++
        if (diagFrameCount <= 5 || diagFrameCount % 300 == 0) {
            Log.d(tag, "packetize #$diagFrameCount: nals=$nalCount, pkts=$packetCount, len=$length, ts=$timestamp")
        }
    }

    /** Fast NAL start code scanner: finds 00 00 01 or 00 00 00 01. */
    private fun findNextStartCode(data: ByteArray, start: Int, length: Int): Int {
        var i = start
        val limit = length - 3
        while (i < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) return i
                if (i + 3 < length && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) return i
                i += 2 // skip past the second 00
            } else {
                i++
            }
        }
        return length
    }

    private fun sendSingleNALUPacket(source: ByteArray, offset: Int, size: Int, marker: Boolean) {
        val h = writeRTPHeader(rtpBuffer, marker)
        System.arraycopy(source, offset, rtpBuffer, h, size)
        sendPacket(rtpBuffer, h, size)
    }

    private fun sendFUAPackets(source: ByteArray, offset: Int, size: Int, marker: Boolean): Int {
        val nalType = getNalType(source, offset)
        val nalHeaderSize = if (isH265) 2 else 1

        // H.264 FU-A: indicator(1) + header(1) = 2 bytes overhead
        // H.265 FU:   PayloadHdr(2) + header(1) = 3 bytes overhead
        val fuOverhead = if (isH265) 3 else 2

        // H.264: FU-A indicator = (nalRefIdc<<5)|28, FU header = S|E|R|type
        // H.265: PayloadHdr byte1 = F+Type49+LayerId_MSB, byte2 = LayerId_LSB+TID; FU header = S|E|FuType
        val fuIndicator: Int
        val fuPayloadHdrByte2: Int  // H.265 only: second byte of PayloadHdr (LayerId_LSB + TID)
        val fuHeaderStart: Int
        val fuHeaderMid: Int
        val fuHeaderEnd: Int
        if (isH265) {
            val origByte1 = source[offset].toInt() and 0xFF
            val origByte2 = source[offset + 1].toInt() and 0xFF
            fuIndicator = (origByte1 and 0x81) or 0x62 // preserve F+LayerId_MSB, set type=49
            fuPayloadHdrByte2 = origByte2               // preserve LayerId_LSB + TID
            fuHeaderStart = 0x80 or nalType
            fuHeaderMid = nalType
            fuHeaderEnd = 0x40 or nalType
        } else {
            val nalRefIdc = (source[offset].toInt() and 0x60) shr 5
            fuIndicator = (nalRefIdc shl 5) or 0x1C
            fuPayloadHdrByte2 = 0 // unused for H.264
            fuHeaderStart = 0x80 or nalType
            fuHeaderMid = nalType
            fuHeaderEnd = 0x40 or nalType
        }

        var currentOffset = offset + nalHeaderSize
        val endOffset = offset + size

        var firstPacket = true
        var count = 0
        while (currentOffset < endOffset) {
            val remaining = endOffset - currentOffset
            val chunkSize = minOf(maxPacketSize - fuOverhead, remaining)
            val lastPacket = (currentOffset + chunkSize) >= endOffset

            val h = writeRTPHeader(rtpBuffer, lastPacket && marker)

            if (isH265) {
                // H.265 FU: PayloadHdr(2) + FU header(1) + payload
                rtpBuffer[h] = fuIndicator.toByte()
                rtpBuffer[h + 1] = fuPayloadHdrByte2.toByte()
                rtpBuffer[h + 2] = when {
                    firstPacket -> fuHeaderStart.toByte()
                    lastPacket -> fuHeaderEnd.toByte()
                    else -> fuHeaderMid.toByte()
                }
                System.arraycopy(source, currentOffset, rtpBuffer, h + 3, chunkSize)
            } else {
                // H.264 FU-A: indicator(1) + FU header(1) + payload
                rtpBuffer[h] = fuIndicator.toByte()
                rtpBuffer[h + 1] = when {
                    firstPacket -> fuHeaderStart.toByte()
                    lastPacket -> fuHeaderEnd.toByte()
                    else -> fuHeaderMid.toByte()
                }
                System.arraycopy(source, currentOffset, rtpBuffer, h + 2, chunkSize)
            }

            sendPacket(rtpBuffer, h, fuOverhead + chunkSize)

            currentOffset += chunkSize
            firstPacket = false
            count++
        }
        return count
    }

    private fun sendStapA(): Boolean {
        val config = frameProvider.parameterSets()
        val sps = config.sps ?: return false
        val pps = config.pps ?: return false

        val spsData = extractNAL(sps)
        val ppsData = extractNAL(pps)

        val totalNalSize = 2 + spsData.size + 2 + ppsData.size
        if (MAX_HEADER + 1 + totalNalSize > rtpBuffer.size) {
            Log.w(tag, "SPS/PPS too large for STAP-A: $totalNalSize")
            return false
        }

        val h = writeRTPHeader(rtpBuffer, false)
        rtpBuffer[h] = 0x78.toByte() // STAP-A: NRI=3(0x60) | type=24(0x18)
        var pos = h + 1
        rtpBuffer[pos++] = (spsData.size shr 8).toByte()
        rtpBuffer[pos++] = (spsData.size and 0xFF).toByte()
        System.arraycopy(spsData, 0, rtpBuffer, pos, spsData.size)
        pos += spsData.size
        rtpBuffer[pos++] = (ppsData.size shr 8).toByte()
        rtpBuffer[pos++] = (ppsData.size and 0xFF).toByte()
        System.arraycopy(ppsData, 0, rtpBuffer, pos, ppsData.size)
        pos += ppsData.size

        sendPacket(rtpBuffer, h, pos - h)
        Log.d(tag, "Sent STAP-A: SPS=${spsData.size}, PPS=${ppsData.size}")
        return true
    }

    /** H.265 Aggregation Packet: VPS + SPS + PPS with 2-byte NAL size prefixes. */
    private fun sendVpsSpsPps(): Boolean {
        val config = frameProvider.parameterSets()
        val vps = config.vps ?: return false
        val sps = config.sps ?: return false
        val pps = config.pps ?: return false

        val vpsData = extractNAL(vps)
        val spsData = extractNAL(sps)
        val ppsData = extractNAL(pps)

        val totalSize = 2 + vpsData.size + 2 + spsData.size + 2 + ppsData.size
        if (MAX_HEADER + 2 + totalSize > rtpBuffer.size) {
            Log.w(tag, "VPS/SPS/PPS too large: $totalSize")
            return false
        }

        val h = writeRTPHeader(rtpBuffer, false)
        // AP payload header (2 bytes): type 48 << 1 = 0x60, layer_id=0, tid+1=1
        rtpBuffer[h] = 0x60.toByte()
        rtpBuffer[h + 1] = 0x01.toByte()
        var pos = h + 2
        // VPS
        rtpBuffer[pos++] = (vpsData.size shr 8).toByte()
        rtpBuffer[pos++] = (vpsData.size and 0xFF).toByte()
        System.arraycopy(vpsData, 0, rtpBuffer, pos, vpsData.size)
        pos += vpsData.size
        // SPS
        rtpBuffer[pos++] = (spsData.size shr 8).toByte()
        rtpBuffer[pos++] = (spsData.size and 0xFF).toByte()
        System.arraycopy(spsData, 0, rtpBuffer, pos, spsData.size)
        pos += spsData.size
        // PPS
        rtpBuffer[pos++] = (ppsData.size shr 8).toByte()
        rtpBuffer[pos++] = (ppsData.size and 0xFF).toByte()
        System.arraycopy(ppsData, 0, rtpBuffer, pos, ppsData.size)
        pos += ppsData.size

        sendPacket(rtpBuffer, h, pos - h)
        Log.d(tag, "Sent H.265 AP: VPS=${vpsData.size}, SPS=${spsData.size}, PPS=${ppsData.size}")
        return true
    }

    private fun extractNAL(data: ByteArray): ByteArray {
        if (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 0.toByte() && data[3] == 1.toByte()) {
            return data.copyOfRange(4, data.size)
        } else if (data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
            data[2] == 1.toByte()) {
            return data.copyOfRange(3, data.size)
        }
        return data
    }

    /** Writes the RTP header, with the capture time on a frame's first packet. Returns its size. */
    private fun writeRTPHeader(packet: ByteArray, marker: Boolean): Int {
        val stamp = pendingStamp
        pendingStamp = null
        packet[0] = (if (stamp != null) 0x90 else 0x80).toByte() // V=2, X if there is an extension
        val payloadType = 96
        packet[1] = ((if (marker) 0x80 else 0x00) or (payloadType and 0x7F)).toByte()

        packet[2] = ((sequenceNumber shr 8) and 0xFF).toByte()
        packet[3] = (sequenceNumber and 0xFF).toByte()
        sequenceNumber = (sequenceNumber + 1) and 0xFFFF

        packet[4] = ((timestamp shr 24) and 0xFF).toByte()
        packet[5] = ((timestamp shr 16) and 0xFF).toByte()
        packet[6] = ((timestamp shr 8) and 0xFF).toByte()
        packet[7] = (timestamp and 0xFF).toByte()

        packet[8] = ((ssrc shr 24) and 0xFF).toByte()
        packet[9] = ((ssrc shr 16) and 0xFF).toByte()
        packet[10] = ((ssrc shr 8) and 0xFF).toByte()
        packet[11] = (ssrc and 0xFF).toByte()
        if (stamp == null) return 12
        NetworkTime.writeExtension(packet, 12, stamp)
        return MAX_HEADER
    }

    private fun sendPacket(data: ByteArray, header: Int, payload: Int) {
        val length = header + payload
        transport.sendPacket(data, length)
        pendingPackets++
        pendingOctets += payload
        frameBytes += length
    }

    private companion object {
        /** RTP header plus the capture-time extension. Still fits a 1500-byte MTU with a full payload. */
        const val MAX_HEADER = 12 + NetworkTime.EXTENSION_BYTES
    }
}

/**
 * A one-shot writer for a single track of a single PLAY. Audio and video have independent
 * RTP state, but share their PTS origin and serialize TCP writes on the RTSP output stream.
 * The lifecycle lock is never held across a queue wait, network write or session callback.
 */
internal class RtpTransport(
    private val tag: String,
    private val clientAddress: InetAddress,
    private val port: Int,
    private val preCreatedSocket: DatagramSocket?,
    private val tcp: OutputStream?,
    private val channel: Int,
    private val rtcpSocket: DatagramSocket?,
    private val origin: AtomicLong,
    private val audio: Boolean
) {
    private enum class State { NEW, ACTIVE, STOPPED }
    @Volatile private var state = State.NEW
    @Volatile var failedFrames = 0L
        private set
    @Volatile var onTransportError: (() -> Unit)? = null
    @Volatile var onClientActivity: (() -> Unit)? = null
    @Volatile var onPacketLoss: ((Int) -> Unit)? = null

    private var socket: DatagramSocket? = null
    private var rtcp: RTCPSender? = null
    private var packet: DatagramPacket? = null
    private val batch = if (tcp == null) null else ByteArray(if (audio) 8192 else 65536)
    private var used = 0
    private var lastActivityNs = 0L

    @Synchronized
    private fun begin(): Boolean {
        if (state != State.NEW) return false
        state = State.ACTIVE
        if (tcp == null) {
            val udp = preCreatedSocket ?: DatagramSocket()
            socket = udp
            try {
                udp.sendBufferSize = if (audio) 256 * 1024 else 512 * 1024
                udp.trafficClass = 0x10
            } catch (e: Exception) {
                Log.w(tag, "Socket tuning failed: ${e.message}")
            }
            val reports = RTCPSender(clientAddress, port + 1, rtcpSocket)
            rtcp = reports
            reports.onPacketLoss = { loss ->
                if (state == State.ACTIVE) {
                    onClientActivity?.invoke()
                    onPacketLoss?.invoke(loss)
                }
            }
            reports.start()
        }
        return true
    }

    /** Wake the provider after this transitions to STOPPED, including a stop before start. */
    @Synchronized
    fun stop(): Boolean {
        if (state == State.STOPPED) return false
        state = State.STOPPED
        rtcp?.stop()
        (socket ?: preCreatedSocket)?.close()
        if (rtcp == null) rtcpSocket?.close()
        return true
    }

    @Synchronized
    fun relativePts(ptsUs: Long): Long {
        ensureActive()
        if (origin.get() == -1L) origin.compareAndSet(-1L, ptsUs)
        return ptsUs - origin.get()
    }

    fun run(
        read: (() -> Boolean) -> NativeFrame?,
        recycle: (NativeFrame) -> Unit,
        send: (NativeFrame) -> Unit
    ) {
        try {
            if (!begin()) return
        } catch (e: Exception) {
            Log.e(tag, "Cannot start RTP transport", e)
            if (stop()) onTransportError?.invoke()
            return
        }

        var failureSinceNs: Long? = null
        val active = { state == State.ACTIVE }
        try {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (e: SecurityException) {
                Log.w(tag, "Using default sender priority: ${e.message}")
            }
            while (active()) {
                val frame = read(active) ?: continue
                try {
                    if (!active()) break
                    send(frame)
                    failureSinceNs = null
                } catch (e: Exception) {
                    if (!active()) break
                    used = 0
                    failedFrames++
                    val now = System.nanoTime()
                    // Log at most once per outage. A failed TCP write invalidates the byte
                    // stream immediately. Give a UDP link two seconds to recover.
                    if (failureSinceNs == null) {
                        failureSinceNs = now
                        Log.w(tag, "RTP frame failed: ${e.message}")
                    }
                    if ((tcp != null && e is java.io.IOException) || now - failureSinceNs >= 2_000_000_000L) break
                } finally {
                    recycle(frame)
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.e(tag, "RTP worker failed", e)
        } finally {
            // A planned stop already owns teardown. Only an unexpected exit should
            // disconnect the matching RTSP client.
            if (stop()) onTransportError?.invoke()
        }
    }

    private fun ensureActive() {
        if (state != State.ACTIVE) throw java.io.InterruptedIOException("sender stopped")
    }

    fun sendPacket(data: ByteArray, length: Int) {
        ensureActive()
        if (tcp != null) {
            enqueue(data, length, channel)
        } else {
            val p = packet ?: DatagramPacket(data, length, clientAddress, port).also { packet = it }
            p.setData(data, 0, length)
            checkNotNull(socket).send(p)
        }
    }

    fun sendReport(data: ByteArray) {
        if (tcp != null) enqueue(data, data.size, channel + 1) else rtcp?.send(data)
    }

    private fun enqueue(data: ByteArray, length: Int, ch: Int) {
        val buffer = checkNotNull(batch)
        if (used + length + 4 > buffer.size) flush()
        buffer[used++] = 0x24
        buffer[used++] = ch.toByte()
        buffer[used++] = (length shr 8).toByte()
        buffer[used++] = length.toByte()
        System.arraycopy(data, 0, buffer, used, length)
        used += length
    }

    fun flush() {
        val output = tcp ?: return
        if (used == 0) return
        synchronized(output) {
            ensureActive()
            output.write(checkNotNull(batch), 0, used)
            output.flush()
        }
        used = 0
        val now = System.nanoTime()
        if (lastActivityNs == 0L || now - lastActivityNs >= 1_000_000_000L) {
            lastActivityNs = now
            onClientActivity?.invoke()
        }
    }
}
