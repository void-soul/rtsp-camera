package com.gld.rtsp_camera

import java.io.OutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

class AudioRTPSender(
    clientAddress: InetAddress,
    clientPort: Int,
    private val frameProvider: AudioFrameProvider,
    preCreatedSocket: DatagramSocket? = null,
    tcpOutputStream: OutputStream? = null,
    tcpChannel: Int = 2,
    rtcpSocket: DatagramSocket? = null,
    streamStartPtsUs: AtomicLong? = null,
    cname: String = "rtsp-camera"
) {
    private val tag = "AudioRTPSender"

    private val transport = RtpTransport(tag, clientAddress, clientPort, preCreatedSocket,
        tcpOutputStream, tcpChannel, rtcpSocket, streamStartPtsUs ?: AtomicLong(-1), audio = true)

    var onTransportError: (() -> Unit)?
        get() = transport.onTransportError
        set(value) { transport.onTransportError = value }
    val failedFrames: Long get() = transport.failedFrames

    private var sequenceNumber = java.util.Random().nextInt(65536)
    private var timestamp = 0L
    private var ssrc = java.util.Random().nextInt().toLong() and 0xFFFFFFFFL

    private val reports = SenderReports(ssrc, 44100, cname)
    private val rtpBuffer = ByteArray(4096 + 16)

    fun start() = transport.run(
        { active -> frameProvider.getFrameBlocking(1000, active) },
        frameProvider::recycleFrame, ::sendAACFrame
    )

    fun stop() {
        transport.stop()
        frameProvider.wakeReaders()
    }

    private fun sendAACFrame(frame: NativeFrame) {
        // RFC 3640 / RFC 6416 generic AAC-hbr
        val rtpHeaderSize = 12
        val auHeaderSize = 4

        if (frame.presentationTimeUs > 0) {
            val relativePtsUs = transport.relativePts(frame.presentationTimeUs)
            timestamp = (relativePtsUs * 44100 / 1000000) and 0xFFFFFFFFL
        }

        writeRTPHeader(rtpBuffer, true)

        // AU-headers-length (in bits)
        rtpBuffer[rtpHeaderSize] = 0
        rtpBuffer[rtpHeaderSize + 1] = 16

        // AU-header: size(13bits) + index(3bits)
        val auHeader = (frame.length shl 3) and 0xFFF8
        rtpBuffer[rtpHeaderSize + 2] = (auHeader shr 8).toByte()
        rtpBuffer[rtpHeaderSize + 3] = (auHeader and 0xFF).toByte()

        System.arraycopy(frame.buffer, 0, rtpBuffer, rtpHeaderSize + auHeaderSize, frame.length)

        val totalLen = rtpHeaderSize + auHeaderSize + frame.length
        transport.sendPacket(rtpBuffer, totalLen)
        reports.record(1, totalLen - rtpHeaderSize, timestamp, SyncClock.monotonicCaptureTime(frame.presentationTimeUs),
            SyncClock.now(), SyncClock::stamp)?.let { transport.sendReport(it) }
        transport.flush()

        if (frame.presentationTimeUs <= 0) {
            timestamp = (timestamp + 1024) and 0xFFFFFFFFL
        }
    }

    private fun writeRTPHeader(packet: ByteArray, marker: Boolean) {
        packet[0] = 0x80.toByte()
        packet[1] = (if (marker) 0x80 else 0x00).toByte()
        packet[1] = (packet[1].toInt() or 97).toByte()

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
    }
}
