import SwiftUI

private extension Dictionary where Key == String, Value == Any {
    var outputDimensions: String {
        guard let width = self["outputWidth"] as? Int, width > 0,
              let height = self["outputHeight"] as? Int, height > 0 else {
            return string("resolution").replacingOccurrences(of: "x", with: "×")
        }
        return "\(width)×\(height)"
    }
    var displaySize: String { outputDimensions.replacingOccurrences(of: "3840×2160", with: "4K") }
}

// The API always expects landscape format IDs. Only transpose their labels.
private func sizeLabel(_ format: String, portrait: Bool) -> String {
    let parts = format.split(separator: "x")
    return portrait ? parts.reversed().joined(separator: "×") : parts.joined(separator: "×")
}

struct CameraRolePicker: View {
    @AppStorage("cameraRole") private var role = ""
    var body: some View {
        VStack(spacing: 12) {
            Text(consoleText("选择工作模式", "Choose a mode")).font(.title2.bold())
            HStack(spacing: 16) {
                option("camera", "video.fill", consoleText("相机", "Camera"), consoleText("推流或录制 MP4", "Stream or record MP4"))
                option("console", "rectangle.split.2x1.fill", consoleText("多机控制台", "Multi-camera"),
                       consoleText("取景、调参和同步录制", "Monitor, adjust and record"))
            }
            Text(consoleText("记住本次选择，可在相机菜单或控制台右上角切换。", "Your choice is saved. Switch modes from the top right."))
                .font(.footnote).foregroundColor(.secondary)
            Link(AppInfo.shortVersion + "  ·  GitHub  " + AppInfo.project, destination: AppInfo.repository)
                .font(.caption).foregroundColor(Theme.accent)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity).background(Color.black.ignoresSafeArea())
        .preferredColorScheme(.dark).statusBarHidden()
    }
    private func option(_ value: String, _ icon: String, _ title: String, _ detail: String) -> some View {
        Button { role = value } label: {
            VStack(spacing: 10) {
                Image(systemName: icon).font(.title).foregroundColor(Theme.accent)
                Text(title).font(.headline)
                Text(detail).font(.footnote).foregroundColor(.secondary)
            }.frame(width: 224, height: 145).background(Color(white: 0.1), in: RoundedRectangle(cornerRadius: 16))
        }.buttonStyle(.plain)
    }
}

private struct ConsoleButton: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size: 14, weight: .semibold))
            .padding(.horizontal, 11).frame(minHeight: 38)
            .background(configuration.isPressed ? Theme.accent.opacity(0.18) : Theme.chip, in: RoundedRectangle(cornerRadius: 8))
            .opacity(enabled ? 1 : 0.38)
    }
}

private enum Panel: Identifiable {
    case add, batteries, settings([ConsolePeer]), details(ConsolePeer)
    var id: String {
        switch self {
        case .add: return "add"
        case .batteries: return "batteries"
        case .settings: return "settings"
        case .details: return "details"
        }
    }
}

struct RecordingNameEditor: View {
    @Environment(\.dismiss) private var dismiss
    let title: String
    let hint: String
    @State var value: String
    let save: (String) -> Void

    var body: some View {
        let empty = value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let name = empty ? "" : RecordingNames.parse(value)
        NavigationView {
            Form {
                TextField(hint, text: $value).disableAutocorrection(true)
                if name == nil {
                    Text(consoleText("请输入有效文件名，最多 40 个字符", "Use a valid file name of up to 40 characters"))
                        .foregroundColor(.red)
                }
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(consoleText("取消", "Cancel")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(consoleText("保存", "Save")) {
                        if let name { save(name); dismiss() }
                    }.disabled(name == nil)
                }
            }
        }.navigationViewStyle(.stack)
    }
}

struct ConsoleView: View {
    @Environment(\.scenePhase) private var phase
    @AppStorage("cameraRole") private var role = "console"
    @StateObject private var model = ConsoleModel()
    @State private var panel: Panel?
    @State private var stopping: [ConsolePeer] = []
    @State private var removing: ConsolePeer?
    @State private var leaving = false
    @State private var stoppingStream: ConsolePeer?
    @State private var checking = false
    @State private var editingMatch = false
    @State private var showingInfo = false

