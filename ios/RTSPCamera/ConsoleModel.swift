import SwiftUI
import Network
import ImageIO

func consoleText(_ zh: String, _ en: String) -> String { L.language == "zh" ? zh : en }

private func consoleError(_ error: Error) -> String {
    switch error {
    case ConsoleError.http(403): return consoleText("无法访问相机", "Camera access denied")
    case ConsoleError.http(409): return consoleText("相机忙", "Camera busy")
    case ConsoleError.http(422): return consoleText("参数不支持或预约过期", "Unsupported or expired")
    case ConsoleError.identity: return consoleText("设备已更换，请移除后重加", "Camera changed · remove and re-add")
    case ConsoleError.clock: return consoleText("校时误差过大", "Clock jitter")
    case ConsoleError.unavailable: return consoleText("请检查 MP4 录制设置", "Check MP4 settings")
    default: return consoleText("离线 · 重连中", "Offline · retrying")
    }
}

extension Dictionary where Key == String, Value == Any {
    func flag(_ key: String) -> Bool { self[key] as? Bool == true }
    func number(_ key: String, _ fallback: Double = 0) -> Double { (self[key] as? NSNumber)?.doubleValue ?? fallback }
    func string(_ key: String) -> String { self[key] as? String ?? "" }
}

/// Keep camera IDs strictly as command values, including on older peers that
/// only send a lens kind. Number duplicates before filtering unavailable lenses.
struct ConsoleLenses {
    struct Option: Identifiable {
        let id: String
        var title: String
        let selectable: Bool
    }
    let options: [Option]
    let selected: String
    let current: String

    init(_ camera: ConsoleJSON) {
        let lenses = camera["lenses"] as? [ConsoleJSON] ?? []
        let nameKey = consoleText("name", "nameEn")
        var seen = Set<String>()
        var rows = [Option]()
        var focalLengths = [String: String]()
        for lens in lenses {
            let id = lens.string("id")
            guard !id.isEmpty, seen.insert(id).inserted else { continue }
            let kind = CapabilityCatalog.names(for: lens.string("kind"))
            let name = lens.string(nameKey).trimmingCharacters(in: .whitespacesAndNewlines)
            let title = name.isEmpty || name == id ? consoleText(kind.zh, kind.en) : name
            rows.append(Option(id: id, title: title, selectable: lens.flag("selectable")))
            let mm = lens.number("equivalentFocalLengthMm", lens.number("focalLengthMm"))
            if (0.1...5000).contains(mm) {
                focalLengths[id] = String(format: mm < 10 ? "%.1f mm" : "%.0f mm", mm)
            }
        }
        let groups = Dictionary(grouping: rows.indices, by: { rows[$0].title })
        for indices in groups.values where indices.count > 1 {
            let sizes = indices.compactMap { focalLengths[rows[$0].id] }
            let distinct = Set(sizes).count == indices.count
            for (n, index) in indices.enumerated() {
                rows[index].title += distinct ? " · " + sizes[n] : " \(n + 1)"
            }
        }
        let id = camera.string("lens")
        selected = id
        options = rows
        current = rows.first { $0.id == id }?.title ?? "—"
    }
}

// Keep image changes local to one tile. A hidden tile still reports recording health.
@MainActor final class ConsolePeer: ObservableObject, Identifiable {
    let client: ConsoleClient
    nonisolated var id: String { client.ip }
    @Published var identity: String
    @Published var alias = ""
    @Published var director = ConsoleJSON()
    @Published var disk = ConsoleJSON()
    @Published var lens = ConsoleJSON() {
        didSet { lensTitle = ConsoleLenses(lens).current }
    }
    private(set) var lensTitle = "—"
    var tileVisible = false
    var inspecting = false {
        didSet {
            if inspecting { refreshControls() }
        }
    }
    // Don't let a status request that started before a command overwrite its readback.
    private var controlRevision = 0
    private(set) var awaitingControls = false
    func refreshControls() {
        controlRevision &+= 1
        awaitingControls = true
        nextStatus = 0
    }
    @Published var format = ConsoleJSON()
    @Published var problem = consoleText("连接中", "Connecting")
    @Published var frame: UIImage?
    @Published var quality: Int {
        didSet {
            guard oldValue != quality else { return }
            UserDefaults.standard.set(quality, forKey: "console.quality." + id)
            updatePreview()
        }
    }
    @Published var clock: ConsoleClock?
    var shown = false {
        didSet { if shown != oldValue { updatePreview() } }
    }

