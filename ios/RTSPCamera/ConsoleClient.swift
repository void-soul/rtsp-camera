import Foundation
import Network

typealias ConsoleJSON = [String: Any]

// A 202 only acknowledges the command. Only a subsequent camera snapshot can confirm the file.
enum StopReceipt: Equatable {
    case pending, stopped, saved, failed

    static func check(_ state: ConsoleJSON, identity: String, needsFile: Bool) -> Self {
        guard !identity.isEmpty, state["cameraID"] as? String == identity,
              state["error"] as? String == "",
              let recording = state["recording"] as? Bool,
              let starting = state["starting"] as? Bool,
              let stopping = state["stopping"] as? Bool else { return .failed }
        if recording || starting || stopping { return .pending }
        if !needsFile { return .stopped }
        guard let file = state["file"] as? String, !file.isEmpty,
              let bytes = state["savedBytes"] as? NSNumber, bytes.int64Value > 0,
              let duration = state["durationMs"] as? NSNumber, duration.int64Value > 0 else { return .failed }
        return .saved
    }
}

struct ConsoleClock {
    struct Probe {
        let before, camera, after: Double
        var rtt: Double { after - before }
        var offset: Double { (before + after) / 2 - camera }
    }
    let offset, uncertainty: Double
    static var now: Double { ProcessInfo.processInfo.systemUptime * 1000 }

    // Same estimator as Android. Only the controller's wall clock supplies UTC.
    init(_ samples: [Probe]) throws {
        let best = samples.filter { (0...100).contains($0.rtt) && $0.camera.isFinite }
            .sorted { $0.rtt < $1.rtt }.prefix(5)
        guard best.count >= 3 else { throw ConsoleError.clock }
        let mid = best.count / 2
        let center = best.map(\.offset).sorted()[mid]
        offset = center
        uncertainty = best[mid].rtt / 2 + best.map { abs($0.offset - center) }.sorted()[mid]
        guard uncertainty <= 50 else { throw ConsoleError.clock }
    }

    func payload(utc: Int64, anchor: Double) -> ConsoleJSON {
        ["sessionID": "M\(utc)", "startAt": utc + 3500,
         "offsetMs": Double(utc) - anchor + offset, "uncertaintyMs": uncertainty]
    }
}

enum ConsoleError: Error {
    case http(Int), identity, clock, unavailable, invalid
}

private final class ConsoleTransport: NSObject, URLSessionTaskDelegate {
    static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 2
        config.httpMaximumConnectionsPerHost = 3
        config.connectionProxyDictionary = [:]
        return URLSession(configuration: config, delegate: ConsoleTransport(), delegateQueue: nil)
    }()

    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) { completionHandler(nil) }
}

struct ConsoleClient {
    let ip: String
    init?(_ ip: String) {
        guard SyncService.local(ip), IPv4Address(ip)?.debugDescription == ip else { return nil }
        self.ip = ip
    }

    func makeRequest(_ path: String, _ payload: ConsoleJSON? = nil, low: Bool = false) throws -> URLRequest {
        var request = URLRequest(url: URL(string: "http://\(ip):9124/v1/\(path)")!, timeoutInterval: 1.4)
        request.httpMethod = payload == nil ? "GET" : "PUT"
        if low { request.setValue("low", forHTTPHeaderField: "X-Preview") }
        if let payload {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: payload)
        }
        return request
    }

    @discardableResult
    func request(_ path: String, _ payload: ConsoleJSON? = nil, low: Bool = false) async throws -> ConsoleJSON {
        try Task.checkCancellation()
        let request = try makeRequest(path, payload, low: low)
        let (data, response) = try await ConsoleTransport.session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw ConsoleError.invalid }
        guard (200...202).contains(http.statusCode) else { throw ConsoleError.http(http.statusCode) }
        guard (2...524288).contains(data.count),
              let object = try JSONSerialization.jsonObject(with: data) as? ConsoleJSON else { throw ConsoleError.invalid }
        return object
    }

    // A saved address can move to a different camera when DHCP leases change.
    func verify(_ expected: String) async throws -> ConsoleJSON {
        let state = try await request("director")
        guard let id = state["cameraID"] as? String, !id.isEmpty,
              expected.isEmpty || expected == id else { throw ConsoleError.identity }
        return state
    }

    func calibrate(_ identity: String, recording: Bool, named: Bool = false) async throws -> ConsoleClock {
        _ = try await verify(identity)
        var probes: [ConsoleClock.Probe] = []
        let start = ConsoleClock.now
        for _ in 0..<9 {
            let before = ConsoleClock.now
            guard before - start < 3000, let remote = try await request("probe")["tick"] as? Double
            else { throw ConsoleError.clock }
            probes.append(.init(before: before, camera: remote, after: ConsoleClock.now))
        }
        if recording {
            let format = try await request("stream")
            let state = try await request("recording")
            if named && state["matchName"] == nil { throw ConsoleError.http(422) }
            guard state["ready"] as? Bool == true,
                  format["output"] as? String == "file" else { throw ConsoleError.unavailable }
            if format["main"] != nil {
                let check = try await request("preflight")
                guard check["cameraID"] as? String == identity, check["ready"] as? Bool == true else { throw ConsoleError.unavailable }
            }
        }
        return try ConsoleClock(probes)
    }
}