    var body: some View {
        VStack(spacing: 2) {
            header
            if model.peers.isEmpty {
                VStack(spacing: 12) {
                    Image(systemName: "rectangle.split.2x1").font(.system(size: 36)).foregroundColor(Theme.accent)
                    Text(consoleText("所有设备连接同一 Wi-Fi 或手机热点", "Connect all phones to the same Wi-Fi or hotspot"))
                    Text(model.addresses).foregroundColor(.secondary).font(.callout.monospacedDigit())
                    Button { panel = .add } label: {
                        Label(consoleText("添加第一台相机", "Add first camera"), systemImage: "plus").foregroundColor(Theme.accent)
                    }
                }.frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                HStack(spacing: 3) {
                    ForEach(model.current) { peer in
                        CameraTile(peer: peer, model: model, panel: $panel, stopping: $stopping, stoppingStream: $stoppingStream, removing: $removing)
                    }
                }
                .frame(maxHeight: .infinity)
                footer
            }
        }
        .buttonStyle(ConsoleButton()).lineLimit(1).minimumScaleFactor(0.75)
        .padding(.horizontal, 6)
        .background(Color.black.ignoresSafeArea()).preferredColorScheme(.dark).statusBarHidden()
        .onAppear { UIApplication.shared.isIdleTimerDisabled = true; model.setVisible(phase == .active) }
        .onDisappear { model.setVisible(false) }
        .onChange(of: phase) { model.setVisible($0 == .active) }
        .onChange(of: model.page) { _ in model.updateTiles() }
        .onChange(of: model.expanded) { _ in model.updateTiles() }
        .sheet(isPresented: $editingMatch) {
            RecordingNameEditor(title: consoleText("比赛名称", "Match name"),
                hint: consoleText("留空使用默认文件名", "Leave blank for default names"),
                value: model.matchName) { model.matchName = $0 }
        }
        .sheet(isPresented: $checking) {
            ConsolePreflight(peers: model.peers)
        }
        .sheet(item: $panel) { item in
            NavigationView {
                Group {
                    switch item {
                    case .add: AddCamera(model: model)
                    case .batteries:
                        List(model.peers) { peer in
                            Button {
                                model.expanded = nil
                                model.page = (model.peers.firstIndex { $0.id == peer.id } ?? 0) / 2
                                panel = nil
                            } label: {
                                HStack {
                                    Text(peer.name).foregroundColor(.white)
                                    Text(peer.id).foregroundColor(.secondary).font(.caption.monospacedDigit())
                                    Spacer()
                                    if peer.problem.isEmpty {
                                        Label(peer.temperatureLabel, systemImage: "thermometer")
                                            .foregroundColor(peer.temperatureColor)
                                        Label(peer.powerLabel, systemImage: peer.powerIcon)
                                            .foregroundColor((peer.battery ?? 100) <= 15 ? Theme.liveRed : .white)
                                    } else { Text(peer.problem).foregroundColor(.secondary) }
                                    Image(systemName: "chevron.right")
                                }
                            }
                        }.navigationTitle(consoleText("机位电量与温度", "Battery & temperature"))
                    case .settings(let peers): CameraAdjustments(model: model, peers: peers)
                    case .details(let peer): CameraDetails(peer: peer)
                    }
                }.navigationBarTitleDisplayMode(.inline)
                .toolbar { Button(consoleText("完成", "Done")) { panel = nil } }
            }.navigationViewStyle(.stack).preferredColorScheme(.dark).accentColor(Theme.accent)
        }
        .disabled(!stopping.isEmpty)
        .overlay {
            if !stopping.isEmpty {
                ZStack {
                    Color.black.opacity(0.65).ignoresSafeArea()
                    VStack(spacing: 16) {
                        Text(consoleText("停止录制并保存？", "Stop and save?")).font(.headline)
                        Text(stopping.map(\.name).joined(separator: " · "))
                            .font(.callout).foregroundColor(.secondary).lineLimit(3)
                        HStack(spacing: 20) {
                            Button(consoleText("取消", "Cancel")) { stopping = [] }
                            Button(consoleText("停止并保存", "Stop and save"), action: confirmStop)
                                .foregroundColor(Theme.liveRed)
                        }.buttonStyle(ConsoleButton())
                    }.padding(20).frame(maxWidth: 380)
                        .background(Color(white: 0.09), in: RoundedRectangle(cornerRadius: 16))
                        .accessibilityAddTraits(.isModal)
                }
            }
        }
        .alert(consoleText("停止 RTSP 推流？", "Stop RTSP stream?"), isPresented: Binding(
            get: { stoppingStream != nil }, set: { if !$0 { stoppingStream = nil } }), presenting: stoppingStream) { peer in
            Button(consoleText("停止推流", "Stop stream"), role: .destructive) {
                model.run([peer], path: "stream", payload: ["streaming": false])
            }
            Button(consoleText("取消", "Cancel"), role: .cancel) {}
        } message: { peer in Text(peer.name + "  ·  " + peer.id) }
        .alert(consoleText("移除机位？", "Remove camera?"), isPresented: Binding(
            get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { peer in
            Button(consoleText("移除", "Remove"), role: .destructive) { model.remove(peer) }
            Button(consoleText("取消", "Cancel"), role: .cancel) {}
        } message: { peer in Text(peer.name + consoleText(" 将继续当前的推流或录制。", " will continue streaming or recording.")) }
        .alert(consoleText("控制台信息", "Console info"), isPresented: $showingInfo) {
            Button(consoleText("复制仓库地址", "Copy repository URL")) {
                UIPasteboard.general.string = AppInfo.repository.absoluteString
            }
            Button(consoleText("完成", "Done"), role: .cancel) {}
        } message: {
            let address = model.addresses.isEmpty ? "" : consoleText("控制台地址", "Console addresses") + "\n" + model.addresses + "\n\n"
            Text(verbatim: address + AppInfo.versionLabel + "\n\n" + AppInfo.repository.absoluteString)
        }
        .alert(consoleText("离开控制台？机位将继续推流或录制。", "Leave console? Cameras will continue streaming or recording."), isPresented: $leaving) {
            Button(consoleText("相机模式", "Camera mode")) { role = "camera" }
            Button(consoleText("取消", "Cancel"), role: .cancel) {}
        }
    }

    private func confirmStop() {
        // Hand off the selected cameras before dismissing the confirmation.
        model.stop(stopping)
        stopping = []
    }

    private var header: some View {
        GeometryReader { size in
            HStack(spacing: 6) {
                Button { showingInfo = true } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "info.circle")
                        if size.size.width >= 710 || model.peers.isEmpty {
                            Text(consoleText("多机控制台", "Console")).font(.subheadline.bold())
                        }
                    }.foregroundColor(Theme.accent).frame(minWidth: 40, minHeight: 40).contentShape(Rectangle())
                }.buttonStyle(.plain).accessibilityLabel(consoleText("控制台信息", "Console info"))
                if !model.peers.isEmpty {
                    Button { panel = .batteries } label: {
                        HStack(spacing: 5) {
                            Text("\(model.online)/\(model.peers.count)").foregroundColor(Theme.accent)
                            if let low = model.lowest {
                                Text(consoleText("最低 ", "Min ") + "\(low)%")
                                    .foregroundColor(low <= 15 ? Theme.liveRed : .white)
                            }
                            Image(systemName: "chevron.down").font(.caption2)
                        }.monospacedDigit()
                    }
                }
                Text(model.statusLine.isEmpty ? model.addresses : model.statusLine)
                    .font(.caption.monospacedDigit()).foregroundColor(model.statusLine.isEmpty ? .secondary : Theme.accent)
                    .frame(maxWidth: .infinity).layoutPriority(-1)
                    .contentShape(Rectangle()).onTapGesture { showingInfo = true }
                Button { checking = true } label: {
                    Image(systemName:"checkmark.circle").frame(width:36,height:40)
                }.accessibilityLabel(consoleText("拍摄预检","Preflight")).disabled(model.peers.isEmpty || model.busy)
                Button { model.controlOnly.toggle() } label: {
                    Label(model.controlOnly ? consoleText("恢复取景", "Show feeds") : consoleText("纯控制", "Controls only"),
                          systemImage: model.controlOnly ? "eye" : "eye.slash")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(model.controlOnly ? Theme.accent : .white)
                        .padding(.horizontal, 10).frame(height: 38)
                        .background(model.controlOnly ? Theme.accent.opacity(0.18) : Theme.chip,
                                    in: RoundedRectangle(cornerRadius: 8))
                }.buttonStyle(.plain)
                    .accessibilityValue(L.tr(model.controlOnly ? "control_on" : "control_off"))
                    .accessibilityHint(consoleText("暂停所有机位的预览，保留状态和控制", "Pause all previews and keep status and controls"))
                Button { panel = .add } label: {
                    Image(systemName: "plus").frame(width: 40, height: 40).foregroundColor(Theme.accent)
                }.accessibilityLabel(consoleText("添加机位", "Add camera")).buttonStyle(.plain)
                    .disabled(model.peers.count >= 8 || model.busy)
                Button {
                    if model.peers.contains(where: { $0.active || $0.streaming }) { leaving = true } else { role = "camera" }
                } label: {
                    Image(systemName: "video.fill").frame(width: 40, height: 40)
                }.accessibilityLabel(consoleText("相机模式", "Camera mode")).buttonStyle(.plain).disabled(model.busy)
            }.font(.system(size: 16, weight: .medium)).frame(height: 44)
        }.frame(height: 44).background(Theme.topScrim.ignoresSafeArea(edges: .top))
    }

    private var footer: some View {
        HStack(spacing: 5) {
            ControlButton(label: consoleText("统一参数", "Adjust all"), value: consoleText("全部机位", "All cameras")) {
                panel = .settings(model.peers)
            }.frame(maxWidth: 110)
            VerticalDivider()
            ControlButton(label: consoleText("同步校时", "Sync clocks"), value: syncLabel) {
                model.run(model.peers)
            }.frame(maxWidth: 110)
            VerticalDivider()
            ControlButton(label: consoleText("比赛名称", "Match name"),
                          value: model.matchName.isEmpty ? consoleText("未设置", "Not set") : model.matchName) {
                editingMatch = true
            }.frame(maxWidth: 130)
            Spacer(minLength: 0)
            if model.peers.count > 2 && model.expanded == nil {
                Button { model.page = (model.page + 1) % ((model.peers.count + 1) / 2) } label: {
                    Text("\(model.page + 1)/\((model.peers.count + 1) / 2)  ›")
                }
            }
            if model.busy { ProgressView() }
            Spacer(minLength: 0)
            Button { model.run(model.peers, record: true) } label: {
                HStack(spacing: 7) {
                    CameraShutter(running: false, size: 34)
                    Text(consoleText("全部录制", "Record all")).bold()
                }.font(.subheadline).frame(minHeight: 44).padding(.horizontal, 4)
            }.buttonStyle(.plain).disabled(!model.peers.allSatisfy(\.ready))
            Button { stopping = model.peers.filter(\.active) } label: {
                Label(consoleText("停止录制", "Stop all REC"), systemImage: "stop.fill").foregroundColor(Theme.liveRed)
            }.disabled(!model.peers.contains(where: \.active))
        }.disabled(model.busy).background(Theme.bottomScrim.ignoresSafeArea(edges: .bottom))
    }

    private var syncLabel: String {
        let times = model.peers.compactMap { $0.clock?.uncertainty }
        guard times.count == model.peers.count, let max = times.max() else { return consoleText("未校时", "Not synced") }
        return String(format: "±%.1f ms", max)
    }
}