    // Android can report a battery measurement. iOS only exposes a thermal state.
    var batteryTemperature: Double? {
        guard problem.isEmpty, let n = director["batteryTempC"] as? NSNumber,
              CFGetTypeID(n) != CFBooleanGetTypeID(), (-50.0...100.0).contains(n.doubleValue) else { return nil }
        return n.doubleValue
    }
    var thermalState: Int? {
        guard problem.isEmpty, let n = director["heat"] as? NSNumber,
              CFGetTypeID(n) != CFBooleanGetTypeID(), (0.0...3.0).contains(n.doubleValue),
              n.doubleValue.rounded() == n.doubleValue else { return nil }
        return n.intValue
    }
    var thermalLabel: String {
        switch thermalState {
        case 0: return consoleText("正常", "Normal")
        case 1: return consoleText("偏热", "Warm")
        case 2: return consoleText("高温", "Hot")
        case 3: return consoleText("临界", "Critical")
        default: return "—"
        }
    }
    var temperatureLabel: String {
        if let t = batteryTemperature {
            return consoleText("电池 ", "Batt ") + String(format: "%.1f°C", t)
        }
        return consoleText("热状态 ", "Thermal ") + thermalLabel
    }
    var battery: Int? {
        guard problem.isEmpty, let value = director["battery"] as? Int, (0...100).contains(value) else { return nil }
        return value
    }
    var powerLabel: String { battery.map { "\($0)%" } ?? "—" }
    var powerIcon: String {
        if director.flag("charging") { return "battery.100.bolt" }
        switch battery ?? 0 {
        case 88...: return "battery.100"
        case 63...: return "battery.75"
        case 38...: return "battery.50"
        case 16...: return "battery.25"
        default: return "battery.0"
        }
    }
    @Published private(set) var stopReceipt: StopReceipt?
    private var diskRevision = 0
    private var needsFile = false
    private var stoppingTake = ""
    var active: Bool { disk.flag("starting") || disk.flag("recording") }
    var ready: Bool { problem.isEmpty && disk.flag("ready") && format.string("output") == "file" }
    var rtsp: Bool { format.string("output") == "rtsp" }
    var streaming: Bool { rtsp && (format.flag("streaming") || format.flag("starting")) }
    var streamReady: Bool { rtsp && problem.isEmpty && format.flag("ready") && !format.flag("stopping") && !active }
    var name: String {
        if !alias.isEmpty { return alias }
        let camera = disk.string("cameraName")
        return camera.isEmpty ? (identity.isEmpty ? id : identity) : camera
    }

    func rename(_ value: String) {
        guard !identity.isEmpty else { return }
        alias = String(value.trimmingCharacters(in: .whitespacesAndNewlines).prefix(20))
        UserDefaults.standard.set(alias, forKey: "console.alias." + identity)
    }
    var nextStatus = 0.0
    var changed: () -> Void = {}
    private var poll: Task<Void, Never>?
    private var preview: Task<Void, Never>?

    init(_ client: ConsoleClient) {
        self.client = client
        let level = UserDefaults.standard.object(forKey: "console.quality." + client.ip) as? Int
        quality = level.flatMap { (0...2).contains($0) ? $0 : nil } ?? 1
        let saved = UserDefaults.standard.string(forKey: "console.id." + client.ip) ?? ""
        identity = saved
        alias = UserDefaults.standard.string(forKey: "console.alias." + saved) ?? ""
    }

