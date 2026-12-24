import Foundation
import Network

class SimpleRTSPServer {
    fileprivate let port: UInt16
    fileprivate let path: String
    fileprivate let videoCodec: String
    fileprivate let audioEnabled: Bool
    
    var bindIP = ""
    var captureTime = false
    var cameraID = ""
    var onTransportEvent: ((String) -> Void)?
    var onFailure: ((String) -> Void)?
    var onLocalAddress: ((String) -> Void)?
    var onVideoLoss: ((UInt8) -> Void)?
    private var listener: NWListener?
    fileprivate let queue = DispatchQueue(label: "com.gld.rtsp_camera.rtspServerQueue")
    private var isRunning = false
    
    // Callbacks to communicate with StreamManager/MainActivity equivalent
    var onSessionPlay: ((String, UInt16, UInt16, Bool, NWConnection?, Int, Int) -> Void)?
    var onSessionStop: (() -> Void)?
    var onClientChange: ((String?) -> Void)?
    
    // Session state and connection callbacks share the server queue.
    private var activeSession: RTSPSession?
    
    // SPS, PPS, VPS data providers
    var getSps: (() -> Data?)?
    var getPps: (() -> Data?)?
    var getVps: (() -> Data?)?
    
    init(port: UInt16, path: String, videoCodec: String, audioEnabled: Bool) {
        self.port = port
        self.path = path
        self.videoCodec = videoCodec.lowercased()
        self.audioEnabled = audioEnabled
    }
    
    func start() {
        guard !isRunning else { return }
        
        do {
            let parameters = NWParameters.tcp
            parameters.serviceClass = .interactiveVideo
            parameters.allowLocalEndpointReuse = true
            if let tcpOptions = parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
                tcpOptions.noDelay = true
            }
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
            
            listener?.start(queue: queue)
            isRunning = true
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
            self.activeSession?.close()
            self.activeSession = nil
        }
    }

    func recordActivity(_ connection: NWConnection) {
        queue.async { [weak self] in
            guard let session = self?.activeSession, session.connection === connection else { return }
            session.lastActivity = ProcessInfo.processInfo.systemUptime
        }
    }

    private func handleNewConnection(_ connection: NWConnection) {
        queue.async { [weak self] in
            guard let self = self else { return }
            
            guard self.isRunning else { connection.cancel(); return }
            let clientIp = self.getIPAddress(from: connection.endpoint) ?? "Unknown"
            
            if let oldSession = self.activeSession {
                if oldSession.isPlaying && ProcessInfo.processInfo.systemUptime - oldSession.lastActivity < 60 {
                    let rejected = RTSPSession(connection: connection, server: self)
                    rejected.rejectBusy = true
                    rejected.start()
                    // Retain the short-lived session until its reply or the request deadline.
                    self.queue.asyncAfter(deadline: .now() + 5) { rejected.close() }
                    return
                }
                print("New connection from \(clientIp) while session from \(oldSession.getClientIp()) is active. Closing old session.")
                oldSession.close()
                self.activeSession = nil
                self.onSessionStop?()
            }
            
            print("Accepted RTSP connection from \(clientIp)")
            self.onClientChange?(clientIp)
            
            let session = RTSPSession(connection: connection, server: self)
            self.activeSession = session
            session.start()
        }
    }
    
    fileprivate func clearSession(session: RTSPSession) {
        queue.async { [weak self] in
            guard let self = self else { return }
            if self.activeSession === session {
                self.activeSession = nil
                self.onClientChange?(nil)
                self.onSessionStop?()
            }
        }
    }
    
    private func getIPAddress(from endpoint: NWEndpoint) -> String? {
        switch endpoint {
        case .hostPort(let host, _):
            return String(describing: host)
        default:
            return nil
        }
    }
}

