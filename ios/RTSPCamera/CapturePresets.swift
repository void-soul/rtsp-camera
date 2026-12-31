import Foundation

/// Version 1 is shared with Android. Only the six video fields are sent to /stream.
struct CapturePreset: Codable, Equatable, Identifiable {
    var version = 1
    var name: String
    let resolution: String
    let fps: Int
    let bitrate: Int
    let recordingBitrate: Int
    let gop: Int
    let adaptiveBitrate: Bool
    let shutter: Int
    let stabilization: Bool
    var codec: String?
    var orientation: String?
    var id: String { name }

    static func builtins(chinese: Bool) -> [Self] {
        [
            Self(name: chinese ? "足球" : "Football", resolution: "1920x1080", fps: 60, bitrate: 25,
                 recordingBitrate: 60, gop: 5, adaptiveBitrate: true, shutter: 500, stabilization: false),
            Self(name: chinese ? "室内" : "Indoor", resolution: "1920x1080", fps: 30, bitrate: 12,
                 recordingBitrate: 30, gop: 15, adaptiveBitrate: false, shutter: 100, stabilization: false),
            Self(name: chinese ? "直播" : "Live", resolution: "1920x1080", fps: 30, bitrate: 6,
                 recordingBitrate: 20, gop: 30, adaptiveBitrate: true, shutter: 0, stabilization: false),
            Self(name: chinese ? "长时间" : "Long session", resolution: "1280x720", fps: 30, bitrate: 3,
                 recordingBitrate: 10, gop: 30, adaptiveBitrate: true, shutter: 0, stabilization: false)
        ]
    }

    var stream: ConsoleJSON {
        ["resolution": resolution, "fps": fps, "bitrate": bitrate, "recordingBitrate": recordingBitrate,
         "gop": gop, "adaptiveBitrate": adaptiveBitrate]
    }