    func stop() async -> StopReceipt {
        stoppingTake = disk.string("takeID")
        needsFile = disk.flag("recording") || disk.flag("stopping")
        stopReceipt = .pending
        changed()
        defer { nextStatus = 0; changed() }
        do {
            guard !identity.isEmpty else { throw ConsoleError.identity }
            _ = try await client.verify(identity)
            // Never replay a stop after a timeout: a new take may already be running.
            var body: ConsoleJSON = ["recording": false]
            if !stoppingTake.isEmpty { body["takeID"] = stoppingTake }
            try await client.request("recording", body)
            let deadline = ConsoleClock.now + 6500
            while ConsoleClock.now < deadline {
                do {
                    let snapshot = try await client.request("recording")
                    guard stoppingTake.isEmpty || snapshot.string("takeID") == stoppingTake else { break }
                    try Task.checkCancellation()
                    let receipt = StopReceipt.check(snapshot, identity: identity, needsFile: needsFile)
                    if receipt == .failed { break }
                    diskRevision += 1
                    disk = snapshot
                    if receipt != .pending {
                        stopReceipt = receipt
                        return receipt
                    }
                } catch is URLError {
                    try Task.checkCancellation()
                }
                try await Task.sleep(nanoseconds: 200_000_000)
            }
        } catch { /* An interrupted command has no confirmed outcome. */ }
        stopReceipt = .failed
        return .failed
    }

    func pause() {
        poll?.cancel()
        poll = nil
        updatePreview()
    }

    // Separate tasks let control-only mode cancel an in-flight JPEG request and
    // clear the frame immediately without interrupting status and save receipts.
    private func updatePreview() {
        preview?.cancel()
        preview = nil
        frame = nil
        guard poll != nil, shown, quality > 0, problem.isEmpty else { return }
        let low = quality == 1
        preview = Task {
            var fresh = 0.0, stamp = -1.0
            while !Task.isCancelled {
                let result = try? await client.request("preview", low: low)
                guard !Task.isCancelled else { return }
                if let result, result.number("stamp") != stamp,
                   let image = await Self.decode(result.string("jpeg")) {
                    guard !Task.isCancelled else { return }
                    stamp = result.number("stamp")
                    fresh = ConsoleClock.now
                    frame = image
                } else if frame != nil && ConsoleClock.now - fresh > 2500 { frame = nil }
                try? await Task.sleep(nanoseconds: result == nil ? 300_000_000 : low ? 220_000_000 : 80_000_000)
            }
        }
    }

    func resume() {
        guard poll == nil else { return }
        nextStatus = 0
        poll = Task {
            while !Task.isCancelled {
                let now = ConsoleClock.now
                if now < nextStatus {
                    try? await Task.sleep(nanoseconds: 200_000_000)
                    continue
                }
                nextStatus = now + 1200
                let controls = controlRevision
                do {
                    let d = try await client.verify(identity)
                    let revision = diskRevision
                    let s = try await client.request("recording")
                    let f = try await client.request("stream")
                    try Task.checkCancellation()
                    guard controls == controlRevision else { continue }
                    guard s.string("cameraID") == d.string("cameraID"),
                          f.string("cameraID") == d.string("cameraID") else { throw ConsoleError.identity }
                    if identity.isEmpty {
                        identity = d.string("cameraID")
                        alias = UserDefaults.standard.string(forKey: "console.alias." + identity) ?? ""
                        UserDefaults.standard.set(identity, forKey: "console.id." + id)
                    }
                    director = d
                    if revision == diskRevision {
                        disk = s
                        // A slow disk or a lost response may resolve on a later poll.
                        if stopReceipt == .failed && (stoppingTake.isEmpty || s.string("takeID") == stoppingTake) {
                            let late = StopReceipt.check(s, identity: identity, needsFile: needsFile)
                            if late == .saved || late == .stopped { stopReceipt = late }
                        }
                    }
                    format = f
                    problem = ""
                    if shown && quality > 0 && preview == nil { updatePreview() }
                    changed()
                    // Lens readback is optional. Don't mark a recording offline if it times out.
                    if tileVisible || inspecting {
                        let camera = try? await client.request("camera")
                        try Task.checkCancellation()
                        guard controls == controlRevision else { continue }
                        lens = camera?.string("cameraID") == identity ? camera ?? [:] : [:]
                    }
                    awaitingControls = false
                    if inspecting { changed() }
                } catch {
                    if Task.isCancelled { return }
                    guard controls == controlRevision else { continue }
                    problem = consoleError(error)
                    updatePreview()
                    changed()
                    try? await Task.sleep(nanoseconds: 1_200_000_000)
                }
            }
        }
    }

    nonisolated private static func decode(_ jpeg: String) async -> UIImage? {
        guard !jpeg.isEmpty, let data = Data(base64Encoded: jpeg),
              let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                  kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceThumbnailMaxPixelSize: 640,
                  kCGImageSourceShouldCacheImmediately: true] as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }
}

