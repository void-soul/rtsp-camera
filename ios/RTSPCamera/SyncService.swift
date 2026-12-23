import Foundation
import Network
import Combine

struct SyncStatus: Codable {
    var cameraID: String
    var state: String
    var server: String
    var offsetMS: Double?
    var rttMS: Double?
    var estimateMS: Double?
    var driftPPM: Double?
    var ageSeconds: Double?
    var samples: Int = 0
    var httpReady = false
    var error: String?
}

final class SyncService: ObservableObject {
    static let shared = SyncService()
    @Published private(set) var status = SyncStatus(cameraID: "", state: "off", server: "")
    @Published private(set) var token = ""
    private(set) var cameraID: String
    private(set) var enabled: Bool
    private(set) var source: String
    private(set) var port: UInt16
    private let queue = DispatchQueue(label: "camera.clock", qos: .userInitiated)
    private var worker: ClockWorker?

    private init() {
        let d = UserDefaults.standard
        cameraID = d.string(forKey: "cameraID") ?? "CAM-" + UUID().uuidString.prefix(6)
        d.set(cameraID, forKey: "cameraID")
        enabled = d.bool(forKey: "syncEnabled")
        source = d.string(forKey: "syncSource") ?? ""
        port = UInt16(exactly: d.integer(forKey: "syncPort")) ?? 123
        if port == 0 { port = 123 }
        restart(http: false)
    }

    static func local(_ ip: String) -> Bool {
        guard let bytes = IPv4Address(ip)?.rawValue else { return false }
        return bytes[0] == 10 || (bytes[0] == 192 && bytes[1] == 168) ||
            (bytes[0] == 172 && (16...31).contains(bytes[1])) ||
            (bytes[0] == 169 && bytes[1] == 254)
    }

    static func validID(_ id: String) -> Bool {
        id.range(of: "^[A-Za-z0-9_-]{1,32}\\z", options: .regularExpression) != nil
    }

    func configure(id: String, enabled: Bool, source: String, port: UInt16, http: Bool) {
        guard Self.validID(id),
              port > 0, !enabled || source.isEmpty || Self.local(source) else { return }
        let changed = self.enabled != enabled || self.source != source || self.port != port
        let sameIdentity = cameraID == id
        self.cameraID = id
        self.enabled = enabled
        self.source = source
        self.port = port
        let d = UserDefaults.standard
        d.set(id,forKey:"cameraID")
        d.set(enabled,forKey:"syncEnabled")
        d.removeObject(forKey:"syncLeader")
        d.set(source,forKey:"syncSource")
        d.set(Int(port),forKey:"syncPort")
        if !changed, sameIdentity, let current = worker {
            if http == token.isEmpty || (http && !status.httpReady) {
                let value = http ? UUID().uuidString : ""
                token = value
                queue.async { current.setHTTP(value) }
            }
            return
        }
        restart(http: http, reset: changed)
    }

    private func restart(http: Bool, reset: Bool = false) {
        let old = worker
        token = http ? (token.isEmpty ? UUID().uuidString : token) : ""
        let next = ClockWorker(queue: queue, id: cameraID, enabled: enabled,
                               source: source, port: port, token: token)
        worker = next
        next.onSource = { [weak self, weak next] host, port in
            DispatchQueue.main.async {
                guard let self, let next, self.worker === next else { return }
                self.source = host
                self.port = port
                UserDefaults.standard.set(host, forKey: "syncSource")
                UserDefaults.standard.set(Int(port), forKey: "syncPort")
            }
        }
        next.publish = { [weak self,weak next] state in
            DispatchQueue.main.async {
                guard let self, let next, self.worker === next else { return }
                self.status = state
            }
        }
        queue.async {
            old?.stop()
            if reset { SyncClock.shared.reset() }
            next.start()
        }
    }

    func resync() {
        let current = worker
        queue.async { current?.poll() }
    }
}

// All sockets, timers and mutable protocol state live on the clock queue.
private final class ClockWorker {
    let queue: DispatchQueue
    let enabled: Bool
    var source: String
    var token: String
    var port: UInt16
    let clock = SyncClock.shared
    var publish: ((SyncStatus) -> Void)?
    var status: SyncStatus
    var stopped = false
    var onSource: ((String, UInt16) -> Void)?
    var control: NWListener?
    var clients: [ObjectIdentifier:NWConnection] = [:]
    var probe: NWConnection?
    var generation = 0
    var polling = false
    var nextPoll = 0.0
    var lastStart = -10.0
    var batch: [ClockSample] = []
    var lastChange = -10.0
    var timer: DispatchSourceTimer?

