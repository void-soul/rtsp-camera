import Foundation
import UIKit
import Darwin
import QuartzCore

class PerformanceMonitor {
    private var uploadMeter = UploadMeter()

    // MARK: - Network Speed (Upload)

    func getNetworkSpeed() -> String {
        let speedBytesPerSec = uploadMeter.sample(UploadMeter.counters(), at: CACurrentMediaTime())
        if speedBytesPerSec >= 1024 * 1024 {
            return String(format: "%.2f MB/s", speedBytesPerSec / (1024 * 1024))
        } else {
            return String(format: "%.1f KB/s", speedBytesPerSec / 1024)
        }
    }

    // MARK: - Memory Usage

    func getMemoryUsage() -> String {
        var info = mach_task_basic_info()
        var count = mach_msg_type_number_t(MemoryLayout<mach_task_basic_info>.size) / 4
        let countCapacity = Int(count)
        let result = withUnsafeMutablePointer(to: &info) { infoPtr in
            withUnsafeMutablePointer(to: &count) { countPtr in
                infoPtr.withMemoryRebound(to: integer_t.self, capacity: countCapacity) { reboundPtr in
                    task_info(mach_task_self_, task_flavor_t(MACH_TASK_BASIC_INFO), reboundPtr, countPtr)
                }
            }
        }
        guard result == KERN_SUCCESS else { return "N/A" }
        let rssMb = Double(info.resident_size) / (1024 * 1024)
        return String(format: "%.1f MB", rssMb)
    }

    // MARK: - CPU Usage

    private var lastCpuTime: UInt64 = 0
    private var lastCpuTimestamp: TimeInterval = 0

    func getAppCpuUsage() -> String {
        let now = CACurrentMediaTime()
        guard let cpuTime = getProcessCpuTimeNs() else { return "N/A" }

        if lastCpuTimestamp == 0 {
            lastCpuTime = cpuTime
            lastCpuTimestamp = now
            return "0.0%"
        }

        let timeDiff = now - lastCpuTimestamp
        let cpuDiff = cpuTime - lastCpuTime

        lastCpuTime = cpuTime
        lastCpuTimestamp = now

        guard timeDiff > 0 else { return "0.0%" }

        let numCores = Double(ProcessInfo.processInfo.activeProcessorCount)
        let cpuPercent = (Double(cpuDiff) / 1_000_000_000.0) / (timeDiff * numCores) * 100.0
        let clamped = min(max(cpuPercent, 0), 100)
        return String(format: "%.1f%%", clamped)
    }

    // Process totals include threads that exited between samples and avoid
    // acquiring a Mach send right for every live thread on each timer tick.
    private func getProcessCpuTimeNs() -> UInt64? {
        var usage = rusage()
        guard getrusage(RUSAGE_SELF, &usage) == 0 else { return nil }
        let seconds = UInt64(usage.ru_utime.tv_sec + usage.ru_stime.tv_sec)
        let micros = UInt64(usage.ru_utime.tv_usec + usage.ru_stime.tv_usec)
        return seconds * 1_000_000_000 + micros * 1_000
    }

    // MARK: - Battery

    func getBatteryLevel() -> String {
        UIDevice.current.isBatteryMonitoringEnabled = true
        let level = UIDevice.current.batteryLevel
        if level < 0 { return "N/A" }
        return String(format: "%d%%", Int(level * 100))
    }

    // MARK: - Combined Status

    func getStatusText() -> String {
        return "\(getAppCpuUsage()) | \(getMemoryUsage()) | \(getNetworkSpeed()) | \(getBatteryLevel())"
    }
}