private extension ConsolePeer {
    var temperatureColor: Color {
        switch thermalState {
        case 0: return .white
        case 1: return Theme.accent
        case 2: return .orange
        case 3: return Theme.liveRed
        default: return .secondary
        }
    }
}

private struct CameraTile: View {
    @ObservedObject var peer: ConsolePeer
    @ObservedObject var model: ConsoleModel
    @Binding var panel: Panel?
    @Binding var stopping: [ConsolePeer]
    @Binding var stoppingStream: ConsolePeer?
    @Binding var removing: ConsolePeer?
    private var d: ConsoleJSON { peer.director }
    private var s: ConsoleJSON { peer.disk }
    private var f: ConsoleJSON { peer.format }
    private var expanded: Bool { model.expanded == peer.id }
    private var noPreview: Bool { model.controlOnly || peer.quality == 0 }
    private var running: Bool { peer.rtsp ? peer.streaming : peer.active }
    private var enabled: Bool {
        guard !model.busy, peer.problem.isEmpty else { return false }
        return peer.rtsp ? !f.flag("stopping") && (peer.streaming || peer.streamReady) : peer.active || peer.ready
    }
    private var recordingTime: String {
        let seconds = max(0, s["seconds"] as? Int ?? 0)
        return String(format: "REC %02ld:%02ld  #%ld", seconds / 60, seconds % 60, s["part"] as? Int ?? 0)
    }
    private var state: String {
        if peer.rtsp {
            if !peer.problem.isEmpty { return peer.problem }
            if f.flag("stopping") { return consoleText("停止推流中", "Stopping stream") }
            if f.flag("starting") { return consoleText("正在启动", "Starting") }
            if peer.streaming {
                guard let main = f["main"] as? ConsoleJSON else { return "RTSP" }
                if main.flag("playing") { return "● LIVE" }
                if (f["preview"] as? ConsoleJSON)?.flag("playing") == true { return consoleText("仅预览流","Preview only") }
                return consoleText("等待收流","Listening")
            }
            return peer.streamReady ? consoleText("RTSP 就绪", "RTSP ready") : consoleText("RTSP 未就绪", "RTSP not ready")
        }
        if peer.stopReceipt == .pending || peer.stopReceipt == .failed {
            let message = peer.stopReceipt == .pending ? consoleText("正在确认停止…", "Confirming stop…")
                : consoleText("停止或保存未确认", "Stop or save unconfirmed")
            guard s.flag("recording") else { return message }
            return (peer.problem.isEmpty ? recordingTime : consoleText("上次 REC", "Last REC")) + " · " + message
        }
        if !peer.problem.isEmpty {
            return (s.flag("recording") ? consoleText("上次 REC · ", "Last REC · ") : "") + peer.problem
        }
        if s.flag("starting") { return consoleText("准备中", "Armed") }
        if s.flag("recording") { return recordingTime }
        if s.flag("stopping") { return consoleText("保存中", "Saving") }
        return peer.ready ? consoleText("MP4 就绪", "MP4 ready") : consoleText("未就绪", "Not ready")
    }
    private var fault: Bool {
        // Show a lost connection only after the first successful response.
        if !peer.problem.isEmpty { return !d.isEmpty }
        if (peer.thermalState ?? 0) >= 3 { return true }
        return !peer.rtsp && (peer.stopReceipt == .failed || s["folderAvailable"] as? Bool == false ||
            !s.string("error").isEmpty || s.number("freeBytes", -1) == 0)
    }
    private var live: Bool {
        if !peer.rtsp { return s.flag("recording") }
        return ["main","preview"].contains { (f[$0] as? ConsoleJSON)?.flag("playing") == true }
    }
    private var border: Color { fault ? Theme.liveRed : live ? Theme.liveGreen : Theme.hairline }
    private var stateColor: Color {
        if fault { return Theme.liveRed }
        if live { return Theme.liveGreen }
        if !warning.isEmpty || f.flag("starting") || f.flag("stopping") { return Theme.accent }
        return peer.streamReady || peer.ready ? Theme.liveGreen : Theme.accent
    }
    private var warning: String {
        guard peer.problem.isEmpty else { return "" }
        if !peer.rtsp {
            if s["folderAvailable"] as? Bool == false {
                return s.number("freeBytes", -1) == 0 ? L.tr("disk_full") : consoleText("目录不可用", "Folder unavailable")
            }
            if s.string("error") == "disk_error" { return consoleText("上次录制失败", "Last take failed") }
            if !s.string("error").isEmpty { return s.string("error") }
            if (0...2e9).contains(s.number("freeBytes", -1)) { return consoleText("空间不足", "Low disk") }
        }
        if peer.batteryTemperature != nil, let heat = peer.thermalState, heat >= 1 { return peer.thermalLabel }
        if (peer.battery ?? 100) <= 15 { return consoleText("低电量", "Low battery") }
        return ""
    }
    private var movieRate: Double { s.number("writeMbps") > 0 ? s.number("writeMbps") : f.number("recordingBitrate", f.number("bitrate")) }
    private var performance: String {
        if peer.rtsp && f.flag("streaming") {
            if f["main"] != nil { return streamText(f,short:true) }
            return String(format: "%.1f fps   %.1f Mb/s", d.number("actualFps"), d.number("mbps"))
        }
        if !peer.rtsp && s.flag("recording") {
            return String(format: "%.1f fps   %.1f Mb/s   Δ%.0f", d.number("actualFps"), d.number("mbps"), d.number("gaps"))
        }
        return f.displaySize
            + String(format: "   %.0f fps   %.0f Mb/s", f.number("fps"), peer.rtsp ? f.number("bitrate") : movieRate)
    }
    private var space: String {
        guard let bytes = s["freeBytes"] as? NSNumber else { return "— GB" }
        let free = bytes.doubleValue
        if peer.rtsp { return String(format: "%.1f GB", free / 1e9) }
        return String(format: "%.1f GB  ≈%.1fh", free / 1e9, free / 450e6 / max(1, movieRate))
    }

