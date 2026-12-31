import Foundation
import Network
import Combine

struct SyncStatus: Codable, Equatable {
    var cameraID: String
    var state: String
    var server: String
    var offsetMS: Double?
    var remainingMS: Double?
    var rttMS: Double?
    var estimateMS: Double?
    var driftPPM: Double?
    var ageSeconds: Double?
    var samples: Int = 0
    var rejectedBatches = 0
    var timingCongested = false
    var httpReady = false
    var error: String?
}

/// Lets the PC set this phone's clock or NTP server over HTTP (port 9124, see ios/SYNC.md).
/// There is nothing to configure on the phone.
final class SyncService: ObservableObject {
    static let shared = SyncService()
    // Installed and invoked on the main queue.
    var cameraHandler: ((CameraCommand) -> CameraReply)?
    @Published private(set) var status: SyncStatus
    let cameraID: String
    private let queue = DispatchQueue(label: "camera.clock", qos: .userInitiated)
    private let worker: ClockWorker
    // Main queue. Commands queued by a previous listener cannot run after
    // the user leaves camera mode and returns.
    fileprivate var session: UUID?

    private init() {
        let d = UserDefaults.standard
        let id = d.string(forKey: "cameraID") ?? "CAM-" + UUID().uuidString.prefix(6)
        d.set(id, forKey: "cameraID")
        let (source, port) = SavedTimeSource.load(d)
        cameraID = id
        worker = ClockWorker(queue: queue, id: id, source: Self.local(source) ? source : "",
                             port: port)
        status = worker.status
        worker.publish = { [weak self] state in
            DispatchQueue.main.async { self?.status = state }
        }
    }

    /// Returns true only on a new foreground service start.
    func resume() -> Bool {
        guard session == nil else { return false }
        let id = UUID()
        session = id
        queue.async { self.worker.start(id) }
        return true
    }

    /// App in the background without a stream: no sockets, no polling.
    func pause() {
        guard session != nil else { return }
        session = nil
        queue.async { self.worker.stop() }
    }

    static func local(_ ip: String) -> Bool {
        guard let bytes = IPv4Address(ip)?.rawValue else { return false }
        return bytes[0] == 10 || (bytes[0] == 192 && bytes[1] == 168) ||
            (bytes[0] == 172 && (16...31).contains(bytes[1])) ||
            (bytes[0] == 169 && bytes[1] == 254)
    }
}

// All sockets, timers and mutable protocol state live on the clock queue.
private final class ClockWorker {
    let queue: DispatchQueue
    var source: String
    var port: UInt16
    let clock = SyncClock.shared
    var publish: ((SyncStatus) -> Void)?
    var status: SyncStatus
    private var session: UUID?
    var running: Bool { session != nil }
    /// Set while the PC has set the time itself instead of an NTP server.
    var manual: (time: Double, slept: Double)?
    var control: NWListener?
    var nextListen = 0.0
    var clients: [ObjectIdentifier:NWConnection] = [:]
    var probe: NWConnection?
    var generation = 0
    var polling = false
    var nextPoll = 0.0
    var lastStart = -10.0
    var batch: [ClockSample] = []
    var lastChange = -10.0
    private var lastReply = -Double.infinity
    private var rejected = false
    private var followups = 0
    var timer: DispatchSourceTimer?

    init(queue: DispatchQueue, id: String, source: String, port: UInt16) {
        self.queue = queue
        self.source = source
        self.port = port
        status = SyncStatus(cameraID: id, state: source.isEmpty ? "off" : "waiting", server: "")
        clock.synced = !source.isEmpty
    }

