import Foundation
import Network

/// Only the header is interpreted. Consume the complete body before parsing the
/// next request or interleaved RTCP packet, even when reads split the body.
enum RTSPRequest: Equatable {
    case incomplete, invalid
    case complete(header: String, bytes: Int)

    static func parse(_ data: Data) -> RTSPRequest {
        guard let end = data.range(of: Data([13, 10, 13, 10]))?.upperBound else {
            return data.count >= 8192 ? .invalid : .incomplete
        }
        let headerBytes = end - data.startIndex
        guard headerBytes <= 8192, let text = String(data: data[..<end], encoding: .utf8) else {
            return .invalid
        }
        var length: Int?
        for line in text.components(separatedBy: "\r\n").dropFirst() {
            guard let colon = line.firstIndex(of: ":"),
                  line[..<colon].trimmingCharacters(in: .whitespaces).lowercased() == "content-length" else { continue }
            let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            guard length == nil, let n = Int(value), (0...65536).contains(n) else { return .invalid }
            length = n
        }
        let size = headerBytes + (length ?? 0)
        return data.count < size ? .incomplete : .complete(header: text, bytes: size)
    }
}

/// Reserve the RTP channel and its adjacent RTCP channel as one pair.
/// Do not change an existing reservation when a SETUP retry fails.
struct InterleavedChannels {
    private(set) var video: Int?
    private(set) var audio: Int?

    mutating func setup(isAudio: Bool, transport: String) -> Bool {
        let other = isAudio ? video : audio
        let channel: Int
        if let field = transport.range(of: "interleaved=", options: .caseInsensitive) {
            let value = transport[field.upperBound...].prefix { $0 != ";" }
            let pair = value.split(separator: "-", omittingEmptySubsequences: false)
            guard pair.count == 1 || pair.count == 2,
                  let first = Int(pair[0].trimmingCharacters(in: .whitespacesAndNewlines)),
                  (0...254).contains(first) else { return false }
            if pair.count == 2 && Int(pair[1].trimmingCharacters(in: .whitespacesAndNewlines)) != first + 1 {
                return false
            }
            channel = first
        } else if let previous = isAudio ? audio : video {
            channel = previous
        } else {
            // An odd-numbered reservation can overlap two even-numbered pairs.
            var candidate = isAudio ? 2 : 0
            if let other {
                while abs(candidate - other) < 2 { candidate += 2 }
            }
            channel = candidate
        }
        if let other, abs(channel - other) < 2 { return false }
        if isAudio { audio = channel } else { video = channel }
        return true
    }
}

/// One independently playable path on a shared RTSP listener.
final class RTSPMount {
    let path: String
    let videoCodec: String
    let audioEnabled: Bool
    let udpBasePort: UInt16
    var onSessionPlay: ((String, UInt16, UInt16, Bool, NWConnection, Int, Int, Bool, Int) -> Void)?
    var onSessionStop: (() -> Void)?
    var onClientChange: ((String?) -> Void)?
    var onVideoLoss: ((UInt8) -> Void)?
    var getSps: (() -> Data?)?
    var getPps: (() -> Data?)?
    var getVps: (() -> Data?)?

    // HTTP diagnostics run off the RTSP queue. Never block that queue on the UI.
    private let statusLock = NSLock()
    private var status = (ip: "", transport: "", state: "idle")
    var clientIP: String { statusLock.lock(); defer { statusLock.unlock() }; return status.ip }
    var transport: String { statusLock.lock(); defer { statusLock.unlock() }; return status.transport }
    var sessionState: String { statusLock.lock(); defer { statusLock.unlock() }; return status.state }

    fileprivate func publish(ip: String = "", transport: String = "", state: String = "idle") {
        statusLock.lock()
        status = (ip, transport, state)
        statusLock.unlock()
    }

    init(path: String, videoCodec: String, audioEnabled: Bool, udpBasePort: UInt16) {
        self.path = path
        self.videoCodec = videoCodec.lowercased()
        self.audioEnabled = audioEnabled
        self.udpBasePort = udpBasePort
    }

