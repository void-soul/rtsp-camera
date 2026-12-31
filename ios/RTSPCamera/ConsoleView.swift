import SwiftUI

struct CameraRolePicker: View {
    @AppStorage("cameraRole") private var role = ""
    var body: some View {
        VStack(spacing: 18) {
            Text(consoleText("选择工作模式", "Choose a mode")).font(.title2.bold())
            HStack(spacing: 16) {
                option("camera", "video.fill", consoleText("相机", "Camera"), consoleText("推流或录制 MP4", "Stream or record MP4"))
                option("console", "rectangle.split.2x1.fill", consoleText("多机控制台", "Multi-camera"),
                       consoleText("取景、调参和同步录制", "Monitor, adjust and record"))
            }
            Text(consoleText("记住本次选择，可在相机菜单或控制台右上角切换。", "Your choice is saved. Switch modes from the top right."))
                .font(.footnote).foregroundColor(.secondary)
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
            .background(configuration.isPressed ? Theme.chip : Color(white: 0.14), in: RoundedRectangle(cornerRadius: 10))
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

struct ConsoleView: View {
    @Environment(\.scenePhase) private var phase
    @AppStorage("cameraRole") private var role = "console"
    @StateObject private var model = ConsoleModel()
    @State private var panel: Panel?
    @State private var stopping: [ConsolePeer] = []
    @State private var removing: ConsolePeer?
    @State private var leaving = false

    var body: some View {
        VStack(spacing: 5) {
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
                HStack(spacing: 8) {
                    ForEach(model.current) { peer in
                        CameraTile(peer: peer, model: model, panel: $panel, stopping: $stopping, removing: $removing)
                    }
                }
                .frame(maxHeight: .infinity)
                .simultaneousGesture(DragGesture(minimumDistance: 36).onEnded { value in
                    if model.expanded == nil && abs(value.translation.width) > abs(value.translation.height) {
                        model.page = min((model.peers.count - 1) / 2, max(0, model.page + (value.translation.width < 0 ? 1 : -1)))
                    }
                })
                footer
            }
        }
        .buttonStyle(ConsoleButton()).lineLimit(1).minimumScaleFactor(0.75)
        .padding(.horizontal, 8).padding(.vertical, 4)
        .background(Color.black.ignoresSafeArea()).preferredColorScheme(.dark).statusBarHidden()
        .onAppear { UIApplication.shared.isIdleTimerDisabled = true; model.setVisible(phase == .active) }
        .onDisappear { model.setVisible(false) }
        .onChange(of: phase) { model.setVisible($0 == .active) }
        .onChange(of: model.page) { _ in model.updateTiles() }
        .onChange(of: model.expanded) { _ in model.updateTiles() }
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
                                        Label(peer.powerLabel, systemImage: peer.powerIcon)
                                            .foregroundColor((peer.battery ?? 100) <= 15 ? Theme.liveRed : .white)
                                    } else { Text(peer.problem).foregroundColor(.secondary) }
                                    Image(systemName: "chevron.right")
                                }
                            }
                        }.navigationTitle(consoleText("机位电量", "Camera batteries"))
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
        .alert(consoleText("移除机位？", "Remove camera?"), isPresented: Binding(
            get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { peer in
            Button(consoleText("移除", "Remove"), role: .destructive) { model.remove(peer) }
            Button(consoleText("取消", "Cancel"), role: .cancel) {}
        } message: { peer in Text(peer.name + consoleText(" 将继续本地录制。", " will continue any local recording.")) }
        .alert(consoleText("离开控制台？机位将继续录制。", "Leave console? Cameras will continue recording."), isPresented: $leaving) {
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
        HStack(spacing: 8) {
            Image(systemName: "rectangle.split.2x1.fill").foregroundColor(Theme.accent)
            Text(consoleText("多机控制台", "Console")).font(.headline)
            if !model.peers.isEmpty {
                Button { panel = .batteries } label: {
                    HStack(spacing: 6) {
                        Text("\(model.online)/\(model.peers.count)").foregroundColor(Theme.accent)
                        if let low = model.lowest {
                            Text(consoleText("最低 ", "Min ") + "\(low)%")
                                .foregroundColor(low <= 15 ? Theme.liveRed : .white)
                        }
                        Image(systemName: "chevron.down").font(.caption2)
                    }.monospacedDigit()
                }
            }
            Spacer(minLength: 0)
            Text(model.statusLine.isEmpty ? model.addresses : model.statusLine)
                .font(.caption.monospacedDigit()).foregroundColor(model.statusLine.isEmpty ? .secondary : Theme.accent)
            Spacer(minLength: 0)
            Button { panel = .add } label: { Label(consoleText("添加机位", "Add"), systemImage: "plus").foregroundColor(Theme.accent) }
                .disabled(model.peers.count >= 8 || model.busy)
            Button {
                if model.peers.contains(where: \.active) { leaving = true } else { role = "camera" }
            } label: { Label(consoleText("相机模式", "Camera"), systemImage: "video.fill") }.disabled(model.busy)
        }
    }

    private var footer: some View {
        HStack(spacing: 10) {
            Button { panel = .settings(model.peers) } label: { Label(consoleText("统一参数", "Adjust all"), systemImage: "slider.horizontal.3") }
            Button { model.run(model.peers) } label: { Label(consoleText("同步校时", "Sync"), systemImage: "clock.arrow.2.circlepath") }
            Spacer(minLength: 0)
            if model.peers.count > 2 && model.expanded == nil {
                Button { model.page = (model.page + 1) % ((model.peers.count + 1) / 2) } label: {
                    Text("\(model.page + 1) / \((model.peers.count + 1) / 2)  ›")
                }
            }
            if model.busy { ProgressView() }
            Spacer(minLength: 0)
            Button { model.run(model.peers, record: true) } label: {
                HStack(spacing: 7) {
                    Circle().fill(Theme.liveRed).padding(5).overlay(Circle().stroke(Color.white, lineWidth: 2)).frame(width: 38, height: 38)
                    Text(consoleText("全部录制", "Record all")).bold()
                }.frame(minHeight: 48)
            }.buttonStyle(.plain).disabled(!model.peers.allSatisfy(\.ready))
            Button { stopping = model.peers } label: {
                Label(consoleText("全部停止", "Stop all"), systemImage: "stop.fill").foregroundColor(Theme.liveRed)
            }.disabled(!model.peers.contains(where: \.active))
        }.disabled(model.busy)
    }
}

private struct CameraTile: View {
    @ObservedObject var peer: ConsolePeer
    @ObservedObject var model: ConsoleModel
    @Binding var panel: Panel?
    @Binding var stopping: [ConsolePeer]
    @Binding var removing: ConsolePeer?
    private var d: ConsoleJSON { peer.director }
    private var s: ConsoleJSON { peer.disk }
    private var f: ConsoleJSON { peer.format }
    private var recordingTime: String {
        let seconds = Int(s.number("seconds"))
        return String(format: "REC %02d:%02d  #%d", seconds / 60, seconds % 60, Int(s.number("part")))
    }
    private var state: String {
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
        if f.string("output") != "file" { return "RTSP" }
        return peer.ready ? consoleText("就绪", "Ready") : consoleText("未就绪", "Not ready")
    }
    private var warning: String {
        if !s.string("error").isEmpty { return s.string("error") }
        if d.number("heat") >= 2 { return consoleText("高温", "Hot") }
        if (0...2e9).contains(s.number("freeBytes", -1)) { return consoleText("空间不足", "Low disk") }
        if (0...15).contains(d.number("battery", -1)) { return consoleText("低电量", "Low battery") }
        return d.number("heat") == 1 ? consoleText("温热", "Warm") : ""
    }
    private var movieRate: Double { f.number("recordingBitrate", f.number("bitrate")) }
    private var performance: String {
        if s.flag("recording") {
            return String(format: "%.1f fps   %.1f Mb/s   Δ%.0f", d.number("actualFps"), d.number("mbps"), d.number("gaps"))
        }
        return f.string("resolution").replacingOccurrences(of: "3840x2160", with: "4K")
            + String(format: "   %.0f fps   %.0f Mb/s", f.number("fps"), f.string("output") == "file" ? movieRate : f.number("bitrate"))
    }
    private var space: String {
        guard let bytes = s["freeBytes"] as? NSNumber else { return "— GB" }
        let free = bytes.doubleValue
        return String(format: "%.1f GB  ≈%.1fh", free / 1e9, free / 450e6 / max(1, movieRate))
    }
    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                Color.black
                if let image = peer.frame {
                    Image(uiImage: image).resizable().scaledToFit()
                } else {
                    VStack(spacing: 7) {
                        Image(systemName: peer.quality == 0 ? "eye.slash" : "video.slash").font(.title2)
                        Text(peer.problem.isEmpty ? (peer.quality == 0 ? consoleText("取景已关闭", "View off") :
                            consoleText("等待画面", "Waiting for preview")) : peer.id)
                    }.foregroundColor(.secondary)
                }
                VStack {
                    HStack {
                        Text(peer.name).bold()
                        Spacer()
                        Text("● " + state).foregroundColor(peer.active || peer.stopReceipt == .failed ? Theme.liveRed : peer.ready ? Theme.liveGreen : Theme.accent)
                            .shadow(color: .black, radius: 2)
                    }.padding(8).background(Color.black.opacity(0.62))
                    Spacer()
                    if peer.problem.isEmpty {
                        HStack {
                            Text(performance)
                            Spacer()
                            if let clock = peer.clock { Text(String(format: "±%.1f ms", clock.uncertainty)).foregroundColor(Theme.accent) }
                            Image(systemName: model.expanded == nil ? "arrow.up.left.and.arrow.down.right" : "arrow.down.right.and.arrow.up.left")
                        }.padding(8).background(Color.black.opacity(0.62))
                    }
                }
            }.font(.system(size: 13, weight: .semibold).monospacedDigit())
            .contentShape(Rectangle()).onTapGesture { model.expanded = model.expanded == nil ? peer.id : nil }
            Button { panel = .details(peer) } label: {
                HStack {
                    if peer.problem.isEmpty {
                        Label(space, systemImage: "externaldrive")
                        Spacer()
                        Text(warning.isEmpty ? consoleText("正常", "OK") : warning)
                            .foregroundColor(warning.isEmpty ? .secondary : Theme.accent)
                        Label(peer.powerLabel, systemImage: peer.powerIcon)
                            .foregroundColor((peer.battery ?? 100) <= 15 ? Theme.liveRed : .white)
                    } else { Text(consoleText("在相机菜单中配对控制台", "Pair console in camera menu")); Spacer() }
                    Image(systemName: "chevron.right").foregroundColor(.secondary)
                }.font(.system(size: 12, weight: .medium).monospacedDigit()).padding(.horizontal, 10).frame(height: 29)
            }.buttonStyle(.plain)
            HStack(spacing: 6) {
                Button { panel = .settings([peer]) } label: { Label(consoleText("参数", "Adjust"), systemImage: "slider.horizontal.3") }
                    .disabled(!peer.problem.isEmpty)
                Menu {
                    ForEach(0..<3) { i in
                        Button { peer.quality = i } label: {
                            let names = [consoleText("关闭取景", "Off"), "320 × 180", "640 × 360"]
                            if peer.quality == i { Label(names[i], systemImage: "checkmark") } else { Text(names[i]) }
                        }
                    }
                    Button { panel = .details(peer) } label: { Label(consoleText("详情", "Details"), systemImage: "info.circle") }
                    Button(role: .destructive) { removing = peer } label: { Label(consoleText("移除机位", "Remove camera"), systemImage: "trash") }
                } label: {
                    Label(consoleText("取景", "View"), systemImage: peer.quality == 0 ? "eye.slash" : "eye")
                        .foregroundColor(peer.quality == 2 ? Theme.accent : .white)
                }
                Spacer(minLength: 0)
                Button {
                    if peer.active { stopping = [peer] }
                    else { model.run([peer], path: "recording", payload: ["recording": true]) }
                } label: {
                    Label(peer.active ? consoleText("停止", "Stop") : consoleText("录制", "Rec"),
                          systemImage: peer.active ? "stop.fill" : "circle.fill").foregroundColor(Theme.liveRed)
                }.disabled(!peer.active && !peer.ready)
            }.padding(.horizontal, 6).padding(.bottom, 5).disabled(model.busy)
        }.frame(maxWidth: .infinity).background(Color(white: 0.075))
        .clipShape(RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(peer.active ? Theme.liveRed : Theme.hairline, lineWidth: peer.active ? 2 : 1))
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
                Text(consoleText("相机选择 MP4，打开「配对多机控制台」，允许上方地址取景与控制。",
                                 "On the camera select MP4, then Pair console and approve this address.")).font(.footnote)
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
    @State private var alias = ""
    @ObservedObject var peer: ConsolePeer
    var body: some View {
        let d = peer.director, s = peer.disk
        List {
            Text(peer.identity + "    " + peer.id).font(.headline.monospacedDigit())
            if !peer.identity.isEmpty {
                HStack {
                    TextField(consoleText("机位名称，如左侧球门", "Camera name, e.g. Left goal"), text: $alias)
                        .onSubmit { peer.rename(alias) }
                    Button(consoleText("保存名称", "Save name")) { peer.rename(alias); alias = peer.alias }.buttonStyle(.borderless)
                }.onAppear { alias = peer.alias }
            }
            if !peer.problem.isEmpty { Text(peer.problem).foregroundColor(.orange) }
            Text("\(peer.format.string("resolution"))   \(Int(peer.format.number("fps"))) fps   GOP \(Int(peer.format.number("gop")))")
            Text(s.string("folder") + "  ·  " + s.string("segment"))
            if s["freeBytes"] != nil { Text(String(format: "%.1f / %.1f GB", s.number("freeBytes") / 1e9, s.number("totalBytes") / 1e9)) }
            if !d.string("sessionID").isEmpty { Text(d.string("sessionID")).font(.caption.monospacedDigit()) }
            if !s.string("file").isEmpty { Text(s.string("file")).font(.caption).textSelection(.enabled) }
            Text(consoleText("帧数 / 估算缺帧", "Frames / estimated lost") + String(format: "   %.0f / %.0f", d.number("frames"), d.number("gaps")))
            Text(consoleText("最大帧间隔", "Largest frame gap") + String(format: "   %.2f ms", d.number("maxGapMs")))
            if d.number("firstAt") > 0 && d.number("startAt") > 0 {
                Text(consoleText("首帧与预约时间差", "First frame vs target") + String(format: "   %+.2f ms", d.number("firstAt") - d.number("startAt")))
            }
        }.navigationTitle(peer.name)
    }
}

