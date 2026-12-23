import Foundation

/// Sampled by both thermal notifications and the one-second telemetry timer.
struct ThermalPolicy {
    private(set) var factor = 1.0
    private var stressedSince: TimeInterval?
    private var stableSince: TimeInterval?

    mutating func update(_ state: ProcessInfo.ThermalState, stressed: Bool, now: TimeInterval) {
        if state == .critical {
            factor = 0
            return
        }
        if state == .serious && stressed {
            stableSince = nil
            let start = stressedSince ?? now
            stressedSince = start
            if now - start >= 45 { factor = 0.5 }
            else if now - start >= 10 { factor = min(factor, 0.75) }
        } else {
            stressedSince = nil
            let start = stableSince ?? now
            stableSince = start
            if state == .nominal || state == .fair { factor = 1 }
            else if now - start >= 30 {
                factor = min(1, factor + 0.25)
                stableSince = now
            }
        }
    }
}
