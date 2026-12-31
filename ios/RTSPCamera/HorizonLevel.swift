import Foundation

enum CaptureOrientation: String, CaseIterable {
    case landscape, auto, portrait

    var title: String { L.tr("orientation_" + rawValue) }
}

// The camera's native format is always specified in landscape. Feed the same
// rotated pixels to both encoders, MP4 and the LAN viewfinder.
enum CaptureDirection {
    case landscapeRight, landscapeLeft, portrait, portraitUpsideDown

    var orientation: CaptureOrientation {
        switch self {
        case .portrait, .portraitUpsideDown: return .portrait
        case .landscapeRight, .landscapeLeft: return .landscape
        }
    }

    var reversed: Self {
        switch self {
        case .landscapeRight: return .landscapeLeft
        case .landscapeLeft: return .landscapeRight
        case .portrait: return .portraitUpsideDown
        case .portraitUpsideDown: return .portrait
        }
    }

    func dimensions(width: Int, height: Int) -> (width: Int, height: Int) {
        orientation == .portrait ? (height, width) : (width, height)
    }
}

struct CaptureFraming {
    private(set) var mode: CaptureOrientation
    private(set) var automatic: CaptureDirection = .landscapeRight
    var rotated180: Bool
    var locked = false

    init(defaults: UserDefaults = .standard) {
        mode = CaptureOrientation(rawValue: defaults.string(forKey: "captureOrientation") ?? "") ?? .landscape
        rotated180 = defaults.bool(forKey: "rotated180")
    }

    var direction: CaptureDirection {
        let base: CaptureDirection
        switch mode {
        case .auto: base = automatic
        case .landscape: base = .landscapeRight
        case .portrait: base = .portrait
        }
        return rotated180 ? base.reversed : base
    }

    var tracksGravity: Bool { mode == .auto && !locked }

    mutating func select(_ mode: CaptureOrientation, defaults: UserDefaults = .standard) {
        guard !locked else { return }
        // A flat phone provides no new heading. Keep the previous axis until
        // gravity points unambiguously in one direction.
        if mode == .auto && self.mode != .auto {
            automatic = self.mode == .portrait ? .portrait : .landscapeRight
        }
        self.mode = mode
        defaults.set(mode.rawValue, forKey: "captureOrientation")
    }

    mutating func follow(_ direction: CaptureDirection) {
        guard tracksGravity else { return }
        automatic = direction
    }
}

struct GravityFilter {
    private var candidate: CaptureDirection?
    private var count = 0

    // Ignore flat and diagonal poses. Require three consecutive samples at
    // 12 Hz before accepting a turn, including an inverted mount.
    mutating func update(x: Double, y: Double) -> CaptureDirection? {
        let horizontal = abs(x), vertical = abs(y)
        guard x.isFinite, y.isFinite, max(horizontal, vertical) >= 0.5,
              abs(horizontal - vertical) >= 0.18 else {
            candidate = nil
            count = 0
            return nil
        }
        let next: CaptureDirection = horizontal > vertical
            ? (x < 0 ? .landscapeRight : .landscapeLeft)
            : (y < 0 ? .portrait : .portraitUpsideDown)
        count = next == candidate ? count + 1 : 1
        candidate = next
        return count == 3 ? next : nil
    }
}

struct HorizonFilter {
    private var previous: Double?

    // In either landscape orientation the slope of the horizon in screen
    // coordinates (right, down) is -y/x. Reversing both axes leaves it intact.
    mutating func update(x: Double, y: Double) -> Double? {
        // Pointing straight up or down leaves too little gravity in the screen
        // plane to give a meaningful roll angle.
        guard x.isFinite, y.isFinite, hypot(x, y) >= 0.15 else {
            previous = nil
            return nil
        }
        let angle = atan2(x < 0 ? y : -y, abs(x)) * 180 / .pi
        let last = previous ?? angle
        // Avoid sweeping through false level readings when crossing ±90°.
        let filtered = abs(angle - last) > 15 ? angle : last + 0.4 * (angle - last)
        previous = filtered
        return (filtered * 10).rounded() / 10
    }
}

#if os(iOS)
import CoreMotion
import SwiftUI

final class HorizonSensor: ObservableObject {
    @Published private(set) var degrees: Double?
    private let motion = CMMotionManager()
    private var filter = HorizonFilter()
    private var gravity = GravityFilter()
    private(set) var stableDirection: CaptureDirection?
    var onTurn: ((CaptureDirection) -> Void)?
    var tracksGravity = false {
        didSet { if oldValue != tracksGravity { refresh() } }
    }
    // nil when hidden, otherwise true if the display is portrait.
    var levelPortrait: Bool? {
        didSet {
            filter = HorizonFilter()
            degrees = nil
            refresh()
        }
    }

    private func refresh() {
        guard tracksGravity || levelPortrait != nil else {
            motion.stopDeviceMotionUpdates()
            gravity = GravityFilter()
            stableDirection = nil
            return
        }
        guard motion.isDeviceMotionAvailable, !motion.isDeviceMotionActive else { return }
        motion.deviceMotionUpdateInterval = 1.0 / 12
        motion.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: .main) { [weak self] sample, _ in
            guard let self, self.motion.isDeviceMotionActive, let g = sample?.gravity else { return }
            if let turn = self.gravity.update(x: g.x, y: g.y) {
                self.stableDirection = turn
                if self.tracksGravity { self.onTurn?(turn) }
            }
            if let portrait = self.levelPortrait {
                let value = self.filter.update(x: portrait ? g.y : g.x, y: portrait ? -g.x : g.y)
                if self.degrees != value { self.degrees = value }
            }
        }
    }
}

// Only the overlay subscribes to the 12 Hz level readout.
struct HorizonLevel: View {
    @ObservedObject var sensor: HorizonSensor
    let portrait: Bool

    var body: some View {
        ZStack {
            if let angle = sensor.degrees {
                let aligned = abs(angle) <= 0.5
                let tint = aligned ? Theme.liveGreen : Theme.accent
                HStack(spacing: 148) {
                    Capsule().frame(width: 24, height: 2)
                    Capsule().frame(width: 24, height: 2)
                }
                .foregroundColor(aligned ? tint : .white)
                HStack(spacing: 4) {
                    Capsule().frame(width: 60, height: 2)
                    Circle().stroke(lineWidth: 2).frame(width: 10, height: 10)
                    Capsule().frame(width: 60, height: 2)
                }
                .foregroundColor(tint)
                .rotationEffect(.degrees(angle))
                Text(String(format: "%.1f°", abs(angle)))
                    .font(.system(size: 12, weight: .semibold, design: .monospaced))
                    .foregroundColor(tint)
                    .padding(.horizontal, 6).padding(.vertical, 2)
                    .background(Capsule().fill(Color.black.opacity(0.55)))
                    .offset(x: abs(angle) > 45 ? 52 : 0, y: 24)
            }
        }
        .frame(width: 200, height: 144)
        .shadow(color: .black.opacity(0.85), radius: 1.5)
        .onAppear { sensor.levelPortrait = portrait }
        .onChange(of: portrait) { sensor.levelPortrait = $0 }
        .onDisappear { sensor.levelPortrait = nil }
    }
}
#endif