@MainActor final class ConsoleModel: ObservableObject {
    @Published var matchName = ""
    @Published var peers = [ConsolePeer]()
    @Published var notice = ""
    var statusLine: String {
        if let peer = peers.first(where: { !$0.rtsp && $0.stopReceipt == .failed }) {
            return consoleText("未确认停止和保存 ", "Stop unconfirmed ") + peer.id
        }
        return notice
    }
    @Published var busy = false
    @Published var controlOnly = UserDefaults.standard.bool(forKey: "console.controlOnly") {
        didSet {
            UserDefaults.standard.set(controlOnly, forKey: "console.controlOnly")
            updateTiles()
        }
    }
    @Published var expanded: String?
    @Published var page = 0
    var lowest: Int? { peers.compactMap(\.battery).min() }
    var online: Int { peers.filter { $0.problem.isEmpty }.count }
    var current: [ConsolePeer] {
        if let expanded { return peers.filter { $0.id == expanded } }
        return Array(peers.dropFirst(page * 2).prefix(2))
    }
    @Published private(set) var addresses = ""
    private var addressTask: Task<Void, Never>?
    private var command: Task<Void, Never>?
    private var visible = false
    private var noticeTask: Task<Void, Never>?

    init() {
        for ip in UserDefaults.standard.stringArray(forKey: "console.peers") ?? [] { _ = add(ip) }
    }

    func setVisible(_ value: Bool) {
        visible = value
        addressTask?.cancel()
        if visible {
            addressTask = Task { [weak self] in
                while !Task.isCancelled {
                    let hosts = Utils.addresses().filter { SyncService.local($0.ip) }
                    self?.addresses = hosts.map(\.label).joined(separator: "    ")
                    try? await Task.sleep(nanoseconds: 5_000_000_000)
                }
            }
        } else { command?.cancel() }
        updateTiles()
        for peer in peers { value ? peer.resume() : peer.pause() }
    }

    func updateTiles() {
        let visibleIDs = Set(current.map(\.id))
        for peer in peers {
            peer.tileVisible = visible && visibleIDs.contains(peer.id)
            peer.shown = peer.tileVisible && !controlOnly
        }
    }

    func add(_ ip: String) -> Bool {
        guard peers.count < 8, !peers.contains(where: { $0.id == ip }),
              let client = ConsoleClient(ip) else { return false }
        let peer = ConsolePeer(client)
        peer.changed = { [weak self] in self?.objectWillChange.send() }
        peers.append(peer)
        if visible {
            expanded = nil
            page = (peers.count - 1) / 2
            updateTiles()
            peer.resume()
            save()
        }
        return true
    }

    func remove(_ peer: ConsolePeer) {
        peer.pause()
        peers.removeAll { $0.id == peer.id }
        UserDefaults.standard.removeObject(forKey: "console.id." + peer.id)
        UserDefaults.standard.removeObject(forKey: "console.quality." + peer.id)
        expanded = nil
        page = min(page, max(0, (peers.count - 1) / 2))
        updateTiles()
        save()
    }

    private func save() { UserDefaults.standard.set(peers.map(\.id), forKey: "console.peers") }