private struct CameraAdjustments: View {
    @ObservedObject var model: ConsoleModel
    let peers: [ConsolePeer]
    @State private var camera = ConsoleJSON()
    @State private var problem = ""
    @State private var input = [String: String]()
    private var peer: ConsolePeer { peers[0] }
    private var d: ConsoleJSON { peer.director }
    private var f: ConsoleJSON { peer.format }
    private var formats: [ConsoleJSON] { f["formats"] as? [ConsoleJSON] ?? [] }
    private func apply(_ route: String, _ key: String, _ value: Any) {
        model.run(peers, path: route, payload: [key: value])
    }
    private func choose(_ title: String, _ route: String, _ key: String, _ choices: [Any], labels: [String]? = nil) -> some View {
        let state = route == "camera" ? camera : route == "director" ? d : route == "stream" ? f : peer.disk
        let current = state[key].map { value in
            if ["hdr", "rotated180", "stabilization"].contains(key) { return String(state.flag(key)) }
            return String(describing: value)
        } ?? "—"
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
    private func number(_ title: String, _ route: String, _ key: String, _ current: Double, integer: Bool = false) -> some View {
        HStack {
            Text(title)
            Spacer()
            TextField(String(format: "%g", current), text: Binding(get: { input[key] ?? "" }, set: { input[key] = $0 }))
                .multilineTextAlignment(.trailing).frame(width: 90)
                .keyboardType(integer ? .numberPad : .numbersAndPunctuation)
            Button(consoleText("应用", "Set")) {
                guard let x = Double((input[key] ?? "").replacingOccurrences(of: ",", with: ".")), x.isFinite,
                      abs(x) < 1e7, !integer || x.rounded() == x else {
                    model.note(consoleText("请检查数值", "Check value")); return
                }
                if integer { apply(route, key, Int(x)) } else { apply(route, key, x) }
                input[key] = nil
            }.disabled(input[key]?.isEmpty != false).buttonStyle(.borderless)
        }
    }
    @ViewBuilder private var lens: some View {
        let lenses = (camera["lenses"] as? [ConsoleJSON] ?? []).filter { $0.flag("selectable") }
        if peers.count == 1 {
            choose(consoleText("镜头", "Lens"), "camera", "lens", lenses.map { $0.string("id") },
                   labels: lenses.map { $0.string("kind") + " · " + $0.string("id") })
        }
        number(consoleText("变焦", "Zoom") + String(format: "  %g – %g", camera.number("minZoom"), camera.number("maxZoom")),
               "camera", "zoom", camera.number("zoom"))
        choose(consoleText("对焦", "Focus"), "camera", "focus", ["auto" as Any] + (0...10).map { Double($0)/10 })
        choose(consoleText("白平衡", "White balance"), "camera", "whiteBalance", camera["whiteBalances"] as? [String] ?? [])
    }
    @ViewBuilder private var image: some View {
        choose(consoleText("快门", "Shutter"), "director", "shutter", [0,60,100,120,250,500,1000,2000],
               labels: [consoleText("自动", "Auto"), "1/60", "1/100", "1/120", "1/250", "1/500", "1/1000", "1/2000"])
        number("ISO", "director", "iso", d.number("iso"), integer: true)
        number(consoleText("曝光补偿", "Exposure bias"), "director", "ev", d.number("ev"))
        let filters = d["filters"] as? [Int] ?? []
        let names = [0: consoleText("原色", "Off"), 1: consoleText("黑白", "Mono"), 4: consoleText("怀旧", "Sepia")]
        choose(consoleText("滤镜", "Filter"), "director", "filter", filters, labels: filters.map { names[$0] ?? String($0) })
        let toggles = [consoleText("开", "On"), consoleText("关", "Off")]
        choose("180°", "camera", "rotated180", [true,false], labels: toggles)
        choose(consoleText("防抖", "Stabilization"), "director", "stabilization", [true,false], labels: toggles)
        choose("HDR", "director", "hdr", [true,false], labels: toggles)
    }
    @ViewBuilder private var format: some View {
        choose(consoleText("分辨率", "Resolution"), "stream", "resolution", formats.map { $0.string("resolution") })
        let selected = formats.first { $0.string("resolution") == f.string("resolution") }
        choose(consoleText("帧率", "Frame rate"), "stream", "fps", selected?["fps"] as? [Int] ?? [])
        number("RTSP Mbps", "stream", "bitrate", f.number("bitrate"), integer: true)
        if let maximum = peers.map({ Int($0.format.number("maxRecordingBitrate")) }).min(), maximum > 0 {
            let rates = Set(RecordingRate.choices.filter { $0 <= maximum } + [maximum, Int(f.number("recordingBitrate"))])
            choose("MP4 Mbps", "stream", "recordingBitrate", rates.filter { $0 > 0 && $0 <= maximum }.sorted())
                .disabled(peers.contains { $0.active || $0.format.flag("streaming") || $0.disk.flag("stopping") })
        }
        number("GOP", "stream", "gop", f.number("gop"), integer: true)
        choose(consoleText("录制分段", "File split"), "recording", "segment", MovieSegment.allCases.map(\.rawValue),
               labels: MovieSegment.allCases.map(\.title))
    }
    var body: some View {
        Form {
            if !problem.isEmpty { Text(problem) }
            else if camera.isEmpty { ProgressView() }
            else {
                Section(consoleText("镜头与对焦", "Lens & focus")) { lens }
                Section(consoleText("画面", "Image")) { image }
                Section(consoleText("录制", "Recording")) { format }
            }
        }.disabled(model.busy)
        .navigationTitle(model.statusLine.isEmpty ? (peers.count == 1 ? peer.name : consoleText("统一参数", "Adjust all")) : model.statusLine)
        .task(id: model.busy) {
            guard !model.busy else { return }
            do {
                _ = try await peer.client.verify(peer.identity)
                camera = try await peer.client.request("camera")
                problem = ""
            } catch { if !Task.isCancelled { problem = consoleText("请检查连接和相机配对", "Check camera connection and pairing") } }
        }
    }
}