    var body: some View {
        GeometryReader { size in
            let wide = size.size.width > 530
            ZStack {
                Color.black
                if !noPreview, let image = peer.frame {
                    // The JPEG carries the final orientation and its own aspect ratio.
                    Image(uiImage: image).resizable().scaledToFit()
                        .frame(width: size.size.width, height: size.size.height)
                }
                Color.clear.contentShape(Rectangle()).onTapGesture { model.expanded = expanded ? nil : peer.id }
                    .gesture(DragGesture(minimumDistance: 36).onEnded { value in
                        if model.expanded == nil && abs(value.translation.width) > abs(value.translation.height) {
                            model.page = min((model.peers.count - 1) / 2, max(0, model.page + (value.translation.width < 0 ? 1 : -1)))
                        }
                    })
                VStack(spacing: 0) {
                    titleBar
                    HStack(spacing: 4) {
                        center
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .allowsHitTesting(false)
                        shutter(size: wide ? 62 : 46)
                    }.padding(.horizontal, wide ? 16 : 8)
                    if wide && size.size.height >= 275 && peer.problem.isEmpty && !running { quickSettings }
                    statusBar
                    if peer.problem.isEmpty {
                        LensStrip(peer: peer, model: model) { panel = .settings([peer]) }
                    }
                }
            }
            .font(.system(size: 13, weight: .semibold).monospacedDigit())
            .frame(width: size.size.width, height: size.size.height)
            .clipShape(RoundedRectangle(cornerRadius: 10))
            .overlay(RoundedRectangle(cornerRadius: 10)
                .strokeBorder(border, lineWidth: fault || live ? 3 : 1).allowsHitTesting(false))
        }
    }

    private var titleBar: some View {
        HStack(spacing: 6) {
            Button { panel = .details(peer) } label: {
                HStack(spacing: 5) {
                    Circle().fill(stateColor).frame(width: 7, height: 7)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(peer.name).truncationMode(.tail)
                        if peer.problem.isEmpty && peer.lensTitle != "—" {
                            Text(peer.lensTitle).font(.caption2.bold()).foregroundColor(Theme.accent)
                        }
                    }
                }.contentShape(Rectangle()).frame(minHeight: 38)
            }
            Spacer(minLength: 0)
            if !noPreview || !peer.problem.isEmpty {
                Text(state).foregroundColor(stateColor).layoutPriority(1)
            }
            viewMenu
        }
        .padding(.leading, 10).padding(.trailing, 3)
        .buttonStyle(.plain).background(Theme.topScrim).shadow(color: .black, radius: 2)
    }

    @ViewBuilder private var center: some View {
        if !peer.problem.isEmpty {
            VStack(spacing: 6) {
                Image(systemName: "wifi.exclamationmark").font(.title2)
                Text(peer.id)
                Text(consoleText("请检查相机模式和局域网连接", "Check camera mode and the local network")).font(.caption)
            }.foregroundColor(.secondary)
        } else if noPreview {
            VStack(spacing: 4) {
                Text(state).font(.system(size: 23, weight: .semibold, design: .monospaced)).foregroundColor(stateColor)
                Text(performance).font(.system(size: 14, weight: .semibold).monospacedDigit())
                if peer.rtsp && s["freeBytes"] == nil { Text(peer.id).foregroundColor(.secondary) }
                else { Label(space, systemImage: "externaldrive").foregroundColor(.secondary) }
                if let clock = peer.clock { Text(String(format: "±%.1f ms", clock.uncertainty)).foregroundColor(Theme.accent) }
            }.padding(.vertical, 4)
        } else if peer.frame == nil {
            VStack(spacing: 5) {
                Image(systemName: "video.slash").font(.title2)
                Text(consoleText("等待画面", "Waiting for preview"))
            }.foregroundColor(.secondary)
        }
    }

    private var statusBar: some View {
        Button { panel = .details(peer) } label: {
            VStack(spacing: 5) {
                if !warning.isEmpty { Text(warning).foregroundColor(fault ? Theme.liveRed : Theme.accent) }
                if !peer.problem.isEmpty {
                    Text(consoleText("机位详情", "Camera details"))
                } else {
                    if !noPreview {
                        HStack {
                            Text(performance)
                            Spacer(minLength: 2)
                            if let clock = peer.clock {
                                Text(String(format: "±%.1f ms", clock.uncertainty)).foregroundColor(Theme.accent)
                            }
                        }
                    }
                    HStack(spacing: 5) {
                        if !noPreview {
                            if peer.rtsp && s["freeBytes"] == nil { Text(peer.id) }
                            else { Label(space, systemImage: "externaldrive") }
                            Spacer(minLength: 2)
                        }
                        Label(peer.temperatureLabel, systemImage: "thermometer").foregroundColor(peer.temperatureColor)
                        if noPreview { Spacer(minLength: 2) }
                        Label(peer.powerLabel, systemImage: peer.powerIcon)
                            .foregroundColor((peer.battery ?? 100) <= 15 ? Theme.liveRed : .white)
                        Image(systemName: "chevron.right").foregroundColor(.secondary).font(.caption2)
                    }
                }
            }.font(.system(size: noPreview ? 15 : 12, weight: .semibold).monospacedDigit())
                .padding(.horizontal, 10).padding(.bottom, 8).padding(.top, 7)
                .frame(maxWidth: .infinity, minHeight: 40).background(Theme.bottomScrim).shadow(color: .black, radius: 2)
        }.buttonStyle(.plain)
    }

    private var viewMenu: some View {
        Menu {
            ForEach(0..<3) { i in
                Button { peer.quality = i } label: {
                    let names = [consoleText("关闭取景", "Off"), consoleText("低 · 320 px", "Low · 320 px"),
                                 consoleText("高 · 640 px", "High · 640 px")]
                    if peer.quality == i { Label(names[i], systemImage: "checkmark") } else { Text(names[i]) }
                }.disabled(model.controlOnly)
            }
            Button { model.expanded = expanded ? nil : peer.id } label: {
                Label(expanded ? consoleText("返回双机位", "Show both") : consoleText("放大机位", "Expand"),
                      systemImage: expanded ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right")
            }
            Button { panel = .details(peer) } label: { Label(consoleText("详情", "Details"), systemImage: "info.circle") }
            Button(role: .destructive) { removing = peer } label: { Label(consoleText("移除机位", "Remove camera"), systemImage: "trash") }
        } label: {
            Image(systemName: noPreview ? "eye.slash" : "eye")
                .foregroundColor(peer.quality == 2 && !noPreview ? Theme.accent : .white)
                .frame(width: 36, height: 38).contentShape(Rectangle())
        }.accessibilityLabel(consoleText("取景与机位管理", "Preview and camera options")).disabled(model.busy)
    }

    private func shutter(size: CGFloat) -> some View {
        let action = peer.rtsp ? L.tr(running ? "stop_stream" : "start_stream") :
            L.tr(running ? "disk_stop" : "disk_start")
        return Button {
            if peer.rtsp {
                if peer.streaming { stoppingStream = peer }
                else { model.run([peer], path: "stream", payload: ["streaming": true]) }
            } else if peer.active { stopping = [peer] }
            else { model.run([peer], path: "recording", payload: ["recording": true]) }
        } label: {
            VStack(spacing: 4) {
                CameraShutter(running: running, size: size)
                Text(peer.rtsp ? "RTSP" : "MP4").font(.caption2.bold()).shadow(color: .black, radius: 2)
            }
        }.buttonStyle(.plain).disabled(!enabled).accessibilityLabel(action)
    }

    private var quickSettings: some View {
        let formats = f["formats"] as? [ConsoleJSON] ?? []
        let size = f.string("resolution")
        let rates = formats.first { $0.string("resolution") == size }?["fps"] as? [Int] ?? []
        let key = peer.rtsp ? "bitrate" : "recordingBitrate"
        let limit = f[peer.rtsp ? "maxBitrate" : "maxRecordingBitrate"] as? Int ?? 0
        let current = f[key] as? Int ?? 0
        let values = RecordingRate.options(limit, current: current, presets: [f[key+"Options"] as? [Int] ?? RecordingRate.choices])
        return HStack(spacing: 0) {
            ParamMenu(title: "RES", options: formats.filter {
                ($0["fps"] as? [Int] ?? []).contains(f["fps"] as? Int ?? 0)
            }.map { $0.string("resolution") }, selection: .constant(size),
                      optionLabel: { sizeLabel($0, portrait: f.string("effectiveOrientation") == "portrait") },
                      buttonLabel: { _ in f.displaySize }) { value in
                model.run([peer], path: "stream", payload: ["resolution": value])
            }
            VerticalDivider()
            ParamMenu(title: "BITRATE", options: values.map(String.init), selection: .constant(String(current)),
                      disabled: values.isEmpty, optionLabel: { $0 + " Mbps" }, buttonLabel: { $0 + " Mbps" }) { value in
                if let n = Int(value) { model.run([peer], path: "stream", payload: [key: n]) }
            }
            VerticalDivider()
            ParamMenu(title: "FPS", options: rates.map(String.init), selection: .constant(String(f["fps"] as? Int ?? 0)),
                      isActive: true, disabled: rates.isEmpty, onSelect: { value in
                if let n = Int(value) { model.run([peer], path: "stream", payload: ["fps": n]) }
            })
        }.buttonStyle(.plain).disabled(model.busy || f.flag("stopping")).padding(.bottom, 4)
    }
}

