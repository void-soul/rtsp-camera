import SwiftUI
import UIKit

func preflightText(_ state: ConsoleJSON) -> String {
    let labels = [
        "camera": consoleText("相机未就绪","Camera unavailable"), "format": consoleText("格式或方向不兼容","Format or orientation"),
        "busy": consoleText("机位使用中","Camera in use"), "microphone": consoleText("麦克风权限","Microphone permission"),
        "network": consoleText("网络接口不可用","Network unavailable"), "storage": consoleText("存储不可用","Storage unavailable"),
        "storageUnknown": consoleText("存储待确认","Check storage"), "lowStorage": consoleText("空间不足","Low storage"),
        "lowBattery": consoleText("电量低","Low battery"), "overheat": consoleText("过热","Overheating"),
        "hot": consoleText("高温","Hot"), "clock": consoleText("检查校时","Check clock"),
        "mainBusy": consoleText("主流使用中","Main in use"), "previewBusy": consoleText("预览流使用中","Preview in use")
    ]
    var parts = [state.flag("ready") ? consoleText("✓ 就绪","✓ Ready") : consoleText("✕ 未就绪","✕ Not ready")]
    for key in ["errors","warnings"] {
        for code in state[key] as? [String] ?? [] {
            parts.append((key == "errors" ? "✕ " : "△ ") + (labels[code] ?? code))
        }
    }
    let level = state.number("battery",-1)
    var line = (level < 0 ? "—" : "\(Int(level))%") + (state.flag("charging") ? " +" : "")
    line += "  ·  " + consoleText("热状态 ","Heat ") + String(Int(state.number("heat"))) + "  ·  " + state.string("clockState")
    if let estimate = state["estimateMS"] as? Double { line += String(format: " ±%.1f ms",estimate) }
    parts.append(line)
    if state["remainingSeconds"] != nil {
        parts.append(consoleText("约可录 ","Est. recording ") + String(Int(state.number("remainingSeconds") / 60)) + " min")
    }
    return parts.joined(separator:"\n")
}

func streamText(_ data: ConsoleJSON, short: Bool = false) -> String {
    ["main","preview"].compactMap { key -> String? in
        guard let track = data[key] as? ConsoleJSON else { return nil }
        let name = key == "main" ? consoleText("主流","Main") : consoleText("预览流","Preview")
        let value: String
        if track.flag("paused") { value = consoleText("暂停","Paused") }
        else if track.flag("playing") { value = String(format:"%.1f fps · %.1f Mb/s",track.number("fps"),track.number("mbps")) }
        else if !track.flag("enabled") { value = consoleText("关闭","Off") }
        else if !track.flag("available") { value = track.string("reason") }
        else { value = track.flag("encoding") ? consoleText("预热","Priming") : consoleText("待机","Idle") }
        var line = name + "  " + value
        if !short {
            let enc = track.flag("encoding") ? consoleText("编码中","Encoding") : consoleText("未编码","Idle")
            let queue = consoleText("队列 ","Queue ") + String(Int(track.number("queue")))
            let drops = consoleText("丢帧 ","Drops ") + String(Int(track.number("droppedFrames")))
            line += "\n" + [track.string("client"),track.string("transport"),enc,queue,drops].filter { !$0.isEmpty }.joined(separator:"  ")
        }
        return line
    }.joined(separator:short ? "    " : "\n\n")
}

func recordingMeters(_ data: ConsoleJSON) -> String {
    var parts = [String]()
    if let rate = data["writeMbps"] as? NSNumber { parts.append(String(format:"MP4 %.1f Mb/s",rate.doubleValue)) }
    if let peak = data["audioPeakDb"] as? NSNumber { parts.append(String(format:"MIC %.1f dBFS",peak.doubleValue)) }
    return parts.joined(separator:"   ")
}

final class ShootingTools: ObservableObject {
    @Published var grid = false
    @Published var meters = false
    @Published var details = false
    @Published var locked = false
    @Published var dim = false
    @Published var events = [String]()
    private var brightness: CGFloat?
    private var previous = ""
    private var previousDrops: Int64 = 0
    private var silent = 0

    func shield(_ dark: Bool) {
        if dark {
            brightness = UIScreen.main.brightness
            UIScreen.main.brightness = 0.01
        }
        dim = dark
        locked = true
    }

    func unlock() {
        if let brightness { UIScreen.main.brightness = brightness }
        brightness = nil
        locked = false
        dim = false
    }

    private func log(_ text: String) {
        if events.count >= 80 { events.removeLast() }
        let time = DateFormatter.localizedString(from: Date(), dateStyle: .none, timeStyle: .medium)
        events.insert(time + "  " + text,at:0)
    }

