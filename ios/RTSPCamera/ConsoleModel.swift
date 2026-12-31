import SwiftUI
import Network
import ImageIO

func consoleText(_ zh: String, _ en: String) -> String { L.language == "zh" ? zh : en }

private func consoleError(_ error: Error) -> String {
    switch error {
    case ConsoleError.http(403): return consoleText("等待相机配对", "Pair on camera")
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

// Keep image changes local to one tile. A hidden tile still reports recording health.
@MainActor final class ConsolePeer: ObservableObject, Identifiable {
    let client: ConsoleClient
    nonisolated var id: String { client.ip }
    @Published var identity: String
    @Published var alias = ""
    @Published var director = ConsoleJSON()
    @Published var disk = ConsoleJSON()
    @Published var format = ConsoleJSON()
    @Published var problem = consoleText("连接中", "Connecting")
    @Published var frame: UIImage?
    @Published var quality = 1 {
        didSet { if quality == 0 { frame = nil } }
    }
    @Published var clock: ConsoleClock?
    var shown = true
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
    var active: Bool { disk.flag("starting") || disk.flag("recording") }
    var ready: Bool { problem.isEmpty && disk.flag("ready") && format.string("output") == "file" }
    var name: String { alias.isEmpty ? (identity.isEmpty ? id : identity) : alias }

    func rename(_ value: String) {
        guard !identity.isEmpty else { return }
        alias = String(value.trimmingCharacters(in: .whitespacesAndNewlines).prefix(20))
        UserDefaults.standard.set(alias, forKey: "console.alias." + identity)
    }
    var nextStatus = 0.0
    var changed: () -> Void = {}
    private var poll: Task<Void, Never>?

    init(_ client: ConsoleClient) {
        self.client = client
        let saved = UserDefaults.standard.string(forKey: "console.id." + client.ip) ?? ""
        identity = saved
        alias = UserDefaults.standard.string(forKey: "console.alias." + saved) ?? ""
    }

    func stop() async -> StopReceipt {
        needsFile = disk.flag("recording") || disk.flag("stopping")
        stopReceipt = .pending
        changed()
        defer { nextStatus = 0; changed() }
        do {
            guard !identity.isEmpty else { throw ConsoleError.identity }
            _ = try await client.verify(identity)
            // Never replay a stop after a timeout: a new take may already be running.
            try await client.request("recording", ["recording": false])
            let deadline = ConsoleClock.now + 6500
            while ConsoleClock.now < deadline {
                do {
                    let snapshot = try await client.request("recording")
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
        frame = nil
    }

    func resume() {
        guard poll == nil else { return }
        nextStatus = 0
        poll = Task {
            var fresh = 0.0, stamp = -1.0
            while !Task.isCancelled {
                let now = ConsoleClock.now
                do {
                    if now >= nextStatus {
                        nextStatus = now + 1200
                        let d = try await client.verify(identity)
                        let revision = diskRevision
                        let s = try await client.request("recording")
                        guard s.string("cameraID") == d.string("cameraID") else { throw ConsoleError.identity }
                        let f = try await client.request("stream")
                        try Task.checkCancellation()
                        if identity.isEmpty {
                            identity = d.string("cameraID")
                            alias = UserDefaults.standard.string(forKey: "console.alias." + identity) ?? ""
                            UserDefaults.standard.set(identity, forKey: "console.id." + id)
                        }
                        director = d
                        if revision == diskRevision {
                            disk = s
                            // A slow disk or a lost response may resolve on a later poll.
                            if stopReceipt == .failed {
                                let late = StopReceipt.check(s, identity: identity, needsFile: needsFile)
                                if late == .saved || late == .stopped { stopReceipt = late }
                            }
                        }
                        format = f
                        problem = ""
                        changed()
                    }
                    if shown && quality > 0 {
                        // A dropped JPEG must not replace an otherwise valid recording status.
                        let preview = try? await client.request("preview", low: quality == 1)
                        try Task.checkCancellation()
                        guard let preview else {
                            if ConsoleClock.now - fresh > 2500 { frame = nil }
                            try await Task.sleep(nanoseconds: 300_000_000)
                            continue
                        }
                        let token = preview.number("stamp")
                        if token != stamp, let image = await Self.decode(preview.string("jpeg")) {
                            try Task.checkCancellation()
                            stamp = token
                            fresh = now
                            if quality > 0 { frame = image }
                        } else if now - fresh > 2500 { frame = nil }
                    } else { frame = nil; stamp = -1 }
                    try await Task.sleep(nanoseconds: quality == 2 && shown ? 80_000_000 : 220_000_000)
                } catch {
                    if Task.isCancelled { return }
                    frame = nil
                    problem = consoleError(error)
                    nextStatus = 0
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
    @Published var peers = [ConsolePeer]()
    @Published var notice = ""
    var statusLine: String {
        if let peer = peers.first(where: { $0.stopReceipt == .failed }) {
            return consoleText("未确认停止和保存 ", "Stop unconfirmed ") + peer.id
        }
        return notice
    }
    @Published var busy = false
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
        for peer in peers { value ? peer.resume() : peer.pause() }
        updateTiles()
    }

    func updateTiles() {
        let visibleIDs = Set(current.map(\.id))
        for peer in peers { peer.shown = visibleIDs.contains(peer.id) }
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
        busy = true
        let list = targets.map { ($0.client, $0.identity) }
        command = Task {
            defer { busy = false; command = nil }
            var errors = [String]()
            if path == nil {
                await withTaskGroup(of: (String, Result<ConsoleClock, Error>).self) { group in
                    for (client, id) in list {
                        group.addTask {
                            do { return (client.ip, .success(try await client.calibrate(id, recording: record))) }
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
                    let body = path == nil ? peer.clock?.payload(utc: utc, anchor: anchor) : payload
                    guard let body else { errors.append(peer.id); continue }
                    group.addTask {
                        do {
                            if path != nil { _ = try await client.verify(id) }
                            try await client.request(path ?? "director", body)
                            return nil
                        } catch { return client.ip + " · " + consoleError(error) }
                    }
                }
                for await error in group { if let error { errors.append(error) } }
            }
            guard !Task.isCancelled else { return }
            for peer in targets { peer.nextStatus = 0 }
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