private struct LensStrip: View {
    @ObservedObject var peer: ConsolePeer
    @ObservedObject var model: ConsoleModel
    let settings: () -> Void
    @State private var selected = ""
    @State private var draft: Double?
    private var camera: ConsoleJSON { peer.lens }
    private var zoom: ClosedRange<Double>? {
        let lo = camera.number("minZoom"), hi = camera.number("maxZoom")
        guard lo.isFinite, hi.isFinite, lo > 0, hi > lo else { return nil }
        return lo...hi
    }
    private var focus: String {
        if camera.string("focus") == "auto" { return "AF" }
        return camera["focus"] == nil ? "—" : String(format: "%.2f", camera.number("focus"))
    }
    private var buttons: some View {
        HStack(spacing: 0) {
            ControlButton(label: consoleText("参数", "Settings"), value: peer.format.displaySize, action: settings)
            VerticalDivider()
            ControlButton(label: L.tr("h_zoom"), value: camera["zoom"] == nil ? "—" :
                            String(format: "%.2f×", camera.number("zoom"))) {
                selected = "zoom"
            }.disabled(zoom == nil)
            VerticalDivider()
            ControlButton(label: L.tr("h_focus"), value: focus) {
                selected = "focus"
            }.disabled(!camera.flag("manualFocusSupported"))
        }
    }
    private func slider(_ range: ClosedRange<Double>) -> some View {
        let current = camera.number(selected, 0.5)
        let value = min(range.upperBound, max(range.lowerBound, draft ?? current))
        let isFocus = selected == "focus"
        let presets = isFocus ? [0, 0.25, 0.5, 0.75, 1] : [range.lowerBound, 1, 2, 3, 5, 10]
        let format = isFocus ? "%.2f" : "%.2f×"
        return HStack(spacing: 8) {
            if isFocus && camera.flag("autoFocusSupported") {
                Button("AF") {
                    model.run([peer], path: "camera", payload: ["focus": "auto"])
                    selected = ""
                }.foregroundColor(Theme.accent).frame(minWidth: 38, minHeight: 40)
            }
            Slider(value: Binding(get: { value }, set: { draft = $0 }), in: range, step: 0.01) { editing in
                if !editing, let x = draft {
                    draft = nil
                    guard !selected.isEmpty, range.contains(x) else { return }
                    model.run([peer], path: "camera", payload: [selected: x])
                }
            }.tint(Theme.accent)
            Menu {
                ForEach(Array(Set(presets.filter(range.contains))).sorted(), id: \.self) { x in
                    Button(String(format: format, x)) {
                        model.run([peer], path: "camera", payload: [selected: x])
                    }
                }
            } label: {
                Text((draft == nil && isFocus && focus == "AF" ? "AF" : String(format: format, value)) + " ▾")
                    .foregroundColor(Theme.accent).frame(minWidth: 54, minHeight: 40)
            }
            Button { selected = "" } label: {
                Image(systemName: "checkmark").frame(width: 36, height: 40)
            }.accessibilityLabel(consoleText("完成", "Done"))
        }.padding(.horizontal, 10).buttonStyle(.plain)
    }
    var body: some View {
        Group {
            if selected == "zoom", let zoom { slider(zoom) }
            else if selected == "focus" && camera.flag("manualFocusSupported") { slider(0...1) }
            else { buttons }
        }
        .frame(height: 44).disabled(model.busy || peer.awaitingControls || !camera.flag("ready"))
        .background(Color.black.opacity(0.66))
        .onChange(of: camera.string("lens")) { _ in selected = "" }
        .onChange(of: selected) { _ in draft = nil }
    }
}

private struct AddCamera: View {
    @ObservedObject var model: ConsoleModel
    @StateObject private var discovery = CameraDiscovery()
    @Environment(\.dismiss) private var dismiss
    @State private var ip = ""
    @State private var invalid = false
    var body: some View {
        Form {
            Section(consoleText("本机控制台地址", "Console address")) {
                Text(model.addresses).font(.body.monospacedDigit()).foregroundColor(Theme.accent)
                Text(consoleText("在同一局域网内打开相机模式，然后选择发现的相机或输入机位地址。",
                                 "Open camera mode on the same network. Select a discovered camera or enter its address.")).font(.footnote)
            }
            Section {
                HStack {
                    TextField(consoleText("相机 IPv4", "Camera IPv4"), text: $ip)
                        .keyboardType(.decimalPad).autocorrectionDisabled()
                    Button(consoleText("添加", "Add")) {
                        if model.add(ip.trimmingCharacters(in: .whitespacesAndNewlines)) { dismiss() }
                        else { invalid = true }
                    }.disabled(ip.isEmpty)
                }
                if invalid { Text(consoleText("请检查局域网 IP，不可重复，最多 8 台", "Check LAN IP, no duplicates, up to 8 cameras")).foregroundColor(.orange) }
            }
            if !discovery.found.isEmpty {
                Section(consoleText("发现的相机", "Discovered cameras")) {
                    ForEach(discovery.found.keys.sorted(), id: \.self) { name in
                        Button(name + "    " + (discovery.found[name] ?? "")) { ip = discovery.found[name] ?? ""; invalid = false }
                    }
                }
            }
        }.navigationTitle(consoleText("添加机位", "Add camera")).onAppear { discovery.start() }.onDisappear { discovery.stop() }
    }
}