    var valid: Bool {
        guard version == 1, (1...40).contains(name.utf16.count),
              name.rangeOfCharacter(from: .controlCharacters) == nil,
              !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              resolution.range(of: #"^[1-9][0-9]{0,4}x[1-9][0-9]{0,4}$"#, options: .regularExpression) != nil,
              (1...240).contains(fps), shutter == 0 || (fps...8000).contains(shutter),
              codec == nil || codec == "h264" || codec == "h265",
              orientation == nil || CaptureOrientation(rawValue: orientation ?? "") != nil,
              let body = try? JSONSerialization.data(withJSONObject: stream)
        else { return false }
        return StreamUpdate.parse(body)?.valid == true
    }

    static func parse(_ text: String) -> Self? {
        guard text.utf16.count <= 4096,
              var p = try? JSONDecoder().decode(Self.self, from: Data(text.utf8)) else { return nil }
        p.name = p.name.trimmingCharacters(in: .whitespacesAndNewlines)
        return p.valid ? p : nil
    }

    static func snapshot(_ stream: ConsoleJSON, _ director: ConsoleJSON) throws -> Self {
        var fields = stream
        fields["name"] = ""
        fields["version"] = 1
        fields["shutter"] = director["shutterDenominator"]
        fields["stabilization"] = director["stabilization"]
        return try JSONDecoder().decode(Self.self, from: JSONSerialization.data(withJSONObject: fields))
    }

    static func idle(_ s: ConsoleJSON) -> Bool {
        s["ready"] as? Bool == true &&
            ["streaming", "recording", "starting", "stopping"].allSatisfy { s[$0] as? Bool == false }
    }

    func issue(_ s: ConsoleJSON, _ d: ConsoleJSON) -> String? {
        guard Self.idle(s) else { return "busy" }
        if let codec, s["codec"] as? String != codec { return "codec" }
        if let orientation, s["orientation"] as? String != orientation { return "orientation" }
        let formats = s["formats"] as? [ConsoleJSON] ?? []
        guard s["recordingBitrate"] != nil, formats.contains(where: {
            $0["resolution"] as? String == resolution && ($0["fps"] as? [Int])?.contains(fps) == true
        }) else { return "format" }
        // Other formats have different caps. Their limits are checked atomically by /stream.
        if s["resolution"] as? String == resolution, s["fps"] as? Int == fps,
           bitrate > (s["maxBitrate"] as? Int ?? 60) || recordingBitrate > (s["maxRecordingBitrate"] as? Int ?? 0) {
            return "bitrate"
        }
        guard (d["shutterOptions"] as? [Int])?.contains(shutter) == true else { return "shutter" }
        if stabilization && (d["stabilizationSupported"] as? Bool ?? d["stabilization"] as? Bool) != true {
            return "stabilization"
        }
        return nil
    }

    func matches(_ s: ConsoleJSON) -> Bool {
        s["resolution"] as? String == resolution && s["fps"] as? Int == fps &&
            s["bitrate"] as? Int == bitrate && s["recordingBitrate"] as? Int == recordingBitrate &&
            s["gop"] as? Int == gop && s["adaptiveBitrate"] as? Bool == adaptiveBitrate
    }
}

#if os(iOS)
import SwiftUI
import UIKit

private struct PresetIssue: Error {
    let key: String
    init(_ key: String) { self.key = key }
}

private func presetError(_ error: Error) -> String {
    let key: String
    switch error {
    case let issue as PresetIssue: key = issue.key
    case ConsoleError.http(409): key = "busy"
    case ConsoleError.http(422): key = "format"
    case ConsoleError.identity: return consoleText("机位已更换", "Camera changed")
    default: key = ""
    }
    switch key {
    case "busy": return consoleText("相机忙，请先停止推流和录制", "Camera busy. Stop streaming and recording first.")
    case "codec": return consoleText("请先切换编码格式", "Set codec first")
    case "orientation": return consoleText("请先切换拍摄方向", "Set capture orientation first")
    case "format": return consoleText("相机不支持此参数组合", "Unsupported settings")
    case "bitrate": return consoleText("码率超出设备上限", "Bitrate exceeds camera limit")
    case "shutter": return consoleText("快门不支持", "Unsupported shutter")
    case "stabilization": return consoleText("防抖不支持", "Stabilization unavailable")
    default: return consoleText("未确认，请核对相机设置", "Unconfirmed. Check camera settings.")
    }
}

@MainActor private struct PresetTarget {
    let client: ConsoleClient?
    let identity: String

    @discardableResult
    func request(_ path: String, _ body: ConsoleJSON? = nil) async throws -> ConsoleJSON {
        try Task.checkCancellation()
        guard UIApplication.shared.applicationState == .active else { throw PresetIssue("busy") }
        if let client {
            guard !identity.isEmpty else { throw ConsoleError.identity }
            if body != nil { _ = try await client.verify(identity) }
            let response = try await client.request(path, body)
            if body == nil, response.string("cameraID") != identity { throw ConsoleError.identity }
            return response
        }
        let command: CameraCommand
        let data = try body.map { try JSONSerialization.data(withJSONObject: $0) }
        if path == "camera" { command = .snapshot }
        else if path == "director" { command = .director(data) }
        else if let data {
            guard let update = StreamUpdate.parse(data) else { throw PresetIssue("format") }
            command = .stream(update)
        } else { command = .stream(nil) }
        guard let reply = SyncService.shared.cameraHandler?(command) else { throw PresetIssue("busy") }
        guard reply.code.hasPrefix("2") else { throw ConsoleError.http(Int(reply.code.prefix(3)) ?? 500) }
        guard let result = try JSONSerialization.jsonObject(with: reply.body) as? ConsoleJSON else {
            throw ConsoleError.invalid
        }
        return result
    }

    func saveCurrent() async throws -> CapturePreset {
        let stream = try await request("stream")
        let director = try await request("director")
        return try CapturePreset.snapshot(stream, director)
    }