    static func normalize(_ input: String) -> String? {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.hasPrefix("//") else { return nil }
        let name = text.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let parts = name.split(separator: "/", omittingEmptySubsequences: false)
        guard !name.isEmpty, name.utf8.count <= 256,
              !parts.contains(where: { $0.isEmpty || $0 == "." || $0 == ".." }),
              name.unicodeScalars.allSatisfy({ CharacterSet.urlPathAllowed.contains($0) && $0 != "%" })
        else { return nil }
        return "/" + name
    }

    static func distinct(_ a: String, _ b: String) -> Bool {
        a != b && !(a + "/track0" == b || a + "/track1" == b ||
                    b + "/track0" == a || b + "/track1" == a)
    }
}

final class SimpleRTSPServer {
    fileprivate let port: UInt16
    let main: RTSPMount
    let preview: RTSPMount?
    let mainEnabled: Bool
    var bindIP = ""
    var cameraID = ""
    var onTransportEvent: ((String) -> Void)?
    var onListening: (() -> Void)?
    var onFailure: ((String) -> Void)?
    var onLocalAddress: ((String) -> Void)?
    private var listener: NWListener?
    fileprivate let queue = DispatchQueue(label: "com.gld.rtsp_camera.rtspServerQueue")
    private var isRunning = false
    private var previewPaused = false
    // Connections remain unassigned until DESCRIBE or SETUP selects a path.
    private var sessions: [ObjectIdentifier: RTSPSession] = [:]

    init(port: UInt16, path: String, videoCodec: String, audioEnabled: Bool, preview: RTSPMount? = nil,
         mainEnabled: Bool = true) {
        self.port = port
        self.mainEnabled = mainEnabled
        main = RTSPMount(path: path, videoCodec: videoCodec, audioEnabled: audioEnabled, udpBasePort: 50000)
        self.preview = preview
    }

    func start() {
        guard !isRunning else { return }
        
        do {
            let tcpOptions = NWProtocolTCP.Options()
            tcpOptions.noDelay = true
            // A passive UDP player need not send RTCP or RTSP requests.
            // Probe its control connection and let transport failure end PLAY.
            tcpOptions.enableKeepalive = true
            tcpOptions.keepaliveIdle = 30
            tcpOptions.keepaliveInterval = 10
            tcpOptions.keepaliveCount = 3
            // Interleaved RTP can have outstanding writes or a stuck zero window.
            tcpOptions.connectionDropTime = 60
            tcpOptions.persistTimeout = 60
            let parameters = NWParameters(tls: nil, tcp: tcpOptions)
            parameters.serviceClass = .interactiveVideo
            parameters.allowLocalEndpointReuse = true
            let listenPort = NWEndpoint.Port(integerLiteral: port)
            if bindIP.isEmpty {
                listener = try NWListener(using: parameters, on: listenPort)
            } else {
                parameters.requiredLocalEndpoint = .hostPort(host: .init(bindIP), port: listenPort)
                listener = try NWListener(using: parameters)
            }
            
            listener?.newConnectionHandler = { [weak self] connection in
                self?.handleNewConnection(connection)
            }
            
            listener?.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    self.onListening?()
                    print("RTSP Server listening on port \(self.port)")
                case .waiting(let error):
                    // A temporary path change does not invalidate existing connections.
                    self.onTransportEvent?("RTSP listener waiting: \(error)")
                case .failed(let error):
                    self.onFailure?(error.localizedDescription)
                    print("RTSP Server listener failed: \(error)")
                default:
                    break
                }
            }
            