    init(queue: DispatchQueue, id: String, enabled: Bool, source: String, port: UInt16, token: String) {
        self.queue = queue
        self.enabled = enabled
        self.source = source
        self.port = port
        self.token = token
        status = SyncStatus(cameraID: id, state: "off", server: "\(source):\(port)")
    }

    func start() {
        if !token.isEmpty { listen() }
        refresh()
        guard enabled else { return }
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now(), repeating: 1)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            if SyncClock.now >= self.nextPoll { self.poll() }
            self.refresh()
        }
        self.timer = timer
        timer.resume()
    }

    func stop() {
        stopped = true
        timer?.cancel()
        control?.cancel()
        probe?.cancel()
        for c in clients.values { c.cancel() }
        clients.removeAll()
    }

    func refresh() {
        let fit = clock.snapshot()
        let now = SyncClock.now
        if !enabled { status.state = "off" }
        else if let sample = fit.points.last {
            let age = max(0, now - sample.time)
            let offset = fit.offset(at: now)
            let residual = abs(sample.offset + age * fit.drift - offset)
            let estimate = sample.delay / 2 + fit.jitter + residual + age * 0.00005
            status.state = age > 30 ? "holdover" : (estimate < 0.003 ? "locked" : (estimate < 0.008 ? "fair" : "poor"))
            status.offsetMS = offset * 1000
            status.rttMS = sample.delay * 1000
            status.driftPPM = fit.drift * 1e6
            status.estimateMS = estimate * 1000
            status.ageSeconds = age
            status.samples = fit.points.count
        } else { status.state = "waiting" }
        publish?(status)
    }

    @discardableResult func poll() -> Bool {
        let now = SyncClock.now
        guard enabled, !stopped, !polling, now-lastStart >= 3,
              SyncService.local(source) else { return false }
        polling = true
        lastStart = now
        nextPoll = now + 10
        batch.removeAll(keepingCapacity: true)
        sample(0)
        return true
    }

    func sample(_ index: Int) {
        guard !stopped else { return }
        guard index < 5 else {
            polling = false
            clock.update(batch)
            refresh()
            return
        }
        let c = NWConnection(host: NWEndpoint.Host(source), port: NWEndpoint.Port(integerLiteral: port), using: .udp)
        probe = c
        queue.asyncAfter(deadline: .now()+0.65) { [weak self, weak c] in
            if let c { self?.finish(c, index) }
        }
        c.stateUpdateHandler = { [weak self, weak c] state in
            guard let self, let c, self.probe === c, !self.stopped, case .ready = state else { return }
            c.stateUpdateHandler = nil
            var d = Data(repeating: 0, count: 40)
            d[0] = 0x23
            let sent = SyncClock.now
            let cookie = NetworkTime.pack(self.clock.base+sent)
            d.append(NetworkTime.bytes(cookie))
            c.send(content: d, completion: .idempotent)
            c.receiveMessage { [weak self, weak c] data,_,_,_ in
                let end = SyncClock.now
                guard let self, let c, self.probe === c, !self.stopped else { return }
                if let data, let s = ClockSample.parse(data, sent: sent, received: end, cookie: cookie, base: self.clock.base) {
                    self.batch.append(s)
                }
                self.finish(c, index)
            }
        }
        c.start(queue: queue)
    }

    func finish(_ c: NWConnection, _ index: Int) {
        guard !stopped, probe === c else { return }
        c.cancel()
        probe = nil
        let current = generation
        queue.asyncAfter(deadline: .now()+0.12) { [weak self] in
            guard let self, current == self.generation else { return }
            self.sample(index+1)
        }
    }

    func setHTTP(_ value: String) {
        control?.cancel()
        control = nil
        token = value
        status.httpReady = false
        status.error = nil
        if !value.isEmpty { listen() }
        refresh()
    }

    func listen() {
        do {
            // Reopened right after the previous listener is cancelled, which releases
            // the port asynchronously.
            let parameters = NWParameters.tcp
            parameters.allowLocalEndpointReuse = true
            let listener = try NWListener(using: parameters, on: 9124)
            control = listener
            listener.stateUpdateHandler = { [weak self, weak listener] state in
                guard let self, let listener, !self.stopped,
                      listener === self.control else { return }
                self.status.httpReady = state == .ready
                if state == .ready { self.status.error = nil }
                if case .failed(let error) = state { self.status.error = error.localizedDescription }
                self.refresh()
            }
            listener.newConnectionHandler = { [weak self] c in
                guard let self, !self.stopped, self.clients.count < 32,
                      case .hostPort(.ipv4(let address), _) = c.endpoint,
                      SyncService.local(address.rawValue.map(String.init).joined(separator: "."))
                else { c.cancel(); return }
                self.clients[ObjectIdentifier(c)] = c
                c.start(queue: self.queue)
                self.queue.asyncAfter(deadline: .now()+3) { [weak self, weak c] in
                    if let c { self?.close(c) }
                }
                self.readHTTP(c, Data())
            }
            listener.start(queue: queue)
        } catch { status.error = error.localizedDescription }
    }

    func close(_ c: NWConnection) {
        clients.removeValue(forKey: ObjectIdentifier(c))
        c.cancel()
    }

    func reply(_ data: Data, to c: NWConnection) {
        c.send(content: data, completion: .contentProcessed { [weak self, weak c] _ in
            if let c { self?.close(c) }
        })
    }

    private struct Source: Decodable {
        let host: String
        let port: UInt16?
    }

    private func changeSource(_ data: Data) -> String {
        guard let config = try? JSONDecoder().decode(Source.self, from: data),
              SyncService.local(config.host), (config.port ?? 123) > 0 else { return "400 Bad Request" }
        guard enabled else { return "409 Conflict" }
        let newPort = config.port ?? 123
        if source == config.host && port == newPort { return "200 OK" }
        let now = SyncClock.now
        guard now - lastChange >= 3 else { return "429 Too Many Requests" }
        lastChange = now
        generation &+= 1
        probe?.cancel()
        probe = nil
        polling = false
        source = config.host
        port = newPort
        onSource?(source, port)
        clock.changeSource()
        status = SyncStatus(cameraID: status.cameraID, state: "waiting", server: "\(source):\(port)", httpReady: status.httpReady)
        lastStart = -10
        poll()
        refresh()
        return "202 Accepted"
    }

    func readHTTP(_ c: NWConnection, _ buffer: Data) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 4096-buffer.count) { [weak self, weak c] data,_,done,error in
            guard let self, let c, !self.stopped else { return }
            guard let data, !data.isEmpty else { self.close(c); return }
            let bytes = buffer + data
            guard let end = bytes.range(of: Data("\r\n\r\n".utf8)) else {
                if done || error != nil || bytes.count == 4096 { self.close(c) }
                else { self.readHTTP(c, bytes) }
                return
            }
            let lines = String(decoding: bytes[..<end.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
            var code = "401 Unauthorized"
            var body = Data("{}".utf8)
            if !self.token.isEmpty, lines.dropFirst().contains(where: { line in
                let pair = line.split(separator: ":", maxSplits: 1)
                return pair.count == 2 && pair[0].lowercased() == "authorization" &&
                    pair[1].trimmingCharacters(in: .whitespaces) == "Bearer " + self.token
            }) {
                switch lines.first {
                case "GET /v1/status HTTP/1.1":
                    code = "200 OK"
                    body = (try? JSONEncoder().encode(self.status)) ?? body
                case "PUT /v1/ntp HTTP/1.1":
                    let lengths = lines.dropFirst().filter { $0.lowercased().hasPrefix("content-length:") }
                    guard lengths.count == 1, let length = Int(lengths[0].dropFirst(15).trimmingCharacters(in: .whitespaces)),
                          (1...512).contains(length), length <= 4096-end.upperBound,
                          !lines.contains(where: { $0.lowercased().hasPrefix("transfer-encoding:") }) else {
                        code = "400 Bad Request"
                        break
                    }
                    let payload = bytes.dropFirst(end.upperBound)
                    if payload.count < length && !done && error == nil {
                        self.readHTTP(c, bytes)
                        return
                    }
                    code = payload.count == length ? self.changeSource(Data(payload)) : "400 Bad Request"
                case "POST /v1/sync HTTP/1.1":
                    code = !self.enabled || self.source.isEmpty ? "409 Conflict" :
                        (self.poll() ? "202 Accepted" : "429 Too Many Requests")
                default: code = "404 Not Found"
                }
            }
            let header = "HTTP/1.1 \(code)\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            self.reply(Data(header.utf8)+body, to: c)
        }
    }
}