    func start(_ id: UUID) {
        guard !running else { return }
        session = id
        nextPoll = 0
        nextListen = 0
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now(), repeating: 1)
        timer.setEventHandler { [weak self] in
            guard let self, self.running else { return }
            let now = SyncClock.now
            if self.control == nil && now >= self.nextListen { self.listen() }
            if now >= self.nextPoll { self.poll() }
            self.refresh()
        }
        self.timer = timer
        timer.resume()
    }

    func stop() {
        session = nil
        timer?.cancel()
        timer = nil
        control?.cancel()
        control = nil
        status.httpReady = false
        publish?(status)
        cancelPoll()
        for c in clients.values { c.cancel() }
        clients.removeAll()
    }

    func cancelPoll() {
        generation &+= 1
        lastReply = -.infinity
        rejected = false
        probe?.cancel()
        probe = nil
        polling = false
    }

    /// Seconds spent asleep since boot. The media clock stands still meanwhile.
    static var slept: Double {
        (Double(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) - Double(clock_gettime_nsec_np(CLOCK_UPTIME_RAW))) / 1e9
    }

    func refresh() {
        if let set = manual, abs(Self.slept - set.slept) > 0.05 {
            // Slept since: the time that was set no longer holds, and nothing corrects it.
            manual = nil
            clock.synced = false
            clock.reset()
        }
        let fit = clock.snapshot()
        let now = SyncClock.now
        var next = SyncStatus(cameraID: status.cameraID, state: "off",
                              server: source.isEmpty ? "" : "\(source):\(port)",
                              httpReady: status.httpReady, error: status.error)
        next.rejectedBatches = fit.rejectedBatches
        if let set = manual {
            next.state = "manual"
            next.remainingMS = fit.remainingCorrection(at: now) * 1000
            next.offsetMS = fit.offset(at: now) * 1000
            next.ageSeconds = max(0, now - set.time)
        } else if !source.isEmpty, let sample = fit.points.last {
            let age = max(0, now - sample.time)
            let offset = fit.offset(at: now)
            let residual = abs(sample.offset + age * fit.drift - offset)
            let estimate = sample.delay / 2 + fit.jitter + residual + age * 0.00005
            next.state = age > 30 ? "holdover" : (estimate < 0.003 ? "locked" : (estimate < 0.008 ? "fair" : "poor"))
            next.offsetMS = offset * 1000
            next.rttMS = sample.delay * 1000
            next.driftPPM = fit.drift * 1e6
            next.estimateMS = estimate * 1000
            next.ageSeconds = age
            next.samples = fit.points.count
            // A silent server is not evidence that the video link is saturated.
            next.timingCongested = age >= 18 && rejected && now - lastReply < 6
        } else if !source.isEmpty { next.state = "waiting" }
        guard next != status || next.state != "off" else { return }
        status = next
        publish?(next)
    }

    @discardableResult func poll() -> Bool {
        let now = SyncClock.now
        guard running, !polling, now-lastStart >= 3,
              SyncService.local(source) else { return false }
        polling = true
        lastStart = now
        followups = 0
        nextPoll = now + Double.random(in: 9...11)
        batch.removeAll(keepingCapacity: true)
        sample(0)
        return true
    }

    func sample(_ index: Int) {
        guard running else { return }
        // Collect more candidates on a busy path, without extending a timeout
        // when the server is unreachable.
        let budget = rejected && !batch.isEmpty ? 8 : 5
        guard index < budget else {
            rejected = !clock.update(batch)
            refresh()
            if rejected {
                // A common reference can move while one camera is in holdover.
                // Confirm a new offset with independent bursts now, not tens of
                // seconds later. Never count the same samples twice.
                if followups < 2, let pending = clock.snapshot().candidate,
                   batch.contains(where: { $0.time == pending.time }) {
                    followups += 1
                    batch.removeAll(keepingCapacity: true)
                    let current = generation
                    queue.asyncAfter(deadline: .now() + 0.45) { [weak self] in
                        guard let self, current == self.generation else { return }
                        self.sample(0)
                    }
                    return
                }
                nextPoll = max(lastStart + 3, SyncClock.now + Double.random(in: 1...3))
            }
            polling = false
            return
        }
        let parameters = NWParameters.udp
        parameters.serviceClass = .responsiveData
        let c = NWConnection(host: NWEndpoint.Host(source), port: NWEndpoint.Port(integerLiteral: port), using: parameters)
        probe = c
        queue.asyncAfter(deadline: .now()+0.65) { [weak self, weak c] in
            if let c { self?.finish(c, index) }
        }
        c.stateUpdateHandler = { [weak self, weak c] state in
            guard let self, let c, self.probe === c, self.running, case .ready = state else { return }
            c.stateUpdateHandler = nil
            var d = Data(repeating: 0, count: 40)
            d[0] = 0x23
            let sent = SyncClock.now
            let cookie = NetworkTime.pack(self.clock.base+sent)
            d.append(NetworkTime.bytes(cookie))
            c.send(content: d, completion: .idempotent)
            c.receiveMessage { [weak self, weak c] data,_,_,_ in
                let end = SyncClock.now
                guard let self, let c, self.probe === c, self.running else { return }
                if let data, let s = ClockSample.parse(data, sent: sent, received: end, cookie: cookie, base: self.clock.base) {
                    self.lastReply = end
                    self.batch.append(s)
                }
                self.finish(c, index)
            }
        }
        c.start(queue: queue)
    }

    func finish(_ c: NWConnection, _ index: Int) {
        guard running, probe === c else { return }
        c.cancel()
        probe = nil
        let current = generation
        queue.asyncAfter(deadline: .now()+0.12) { [weak self] in
            guard let self, current == self.generation else { return }
            self.sample(index+1)
        }
    }

    func listen() {
        nextListen = SyncClock.now + 5
        do {
            // Reopened right after the previous listener is cancelled, which releases
            // the port asynchronously.
            let parameters = NWParameters.tcp
            parameters.allowLocalEndpointReuse = true
            let listener = try NWListener(using: parameters, on: 9124)
            listener.service = NWListener.Service(name: status.cameraID, type: "_rtspcam._tcp")
            control = listener
            listener.stateUpdateHandler = { [weak self, weak listener] state in
                guard let self, let listener, listener === self.control else { return }
                self.status.httpReady = state == .ready
                if state == .ready { self.status.error = nil }
                if case .failed(let error) = state {
                    self.status.error = error.localizedDescription
                    self.control = nil // the timer tries again
                    listener.cancel()
                }
                self.publish?(self.status)
            }
            listener.newConnectionHandler = { [weak self, weak listener] c in
                guard let self, let listener, listener === self.control, self.running, self.clients.count < 32,
                      case .hostPort(.ipv4(let address), _) = c.endpoint
                else { c.cancel(); return }
                let caller = address.rawValue.map(String.init).joined(separator: ".")
                guard SyncService.local(caller) else { c.cancel(); return }
                self.clients[ObjectIdentifier(c)] = c
                c.start(queue: self.queue)
                self.queue.asyncAfter(deadline: .now()+3) { [weak self, weak c] in
                    if let c, self?.downloading.contains(ObjectIdentifier(c)) != true { self?.close(c) }
                }
                self.readHTTP(c, caller, Data())
            }
            listener.start(queue: queue)
        } catch { status.error = error.localizedDescription }
    }

    func close(_ c: NWConnection) {
        downloading.remove(ObjectIdentifier(c))
        clients.removeValue(forKey: ObjectIdentifier(c))
        c.cancel()
    }

    func reply(_ data: Data, to c: NWConnection) {
        c.send(content: data, completion: .contentProcessed { [weak self, weak c] _ in
            if let c { self?.close(c) }
        })
    }

    private struct Source: Decodable {
        let enabled: Bool?
        let host: String?
        let port: UInt16?
    }

    private struct Time: Decodable {
        let unixMS: Double
    }

    /// PUT /v1/ntp. Without a host, the PC that sent the request is the server.
    private func changeSource(_ data: Data, from caller: String) -> String {
        guard let config = try? JSONDecoder().decode(Source.self, from: data) else { return "400 Bad Request" }
        if config.enabled == false {
            guard !source.isEmpty else { return "200 OK" }
            cancelPoll()
            save("", port)
            clock.synced = false
            clock.reset()
            refresh()
            return "200 OK"
        }
        let host = config.host ?? caller
        let newPort = config.port ?? 123
        guard SyncService.local(host), newPort > 0 else { return "400 Bad Request" }
        if source == host && port == newPort { return "200 OK" }
        let now = SyncClock.now
        guard now - lastChange >= 3 else { return "429 Too Many Requests" }
        lastChange = now
        cancelPoll()
        manual = nil
        save(host, newPort)
        clock.changeSource()
        clock.synced = true
        lastStart = -10
        poll()
        refresh()
        return "202 Accepted"
    }

    private func save(_ host: String, _ newPort: UInt16) {
        source = host
        port = newPort
        SavedTimeSource.save(.standard, host: host, port: newPort)
    }

    /// PUT /v1/time. Refused while an NTP server is in charge, which would undo it.
    private func setTime(_ data: Data) -> String {
        let now = SyncClock.now
        guard let time = try? JSONDecoder().decode(Time.self, from: data),
              (1_577_836_800_000...4_102_444_800_000).contains(time.unixMS) else { return "400 Bad Request" }
        guard source.isEmpty else { return "409 Conflict" }
        clock.set(unix: time.unixMS / 1000, at: now)
        manual = (now, Self.slept)
        clock.synced = true
        refresh()
        return "200 OK"
    }

    // File I/O runs off the clock queue. At most one send per transfer is in flight.
    private let transfers = DispatchSemaphore(value: 2)
    private var downloading = Set<ObjectIdentifier>()
    private func download(_ id: String, ranges: [String], to c: NWConnection) {
        guard UUID(uuidString: id) != nil else { respond("404 Not Found", Data(), to: c); return }
        guard transfers.wait(timeout: .now()) == .success else { respond("503 Service Unavailable", Data(), to: c); return }
        downloading.insert(ObjectIdentifier(c))
        DispatchQueue.global(qos: .utility).async { [self] in
            defer {
                transfers.signal()
                queue.async { self.close(c) }
            }
            func send(_ data: Data) -> Bool {
                let sent = DispatchSemaphore(value: 0)
                c.send(content: data, completion: .contentProcessed { error in
                    if error != nil { c.cancel() }
                    sent.signal()
                })
                guard sent.wait(timeout: .now() + 15) == .success else { return false }
                if case .cancelled = c.state { return false }
                return true
            }
            guard let (file, size, release) = MovieLibrary.open(id) else {
                _ = send(Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
                return
            }
            defer { release() }
            guard let part = MovieRange.resolve(ranges, size: size) else {
                _ = send(Data("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(size)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
                return
            }
            var remaining = part.upperBound - part.lowerBound + 1
            let status = ranges.isEmpty ? "200 OK" : "206 Partial Content"
            let range = ranges.isEmpty ? "" : "Content-Range: bytes \(part.lowerBound)-\(part.upperBound)/\(size)\r\n"
            let head = "HTTP/1.1 \(status)\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\n\(range)Content-Length: \(remaining)\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            do {
                try file.seek(toOffset: UInt64(part.lowerBound))
                guard send(Data(head.utf8)) else { return }
                while remaining > 0 {
                    guard let chunk = try file.read(upToCount: Int(min(remaining, 131072))),
                          !chunk.isEmpty, send(chunk) else { return }
                    remaining -= Int64(chunk.count)
                }
            } catch { return }
        }
    }

    func readHTTP(_ c: NWConnection, _ caller: String, _ buffer: Data) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 4096-buffer.count) { [weak self, weak c] data,_,done,error in
            guard let self, let c, self.running, self.clients[ObjectIdentifier(c)] === c else { return }
            guard let data, !data.isEmpty else { self.close(c); return }
            let bytes = buffer + data
            guard let end = bytes.range(of: Data("\r\n\r\n".utf8)) else {
                if done || error != nil || bytes.count == 4096 { self.close(c) }
                else { self.readHTTP(c, caller, bytes) }
                return
            }
            let lines = String(decoding: bytes[..<end.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
            let code: String
            var body = Data("{}".utf8)
            let line = lines[0]
            var payload = Data()
            if line.hasPrefix("PUT ") {
                let lengths = lines.dropFirst().filter { $0.lowercased().hasPrefix("content-length:") }
                guard lengths.count == 1, let length = Int(lengths[0].dropFirst(15).trimmingCharacters(in: .whitespaces)),
                      (1...512).contains(length), length <= 4096-end.upperBound,
                      !lines.contains(where: { $0.lowercased().hasPrefix("transfer-encoding:") }) else {
                    self.respond("400 Bad Request",body,to:c); return
                }
                payload = Data(bytes.dropFirst(end.upperBound))
                if payload.count < length && !done && error == nil {
                    self.readHTTP(c, caller, bytes)
                    return
                }
                guard payload.count == length else { self.respond("400 Bad Request",body,to:c); return }
            }
            if line.hasPrefix("GET /v1/files/"), line.hasSuffix(" HTTP/1.1") {
                let id = String(line.dropFirst("GET /v1/files/".count).dropLast(" HTTP/1.1".count))
                let ranges = lines.dropFirst().filter { $0.lowercased().hasPrefix("range:") }
                    .map { String($0.dropFirst(6)).trimmingCharacters(in: .whitespaces) }
                self.download(id, ranges: ranges, to: c)
                return
            }
            switch lines.first {
            case "GET /v1/files HTTP/1.1":
                let cameraID = self.status.cameraID
                DispatchQueue.global(qos: .utility).async {
                    let info: [String: Any] = ["cameraID": cameraID, "files": MovieLibrary.list()]
                    let result = try? JSONSerialization.data(withJSONObject: info)
                    self.queue.async {
                        guard self.clients[ObjectIdentifier(c)] === c else { return }
                        self.respond(result == nil ? "500 Internal Server Error" : "200 OK", result ?? Data(), to: c)
                    }
                }
                return
            case "GET /v1/preflight HTTP/1.1":
                self.camera(.preflight, to: c)
                return
            case "GET /v1/probe HTTP/1.1":
                let tick = SyncClock.now * 1000
                code = "200 OK"
                body = Data("{\"tick\":\(tick)}".utf8)
            case "GET /v1/preview HTTP/1.1":
                self.camera(.viewfinder(lines.contains { $0.lowercased() == "x-preview: low" }), to: c)
                return
            case "GET /v1/director HTTP/1.1":
                self.camera(.director(nil), to: c)
                return
            case "GET /v1/capabilities HTTP/1.1":
                self.camera(.capabilities, to: c, lines: lines)
                return
            case "GET /v1/recording HTTP/1.1":
                self.camera(.recording(nil), to: c)
                return
            case "GET /v1/stream HTTP/1.1":
                self.camera(.stream(nil), to: c)
                return
            case "GET /v1/camera HTTP/1.1":
                self.camera(.snapshot, to: c)
                return
            case "GET /v1/status HTTP/1.1":
                self.refresh()
                code = "200 OK"
                body = (try? JSONEncoder().encode(self.status)) ?? body
            case "PUT /v1/director HTTP/1.1", "PUT /v1/ntp HTTP/1.1", "PUT /v1/time HTTP/1.1", "PUT /v1/camera HTTP/1.1", "PUT /v1/stream HTTP/1.1", "PUT /v1/recording HTTP/1.1":
                if lines[0] == "PUT /v1/director HTTP/1.1" {
                    self.camera(.director(payload), to: c)
                    return
                }
                else if lines[0] == "PUT /v1/recording HTTP/1.1" {
                    guard let command = CameraCommand.parseRecording(payload) else {
                        code = "400 Bad Request"
                        break
                    }
                    self.camera(command, to: c)
                    return
                }
                else if lines[0] == "PUT /v1/stream HTTP/1.1" {
                    guard let update = StreamUpdate.parse(payload) else {
                        code = "400 Bad Request"
                        break
                    }
                    self.camera(.stream(update), to: c)
                    return
                }
                else if lines[0] == "PUT /v1/camera HTTP/1.1" {
                    guard let command = CameraCommand.parse(payload) else {
                        code = "400 Bad Request"
                        break
                    }
                    self.camera(command, to: c)
                    return
                }
                else if lines[0].hasPrefix("PUT /v1/ntp") { code = self.changeSource(payload, from: caller) }
                else { code = self.setTime(payload) }
            case "POST /v1/sync HTTP/1.1":
                code = self.source.isEmpty ? "409 Conflict" :
                    (self.poll() ? "202 Accepted" : "429 Too Many Requests")
            default: code = "404 Not Found"
            }
            self.respond(code, body, to: c)
        }
    }

    private func camera(_ command: CameraCommand, to c: NWConnection, lines: [String] = []) {
        guard let session else { return }
        let deadline = DispatchTime.now() + 1
        DispatchQueue.main.async { [weak self, weak c] in
            guard let self, let c else { return }
            let result: CameraReply = .now() < deadline && session == SyncService.shared.session
                ? (SyncService.shared.cameraHandler?(command) ?? .busy) : .busy
            self.queue.async {
                guard self.running, self.clients[ObjectIdentifier(c)] === c else { return }
                if let capabilities = result.capabilities {
                    self.reply(capabilities.packet(lines), to: c)
                } else {
                    self.respond(result.code, result.body, to: c)
                }
            }
        }
    }

    private func respond(_ code: String, _ body: Data, to c: NWConnection) {
        let header = "HTTP/1.1 \(code)\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        reply(Data(header.utf8) + body, to: c)
    }
}

enum MovieRange {
    static func resolve(_ ranges: [String], size: Int64) -> ClosedRange<Int64>? {
        guard size > 0 else { return nil }
        if ranges.isEmpty { return 0...(size - 1) }
        guard ranges.count == 1, ranges[0].lowercased().hasPrefix("bytes=") else { return nil }
        let pair = ranges[0].dropFirst(6).split(separator: "-", omittingEmptySubsequences: false)
        guard pair.count == 2, pair.allSatisfy({ $0.utf8.allSatisfy { (48...57).contains($0) } }) else { return nil }
        if pair[0].isEmpty {
            guard let suffix = Int64(pair[1]), suffix > 0 else { return nil }
            return max(0, size - suffix)...(size - 1)
        }
        guard let first = Int64(pair[0]), first < size,
              let last = pair[1].isEmpty ? size - 1 : Int64(pair[1]), last >= first else { return nil }
        return first...min(size - 1, last)
    }
}
