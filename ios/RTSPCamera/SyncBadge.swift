import SwiftUI

private func trSync(_ zh: String, _ en: String) -> String { L.language == "zh" ? zh : en }

/// Clock state while the PC controls it. Read-only: the PC does the configuring.
struct SyncBadge: View {
    @ObservedObject private var service = SyncService.shared

    var body: some View {
        let s = service.status
        if s.state != "off" {
            let names = ["locked":"已锁定", "waiting":"等待校时",
                         "holdover":"失联保持", "poor":"偏差大", "fair":"一般", "manual":"已对时"]
            let adjusting = (s.remainingMS ?? 0) > 0
            let label = adjusting ? trSync("校正中", "Adjusting") : trSync(names[s.state] ?? s.state, s.state)
            let metric = adjusting ? s.remainingMS.map { String(format:" %.1fms", $0) } :
                s.state == "holdover" ? s.ageSeconds.map { String(format:" %.0fs", $0) } :
                s.estimateMS.map { String(format:" ~%.1fms", $0) }
            Text("\(s.cameraID) · \(label)\(metric ?? "")")
                .font(.caption.monospacedDigit())
                .foregroundColor(s.state == "locked" || (s.state == "manual" && !adjusting) ? .green : .yellow)
                .padding(5).background(.black.opacity(0.7)).cornerRadius(6)
        }
    }
}