private struct CameraDetails: View {
    @ObservedObject var peer: ConsolePeer
    var body: some View {
        let d = peer.director, s = peer.disk
        List {
            Text(peer.identity + "    " + peer.id).font(.headline.monospacedDigit())
            if !peer.problem.isEmpty { Text(peer.problem).foregroundColor(.orange) }
            Text("\(peer.format.outputDimensions)   \(peer.format["fps"] as? Int ?? 0) fps   GOP \(peer.format["gop"] as? Int ?? 0)")
            if peer.problem.isEmpty {
                Label(peer.lensTitle, systemImage: "camera.aperture")
                Label(peer.powerLabel, systemImage: peer.powerIcon)
                Label(consoleText("系统热状态  ", "System thermal state  ") + peer.thermalLabel, systemImage: "thermometer")
                    .foregroundColor(peer.temperatureColor)
                if peer.batteryTemperature != nil {
                    Label(peer.temperatureLabel, systemImage: "battery.100")
                }
                if s["freeBytes"] != nil && s["totalBytes"] != nil {
                    Label(L.tr("disk_free") + String(format: "  %.1f / %.1f GB", s.number("freeBytes") / 1e9,
                                                       s.number("totalBytes") / 1e9), systemImage: "externaldrive")
                }
            }
            if peer.format["main"] != nil { Text(streamText(peer.format)).monospacedDigit() }
            if peer.rtsp {
                Text(peer.streaming ? consoleText("RTSP 服务已开启", "RTSP listening") : "RTSP")
            } else {
                if !s.string("takeID").isEmpty { Text(s.string("takeID")).font(.caption).textSelection(.enabled) }
                if !recordingMeters(s).isEmpty { Text(recordingMeters(s)) }
                Text(s.string("folder") + "  ·  " + s.string("segment"))
                if !d.string("sessionID").isEmpty { Text(d.string("sessionID")).font(.caption.monospacedDigit()) }
                if !s.string("file").isEmpty { Text(s.string("file")).font(.caption).textSelection(.enabled) }
                Text(consoleText("帧数 / 估算缺帧", "Frames / estimated lost") + String(format: "   %.0f / %.0f", d.number("frames"), d.number("gaps")))
                Text(consoleText("最大帧间隔", "Largest frame gap") + String(format: "   %.2f ms", d.number("maxGapMs")))
                if d.number("firstAt") > 0 && d.number("startAt") > 0 {
                    Text(consoleText("首帧与预约时间差", "First frame vs target") + String(format: "   %+.2f ms", d.number("firstAt") - d.number("startAt")))
                }
            }
        }.navigationTitle(peer.name)
    }
}

// The draft belongs to the drag, not to the once-per-second camera readback.
// Only releasing the thumb, tapping a preset or nudging a step sends a request.
private struct ConsoleDial: View {
    let title: String
    let current: Double
    let bounds: ClosedRange<Double>
    let step: Double
    let presets: [Double]
    let valueText: (Double) -> String
    var status: String?
    var autoFocus: (() -> Void)?
    let commit: (Double) -> Void
    @State private var draft: Double?

    private func clamp(_ x: Double) -> Double {
        min(max(x, bounds.lowerBound), bounds.upperBound)
    }
    private var value: Double { clamp(draft ?? current) }
    private func nudge(_ direction: Double) -> some View {
        Button { commit(clamp(value + direction * step)) } label: {
            Image(systemName: direction < 0 ? "minus" : "plus")
                .frame(width: 42, height: 42).contentShape(Rectangle())
        }
        .disabled(direction < 0 ? value <= bounds.lowerBound : value >= bounds.upperBound)
        .accessibilityLabel(direction < 0 ? consoleText("减小", "Decrease") : consoleText("增大", "Increase"))
    }
    var body: some View {
        VStack(spacing: 2) {
            HStack {
                Text(title).font(.subheadline.weight(.medium))
                Spacer()
                Text(draft == nil ? status ?? valueText(current) : valueText(value))
                    .monospacedDigit().foregroundColor(Theme.accent)
            }
            HStack(spacing: 4) {
                if let autoFocus {
                    Button("AF", action: autoFocus).frame(minWidth: 44, minHeight: 40)
                        .foregroundColor(status == "AF" ? Theme.accent : .white)
                }
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(presets.filter(bounds.contains), id: \.self) { x in
                            let selected = status == nil && abs(value - x) < step / 2
                            Button { commit(x) } label: {
                                Text(valueText(x)).font(.subheadline.monospacedDigit())
                                    .frame(minWidth: 36).padding(.horizontal, 7).frame(height: 34)
                                    .background(selected ? Theme.accent : Theme.chip, in: RoundedRectangle(cornerRadius: 8))
                                    .foregroundColor(selected ? .black : .white)
                                    .padding(.vertical, 4).contentShape(Rectangle())
                            }
                        }
                    }
                }
            }
            if bounds.lowerBound < bounds.upperBound {
                HStack(spacing: 4) {
                    nudge(-1)
                    Slider(value: Binding(get: { value }, set: { draft = clamp($0) }),
                           in: bounds, step: step) { editing in
                        if !editing, let x = draft {
                            draft = nil
                            commit(clamp(x))
                        }
                    }.accessibilityLabel(title).tint(Theme.accent)
                    nudge(1)
                }
            }
        }.buttonStyle(.borderless)
    }
}

private struct CameraAdjustments: View {
    @ObservedObject var model: ConsoleModel
    let peers: [ConsolePeer]
    @State private var section = 0
    @State private var legacy = [String: ConsoleJSON]()
    private var peer: ConsolePeer { peers[0] }
    private var camera: ConsoleJSON { peer.lens }
    private var locked: Bool {
        model.busy || peers.contains { !$0.problem.isEmpty || $0.awaitingControls ||
            !$0.lens.flag("ready") || $0.lens.flag("switching") }
    }
    private var recording: Bool {
        peers.contains { $0.active || $0.disk.flag("stopping") || $0.format.flag("starting") || $0.format.flag("stopping") }
    }
    private var running: Bool { recording || peers.contains(where: \.streaming) }
    private var mixed: String { consoleText("不同", "Mixed") }

