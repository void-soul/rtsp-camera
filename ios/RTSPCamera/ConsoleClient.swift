import Foundation
import Network
import CryptoKit
import Security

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

// A controller keeps the same signing identity across launches and app updates.
// A missing or inaccessible Keychain item must never be replaced with an
// unpersisted identity that the camera could mistakenly remember.
struct ConsoleIdentity {
    static let shared = ConsoleIdentity(key: loadKey())
    private let key: P256.Signing.PrivateKey?
    let publicKey: String
    let code: String

    init(key: P256.Signing.PrivateKey?) {
        self.key = key
        publicKey = key?.publicKey.derRepresentation.base64EncodedString() ?? ""
        code = Self.fingerprint(publicKey)
    }

    private static func loadKey() -> P256.Signing.PrivateKey? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "com.gld.rtspCamera.console",
            kSecAttrAccount as String: "signing-p256-v1",
            kSecAttrSynchronizable as String: false,
            kSecUseDataProtectionKeychain as String: true
        ]
        var read = query
        read[kSecReturnData as String] = true
        var result: CFTypeRef?
        switch SecItemCopyMatching(read as CFDictionary, &result) {
        case errSecSuccess:
            guard let bytes = result as? Data else { return nil }
            return try? P256.Signing.PrivateKey(rawRepresentation: bytes)
        case errSecItemNotFound:
            let created = P256.Signing.PrivateKey()
            var item = query
            item[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            item[kSecValueData as String] = created.rawRepresentation
            return SecItemAdd(item as CFDictionary, nil) == errSecSuccess ? created : nil
        default: return nil
        }
    }

    static func fingerprint(_ key: String) -> String {
        guard key.utf8.count == 124, let bytes = Data(base64Encoded: key), bytes.count == 91,
              let parsed = try? P256.Signing.PublicKey(derRepresentation: bytes),
              parsed.derRepresentation.base64EncodedString() == key else { return "" }
        return SHA256.hash(data: bytes).prefix(4).map { String(format: "%02X", $0) }.joined()
    }

    func proof(challenge: String, nonce: String, line: String, body: Data) -> String? {
        guard let key, ConsoleChallenge.valid(challenge), ConsoleChallenge.valid(nonce) else { return nil }
        var message = Data("RTSPCamera-1\n\(challenge)\n\(nonce)\n\(line)\n".utf8)
        message.append(body)
        return try? key.signature(for: message).derRepresentation.base64EncodedString()
    }
}

// Copies of a camera's client share the same challenge, including the copies
// used by concurrent preview, polling, and control tasks.
final class ConsoleChallenge: @unchecked Sendable {
    private let lock = NSLock()
    private var value: String?

    static func valid(_ s: String) -> Bool {
        s.utf8.count == 32 && s.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    var current: String? {
        lock.lock(); defer { lock.unlock() }
        return value
    }

    func replace(_ old: String?, with new: String?) {
        lock.lock(); defer { lock.unlock() }
        if value == old { value = new } // Ignore late replies from an earlier generation.
    }

    func sign(_ request: inout URLRequest, challenge: String, line: String) throws {
        var random = [UInt8](repeating: 0, count: 16)
        guard SecRandomCopyBytes(kSecRandomDefault, random.count, &random) == errSecSuccess else {
            throw ConsoleError.unavailable
        }
        let nonce = random.map { String(format: "%02x", $0) }.joined()
        guard let signature = ConsoleIdentity.shared.proof(challenge: challenge, nonce: nonce, line: line,
                                                            body: request.httpBody ?? Data()) else {
            throw ConsoleError.unavailable
        }
        request.setValue(challenge, forHTTPHeaderField: "X-Console-Challenge")
        request.setValue(nonce, forHTTPHeaderField: "X-Console-Nonce")
        request.setValue(signature, forHTTPHeaderField: "X-Console-Signature")
    }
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
    private let challenge = ConsoleChallenge()
    init?(_ ip: String) {
        guard SyncService.local(ip), IPv4Address(ip)?.debugDescription == ip else { return nil }
        self.ip = ip
    }

    @discardableResult
    func request(_ path: String, _ payload: ConsoleJSON? = nil, low: Bool = false) async throws -> ConsoleJSON {
        try Task.checkCancellation()
        var request = URLRequest(url: URL(string: "http://\(ip):9124/v1/\(path)")!, timeoutInterval: 1.4)
        if low { request.setValue("low", forHTTPHeaderField: "X-Preview") }
        if let payload {
            request.httpMethod = "PUT"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: payload)
        }
        let director = path == "director" && payload == nil
        if director, !ConsoleIdentity.shared.publicKey.isEmpty {
            request.setValue(ConsoleIdentity.shared.publicKey, forHTTPHeaderField: "X-Console-Key")
        }
        let line = (payload == nil ? "GET" : "PUT") + " /v1/" + path
        var canRetry = director
        while true {
            try Task.checkCancellation()
            let used = challenge.current
            var outgoing = request
            if let used { try challenge.sign(&outgoing, challenge: used, line: line) }
            let (data, response) = try await ConsoleTransport.session.data(for: outgoing)
            guard let http = response as? HTTPURLResponse else { throw ConsoleError.invalid }
            if director && (http.statusCode == 200 || http.statusCode == 403) {
                if let next = http.value(forHTTPHeaderField: "X-Console-Challenge") {
                    guard ConsoleChallenge.valid(next) else { throw ConsoleError.invalid }
                    challenge.replace(used, with: next)
                    // Only a read-only handshake may retry. Never replay a PUT.
                    if canRetry && http.statusCode == 403 && used != next {
                        canRetry = false
                        continue
                    }
                } else if http.statusCode == 200 {
                    challenge.replace(used, with: nil) // Temporary address-only grant.
                }
            }
            guard (200...202).contains(http.statusCode) else { throw ConsoleError.http(http.statusCode) }
            guard (2...524288).contains(data.count),
                  let object = try JSONSerialization.jsonObject(with: data) as? ConsoleJSON else { throw ConsoleError.invalid }
            return object
        }
    }

    func verify(_ expected: String) async throws -> ConsoleJSON {
        let state = try await request("director")
        guard let id = state["cameraID"] as? String, !id.isEmpty,
              expected.isEmpty || expected == id else { throw ConsoleError.identity }
        return state
    }

    func calibrate(_ identity: String, recording: Bool) async throws -> ConsoleClock {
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
            guard try await request("recording")["ready"] as? Bool == true,
                  try await request("stream")["output"] as? String == "file" else { throw ConsoleError.unavailable }
        }
        return try ConsoleClock(probes)
    }
}