    func tick(_ stream: StreamManager) {
        guard stream.isServerRunning else {
            if !previous.isEmpty { log("STOP"); previous = "" }
            previousDrops = 0
            silent = 0
            return
        }
        let main = (stream.streamDiagnostics()["main"] as? ConsoleJSON)?.flag("playing") == true
        var label = stream.recording ? "REC" : "RTSP"
        if main { label += " MAIN" }
        if stream.previewPlaying { label += " PREVIEW" }
        label += " heat=\(stream.thermalState.rawValue)"
        if previous != label { previous = label; log(label) }
        if stream.totalDroppedFrames > previousDrops {
            log(consoleText("丢帧 +","Drops +") + String(stream.totalDroppedFrames - previousDrops))
        }
        previousDrops = stream.totalDroppedFrames
        silent = (main || stream.recording) && stream.currentFps == 0 ? silent + 1 : 0
        if silent == 2 { log(consoleText("主路连续无帧","No main frames")) }
    }
}

struct ShootingMenu: View {
    @ObservedObject var tools: ShootingTools
    @ObservedObject var camera: CameraManager
    @Binding var horizon: Bool

    var body: some View {
        Menu {
            Toggle(L.tr("h_horizon"), isOn: $horizon)
            Toggle(consoleText("构图参考线", "Rule of thirds"), isOn: $tools.grid)
            if camera.cameraCaps.torch {
                Toggle(L.tr("h_flash"), isOn: Binding(
                    get: { camera.isTorchOn },
                    set: { if $0 != camera.isTorchOn { camera.toggleTorch() } }
                )).disabled(camera.changingLens)
            }
            Button(consoleText("防误触锁屏", "Lock controls")) { tools.shield(false) }
            Button(consoleText("极暗屏幕并锁定", "Dim & lock")) { tools.shield(true) }
        } label: { Label(consoleText("拍摄工具","Shooting tools"), systemImage:"scope") }
    }
}

struct ShootingStatus: View {
    @ObservedObject var stream: StreamManager
    @ObservedObject var tools: ShootingTools
    var body: some View {
        TimelineView(.periodic(from:.now,by:1)) { _ in
            let report = stream.preflight()
            NavigationView {
                List {
                    Text(preflightText(report))
                    Text(streamText(stream.streamDiagnostics())).monospacedDigit()
                    Text(recordingMeters(report))
                    Section(consoleText("近期拍摄事件","Recent events")) {
                        ForEach(tools.events.indices,id:\.self) { index in Text(tools.events[index]).font(.caption.monospacedDigit()) }
                    }
                }
                .navigationTitle(consoleText("拍摄预检","Preflight"))
                .toolbar { Button(L.tr("close")) { tools.details = false } }
            }.navigationViewStyle(.stack)
        }
    }
}

struct ConsolePreflight: View {
    let peers: [ConsolePeer]
    @Environment(\.dismiss) var dismiss
    @State private var reports = [String:String]()
    var body: some View {
        NavigationView {
            List(peers) { peer in
                VStack(alignment:.leading,spacing:6) {
                    Text(peer.name).bold()
                    Text(reports[peer.id] ?? "…").font(.callout.monospacedDigit())
                }.task {
                    do {
                        _ = try await peer.client.verify(peer.identity)
                        let report = try await peer.client.request("preflight")
                        guard report.string("cameraID") == peer.identity else { throw ConsoleError.identity }
                        reports[peer.id] = preflightText(report)
                    } catch { reports[peer.id] = consoleText("无法确认，请检查连接和版本","Unavailable · check connection and version") }
                }
            }
            .navigationTitle(consoleText("拍摄预检","Preflight"))
            .toolbar { Button(L.tr("close")) { dismiss() } }
        }.navigationViewStyle(.stack)
    }
}

struct ShootingOverlay: View {
    @ObservedObject var tools: ShootingTools
    @ObservedObject var stream: StreamManager
    let visible: Bool
    @Environment(\.scenePhase) private var phase
    var body: some View {
        ZStack {
            if visible && tools.grid {
                Canvas { context, size in
                    var path = Path()
                    for i in 1...2 {
                        let x = size.width*CGFloat(i)/3, y = size.height*CGFloat(i)/3
                        path.move(to:CGPoint(x:x,y:0)); path.addLine(to:CGPoint(x:x,y:size.height))
                        path.move(to:CGPoint(x:0,y:y)); path.addLine(to:CGPoint(x:size.width,y:y))
                    }
                    context.stroke(path,with:.color(.white.opacity(0.6)),lineWidth:0.6)
                }.ignoresSafeArea()
            }
            if tools.meters {
                HStack {
                    Text(stream.audioPeakDb.map { String(format:"MIC %.1f dBFS",$0) } ?? "MIC —")
                    if let rate = stream.writeMbps { Text(String(format:"MP4 %.1f Mb/s",rate)) }
                }.font(.caption.monospacedDigit()).foregroundColor(.white).padding(4).background(.black.opacity(0.7))
                    .frame(maxWidth:.infinity,maxHeight:.infinity,alignment:.bottomLeading).padding(.leading,18).padding(.bottom,74)
            }
        }
        .allowsHitTesting(false)
        .onReceive(Timer.publish(every:1,on:.main,in:.common).autoconnect()) { _ in
            if phase == .active { tools.tick(stream) }
        }
    }
}
