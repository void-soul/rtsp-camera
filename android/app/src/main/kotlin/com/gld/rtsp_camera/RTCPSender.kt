package com.gld.rtsp_camera

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RTCP socket of one UDP stream: sends the Sender Reports built by [SenderReports] and receives
 * the client's reports. Over TCP both travel on the RTSP connection instead.
 */
class RTCPSender(
    private val clientAddress: InetAddress,
    private val clientRTCPPort: Int,
    private val preCreatedSocket: DatagramSocket? = null
) {
    // Adaptive bitrate: callback with fraction lost (0-255, where 255 = 100%)
    // Invoked for every Receiver Report, including fractionLost == 0, so ABR can also recover.
    @Volatile var onPacketLoss: ((fractionLost: Int) -> Unit)? = null
    private val tag = "RTCPSender"
    private val running = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null

    fun start() {
        running.set(true)
        val s = try {
            preCreatedSocket ?: DatagramSocket()
        } catch (e: Exception) {
            Log.w(tag, "Cannot open RTCP socket: ${e.message}")
            running.set(false)
            return
        }
        socket = s
        Thread({
            Log.d(tag, "RTCP started to ${clientAddress.hostAddress}:$clientRTCPPort (local port: ${s.localPort})")
            val buffer = ByteArray(1500)
            val packet = DatagramPacket(buffer, buffer.size)
            while (running.get()) {
                try {
                    packet.setData(buffer, 0, buffer.size)
                    s.receive(packet)
                    fractionLost(buffer, 0, packet.length)?.let { onPacketLoss?.invoke(it) }
                } catch (e: Exception) {
                    if (!running.get() || s.isClosed) break
                    Log.w(tag, "Receive RTCP error: ${e.message}")
                    // Avoid a busy loop if the socket is broken
                    try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                }
            }
            Log.d(tag, "RTCP stopped")
        }, "RTCP").start()
    }

    fun send(report: ByteArray) {
        try {
            socket?.send(DatagramPacket(report, report.size, clientAddress, clientRTCPPort))
        } catch (e: Exception) {
            Log.w(tag, "Send SR error: ${e.message}")
        }
    }

    fun stop() {
        running.set(false)
        try { socket?.close() } catch (e: Exception) {}
        socket = null
    }

    companion object {
        /** Loss since the previous report, in 1/256, if the packet starts with a Receiver Report. */
        fun fractionLost(data: ByteArray, offset: Int, length: Int): Int? {
            if (length < 32) return null
            val first = data[offset].toInt() and 0xFF
            val type = data[offset + 1].toInt() and 0xFF
            if (first shr 6 != 2 || type != 201 || first and 0x1F == 0) return null
            return data[offset + 12].toInt() and 0xFF
        }
    }
}
