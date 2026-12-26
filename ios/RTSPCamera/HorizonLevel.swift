import Foundation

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

private final class HorizonSensor: ObservableObject {
    @Published private(set) var degrees: Double?
    private let motion = CMMotionManager()
    private var filter = HorizonFilter()

    func start() {
        guard motion.isDeviceMotionAvailable, !motion.isDeviceMotionActive else { return }
        motion.deviceMotionUpdateInterval = 1.0 / 12
        motion.startDeviceMotionUpdates(using: .xArbitraryZVertical, to: .main) { [weak self] sample, _ in
            guard let self, self.motion.isDeviceMotionActive else { return }
            let value = sample.flatMap { self.filter.update(x: $0.gravity.x, y: $0.gravity.y) }
            if self.degrees != value { self.degrees = value }
        }
    }

    func stop() {
        motion.stopDeviceMotionUpdates()
        filter = HorizonFilter()
        degrees = nil
    }
}

// Observe motion only in this overlay, independently of camera and encoder updates.
struct HorizonLevel: View {
    @StateObject private var sensor = HorizonSensor()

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
        .onAppear { sensor.start() }
        .onDisappear { sensor.stop() }
    }
}
#endif