    private func common<T: Equatable>(_ values: (ConsolePeer) -> [T]) -> [T] {
        peers.dropFirst().reduce(values(peer)) { result, p in
            let supported = values(p)
            return result.filter(supported.contains)
        }
    }
    private func range(_ states: [ConsoleJSON], _ minKey: String, _ maxKey: String) -> ClosedRange<Double>? {
        let lo = states.map { $0.number(minKey, .infinity) }.max() ?? .infinity
        let hi = states.map { $0.number(maxKey, -.infinity) }.min() ?? -.infinity
        guard lo >= -1e7, hi <= 1e7, lo <= hi else { return nil }
        return lo...hi
    }
    private func apply(_ route: String, _ key: String, _ value: Any) {
        guard !locked else { return }
        model.run(peers, path: route, payload: [key: value])
    }
    private func states(_ route: String) -> [ConsoleJSON] {
        peers.map { p in
            switch route {
            case "camera": return p.lens
            case "stream": return p.format
            case "director": return p.director
            default: return p.disk
            }
        }
    }
    private func choiceText(_ state: ConsoleJSON, _ key: String) -> String {
        if ["hdr", "rotated180", "stabilization"].contains(key) { return String(state.flag(key)) }
        if key == "shutter" {
            let label = state.string(key)
            if label.hasPrefix("≤") || label.contains("EV") { return label }
            if let n = state["shutterDenominator"] as? Int { return String(n) }
            if label == "AUTO" { return "0" }
            if label.hasPrefix("1/") { return String(label.dropFirst(2)) }
        }
        return state[key].map { String(describing: $0) } ?? "—"
    }
    private func choose(_ title: String, _ route: String, _ key: String, _ choices: [Any], labels: [String]? = nil) -> some View {
        let values = Set(states(route).map { choiceText($0, key) })
        let current = values.count == 1 ? values.first ?? "—" : mixed
        let names = labels ?? choices.map { String(describing: $0) }
        let index = choices.firstIndex { String(describing: $0) == current }
        return Menu {
            ForEach(choices.indices, id: \.self) { i in
                Button { apply(route, key, choices[i]) } label: {
                    if index == i { Label(names[i], systemImage: "checkmark") } else { Text(names[i]) }
                }
            }
        } label: {
            HStack {
                Text(title).foregroundColor(.white)
                Spacer()
                Text(index.map { names[$0] } ?? current)
                Image(systemName: "chevron.up.chevron.down")
            }
        }.disabled(choices.isEmpty)
    }
    private func dial(_ title: String, _ route: String, _ key: String, _ bounds: ClosedRange<Double>,
                      step: Double = 1, presets: [Double], autoFocus: (() -> Void)? = nil,
                      label: @escaping (Double) -> String = { String(format: "%.0f", $0) }) -> some View {
        let readings = states(route)
        let value = readings[0].number(key, key == "focus" ? 0.5 : bounds.lowerBound)
        let different = Set(readings.map { choiceText($0, key) }).count > 1
        let af = key == "focus" && camera.string(key) == "auto"
        return ConsoleDial(title: title, current: value, bounds: bounds, step: step,
                           presets: presets, valueText: label, status: different ? mixed : af ? "AF" : nil,
                           autoFocus: autoFocus) { x in
            if step == 1 { apply(route, key, Int(x.rounded())) }
            else { apply(route, key, min(bounds.upperBound, max(bounds.lowerBound, (x * 1e6).rounded() / 1e6))) }
        }.id(key)
    }
    @ViewBuilder private var lens: some View {
        if peers.count == 1 {
            let lenses = ConsoleLenses(camera)
            Menu {
                ForEach(lenses.options) { lens in
                    Button { apply("camera", "lens", lens.id) } label: {
                        if lens.id == lenses.selected { Label(lens.title, systemImage: "checkmark") }
                        else { Text(lens.title) }
                    }.disabled(!lens.selectable)
                }
            } label: {
                HStack {
                    Text(consoleText("镜头", "Lens")).foregroundColor(.white)
                    Spacer()
                    Text(lenses.current)
                    Image(systemName: "chevron.up.chevron.down")
                }
            }.disabled(!lenses.options.contains(where: \.selectable))
        }
        if let zoom = range(peers.map(\.lens), "minZoom", "maxZoom"), zoom.lowerBound > 0 {
            let markers = Array(Set([zoom.lowerBound, 1, 2, 3, 5, 10, zoom.upperBound])).sorted()
            dial(L.tr("h_zoom"), "camera", "zoom", zoom, step: 0.01, presets: markers,
                 label: { String(format: "%.2f×", $0) })
        }
        let af = peers.allSatisfy { $0.lens.flag("autoFocusSupported") }
        if peers.allSatisfy({ $0.lens.flag("manualFocusSupported") }) {
            dial(L.tr("h_focus"), "camera", "focus", 0...1, step: 0.01, presets: [0, 0.25, 0.5, 0.75, 1],
                 autoFocus: af ? { apply("camera", "focus", "auto") } : nil) { String(format: "%.2f", $0) }
        } else if af {
            Button(consoleText("自动对焦", "Autofocus")) { apply("camera", "focus", "auto") }
        }
        let wb = common { $0.lens["whiteBalances"] as? [String] ?? [] }
        choose(L.tr("white_balance"), "camera", "whiteBalance", wb, labels: wb.map {
            let key = "wb_" + $0.lowercased()
            return L.tr(key) == key ? $0 : L.tr(key)
        })
    }