// MARK: - RTSP Session
private class RTSPSession {
    let connection: NWConnection
    private weak var server: SimpleRTSPServer?
    private let queue: DispatchQueue
    var lastActivity = ProcessInfo.processInfo.systemUptime
    var rejectBusy = false
    private var closing = false
    
    private var cSeq = 0
    private var clientVideoPort: UInt16 = 0
    private var clientAudioPort: UInt16 = 0
    var isPlaying = false
    private let rtspSessionId = String(format: "%08X", UInt32.random(in: 0...UInt32.max))
    
    private var videoSetup = false
    private var audioSetup = false
    private var useTcp = false
    private var videoTcpChannel = 0
    private var audioTcpChannel = 2
    
    private var requestBuffer = Data()
    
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
                if !self.rejectBusy, let ip = self.localIP { self.server?.onLocalAddress?(ip) }
                print("[RTSPCamera] Session connection ready")
            case .failed(let error):
                self.server?.onTransportEvent?("RTSP connection failed: \(error)")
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
    }
    
    private func readNext() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 4096) { [weak self] data, _, isComplete, error in
            guard let self = self else { return }
            
            if let error = error {
                self.server?.onTransportEvent?("RTSP read error: \(error)")
                self.handleDisconnect()
                return
            }
            
            if isComplete {
                self.server?.onTransportEvent?("RTSP client closed connection")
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
                if Int(requestBuffer[1]) == videoTcpChannel + 1, length >= 32,
                   requestBuffer[5] == 201, requestBuffer[4] & 0x1f > 0 {
                    server?.onVideoLoss?(requestBuffer[16])
                }
                requestBuffer.removeSubrange(0..<(4 + length))
            } else {
                let delimiter = Data([0x0D, 0x0A, 0x0D, 0x0A])
                guard let range = requestBuffer.range(of: delimiter) else {
                    if requestBuffer.count > 8192 {
                        print("[RTSPCamera] Warning: request buffer exceeded 8KB without delimiter, clearing.")
                        requestBuffer.removeAll()
                    }
                    return
                }
                
                let requestData = requestBuffer.subdata(in: 0..<range.upperBound)
                requestBuffer.removeSubrange(0..<range.upperBound)
                
                if let requestString = String(data: requestData, encoding: .utf8) {
                    print("[RTSPCamera] Client Request:\n\(requestString.trimmingCharacters(in: .whitespacesAndNewlines))")
                    lastActivity = ProcessInfo.processInfo.systemUptime
                    let (response, isPlayRequest) = processRequest(requestString)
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
                            self.triggerSessionPlay()
                        }
                    }))
                    if closing { return }
                }
            }
        }
    }
    
    private var didStart = false
    private func triggerSessionPlay() {
        print("[RTSPCamera] triggerSessionPlay called. isPlaying = \(isPlaying)")
        if !didStart {
            didStart = true
            let clientIp = getClientIp()
            print("[RTSPCamera] Triggering server.onSessionPlay: host=\(clientIp), videoPort=\(clientVideoPort), audioPort=\(clientAudioPort), useTcp=\(useTcp)")
            server?.onSessionPlay?(clientIp, clientVideoPort, clientAudioPort, useTcp, connection, videoTcpChannel, audioSetup ? audioTcpChannel : -1)
        }
    }
    
    private func processRequest(_ request: String) -> (String, Bool) {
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
        
        if rejectBusy {
            closing = true
            return (buildResponse("453 Not Enough Bandwidth", "Connection: close"), false)
        }

        print("RTSP \(method) for \(url)")
        
        switch method {
        case "OPTIONS":
            return (buildResponse("200 OK", "Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER"), false)
            
        case "DESCRIBE":
            let sdp = buildSDP()
            return (buildResponse(
                "200 OK",
                "Content-Type: application/sdp\r\nContent-Length: \(sdp.utf8.count)",
                sdp
            ), false)
            
        case "SETUP":
            // Only the control suffix names the track: the stream path itself may contain "track1".
            // Anything else (a player using the aggregate URL) is the video track.
            let isAudio = url.hasSuffix("/track1") || url.hasSuffix("/track1/")
            if isAudio && server?.audioEnabled != true {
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
                useTcp = true
                if let interleavedRangeRange = transportHeader.range(of: "interleaved=") {
                    let channelsSubstring = transportHeader[interleavedRangeRange.upperBound...]
                    let channels = channelsSubstring.components(separatedBy: ";").first?.components(separatedBy: "-") ?? []
                    if let firstChannel = channels.first, let channelVal = Int(firstChannel.trimmingCharacters(in: .whitespacesAndNewlines)) {
                        guard (0...254).contains(channelVal) else { return (buildResponse("461 Unsupported Transport", ""), false) }
                        if !isAudio {
                            videoTcpChannel = channelVal
                        } else {
                            audioTcpChannel = channelVal
                        }
                    }
                }
            }
            
            if !isTcpRequest && (clientPort == 0 || clientPort == UInt16.max) {
                return (buildResponse("461 Unsupported Transport", ""), false)
            }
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
                let serverPortRange = !isAudio ? "50000-50001" : "50002-50003"
                transportResp = "Transport: RTP/AVP;unicast;client_port=\(clientPort)-\(clientPort+1);server_port=\(serverPortRange)\r\nSession: \(rtspSessionId)"
            }
            return (buildResponse("200 OK", transportResp), false)
            
        case "PLAY":
            guard videoSetup else { return (buildResponse("455 Method Not Valid in This State", ""), false) }
            isPlaying = true
            print("[RTSPCamera] PLAY request parsed successfully. Session: \(rtspSessionId)")
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), true)
            
        case "TEARDOWN":
            closing = true
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), false)
            
        case "GET_PARAMETER", "SET_PARAMETER":
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), false)
            
        default:
            return (buildResponse("200 OK", "Session: \(rtspSessionId)"), false)
        }
    }
    
    private var localIP: String? {
        guard case let .hostPort(host, _) = connection.currentPath?.localEndpoint else { return nil }
        return String(describing: host).components(separatedBy: "%")[0]
    }

    private func buildSDP() -> String {
        guard let server = server else { return "" }
        let isH265 = (server.videoCodec == "h265")
        
        let sps = server.getSps?()
        let pps = server.getPps?()
        let vps = server.getVps?()
        
        print("[RTSPCamera] buildSDP: SPS length = \(sps?.count ?? -1), PPS length = \(pps?.count ?? -1), VPS length = \(vps?.count ?? -1)")
        
        let ip = localIP ?? Utils.getIPAddress()
        let authority = ip.contains(":") ? "[\(ip)]" : ip
        let base = "rtsp://\(authority):\(server.port)\(server.path)"
        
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
            var profileLevelId = "42e01f"
            if let sps = sps {
                let spsBytes = extractNAL(sps)
                if spsBytes.count >= 4 {
                    profileLevelId = String(format: "%02x%02x%02x", spsBytes[1], spsBytes[2], spsBytes[3])
                    print("[RTSPCamera] Extracted profile-level-id from SPS: \(profileLevelId)")
                }
            }
            
            videoSection = "m=video 0 RTP/AVP 96\r\n" +
                           "a=rtpmap:96 H264/90000\r\n" +
                           "a=fmtp:96 packetization-mode=1;profile-level-id=\(profileLevelId)\(sprop)\r\n" +
                           "a=control:\(base)/track0\r\n"
        }
        
        // Decided once per player, so its stream always matches its SDP.
        server.captureTime = SyncClock.shared.synced
        if server.captureTime {
            videoSection += "a=extmap:1 urn:ietf:params:rtp-hdrext:ntp-64\r\n"
            videoSection += "a=x-camera-id:\(server.cameraID)\r\n"
        }
        let audioSection = server.audioEnabled ?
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
        close()
        server?.clearSession(session: self)
    }
}