    private func confirm(_ p: CapturePreset, image: Bool) async throws {
        for _ in 0..<15 {
            try await Task.sleep(nanoseconds: 200_000_000)
            let stream = try await request("stream")
            guard CapturePreset.idle(stream), p.matches(stream) else { continue }
            let camera = try await request("camera")
            guard camera.flag("ready") else { continue }
            let d = try await request("director")
            if let issue = p.issue(stream, d) { throw PresetIssue(issue) }
            if !image || (d["shutterDenominator"] as? Int == p.shutter && d["stabilization"] as? Bool == p.stabilization) {
                return
            }
        }
        throw PresetIssue("timeout")
    }

    func apply(_ p: CapturePreset) async -> String {
        let prefix = client.map { $0.ip + " · " } ?? ""
        do {
            let stream = try await request("stream")
            let d = try await request("director")
            if let issue = p.issue(stream,d) { throw PresetIssue(issue) }
            let camera = try await request("camera")
            guard camera.flag("ready") else { throw PresetIssue("busy") }
            try await request("stream",p.stream)
            try await confirm(p, image: false)
            try await request("director",["shutter": p.shutter])
            try await request("director",["stabilization": p.stabilization])
            try await confirm(p, image: true)
            return prefix + consoleText("已确认","Confirmed")
        } catch { return prefix + presetError(error) }
    }
}

private extension CapturePreset {
    var summary: String {
        let on = consoleText("开","On"), off = consoleText("关","Off")
        let speed = shutter == 0 ? consoleText("自动", "Auto") : "1/\(shutter)"
        let direction = orientation.flatMap { CaptureOrientation(rawValue: $0)?.title }
        let required = [codec?.uppercased(), direction].compactMap { $0 }.joined(separator: " · ")
        var lines = ["\(resolution) · \(fps) fps · GOP \(gop)", "RTSP \(bitrate) Mbps · MP4 \(recordingBitrate) Mbps",
                     consoleText("自适应码率 ", "Adaptive bitrate ") + (adaptiveBitrate ? on : off),
                     consoleText("快门 ", "Shutter ") + speed,
                     consoleText("防抖 ", "Stabilization ") + (stabilization ? on : off)]
        if !required.isEmpty { lines.append(consoleText("需先选择 ", "Requires ") + required) }
        return lines.joined(separator: "\n")
    }
}

@MainActor struct CapturePresets: View {
    let peers: [ConsolePeer]
    init(peers: [ConsolePeer] = []) { self.peers = peers }
    @Environment(\.dismiss) private var dismiss
    @AppStorage("capturePresets.v1") private var saved = Data()
    @State private var selected: CapturePreset?
    @State private var editing: CapturePreset?
    @State private var result = ""
    @State private var job: Task<Void, Never>?
    private var custom: [CapturePreset] {
        ((try? JSONDecoder().decode([CapturePreset].self, from: saved)) ?? []).filter(\.valid)
    }
    private var targets: [PresetTarget] {
        if peers.isEmpty { return [PresetTarget(client: nil, identity: "")] }
        return peers.map { PresetTarget(client: $0.client, identity: $0.identity) }
    }

