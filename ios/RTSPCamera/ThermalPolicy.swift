import Foundation

/// The telemetry timer runs once per second. Heat can postpone the single
/// restart, but a silent encoder must not keep an unusable stream alive forever.
struct VideoWatchdog {
    enum Action { case wait, restart, stop }
    private var silentTicks = 0
    private var restarted = false

    mutating func tick(silent: Bool, canRestart: Bool) -> Action {
        guard silent else { self = VideoWatchdog(); return .wait }
        silentTicks += 1
        if silentTicks >= 4 && canRestart && !restarted {
            restarted = true
            silentTicks = 0
            return .restart
        }
        // A pressure warning can clear on the very last check. Use the
        // outstanding retry if it just became possible.
        if silentTicks >= 15 { return .stop }
        return .wait
    }
}

/// Sampled by both thermal notifications and the one-second telemetry timer.
struct ThermalPolicy {
    private(set) var factor = 1.0
    /// Share of the configured target allowed by heat alone. Critical heat stops capture.
    var bitrateLimitPercent: Int? {
        guard factor > 0, factor < 1 else { return nil }
        return Int((factor * 100).rounded())
    }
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