            isRunning = true
            listener?.start(queue: queue)
        } catch {
            onFailure?(error.localizedDescription)
            print("Failed to start RTSP listener: \(error)")
        }
    }
    
    func stop() {
        queue.async {
            self.isRunning = false
            self.listener?.cancel()
            self.listener = nil
            self.sessions.values.forEach { $0.close() }
            self.sessions.removeAll()
            self.main.publish()
            self.preview?.publish()
        }
    }

    func recordActivity(_ connection: NWConnection, expected: Int) {
        queue.async { [weak self] in
            guard let session = self?.sessions[ObjectIdentifier(connection)], session.acceptsSender(expected) else { return }
            session.lastActivity = ProcessInfo.processInfo.systemUptime
        }
    }

    func failSession(_ connection: NWConnection, reason: String, expected: Int) {
        queue.async { [weak self] in
            guard let self, let session = self.sessions[ObjectIdentifier(connection)], session.acceptsSender(expected) else { return }
            self.onTransportEvent?((session.mount?.path ?? "RTSP") + " " + reason)
            self.clearSession(session: session)
        }
    }

    func pausePreview(_ paused: Bool) {
        queue.async { [weak self] in
            guard let self, let preview = self.preview else { return }
            self.previewPaused = paused
            if paused, let current = self.sessions.values.first(where: { $0.mount === preview }) {
                self.onTransportEvent?(preview.path + " paused to protect main stream")
                self.clearSession(session: current)
            }
        }
    }

    private func handleNewConnection(_ connection: NWConnection) {
        // NWListener already delivers on queue. Bound the number and lifetime of
        // sockets that have not selected a stream, including OPTIONS-only probes.
        guard isRunning, sessions.count < 10 else { connection.cancel(); return }
        let session = register(connection)
        session.start()
        queue.asyncAfter(deadline: .now() + 10) { [weak self, weak session] in
            if let session, !session.isPlaying && !session.paused { self?.clearSession(session: session) }
        }
    }

    func register(_ connection: NWConnection) -> RTSPSession {
        let session = RTSPSession(connection: connection, server: self)
        sessions[ObjectIdentifier(connection)] = session
        return session
    }

    func resolve(_ target: String, setup: Bool) -> RTSPMount? {
        guard let path = URLComponents(string: target)?.path else { return nil }
        let name = path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let key = "/" + name
        for mount in [main, preview].compactMap({ $0 }) {
            if key == mount.path || (setup && (key == mount.path + "/track0" || key == mount.path + "/track1")) {
                return mount
            }
        }
        return nil
    }

    fileprivate func claim(_ session: RTSPSession, mount: RTSPMount) -> String? {
        if (mount === main && !mainEnabled) || (mount === preview && previewPaused) {
            return "503 Service Unavailable"
        }
        if let old = sessions.values.first(where: { $0.mount === mount }) {
            if old === session { return nil }
            if old.isPlaying && ProcessInfo.processInfo.systemUptime - old.lastActivity < 60 {
                return "453 Not Enough Bandwidth"
            }
            clearSession(session: old)
        }
        session.mount = mount
        mount.publish(ip: session.getClientIp(), state: "connected")
        mount.onClientChange?(session.getClientIp())
        return nil
    }

    fileprivate func clearSession(session: RTSPSession) {
        guard sessions.removeValue(forKey: ObjectIdentifier(session.connection)) != nil else { return }
        let playing = session.didStart
        if playing { onTransportEvent?((session.mount?.path ?? "RTSP") + " stopped") }
        session.close()
        session.mount?.publish()
        session.mount?.onClientChange?(nil)
        if playing { session.mount?.onSessionStop?() }
    }
}

// MARK: - RTSP Session
final class RTSPSession {
    let connection: NWConnection
    private weak var server: SimpleRTSPServer?
    private let queue: DispatchQueue
    var lastActivity = ProcessInfo.processInfo.systemUptime
    var mount: RTSPMount?
    private var closing = false
    
    private var cSeq = 0
    private var clientVideoPort: UInt16 = 0
    private var clientAudioPort: UInt16 = 0
    private(set) var isPlaying = false
    private(set) var paused = false
    private(set) var didStart = false
    private(set) var playGeneration = 0
    private let methods = "OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER"
    private let rtspSessionId = String(format: "%08X", UInt32.random(in: 0...UInt32.max))
    
    private var videoSetup = false
    private var audioSetup = false
    private var useTcp = false
    private var tcpChannels = InterleavedChannels()
    private var videoTcpChannel: Int { tcpChannels.video ?? 0 }
    private var audioTcpChannel: Int { tcpChannels.audio ?? 2 }
    