    private func persist(_ presets: [CapturePreset]) {
        if let data = try? JSONEncoder().encode(presets) { saved = data }
    }
    private func saveCurrent() {
        let first = targets[0]
        job = Task {
            defer { job = nil }
            do { editing = try await first.saveCurrent() }
            catch { result = presetError(error) }
        }
    }
    private func apply(_ preset: CapturePreset) {
        let list = targets
        job = Task {
            defer { job = nil }
            let results = await withTaskGroup(of: String.self) { group in
                for target in list { group.addTask { await target.apply(preset) } }
                var rows = [String]()
                for await row in group { rows.append(row) }
                return rows.sorted()
            }
            guard !Task.isCancelled else { return }
            for peer in peers { peer.refreshControls() }
            result = results.joined(separator: "\n")
        }
    }
    private func row(_ preset: CapturePreset) -> some View {
        HStack {
            Button { selected = preset } label: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(preset.name).font(.headline)
                    Text("\(preset.resolution) · \(preset.fps) fps · GOP \(preset.gop)")
                        .font(.caption).foregroundColor(.secondary)
                }
            }
            Spacer()
            Button {
                if let json = try? JSONEncoder().encode(preset) {
                    UIPasteboard.general.string = String(decoding: json, as: UTF8.self)
                    result = consoleText("已复制预设 JSON","Preset JSON copied")
                }
            } label: { Image(systemName: "doc.on.doc").frame(width: 40, height: 40) }
                .accessibilityLabel(consoleText("复制 JSON","Copy JSON"))
        }.buttonStyle(.borderless)
    }

    var body: some View {
        List {
            Section {
                Button(action: saveCurrent) {
                    Label(peers.count > 1 ? consoleText("保存首台设置 · ", "Save first camera · ") + peers[0].id
                        : consoleText("保存当前设置", "Save current settings"), systemImage: "plus")
                }
                Button {
                    if let value = CapturePreset.parse(UIPasteboard.general.string ?? "") { editing = value }
                    else { result = consoleText("无效的预设 JSON", "Invalid preset JSON") }
                } label: { Label(consoleText("从剪贴板导入","Import from clipboard"), systemImage: "doc.on.clipboard") }
            }
            if !custom.isEmpty {
                Section(consoleText("我的预设","My presets")) {
                    ForEach(custom) { row($0) }.onDelete { offsets in
                        var items = custom
                        items.remove(atOffsets: offsets)
                        persist(items)
                    }
                }
            }
            Section(consoleText("内置预设","Built-in presets")) {
                ForEach(CapturePreset.builtins(chinese: L.language == "zh")) { row($0) }
            }
        }
        .navigationTitle(consoleText("拍摄预设","Capture presets"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if peers.isEmpty { Button(consoleText("完成","Done")) { dismiss() } }
        }
        .disabled(job != nil)
        .interactiveDismissDisabled(job != nil)
        .overlay { if job != nil { ProgressView().padding().background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12)) } }
        .onDisappear { job?.cancel() }
        .sheet(item: $editing) { preset in
            PresetName(preset: preset, existing: Set(custom.map(\.name))) { item in
                persist(custom.filter { $0.name != item.name } + [item])
            }
        }
        .alert(selected?.name ?? "", isPresented: Binding(get: { selected != nil }, set: { if !$0 { selected = nil } }),
               presenting: selected) { preset in
            Button(consoleText("应用到 \(targets.count) 台", "Apply to \(targets.count)")) { apply(preset) }
            Button(consoleText("取消","Cancel"), role: .cancel) {}
        } message: { preset in
            Text(preset.summary + "\n\n" + consoleText("将按机位校验并切换到手动参数。失败后请核对已生效的设置。",
                "Each camera is checked separately and switches to manual settings. Check for partial changes if a camera fails."))
        }
        .alert(consoleText("拍摄预设","Capture presets"), isPresented: Binding(get: { !result.isEmpty }, set: { if !$0 { result = "" } })) {
            Button(consoleText("好","OK")) { result = "" }
        } message: { Text(result) }
    }
}

private struct PresetName: View {
    let preset: CapturePreset
    let existing: Set<String>
    let save: (CapturePreset) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    private var value: CapturePreset {
        var p = preset
        p.name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        return p
    }
    var body: some View {
        NavigationView {
            Form {
                TextField(consoleText("预设名称","Preset name"), text: $name)
                Text(preset.summary)
                Button(existing.contains(value.name) ? consoleText("覆盖同名预设","Replace existing preset") : consoleText("保存","Save")) {
                    save(value)
                    dismiss()
                }.disabled(!value.valid)
            }
            .onAppear { name = preset.name }
            .navigationTitle(consoleText("保存预设","Save preset"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(consoleText("取消","Cancel")) { dismiss() } }
        }.navigationViewStyle(.stack)
    }
}
#endif