    // Build 117 and earlier expose ranges only through the active lens's capabilities.
    private func legacyID(_ p: ConsolePeer) -> String { p.identity + "/" + p.lens.string("lens") }
    private var legacyPeers: [ConsolePeer] {
        peers.filter { $0.director["isoAdjustable"] == nil && !$0.lens.string("lens").isEmpty }
    }
    private func readLegacyLimits() async {
        for p in legacyPeers {
            let id = legacyID(p)
            guard legacy[id] == nil,
                  let result = try? await p.client.request("capabilities"),
                  !Task.isCancelled, result.string("cameraID") == p.identity,
                  let list = result["lenses"] as? [ConsoleJSON],
                  var lens = list.first(where: { $0.string("id") == p.lens.string("lens") }) else { continue }
            // Capabilities report EV; Android's director accepts integer compensation indices.
            let unit = lens.number("evStep")
            if unit > 0 {
                for k in ["minEV", "maxEV"] { lens[k] = (lens.number(k) / unit).rounded() }
            }
            legacy[id] = lens
        }
    }
    private var exposure: [ConsoleJSON] {
        peers.map { p in
            var result = p.director
            guard result["isoAdjustable"] == nil else { return result }
            let auto = choiceText(result, "shutter") == "0"
            let motion = result.string("shutter").hasPrefix("≤")
            result["isoAdjustable"] = !auto && !motion && !result.string("shutter").contains("EV")
            result["evAdjustable"] = auto || motion
            return result.merging(legacy[legacyID(p)] ?? [:]) { current, _ in current }
        }
    }
    @ViewBuilder private var image: some View {
        let speeds = common { p in
            p.director["shutterOptions"] as? [Int] ??
                [0, 60, 100, 120, 250, 500, 1000, 2000].filter { $0 == 0 || $0 >= (p.format["fps"] as? Int ?? 0) }
        }
        choose(consoleText("快门", "Shutter"), "director", "shutter", speeds,
               labels: speeds.map { $0 == 0 ? consoleText("自动", "Auto") : "1/\($0)" })
        let limits = exposure
        if limits.allSatisfy({ $0.flag("isoAdjustable") }), let iso = range(limits, "minISO", "maxISO") {
            dial("ISO", "director", "iso", iso, presets: [50, 100, 200, 400, 800, 1600, 3200, 6400])
        } else {
            Text(consoleText("ISO · 请选择支持手动感光度的固定快门", "ISO · Select a supported fixed shutter"))
                .foregroundColor(.secondary).font(.footnote)
        }
        let units = Set(limits.map { $0.number("evStep", $0["shutter"] is String ? 0 : -1) })
        if units.count > 1 {
            Text(consoleText("曝光补偿档位不同，请逐台调整", "Different EV steps · adjust separately"))
                .foregroundColor(.secondary).font(.footnote)
        } else if limits.allSatisfy({ $0.flag("evAdjustable") }), let ev = range(limits, "minEV", "maxEV") {
            let unit = units.first ?? 0
            let shortcuts = [-2.0, -1, 0, 1, 2].map { unit > 0 ? ($0 / unit).rounded() : $0 }
            dial(consoleText("曝光补偿", "Exposure bias"), "director", "ev", ev, step: unit == 0 ? 0.1 : 1,
                 presets: Array(Set(shortcuts)).sorted(), label: {
                     unit < 0 ? String(format: "%+.0f", $0) : String(format: "%+.2f EV", $0 * (unit > 0 ? unit : 1))
                 })
        } else {
            Text(consoleText("曝光补偿 · 请切换为自动曝光", "Exposure bias · Select auto exposure"))
                .foregroundColor(.secondary).font(.footnote)
        }
        let filters = common { $0.director["filters"] as? [Int] ?? [] }
        let names = [0: consoleText("原色", "Off"), 1: consoleText("黑白", "Mono"), 2: consoleText("负片", "Negative"),
                     3: consoleText("曝光反转", "Solarize"), 4: consoleText("怀旧", "Sepia"), 5: consoleText("色调分离", "Posterize"),
                     6: consoleText("白板", "Whiteboard"), 7: consoleText("黑板", "Blackboard"), 8: consoleText("水色", "Aqua")]
        choose(consoleText("滤镜", "Filter"), "director", "filter", filters, labels: filters.map { names[$0] ?? String($0) })
        let toggles = [consoleText("开", "On"), consoleText("关", "Off")]
        choose("180°", "camera", "rotated180", [true,false], labels: toggles)
        choose(consoleText("防抖", "Stabilization"), "director", "stabilization", [true,false], labels: toggles)
        choose("HDR", "director", "hdr", [true,false], labels: toggles).disabled(running)
    }
    @ViewBuilder private func bitrate(local: Bool) -> some View {
        let key = local ? "recordingBitrate" : "bitrate"
        let maxKey = local ? "maxRecordingBitrate" : "maxBitrate"
        let limits = peers.map { peer -> Int in
            guard let raw = peer.format[maxKey] else { return local ? 0 : 60 }
            return raw as? Int ?? 0
        }
        let maximum = min(local ? 200 : 60, limits.min() ?? 0)
        if maximum > 0 {
            let presets = peers.compactMap { $0.format[key + "Options"] as? [Int] }.filter { !$0.isEmpty }
            let values = RecordingRate.options(maximum, presets: presets)
            let title = local ? "MP4" : "RTSP"
            let commonRates = local ? [20, 40, 60, 80, 100, 120, 150, 200] : [5, 10, 15, 20, 25, 30, 40, 60]
            let shortcuts = values.filter { commonRates.contains($0) || $0 == maximum }
            dial("\(title) · 1–\(maximum) Mbps", "stream", key, 1...Double(maximum),
                 presets: shortcuts.map(Double.init)).disabled(local && running)
        }
    }

    @ViewBuilder private var captureOrientation: some View {
        let modes = CaptureOrientation.allCases.map(\.rawValue)
        if peers.allSatisfy({ modes.contains($0.lens.string("orientation")) }) {
            choose(L.tr("capture_orientation"), "camera", "orientation", modes,
                   labels: CaptureOrientation.allCases.map(\.title)).disabled(running)
            if peers.allSatisfy({ $0.lens.string("orientation") == "auto" }) {
                let directions = Set(peers.map { $0.lens.string("effectiveOrientation") })
                let active = directions.count == 1 ? directions.first ?? "" : ""
                let direction = CaptureOrientation(rawValue: active)?.title ?? mixed
                Text(consoleText("当前方向  ", "Current orientation  ") + direction)
                    .foregroundColor(.secondary).font(.footnote)
            }
            if running {
                Text(consoleText("停止推流或录制后可更改方向", "Stop streaming or recording to change orientation."))
                    .foregroundColor(.secondary).font(.footnote)
            }
        }
    }
    private func formats(_ p: ConsolePeer) -> [ConsoleJSON] { p.format["formats"] as? [ConsoleJSON] ?? [] }
    @ViewBuilder private var format: some View {
        let sizes = common { p in
            formats(p).filter { ($0["fps"] as? [Int] ?? []).contains(p.format["fps"] as? Int ?? 0) }
                .map { $0.string("resolution") }
        }
        let rates = common { p in
            formats(p).first { $0.string("resolution") == p.format.string("resolution") }?["fps"] as? [Int] ?? []
        }
        let portrait = peers.allSatisfy { $0.lens.string("effectiveOrientation") == "portrait" }
        captureOrientation
        choose(consoleText("分辨率", "Resolution"), "stream", "resolution", sizes,
               labels: sizes.map { sizeLabel($0, portrait: portrait) }).disabled(running)
        choose(consoleText("帧率", "Frame rate"), "stream", "fps", rates)
        dial("GOP", "stream", "gop", 1...120, presets: [1, 5, 10, 15, 30, 60, 120])
        bitrate(local: !peer.rtsp)
        bitrate(local: peer.rtsp)
        choose(consoleText("录制分段", "File split"), "recording", "segment", MovieSegment.allCases.map(\.rawValue),
               labels: MovieSegment.allCases.map(\.title)).disabled(running)
    }
    var body: some View {
        VStack(spacing: 0) {
            Picker("", selection: $section) {
                Text(consoleText("镜头", "Lens")).tag(0)
                Text(consoleText("画面", "Image")).tag(1)
                Text(consoleText("视频", "Video")).tag(2)
            }.pickerStyle(.segmented).padding(.horizontal).padding(.vertical, 6)
            if let offline = peers.first(where: { !$0.problem.isEmpty }) {
                Text(offline.name + " · " + offline.problem).padding()
                Spacer()
            } else if peers.contains(where: { $0.lens.isEmpty }) {
                ProgressView().frame(maxHeight: .infinity)
            } else {
                Form {
                    NavigationLink(destination: CapturePresets(peers: peers)) {
                        Label(consoleText("拍摄预设", "Capture presets"), systemImage: "slider.horizontal.3")
                    }
                    switch section {
                    case 0: lens
                    case 1: image
                    default: format.disabled(recording)
                    }
                }.id(section).disabled(locked)
            }
        }
        .navigationTitle(model.statusLine.isEmpty ? (peers.count == 1 ? peer.name : consoleText("统一参数", "Adjust all")) : model.statusLine)
        .onAppear { for p in peers { p.inspecting = true } }
        .onDisappear { for p in peers { p.inspecting = false } }
        .task(id: section == 1 ? legacyPeers.map(legacyID) : []) {
            if section == 1 { await readLegacyLimits() }
        }
    }
}
