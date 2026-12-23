package com.gld.rtsp_camera

import android.os.Process
import android.util.Log
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

class RTPSender(
    private val clientAddress: InetAddress,
    private val clientPort: Int,
    private val frameProvider: H264FrameProvider,
    private val preCreatedSocket: DatagramSocket? = null,
    private val tcpOutputStream: OutputStream? = null,
    private val tcpChannel: Int = 0,
    private val rtcpSocket: DatagramSocket? = null,
    private val videoCodec: String = "h264",
    private val streamStartPtsUs: java.util.concurrent.atomic.AtomicLong? = null,
    /** Shared by the audio and video of one PLAY so receivers can tell they belong together. */
    cname: String = "rtsp-camera",
    /** Put the capture time of each frame in its first RTP packet (multi-camera sync). */
    private val captureTime: Boolean = false
) {
    private val tag = "RTPSender"
    private val running = AtomicBoolean(false)
    private val isTcp = tcpOutputStream != null
    private val isH265 = videoCodec == "h265"
    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    var totalSentFrames = 0L
        private set

    @Volatile
    var currentFps = 0.0
        private set

    /** RTP bytes per second put on the wire, headers included. */
    @Volatile
    var currentBitrateBps = 0L
        private set

    /** Capture to socket write in ms, smoothed; negative until known. */
    @Volatile
    var latencyMs = -1.0
        private set

    private var windowBytes = 0L
    private var fpsLastTime = 0L
    private var fpsFrameCount = 0

    // RTP state
    private var sequenceNumber = java.util.Random().nextInt(65536)
    private var timestamp = 0L
    private var ssrc = java.util.Random().nextInt().toLong() and 0xFFFFFFFFL

    private val clockRate = 90000
    private var frameIntervalTicks = 3000
    private val maxPacketSize = 1400

    // UDP only: sends our reports and receives the client's
    private var rtcpSender: RTCPSender? = null
    private val reports = SenderReports(ssrc, clockRate, cname)
    private var framePackets = 0
    private var frameOctets = 0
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

    // Reuse buffer and packet for outgoing UDP to reduce GC
    private val rtpBuffer = ByteArray(1500)
    private var rtpPacket: DatagramPacket? = null
    // TCP interleaved: larger staging buffer for batched writes
    private val tcpBatchBuffer = ByteArray(65536)
    private var tcpBatchLen = 0
    private var tcpTotalBytes = 0L
    private var tcpLastLogTime = 0L

    fun setFramerate(fps: Int) {
        frameIntervalTicks = if (fps > 0) clockRate / fps else 3000
    }

    fun resetSPSPPS() {
        sentCodecConfig = false
    }

    @Volatile
    private var packetLossCallback: ((Int) -> Unit)? = null

    /** May be called before start(): the RTCP listener reads it when each report arrives. */
    fun setPacketLossCallback(cb: (Int) -> Unit) {
        packetLossCallback = cb
    }

    /** Called (throttled to 1/s) whenever the client proves it is alive: RTCP report or TCP delivery. */
    @Volatile
    var onClientActivity: (() -> Unit)? = null
    private var lastActivityNotifyMs = 0L

    private fun notifyActivity() {
        val now = System.currentTimeMillis()
        if (now - lastActivityNotifyMs >= 1000) {
            lastActivityNotifyMs = now
            onClientActivity?.invoke()
        }
    }

    /** Set once stop() has been called; a stopped sender can never be (re)started. */
    private val stopped = AtomicBoolean(false)

    fun start() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        if (stopped.get()) return
        running.set(true)
        if (!isTcp) {
            // The sender owns the session's sockets once PLAY has started, including the
            // ones pre-created at SETUP, and closes them in stop().
            socket = try {
                preCreatedSocket ?: DatagramSocket()
            } catch (e: Exception) {
                Log.e(tag, "Cannot open RTP socket: ${e.message}")
                running.set(false)
                return
            }
            // Enlarge send buffer and set low-delay TOS for UDP
            try {
                socket?.sendBufferSize = 512 * 1024
                socket?.trafficClass = 0x10 // IPTOS_LOWDELAY
            } catch (e: Exception) { Log.w(tag, "Socket tuning failed: ${e.message}") }
            Log.d(tag, "RTP sender started to ${clientAddress.hostAddress}:$clientPort (local port: ${socket?.localPort})")
            rtcpSender = RTCPSender(clientAddress, clientPort + 1, rtcpSocket).also {
                it.onPacketLoss = { fractionLost ->
                    onClientActivity?.invoke()
                    packetLossCallback?.invoke(fractionLost)
                }
                it.start()
            }
            // stop() may have run while we were starting; make sure nothing is left open
            if (stopped.get()) { stop(); return }
        } else {
            // SimpleRTSPServer writes the PLAY response before starting the sender, so RTP
            // data can never precede it on the interleaved connection.
            Log.d(tag, "RTP sender started TCP interleaved channel $tcpChannel to ${clientAddress.hostAddress}")
        }

        var sentFrameCount = 0
        while (running.get()) {
            val frame: NativeFrame? = try {
                frameProvider.getFrameBlocking(1000)
            } catch (e: InterruptedException) {
                break
            }
            if (frame == null) continue
            if (!running.get()) {
                // Stopped while waiting: this frame may be the keyframe of the next session, so
                // have the queue start over at a new one instead of continuing after it
                frameProvider.recycleFrame(frame)
                frameProvider.discardPending()
                break
            }
            try {
                sendH264Frame(frame)
                sentFrameCount++
                if (sentFrameCount <= 5 || sentFrameCount % 300 == 0) {
                    Log.d(tag, "Sent frame #$sentFrameCount: size=${frame.length}, pts=${frame.presentationTimeUs}")
                }
            } catch (e: java.io.IOException) {
                // TCP connection is gone; the RTSP session teardown will clean up
                Log.w(tag, "TCP write failed, stopping sender: ${e.message}")
                running.set(false)
            } catch (e: Exception) {
                // One bad frame must not kill the stream
                Log.e(tag, "Failed to send frame #$sentFrameCount", e)
            } finally {
                frameProvider.recycleFrame(frame)
            }
        }
        Log.d(tag, "RTP sender loop exiting (sent $sentFrameCount frames)")
    }

    fun stop() {
        stopped.set(true)
        running.set(false)
        rtcpSender?.stop()
        rtcpSender = null
        if (!isTcp) {
            try { socket?.close() } catch (_: Exception) {}
            // Also close sockets handed over at SETUP if start() never ran
            try { preCreatedSocket?.close() } catch (_: Exception) {}
            try { rtcpSocket?.close() } catch (_: Exception) {}
        }
        socket = null
        Log.d(tag, "RTP sender stopped")
    }

    private var diagFrameCount = 0

    private fun sendH264Frame(frame: NativeFrame) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (fpsLastTime == 0L) {
            fpsLastTime = nowMs
        }
        fpsFrameCount++
        if (nowMs - fpsLastTime >= 1000) {
            currentFps = fpsFrameCount * 1000.0 / (nowMs - fpsLastTime)
            currentBitrateBps = windowBytes * 8000 / (nowMs - fpsLastTime)
            windowBytes = 0
            fpsFrameCount = 0
            fpsLastTime = nowMs
        }
        totalSentFrames++

        val data = frame.buffer
        val length = frame.length

        // Use capture-based timestamp for sync with player clock
        if (frame.presentationTimeUs > 0) {
            val startPts = streamStartPtsUs?.get() ?: -1L
            val relativePtsUs = if (startPts > 0) {
                frame.presentationTimeUs - startPts
            } else {
                streamStartPtsUs?.compareAndSet(-1L, frame.presentationTimeUs)
                frame.presentationTimeUs - (streamStartPtsUs?.get() ?: frame.presentationTimeUs)
            }
            timestamp = (relativePtsUs * 90000 / 1000000) and 0xFFFFFFFFL
        }

        val captured = SyncClock.captureTime(frame.presentationTimeUs)
        pendingStamp = if (captureTime && captured != null) SyncClock.stamp(captured) else null
        framePackets = 0
        frameOctets = 0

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

        // The report goes out with the frame it describes
        val now = SyncClock.now()
        reports.record(framePackets, frameOctets, timestamp, captured, now, SyncClock::stamp)?.let { report ->
            if (isTcp) sendInterleaved(report, report.size, tcpChannel + 1) else rtcpSender?.send(report)
        }

        // Flush any batched TCP data at frame boundary
        flushTcpBatch()
        if (captured != null) {
            val ms = ((SyncClock.now() - captured) * 1000).coerceAtLeast(0.0)
            latencyMs = if (latencyMs < 0) ms else latencyMs + (ms - latencyMs) * 0.1
        }

        if (frame.presentationTimeUs <= 0) {
            timestamp = (timestamp + frameIntervalTicks) and 0xFFFFFFFFL
        }

        diagFrameCount++
        if (diagFrameCount <= 5 || diagFrameCount % 300 == 0) {
            Log.d(tag, "sendFrame #$diagFrameCount: nals=$nalCount, pkts=$packetCount, len=$length, ts=$timestamp")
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
        val sps = frameProvider.getSPS() ?: return false
        val pps = frameProvider.getPPS() ?: return false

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
        val vps = frameProvider.getVPS() ?: return false
        val sps = frameProvider.getSPS() ?: return false
        val pps = frameProvider.getPPS() ?: return false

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
        try {
            if (isTcp) {
                sendInterleaved(data, length, tcpChannel)
            } else {
                if (rtpPacket == null) {
                    rtpPacket = DatagramPacket(data, length, clientAddress, clientPort)
                } else {
                    rtpPacket?.setData(data, 0, length)
                }
                socket?.send(rtpPacket)
            }
            framePackets++
            frameOctets += payload
            windowBytes += length
        } catch (e: Exception) {
            // Over TCP a failed write means the connection is gone and the framing is broken
            if (isTcp) throw e
            Log.w(tag, "Send error: ${e.message}")
        }
    }

    private fun sendInterleaved(data: ByteArray, length: Int, channel: Int) {
        // Batch TCP interleaved writes to reduce system calls
        val headerLen = 4
        val totalLen = headerLen + length
        if (tcpBatchLen + totalLen > tcpBatchBuffer.size) {
            flushTcpBatch()
        }
        tcpBatchBuffer[tcpBatchLen] = 0x24.toByte()
        tcpBatchBuffer[tcpBatchLen + 1] = channel.toByte()
        tcpBatchBuffer[tcpBatchLen + 2] = (length shr 8).toByte()
        tcpBatchBuffer[tcpBatchLen + 3] = (length and 0xFF).toByte()
        System.arraycopy(data, 0, tcpBatchBuffer, tcpBatchLen + headerLen, length)
        tcpBatchLen += totalLen
    }

    private fun flushTcpBatch() {
        if (isTcp && tcpBatchLen > 0) {
            val output = tcpOutputStream ?: return
            synchronized(output) {
                output.write(tcpBatchBuffer, 0, tcpBatchLen)
                output.flush()
            }
            notifyActivity()
            tcpTotalBytes += tcpBatchLen
            val now = System.currentTimeMillis()
            if (now - tcpLastLogTime > 5000 && tcpTotalBytes > 0) {
                Log.d(tag, "TCP sent: ${tcpTotalBytes / 1024}KB total, last batch=${tcpBatchLen}B")
                tcpLastLogTime = now
            }
            tcpBatchLen = 0
        }
    }

    private companion object {
        /** RTP header plus the capture-time extension. Still fits a 1500-byte MTU with a full payload. */
        const val MAX_HEADER = 12 + NetworkTime.EXTENSION_BYTES
    }
}