    func note(_ text: String) {
        noticeTask?.cancel()
        notice = text
        noticeTask = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: 4_000_000_000); self?.notice = "" } catch {}
        }
    }

    func stop(_ targets: [ConsolePeer]) {
        guard !busy, visible, !targets.isEmpty else {
            note(consoleText("未发送停止指令，请检查机位", "Stop not sent · check cameras"))
            return
        }
        busy = true
        noticeTask?.cancel()
        notice = consoleText("正在确认停止和保存…", "Confirming stop and save…")
        command = Task {
            defer { busy = false; command = nil }
            var failed = false
            var saved = 0
            await withTaskGroup(of: StopReceipt.self) { group in
                for peer in targets {
                    group.addTask { await peer.stop() }
                }
                for await receipt in group {
                    switch receipt {
                    case .saved: saved += 1
                    case .stopped: break
                    default: failed = true
                    }
                }
            }
            if failed {
                notice = ""
            } else {
                note(saved == 0 ? consoleText("已停止", "Stopped") :
                        consoleText("已停止，已保存 \(saved) 台", "Stopped · \(saved) saved"))
            }
        }
    }

    // All cameras must pass preflight. A lost acknowledgement after dispatch is ambiguous.
    func run(_ targets: [ConsolePeer], record: Bool = false, path: String? = nil, payload: ConsoleJSON = [:]) {
        guard !busy, !targets.isEmpty, visible else { return }
        let match = record || payload.flag("recording") ? matchName : ""
        busy = true
        let list = targets.map { ($0.client, $0.identity) }
        command = Task {
            defer { busy = false; command = nil }
            var errors = [String]()
            if path == nil {
                await withTaskGroup(of: (String, Result<ConsoleClock, Error>).self) { group in
                    for (client, id) in list {
                        group.addTask {
                            do { return (client.ip, .success(try await client.calibrate(id, recording: record, named: !match.isEmpty))) }
                            catch { return (client.ip, .failure(error)) }
                        }
                    }
                    for await (ip, result) in group {
                        do { targets.first { $0.id == ip }?.clock = try result.get() }
                        catch { errors.append(ip + " · " + consoleError(error)) }
                    }
                }
                guard !Task.isCancelled else { return }
                if let error = errors.first { note(error); return }
                if !record { note(consoleText("校时完成", "Clocks measured")); return }
            }
            guard !Task.isCancelled, visible else { return }
            let anchor = ConsoleClock.now
            let utc = Int64(Date().timeIntervalSince1970 * 1000)
            await withTaskGroup(of: String?.self) { group in
                for peer in targets {
                    let client = peer.client, id = peer.identity
                    let request = path == nil ? peer.clock?.payload(utc: utc, anchor: anchor) : payload
                    guard var fields = request else { errors.append(peer.id); continue }
                    if !match.isEmpty { fields["matchName"] = match }
                    let body = fields
                    group.addTask {
                        do {
                            if path != nil { _ = try await client.verify(id) }
                            // Starting through either API can change the camera's output.
                            // Don't silently do so if the user just switched modes there.
                            if body["streaming"] != nil || body["recording"] != nil {
                                let config = try await client.request("stream")
                                guard config.string("cameraID") == id else { throw ConsoleError.identity }
                                guard config.string("output") == (path == "stream" ? "rtsp" : "file") else {
                                    throw ConsoleError.http(409)
                                }
                            }
                            try await client.request(path ?? "director", body)
                            return nil
                        } catch { return client.ip + " · " + consoleError(error) }
                    }
                }
                for await error in group { if let error { errors.append(error) } }
            }
            guard !Task.isCancelled else { return }
            for peer in targets { peer.refreshControls() }
            if let error = errors.first { note(consoleText("未确认 ", "Unconfirmed ") + error) }
            else { note(record ? consoleText("已预约，请确认各机位 REC", "Armed · check REC") : consoleText("已发送", "Sent")) }
        }
    }
}

final class CameraDiscovery: NSObject, ObservableObject, NetServiceBrowserDelegate, NetServiceDelegate {
    private let browser = NetServiceBrowser()
    private var services = [String: NetService]()
    @Published var found = [String: String]()
    func start() {
        browser.delegate = self
        browser.searchForServices(ofType: "_rtspcam._tcp.", inDomain: "local.")
    }
    func stop() {
        browser.stop()
        for service in services.values { service.stop() }
        services.removeAll()
        found.removeAll()
    }
    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        services[service.name] = service
        service.delegate = self
        service.resolve(withTimeout: 3)
    }
    func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        services.removeValue(forKey: service.name)?.stop()
        found.removeValue(forKey: service.name)
    }
    func netServiceDidResolveAddress(_ sender: NetService) {
        guard sender.port == 9124 else { return }
        for data in sender.addresses ?? [] {
            guard data.count >= MemoryLayout<sockaddr_in>.size else { continue }
            var address = sockaddr_in()
            _ = withUnsafeMutableBytes(of: &address) { data.copyBytes(to: $0) }
            guard address.sin_family == AF_INET else { continue }
            let ip = String(cString: inet_ntoa(address.sin_addr))
            if SyncService.local(ip) { found[sender.name] = ip; break }
        }
    }
}