    private var requestBuffer = Data()
    private var captureTime = false
    
    init(connection: NWConnection, server: SimpleRTSPServer) {
        self.queue = server.queue
        self.connection = connection
        self.server = server
    }
    
    func start() {
        connection.stateUpdateHandler = { [weak self] state in
            guard let self = self else { return }
            switch state {
            case .ready:
                print("[RTSPCamera] Session connection ready")
            case .failed(let error):
                self.server?.onTransportEvent?((self.mount?.path ?? "RTSP") + " connection failed: \(error)")
                self.handleDisconnect()
            case .cancelled:
                print("[RTSPCamera] Session connection cancelled")
                self.handleDisconnect()
            default:
                break
            }
        }
        connection.start(queue: queue)
        readNext()
    }
    
    func close() {
        closing = true
        connection.cancel()
        isPlaying = false
        paused = false
        didStart = false
    }
    
    private func readNext() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 4096) { [weak self] data, _, isComplete, error in
            guard let self, !self.closing else { return }
            
            if let error = error {
                self.server?.onTransportEvent?((self.mount?.path ?? "RTSP") + " read error: \(error)")
                self.handleDisconnect()
                return
            }
            
            if isComplete {
                self.server?.onTransportEvent?((self.mount?.path ?? "RTSP") + " client closed connection")
                self.handleDisconnect()
                return
            }
            
            if let data = data, !data.isEmpty {
                self.requestBuffer.append(data)
                self.processBuffer()
            }
            
            if !self.closing { self.readNext() }
        }
    }
    
    private func processBuffer() {
        while !requestBuffer.isEmpty {
            if requestBuffer[0] == 0x24 { // '$'
                guard requestBuffer.count >= 4 else { return }
                let length = (Int(requestBuffer[2]) << 8) | Int(requestBuffer[3])
                guard requestBuffer.count >= 4 + length else { return }
                lastActivity = ProcessInfo.processInfo.systemUptime
                // Receiver Report, first report block: fraction lost at offset 12.
                if isPlaying && useTcp, Int(requestBuffer[1]) == videoTcpChannel + 1, length >= 32,
                   requestBuffer[5] == 201, requestBuffer[4] & 0x1f > 0 {
                    mount?.onVideoLoss?(requestBuffer[16])
                }
                requestBuffer.removeSubrange(0..<(4 + length))
            } else {
                switch RTSPRequest.parse(requestBuffer) {
                case .incomplete:
                    return
                case .invalid:
                    server?.onTransportEvent?("Invalid RTSP request framing")
                    handleDisconnect()
                    return
                case let .complete(requestString, consumed):
                    requestBuffer.removeSubrange(0..<consumed)
                    print("[RTSPCamera] Client Request:\n\(requestString.trimmingCharacters(in: .whitespacesAndNewlines))")
                    lastActivity = ProcessInfo.processInfo.systemUptime
                    let (response, isPlayRequest) = processRequest(requestString)
                    let generation = playGeneration
                    print("[RTSPCamera] Server Response:\n\(response.trimmingCharacters(in: .whitespacesAndNewlines))")
                    let closeAfterReply = closing
                    connection.send(content: response.data(using: .utf8), completion: .contentProcessed({ [weak self] error in
                        guard let self = self else { return }
                        if let error = error {
                            print("[RTSPCamera] Error sending response: \(error)")
                        } else {
                            print("[RTSPCamera] Response sent successfully, isPlayRequest = \(isPlayRequest)")
                        }
                        if closeAfterReply || error != nil {
                            self.handleDisconnect()
                        } else if isPlayRequest && !self.closing {
                            self.triggerSessionPlay(generation)
                        }
                    }))
                    if closing { return }
                }
            }
        }
    }
    
    // A pipelined PAUSE can arrive before the prior PLAY reply has drained.
    func triggerSessionPlay(_ generation: Int) {
        guard isPlaying, !closing, !didStart, playGeneration == generation else { return }
        didStart = true
        publishStatus()
        server?.onTransportEvent?((mount?.path ?? "RTSP") + (useTcp ? " PLAY TCP" : " PLAY UDP"))
        mount?.onSessionPlay?(getClientIp(), clientVideoPort, clientAudioPort, useTcp, connection, videoTcpChannel, audioSetup ? audioTcpChannel : -1, captureTime, generation)
    }

    // An old sender may finish on the RTSP queue after PAUSE followed by PLAY.
    func acceptsSender(_ generation: Int) -> Bool {
        isPlaying && didStart && !closing && playGeneration == generation
    }

    private func publishStatus() {
        mount?.publish(ip: getClientIp(), transport: useTcp ? "TCP" : "UDP",
                       state: paused ? "paused" : didStart ? "playing" : "connected")
    }

    private func expirePause(_ generation: Int, after delay: TimeInterval = 60) {
        queue.asyncAfter(deadline: .now() + delay) { [weak self] in
            guard let self, self.paused, self.playGeneration == generation else { return }
            let remaining = 60 - (ProcessInfo.processInfo.systemUptime - self.lastActivity)
            if remaining > 0 { self.expirePause(generation, after: remaining) }
            else { self.handleDisconnect() }
        }
    }

    func processRequest(_ request: String) -> (String, Bool) {
        let lines = request.components(separatedBy: "\r\n")
        guard let firstLine = lines.first else { return (buildResponse("400 Bad Request", ""), false) }
        
        let parts = firstLine.components(separatedBy: " ")
        guard parts.count >= 3 else { return (buildResponse("400 Bad Request", ""), false) }
        
        let method = parts[0]
        let url = parts[1]
        
        // Parse CSeq
        for line in lines {
            if line.lowercased().hasPrefix("cseq:") {
                let seqStr = line.components(separatedBy: ":").last?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                cSeq = Int(seqStr) ?? 0
            }
        }
        
        if method == "DESCRIBE" || method == "SETUP" || method == "PLAY" {
            guard let server else { return (buildResponse("503 Service Unavailable", ""), false) }
            let selected: RTSPMount?
            if let mount, method == "SETUP", ["track0", "track1"].contains(url) {
                selected = mount
            } else {
                selected = server.resolve(url, setup: method == "SETUP")
            }
            guard let selected else { return (buildResponse("404 Not Found", ""), false) }
            if let mount, mount !== selected { return (buildResponse("455 Method Not Valid in This State", ""), false) }
            if method == "PLAY" && !videoSetup { return (buildResponse("455 Method Not Valid in This State", ""), false) }
            if mount == nil {
                if let error = server.claim(self, mount: selected) {
                    closing = true
                    return (buildResponse(error, "Connection: close"), false)
                }
                if selected === server.main, let localIP { server.onLocalAddress?(localIP) }
            }
        }

        print("RTSP \(method) for \(url)")
        
        switch method {
        case "OPTIONS":
            if let server, !server.mainEnabled, server.resolve(url, setup: false) === server.main {
                return (buildResponse("503 Service Unavailable", ""), false)
            }
            return (buildResponse("200 OK", "Public: \(methods)"), false)
            
        case "DESCRIBE":
            let sdp = buildSDP()
            return (buildResponse(
                "200 OK",
                "Content-Type: application/sdp\r\nContent-Length: \(sdp.utf8.count)",
                sdp
            ), false)
            
        case "SETUP":
            // Existing RTP senders own the negotiated channels and sockets until teardown.
            guard !isPlaying else { return (buildResponse("455 Method Not Valid in This State", ""), false) }
            // Only the control suffix names the track: the stream path itself may contain "track1".
            // Anything else (a player using the aggregate URL) is the video track.
            let track = URLComponents(string: url)?.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            let isAudio = url == "track1" || track.map { "/" + $0 == (mount?.path ?? "") + "/track1" } == true
            if isAudio && mount?.audioEnabled != true {
                return (buildResponse("404 Not Found", ""), false)
            }
            var transportHeader = ""
            for line in lines {
                if line.lowercased().hasPrefix("transport:") {
                    transportHeader = line
                    break
                }
            }
            
            let isTcpRequest = transportHeader.lowercased().contains("tcp") || transportHeader.lowercased().contains("interleaved")
            
            guard !(videoSetup || audioSetup) || isTcpRequest == useTcp else {
                return (buildResponse("461 Unsupported Transport", ""), false)
            }
            // Extract ports
            var clientPort: UInt16 = 0
            if let portRangeRange = transportHeader.range(of: "client_port=") {
                let portsSubstring = transportHeader[portRangeRange.upperBound...]
                let ports = portsSubstring.components(separatedBy: ";").first?.components(separatedBy: "-") ?? []
                if let firstPort = ports.first, let portVal = UInt16(firstPort.trimmingCharacters(in: .whitespacesAndNewlines)) {
                    clientPort = portVal
                }
            }
            
            if isTcpRequest {
                guard tcpChannels.setup(isAudio: isAudio, transport: transportHeader) else {
                    return (buildResponse("461 Unsupported Transport", ""), false)
                }
            } else if clientPort == 0 || clientPort == UInt16.max {
                return (buildResponse("461 Unsupported Transport", ""), false)
            }
            // A rejected SETUP must leave a later UDP or TCP retry free to choose its transport.
            useTcp = isTcpRequest
            if isAudio { audioSetup = true } else { videoSetup = true }
            var transportResp = ""
            if useTcp {
                let ch = !isAudio ? videoTcpChannel : audioTcpChannel
                transportResp = "Transport: RTP/AVP/TCP;unicast;interleaved=\(ch)-\(ch+1)\r\nSession: \(rtspSessionId)"
            } else {
                if !isAudio {
                    clientVideoPort = clientPort
                } else {
                    clientAudioPort = clientPort
                }
                let port = Int(mount?.udpBasePort ?? 50000) + (isAudio ? 2 : 0)
                let serverPortRange = "\(port)-\(port+1)"
                transportResp = "Transport: RTP/AVP;unicast;client_port=\(clientPort)-\(clientPort+1);server_port=\(serverPortRange)\r\nSession: \(rtspSessionId)"
            }
            publishStatus()
            return (buildResponse("200 OK", transportResp), false)
            
        case "PLAY":
            guard videoSetup else { return (buildResponse("455 Method Not Valid in This State", ""), false) }
            let start = !isPlaying
            if start {
                playGeneration += 1
                paused = false
                isPlaying = true
            }
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), start)

        case "PAUSE":
            guard let mount, isPlaying, server?.resolve(url, setup: false) === mount else {
                return (buildResponse("455 Method Not Valid in This State", ""), false)
            }
            isPlaying = false
            paused = true
            if didStart {
                didStart = false
                mount.onSessionStop?()
            }
            publishStatus()
            expirePause(playGeneration)
            server?.onTransportEvent?(mount.path + " PAUSE")
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), false)
            
        case "TEARDOWN":
            server?.onTransportEvent?((mount?.path ?? "RTSP") + " TEARDOWN")
            closing = true
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), false)
            
        case "GET_PARAMETER", "SET_PARAMETER":
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), false)
            
        default:
            return (buildResponse("405 Method Not Allowed", "Allow: \(methods)"), false)
        }
    }
    
    private var localIP: String? {
        guard case let .hostPort(host, _) = connection.currentPath?.localEndpoint else { return nil }
        return String(describing: host).components(separatedBy: "%")[0]
    }

    private func buildSDP() -> String {
        guard let server, let mount else { return "" }
        let isH265 = (mount.videoCodec == "h265")
        
        let sps = mount.getSps?()
        let pps = mount.getPps?()
        let vps = mount.getVps?()
        
        print("[RTSPCamera] buildSDP: SPS length = \(sps?.count ?? -1), PPS length = \(pps?.count ?? -1), VPS length = \(vps?.count ?? -1)")
        
        let ip = localIP ?? Utils.getIPAddress()
        let authority = ip.contains(":") ? "[\(ip)]" : ip
        let base = "rtsp://\(authority):\(server.port)\(mount.path)"
        
        var videoSection = ""
        if isH265 {
            var sprop = ""
            if let vps = vps, let sps = sps, let pps = pps {
                let vpsB64 = extractNAL(vps).base64EncodedString()
                let spsB64 = extractNAL(sps).base64EncodedString()
                let ppsB64 = extractNAL(pps).base64EncodedString()
                sprop = " sprop-vps=\(vpsB64);sprop-sps=\(spsB64);sprop-pps=\(ppsB64)"
            }
            videoSection = "m=video 0 RTP/AVP 96\r\n" +
                           "a=rtpmap:96 H265/90000\r\n" +
                           "a=fmtp:96\(sprop)\r\n" +
                           "a=control:\(base)/track0\r\n"
        } else {
            var sprop = ""
            if let sps = sps, let pps = pps {
                let spsB64 = extractNAL(sps).base64EncodedString()
                let ppsB64 = extractNAL(pps).base64EncodedString()
                sprop = ";sprop-parameter-sets=\(spsB64),\(ppsB64)"
            }
            
            // Dynamically extract profile-level-id from H.264 SPS payload
            var profileLevelId = ""
            if let sps = sps {
                let spsBytes = extractNAL(sps)
                if spsBytes.count >= 4 {
                    profileLevelId = String(format: ";profile-level-id=%02x%02x%02x", spsBytes[1], spsBytes[2], spsBytes[3])
                    print("[RTSPCamera] Extracted profile-level-id from SPS: \(profileLevelId)")
                }
            }
            
            videoSection = "m=video 0 RTP/AVP 96\r\n" +
                           "a=rtpmap:96 H264/90000\r\n" +
                           "a=fmtp:96 packetization-mode=1\(profileLevelId)\(sprop)\r\n" +
                           "a=control:\(base)/track0\r\n"
        }
        
        // Decided once per player, so its stream always matches its SDP.
        if !isPlaying && !paused { captureTime = SyncClock.shared.synced }
        if captureTime {
            videoSection += "a=extmap:1 urn:ietf:params:rtp-hdrext:ntp-64\r\n"
            videoSection += "a=x-camera-id:\(server.cameraID)\r\n"
        }
        let audioSection = mount.audioEnabled ?
            "m=audio 0 RTP/AVP 97\r\n" +
            "a=rtpmap:97 mpeg4-generic/44100/1\r\n" +
            "a=fmtp:97 streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=1208\r\n" +
            "a=control:\(base)/track1\r\n" : ""
            
        return "v=0\r\n" +
               "o=- 0 0 IN \(ip.contains(":") ? "IP6" : "IP4") \(ip)\r\n" +
               "s=RTSP Camera\r\n" +
               (ip.contains(":") ? "c=IN IP6 ::\r\n" : "c=IN IP4 0.0.0.0\r\n") +
               "t=0 0\r\n" +
               "a=range:npt=now-\r\n" +
               videoSection +
               audioSection
    }
    
    private func extractNAL(_ data: Data) -> Data {
        if data.count >= 4 && data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1 {
            return data.subdata(in: 4..<data.count)
        } else if data.count >= 3 && data[0] == 0 && data[1] == 0 && data[2] == 1 {
            return data.subdata(in: 3..<data.count)
        }
        return data
    }
    
    private func buildResponse(_ status: String, _ headers: String, _ body: String = "") -> String {
        // Without headers, leave no extra blank line: a client would read it as the next reply.
        let extra = headers.isEmpty ? "" : headers + "\r\n"
        return "RTSP/1.0 \(status)\r\nCSeq: \(cSeq)\r\n\(extra)\r\n\(body)"
    }
    
    fileprivate func getClientIp() -> String {
        switch connection.endpoint {
        case .hostPort(let host, _):
            return String(describing: host)
        default:
            return "127.0.0.1"
        }
    }
    
    private func handleDisconnect() {
        server?.clearSession(session: self)
    }
}
