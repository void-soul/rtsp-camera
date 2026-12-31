import Foundation

enum CameraExposure: Equatable, Codable {
    case auto, lowLight
    case motion(Int) // Longest permitted auto exposure, in reciprocal seconds.
    case fixed(Int)  // Exposure duration and ISO are both locked.

    var label: String {
        switch self {
        case .auto: return "AUTO"
        case .lowLight: return "+0.5 EV"
        case let .motion(speed): return "≤1/\(speed)"
        case let .fixed(speed): return "1/\(speed)"
        }
    }

    var supportsBias: Bool {
        switch self {
        case .auto, .motion: return true
        case .lowLight, .fixed: return false
        }
    }

    var shutterDenominator: Int {
        switch self {
        case .auto, .lowLight: return 0
        case let .fixed(speed), let .motion(speed): return speed
        }
    }

    var supportsISO: Bool {
        if case .fixed = self { return true }
        return false
    }
}

struct ExposureLimits {
    static let sports = [250, 500, 1000, 2000]
    static let presets = [250, 500, 1000, 2000, 320, 400, 640, 800, 1250, 1600, 3200, 4000,
                          100, 120, 125, 200, 24, 25, 30, 50, 60]
    private static let directorPresets = ([0] + presets + [8000]).sorted()

    var shutterOptions: [Int] {
        Self.directorPresets.filter { allows($0 == 0 ? .auto : .fixed($0)) }
    }

    var shortest = 0.0
    var longest = 0.0
    var auto = false
    var custom = false

    func allows(_ mode: CameraExposure) -> Bool {
        switch mode {
        case .auto, .lowLight: return auto
        case let .fixed(speed), let .motion(speed):
            guard speed > 0, speed <= Int(Int32.max), shortest.isFinite, longest.isFinite, shortest > 0 else { return false }
            let duration = 1 / Double(speed)
            guard duration >= shortest && duration <= longest else { return false }
            if case .motion = mode { return auto }
            return custom
        }
    }

    // Average over a whole brightness cycle of a typical mains-driven lamp.
    // A faster multiple of the shutter speed covers only part of a cycle.
    static func mains(_ hz: Int) -> CameraExposure {
        .fixed(hz * 2)
    }

    var fineRange: ClosedRange<Int>? {
        guard custom, shortest.isFinite, longest.isFinite, shortest > 0, longest >= shortest else { return nil }
        let lower = max(60, ceil(1 / longest))
        let upper = min(8000, floor(1 / shortest))
        guard lower <= upper else { return nil }
        return Int(lower)...Int(upper)
    }
}
