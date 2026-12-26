package com.gld.rtsp_camera

import android.net.TrafficStats
import android.os.SystemClock
import java.io.File

class PerformanceMonitor {
    companion object {
        internal fun batteryCelsius(tenths: Int, present: Boolean): Double? =
            if (present && tenths != Int.MIN_VALUE) tenths / 10.0 else null
    }

    private var lastTxBytes = 0L
    private var lastTimeMs = 0L

    private var lastAppCpuTime = 0L
    private var lastCpuTimeMs = 0L
    private val numCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    fun getNetworkSpeed(): String {
        val nowMs = SystemClock.elapsedRealtime()
        val currentTxBytes = TrafficStats.getUidTxBytes(android.os.Process.myUid())
        if (currentTxBytes == TrafficStats.UNSUPPORTED.toLong()) return "NET: N/A"

        if (lastTimeMs == 0L) {
            lastTxBytes = currentTxBytes
            lastTimeMs = nowMs
            return "NET: 0.0 KB/s"
        }

        val timeDiffMs = nowMs - lastTimeMs
        val byteDiff = currentTxBytes - lastTxBytes

        lastTxBytes = currentTxBytes
        lastTimeMs = nowMs

        if (timeDiffMs <= 0 || byteDiff < 0) return "NET: 0.0 KB/s"

        val speedBytesPerSec = byteDiff * 1000.0 / timeDiffMs
        return if (speedBytesPerSec >= 1024 * 1024) {
            String.format(java.util.Locale.US, "NET: %.2f MB/s", speedBytesPerSec / (1024 * 1024))
        } else {
            String.format(java.util.Locale.US, "NET: %.1f KB/s", speedBytesPerSec / 1024)
        }
    }

    fun getAppCpuUsage(): String {
        val nowMs = SystemClock.elapsedRealtime()
        val appCpuTimeMs = android.os.Process.getElapsedCpuTime()
        if (appCpuTimeMs < 0) return "CPU: 0.0%"

        if (lastCpuTimeMs == 0L) {
            lastAppCpuTime = appCpuTimeMs
            lastCpuTimeMs = nowMs
            return "CPU: 0.0%"
        }

        val timeDiffMs = nowMs - lastCpuTimeMs
        val cpuDiffMs = appCpuTimeMs - lastAppCpuTime

        lastAppCpuTime = appCpuTimeMs
        lastCpuTimeMs = nowMs

        if (timeDiffMs <= 0 || cpuDiffMs < 0) return "CPU: 0.0%"

        val percent = (cpuDiffMs.toDouble() / (timeDiffMs * numCores)) * 100.0
        val clampedPercent = percent.coerceIn(0.0, 100.0)
        return String.format(java.util.Locale.US, "CPU: %.1f%%", clampedPercent)
    }

    fun getMemoryUsage(): String {
        val rssMb = readProcessMemoryMb()
        return String.format(java.util.Locale.US, "MEM: %.1f MB", rssMb)
    }

    private fun readProcessMemoryMb(): Double {
        try {
            val statusFile = File("/proc/self/status")
            if (statusFile.exists()) {
                val lines = statusFile.readLines()
                for (line in lines) {
                    if (line.startsWith("VmRSS:")) {
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 2) {
                            val rssKb = parts[1].toDoubleOrNull() ?: 0.0
                            return rssKb / 1024.0
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        // Fallback to Java VM memory
        val runtime = Runtime.getRuntime()
        return (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
    }
}
