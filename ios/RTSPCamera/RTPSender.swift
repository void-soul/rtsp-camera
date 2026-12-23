import Foundation
import Network
import CoreMedia

// MARK: - RTCPSender (Sends RTCP Sender Reports)
class RTCPSender {
    private var connection: NWConnection?
    private let queue = DispatchQueue(label: "com.gld.rtsp_camera.rtcpSenderQueue")
    // ABR callback for packet loss feedback
    var onPacketLoss: ((UInt8) -> Void)?
    
    init(clientHost: String, clientPort: UInt16, localPort: UInt16?, source: NWEndpoint.Host?) {
        
        let host = NWEndpoint.Host(clientHost)
        let port = NWEndpoint.Port(integerLiteral: clientPort)
        let parameters = NWParameters.udp
        parameters.allowLocalEndpointReuse = true
        if let local = localPort {
            let isClientIpv6 = clientHost.contains(":")
            let localHost: NWEndpoint.Host = isClientIpv6 ? .ipv6(.any) : .ipv4(.any)
            parameters.requiredLocalEndpoint = NWEndpoint.hostPort(host: source ?? localHost, port: NWEndpoint.Port(integerLiteral: local))
        }
        self.connection = NWConnection(host: host, port: port, using: parameters)
    }
    
    func start() {
        guard let connection = connection else { return }
        
        let clientHostDesc = String(describing: connection.endpoint)
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready:
                print("[RTSPCamera] RTCPSender UDP connection to \(clientHostDesc) ready")
            case .failed(let error):
                print("[RTSPCamera] RTCPSender UDP connection failed: \(error)")
            case .waiting(let error):
                print("[RTSPCamera] RTCPSender UDP connection waiting: \(error)")
            default:
                break
            }
        }
        
        connection.start(queue: queue)
        
        receiveRTCP()
    }
    
    func stop() {
        connection?.cancel()
    }

    func send(_ packet: Data) {
        connection?.send(content: packet, completion: .contentProcessed { _ in })
    }

    private func receiveRTCP() {
        guard let connection = connection else { return }
        
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1500) { [weak self] data, _, _, error in
            guard let self = self, let data = data, error == nil else { return }
            
            defer { self.receiveRTCP() }
            // Receiver report, first block.
            if data.count >= 32 && data[0] & 0x1f > 0 && data[1] == 201 {
                self.onPacketLoss?(data[12])
            }
        }
    }
}


// MARK: - RTPSender (Handles both Video H.264/H.265 and Audio AAC RTP transmission)
class RTPSender {
    var onDelivery: (() -> Void)?
    var onPacketLoss: ((UInt8) -> Void)?
    private let clientHost: String
    private let clientPort: UInt16
    private let localPort: UInt16?
    private let isTcp: Bool
    private let codec: String
    private let tcpChannel: Int
    
    private var tcpConnection: NWConnection?
    private var rtpUdpConnection: NWConnection?

    
    private let queue = DispatchQueue(label: "com.gld.rtsp_camera.rtpSenderQueue", qos: .userInteractive)

    /// Shared serial queue for all TCP writes to a given connection.
    /// Video and audio RTPSenders share the same NWConnection in TCP interleaved mode;
    /// without serialization, concurrent `NWConnection.send` calls from each sender's
    /// queue can interleave the 4-byte `$|ch|len` interleaved headers, corrupting the
    /// client's RTSP/RTP demuxer. Routing every actual socket write through this single
    /// serial queue guarantees strict FIFO ordering on the byte stream.
    static let sharedTcpWriteQueue = DispatchQueue(label: "com.gld.rtsp_camera.tcpWriteQueue", qos: .userInteractive)

    /// Set true when the sender is stopped or its connection is known to be dead.
    /// Checked at the entry of sendVideoFrame/sendAudioFrame to drop work early instead
    /// of repeatedly sending into a cancelled connection.
    private var isStopped = false
    private let stopLock = NSLock()

    private var sequenceNumber: UInt16 = UInt16.random(in: 0...65535)
    private var ssrc: UInt32 = UInt32.random(in: 0...UInt32.max)
    private var timestamp: UInt32 = 0
    private let sharedState: SharedStreamState
    
    private var rtcpSender: RTCPSender?
    private var reports = SenderReports()
    private var captureStamp: UInt64?
    private var extensionBytes = 0
    private var sentCodecConfig = false
    private var interleaved = Data()
    private var frameBytes = 0
    private var packetCount = 0
    private var udpWrites = DispatchGroup()
    private var lastLatencyMs: Double = 0
    private var delivered: Int64 = 0
    private var deliveredBytes: Int64 = 0
    var deliveryStats: (frames: Int64, bytes: Int64, latencyMs: Double) {
        stopLock.lock()
        defer { stopLock.unlock() }
        return (delivered, deliveredBytes, lastLatencyMs)
    }
    private let maxPacketSize = 1400
    private var debugFrameCount = 0
    private var debugByteCount = 0



    // A slot remains occupied until Network.framework consumes the frame.
    private let frameSlot = DispatchSemaphore(value: 4)

    // Config params
    private let isH265: Bool
    private let clockRate: UInt32
    
    // Video provider refs
    private var getSps: (() -> Data?)?
    private var getPps: (() -> Data?)?
    private var getVps: (() -> Data?)? // For H.265
    
    init(clientHost: String,
         clientPort: UInt16,
         localPort: UInt16? = nil,
         codec: String,
         isTcp: Bool,
         tcpConnection: NWConnection?,
         tcpChannel: Int,
         clockRate: UInt32 = 90000,
         sharedState: SharedStreamState,
         getSps: (() -> Data?)? = nil,
         getPps: (() -> Data?)? = nil,
         getVps: (() -> Data?)? = nil) {
        
        self.clientHost = clientHost
        self.clientPort = clientPort
        self.localPort = localPort
        self.codec = codec.lowercased()
        self.isH265 = (self.codec == "h265")
        self.isTcp = isTcp
        self.tcpConnection = tcpConnection
        self.tcpChannel = tcpChannel
        self.clockRate = clockRate
        self.sharedState = sharedState
        
        self.getSps = getSps
        self.getPps = getPps
        self.getVps = getVps
    }
    
    func start() {
        print("[RTSPCamera] RTPSender \(codec) start() called, isTcp=\(isTcp), tcpConnection=\(tcpConnection != nil ? "valid" : "nil")")
        // Clear the stopped flag for this (re)start
        stopLock.lock()
        isStopped = false
        stopLock.unlock()
        queue.async { [weak self] in
            guard let self = self else { return }
            print("[RTSPCamera] RTPSender \(self.codec) starting: host=\(self.clientHost), port=\(self.clientPort), isTcp=\(self.isTcp), localPort=\(self.localPort ?? 0)")
            
            if !self.isTcp {
                // Initialize UDP sockets
                let host = NWEndpoint.Host(self.clientHost)
                let rtpPort = NWEndpoint.Port(integerLiteral: self.clientPort)
                let source: NWEndpoint.Host?
                if case let .hostPort(address, _) = self.tcpConnection?.currentPath?.localEndpoint {
                    source = address
                } else { source = nil }
                
                let rtpParams = NWParameters.udp
                rtpParams.allowLocalEndpointReuse = true
                if let local = self.localPort {
                    let isClientIpv6 = self.clientHost.contains(":")
                    let localHost: NWEndpoint.Host = isClientIpv6 ? .ipv6(.any) : .ipv4(.any)
                    rtpParams.requiredLocalEndpoint = NWEndpoint.hostPort(host: source ?? localHost, port: NWEndpoint.Port(integerLiteral: local))
                }
                
                let rtpConn = NWConnection(host: host, port: rtpPort, using: rtpParams)
                self.rtpUdpConnection = rtpConn
                
                rtpConn.stateUpdateHandler = { [weak self] state in
                    guard let self = self else { return }
                    switch state {
                    case .ready:
                        print("[RTSPCamera] RTPSender \(self.codec) UDP connection to \(self.clientHost):\(self.clientPort) ready")
                    case .failed(let error):
                        print("[RTSPCamera] RTPSender \(self.codec) UDP connection failed: \(error)")
                    case .waiting(let error):
                        print("[RTSPCamera] RTPSender \(self.codec) UDP connection waiting: \(error)")
                    default:
                        break
                    }
                }
                
                rtpConn.start(queue: self.queue)
                
                let rtcpLocal = self.localPort != nil ? self.localPort! + 1 : nil
                let rtcp = RTCPSender(clientHost: self.clientHost, clientPort: self.clientPort + 1, localPort: rtcpLocal, source: source)
                rtcp.onPacketLoss = { [weak self] fractionLost in
                    self?.onDelivery?()
                    self?.onPacketLoss?(fractionLost)
                }
                self.rtcpSender = rtcp
                rtcp.start()
            }
        }
    }
    
    func stop() {
        // Mark stopped immediately so in-flight sendVideoFrame/sendAudioFrame calls
        // short-circuit instead of queueing more work onto a connection we're tearing down.
        stopLock.lock()
        isStopped = true
        stopLock.unlock()

        // Unblock any threads waiting on the frame-granular backpressure semaphore
        // (up to the slot depth). Each unblocked thread will see isStopped==true,
        // signal back, and return — so the semaphore balance stays correct.
        for _ in 0..<4 { frameSlot.signal() }

        queue.async {
            self.rtcpSender?.stop()
            self.rtcpSender = nil

            self.rtpUdpConnection?.cancel()
            self.rtpUdpConnection = nil
            self.tcpConnection = nil
        }
    }

    private func isStoppedFlag() -> Bool {
        stopLock.lock()
        defer { stopLock.unlock() }
        return isStopped
    }
    
    // MARK: - Sending Frames

    func sendVideoFrame(data: Data, timestampUs: Int64, isKeyFrame: Bool) {
        // Drop work early if this sender has been stopped (client disconnect / teardown).
        if isStoppedFlag() { return }

        // Frame-granular backpressure: wait for a slot before dispatching this frame.
        // Blocks the FrameReader thread, which cascades to the bounded FrameProvider
        // when all slots are occupied — the same backpressure chain Android gets from
        // its blocking OutputStream.write().
        frameSlot.wait()
        if isStoppedFlag() { frameSlot.signal(); return }

        queue.async { [weak self] in
            guard let self = self else { return }
            if self.isStoppedFlag() { self.frameSlot.signal(); return }

            // Maintain timestamp (relative to the first frame of this session)
            let startPts = self.sharedState.getOrSetStartPts(timestampUs)
            let relativePtsUs = timestampUs - startPts
            self.timestamp = UInt32((relativePtsUs * Int64(self.clockRate) / 1000000) & 0xFFFFFFFF)

            if self.sharedState.includeCaptureTime {
                self.captureStamp = nil
                let pts = CMTime(value: timestampUs, timescale: 1_000_000)
                let host = CMSyncConvertTime(pts, from: self.sharedState.clock, to: CMClockGetHostTimeClock()).seconds
                if host.isFinite { self.captureStamp = SyncClock.shared.stamp(host) }
            }
            self.debugFrameCount += 1
            self.debugByteCount += data.count
            if self.debugFrameCount <= 2 || self.debugFrameCount % 150 == 0 {
                print("[RTSPCamera] RTPSender \(self.codec) frame #\(self.debugFrameCount), size=\(data.count)B, keyframe=\(isKeyFrame), isTcp=\(self.isTcp), channel=\(self.tcpChannel)")
            }

            if isKeyFrame && !self.sentCodecConfig {
                let sent = self.isH265 ? self.sendVpsSpsPps() : self.sendStapA()
                self.sentCodecConfig = sent
                print("[RTSPCamera] RTPSender \(self.codec) sent codec config (VPS/SPS/PPS): \(sent)")
            }

            // Search NALUs inside Annex-B
            var i = 0
            let length = data.count
            while i < length - 3 {
                var startCodeSize = 0
                if data[i] == 0 && data[i + 1] == 0 {
                    if data[i + 2] == 1 {
                        startCodeSize = 3
                    } else if i + 3 < length && data[i + 2] == 0 && data[i + 3] == 1 {
                        startCodeSize = 4
                    }
                }

                if startCodeSize > 0 {
                    let start = i + startCodeSize
                    let end = self.findNextStartCode(data: data, start: start)
                    let nalSize = end - start

                    if nalSize > 0 {
                        let isLastNALU = (end == length)
                        if nalSize <= self.maxPacketSize {
                            self.sendSingleNALUPacket(data: data, offset: start, size: nalSize, marker: isLastNALU)
                        } else {
                            self.sendFUAPackets(data: data, offset: start, size: nalSize, marker: isLastNALU)
                        }
                    }
                    i = end
                } else {
                    i += 1
                }
            }

            self.finishFrame(timestampUs: timestampUs)

        }
    }
    
    func sendAudioFrame(data: Data, timestampUs: Int64) {
        // Drop work early if this sender has been stopped (client disconnect / teardown).
        if isStoppedFlag() { return }

        frameSlot.wait()
        if isStoppedFlag() { frameSlot.signal(); return }

        queue.async { [weak self] in
            guard let self = self else { return }
            if self.isStoppedFlag() { self.frameSlot.signal(); return }

            // Maintain timestamp
            let startPts = self.sharedState.getOrSetStartPts(timestampUs)
            let relativePtsUs = timestampUs - startPts
            self.timestamp = UInt32(truncatingIfNeeded: Int64((Double(relativePtsUs) * Double(self.clockRate) / 1_000_000).rounded()))
            
            self.debugFrameCount += 1
            self.debugByteCount += data.count
            if self.debugFrameCount % 200 == 0 {
                print("[RTSPCamera] RTPSender \(self.codec) sent \(self.debugFrameCount) frames (\(self.debugByteCount) bytes)")
            }
            
            // RFC 3640 AAC
            let rtpHeaderSize = 12
            let auHeaderSize = 4
            let totalLen = rtpHeaderSize + auHeaderSize + data.count
            
            var rtpBuffer = Data(repeating: 0, count: totalLen)
            self.writeRTPHeader(packet: &rtpBuffer, marker: true, payloadType: 97)
            
            // AU-headers-length (16 bits value = 16)
            rtpBuffer[rtpHeaderSize] = 0
            rtpBuffer[rtpHeaderSize + 1] = 16
            
            // AU-header: size(13bits) + index(3bits)
            let auHeader = UInt16((data.count << 3) & 0xFFF8)
            rtpBuffer[rtpHeaderSize + 2] = UInt8((auHeader >> 8) & 0xFF)
            rtpBuffer[rtpHeaderSize + 3] = UInt8(auHeader & 0xFF)
            
            rtpBuffer.replaceSubrange(rtpHeaderSize + auHeaderSize..<rtpBuffer.count, with: data)
            
            self.sendPacket(data: rtpBuffer)

            self.finishFrame(timestampUs: timestampUs)
        }
    }
    
    // MARK: - Internal Packetization
    
    private func findNextStartCode(data: Data, start: Int) -> Int {
        var i = start
        let limit = data.count - 3
        while i < limit {
            if data[i] == 0 && data[i + 1] == 0 {
                if data[i + 2] == 1 { return i }
                if i + 3 < data.count && data[i + 2] == 0 && data[i + 3] == 1 { return i }
                i += 2
            } else {
                i += 1
            }
        }
        return data.count
    }
    
    private func getNalType(data: Data, offset: Int) -> UInt8 {
        let b = data[offset]
        if isH265 {
            return (b >> 1) & 0x3F
        } else {
            return b & 0x1F
        }
    }
    
    private func sendSingleNALUPacket(data: Data, offset: Int, size: Int, marker: Bool) {
        var packet = Data(repeating: 0, count: 12 + size)
        writeRTPHeader(packet: &packet, marker: marker, payloadType: 96)
        packet[12...] = data[offset..<(offset + size)]
        sendPacket(data: packet)
    }
    
    private func sendFUAPackets(data: Data, offset: Int, size: Int, marker: Bool) {
        let nalType = getNalType(data: data, offset: offset)
        let nalHeaderSize = isH265 ? 2 : 1
        let fuOverhead = isH265 ? 3 : 2
        
        let fuIndicator: UInt8
        let fuPayloadHdrByte2: UInt8
        let fuHeaderStart: UInt8
        let fuHeaderMid: UInt8
        let fuHeaderEnd: UInt8
        
        if isH265 {
            let origByte1 = data[offset]
            let origByte2 = data[offset + 1]
            fuIndicator = (origByte1 & 0x81) | 0x62 // type=49 (FU)
            fuPayloadHdrByte2 = origByte2
            fuHeaderStart = 0x80 | nalType
            fuHeaderMid = nalType
            fuHeaderEnd = 0x40 | nalType
        } else {
            let nalRefIdc = (data[offset] & 0x60) >> 5
            fuIndicator = (nalRefIdc << 5) | 28 // type=28 (FU-A)
            fuPayloadHdrByte2 = 0
            fuHeaderStart = 0x80 | nalType
            fuHeaderMid = nalType
            fuHeaderEnd = 0x40 | nalType
        }
        
        var currentOffset = offset + nalHeaderSize
        let endOffset = offset + size
        var firstPacket = true
        
        while currentOffset < endOffset {
            let remaining = endOffset - currentOffset
            let chunkSize = min(maxPacketSize - fuOverhead, remaining)
            let lastPacket = (currentOffset + chunkSize) >= endOffset
            
            var packet = Data(repeating: 0, count: 12 + fuOverhead + chunkSize)
            writeRTPHeader(packet: &packet, marker: lastPacket && marker, payloadType: 96)
            
            if isH265 {
                packet[12] = fuIndicator
                packet[13] = fuPayloadHdrByte2
                packet[14] = firstPacket ? fuHeaderStart : (lastPacket ? fuHeaderEnd : fuHeaderMid)
                packet[15...] = data[currentOffset..<(currentOffset + chunkSize)]
            } else {
                packet[12] = fuIndicator
                packet[13] = firstPacket ? fuHeaderStart : (lastPacket ? fuHeaderEnd : fuHeaderMid)
                packet[14...] = data[currentOffset..<(currentOffset + chunkSize)]
            }
            
            sendPacket(data: packet)
            
            currentOffset += chunkSize
            firstPacket = false
        }
    }
    
    private func sendStapA() -> Bool {
        guard let sps = getSps?(), let pps = getPps?() else { return false }
        let spsData = extractNAL(sps)
        let ppsData = extractNAL(pps)
        
        let totalNalSize = 2 + spsData.count + 2 + ppsData.count
        var packet = Data(repeating: 0, count: 13 + totalNalSize)
        
        writeRTPHeader(packet: &packet, marker: false, payloadType: 96)
        packet[12] = 0x78 // STAP-A
        var pos = 13
        
        packet[pos] = UInt8((spsData.count >> 8) & 0xFF)
        packet[pos + 1] = UInt8(spsData.count & 0xFF)
        pos += 2
        packet[pos..<(pos + spsData.count)] = spsData
        pos += spsData.count
        
        packet[pos] = UInt8((ppsData.count >> 8) & 0xFF)
        packet[pos + 1] = UInt8(ppsData.count & 0xFF)
        pos += 2
        packet[pos..<(pos + ppsData.count)] = ppsData
        
        sendPacket(data: packet)
        return true
    }
    
    private func sendVpsSpsPps() -> Bool {
        guard let vps = getVps?(), let sps = getSps?(), let pps = getPps?() else { return false }
        let vpsData = extractNAL(vps)
        let spsData = extractNAL(sps)
        let ppsData = extractNAL(pps)
        
        let totalSize = 2 + vpsData.count + 2 + spsData.count + 2 + ppsData.count
        var packet = Data(repeating: 0, count: 14 + totalSize)
        
        writeRTPHeader(packet: &packet, marker: false, payloadType: 96)
        packet[12] = 0x60 // AP payload header byte 1 (type 48)
        packet[13] = 0x01 // AP payload header byte 2
        var pos = 14
        
        packet[pos] = UInt8((vpsData.count >> 8) & 0xFF)
        packet[pos + 1] = UInt8(vpsData.count & 0xFF)
        pos += 2
        packet[pos..<(pos + vpsData.count)] = vpsData
        pos += vpsData.count
        
        packet[pos] = UInt8((spsData.count >> 8) & 0xFF)
        packet[pos + 1] = UInt8(spsData.count & 0xFF)
        pos += 2
        packet[pos..<(pos + spsData.count)] = spsData
        pos += spsData.count
        
        packet[pos] = UInt8((ppsData.count >> 8) & 0xFF)
        packet[pos + 1] = UInt8(ppsData.count & 0xFF)
        pos += 2
        packet[pos..<(pos + ppsData.count)] = ppsData
        
        sendPacket(data: packet)
        return true
    }
    
    private func extractNAL(_ data: Data) -> Data {
        if data.count >= 4 && data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1 {
            return data.subdata(in: 4..<data.count)
        } else if data.count >= 3 && data[0] == 0 && data[1] == 0 && data[2] == 1 {
            return data.subdata(in: 3..<data.count)
        }
        return data
    }
    
    private func writeRTPHeader(packet: inout Data, marker: Bool, payloadType: UInt8) {
        packet[0] = 0x80
        packet[1] = (marker ? 0x80 : 0x00) | (payloadType & 0x7F)
        
        packet.withUnsafeMutableBytes { (bytes: UnsafeMutableRawBufferPointer) in
            bytes.storeBytes(of: sequenceNumber.bigEndian, toByteOffset: 2, as: UInt16.self)
            bytes.storeBytes(of: timestamp.bigEndian, toByteOffset: 4, as: UInt32.self)
            bytes.storeBytes(of: ssrc.bigEndian, toByteOffset: 8, as: UInt32.self)
        }
        sequenceNumber &+= 1
    }

    private func sendPacket(data: Data) {
        if let stamp = captureStamp {
            captureStamp = nil
            var extended = data
            extended[0] |= 0x10
            extended.insert(contentsOf: NetworkTime.extensionHeader(stamp), at: 12)
            extensionBytes += 16
            enqueuePacket(extended)
        } else {
            enqueuePacket(data)
        }
    }

    private func enqueuePacket(_ data: Data) {
        packetCount += 1
        frameBytes += data.count
        if isTcp {
            // Preserve every interleaved packet header but use one write per frame.
            interleaved.append(0x24)
            interleaved.append(UInt8(tcpChannel))
            interleaved.append(UInt8(data.count >> 8))
            interleaved.append(UInt8(truncatingIfNeeded: data.count))
            interleaved.append(data)
        } else {
            guard let connection = rtpUdpConnection else { return }
            let group = udpWrites
            group.enter()
            connection.send(content: data, completion: .contentProcessed { _ in group.leave() })
            // Spread large keyframe bursts instead of sleeping after the last packet.
            if packetCount.isMultiple(of: 32) { usleep(150) }
        }
    }

    private func finishFrame(timestampUs: Int64) {
        let bytes = frameBytes
        let packets = packetCount
        frameBytes = 0
        packetCount = 0
        let payload = bytes - packets * 12 - extensionBytes
        extensionBytes = 0
        if packets > 0, let report = reports.record(count: packets, payload: payload, ssrc: ssrc,
            timestamp: timestamp, rate: clockRate, pts: Double(timestampUs)/1e6,
            clock: sharedState.clock, cname: sharedState.cname) {
            if isTcp {
                interleaved.append(contentsOf: [0x24, UInt8(tcpChannel + 1)])
                interleaved.append(NetworkTime.bytes(UInt16(report.count)))
                interleaved.append(report)
            } else {
                rtcpSender?.send(report)
            }
        }
        guard isTcp else {
            udpWrites.notify(queue: queue) { [weak self] in
                self?.recordDelivery(bytes, timestampUs: timestampUs)
                self?.frameSlot.signal()
            }
            udpWrites = DispatchGroup()
            return
        }
        let data = interleaved
        interleaved = Data()
        guard !data.isEmpty, let connection = tcpConnection else {
            frameSlot.signal()
            return
        }
        RTPSender.sharedTcpWriteQueue.async { [weak self] in
            guard let self, !self.isStoppedFlag() else { return }
            connection.send(content: data, completion: .contentProcessed { [weak self] error in
                guard let self else { return }
                self.frameSlot.signal()
                if error == nil {
                    self.recordDelivery(bytes, timestampUs: timestampUs)
                } else if !self.isStoppedFlag() {
                    self.stop()
                }
            })
        }
    }

    private func recordDelivery(_ bytes: Int, timestampUs: Int64) {
        // AVCapture PTS and the host clock can drift apart during a long PLAY.
        let mediaNow = CMClockGetTime(sharedState.clock).seconds
        stopLock.lock()
        delivered += 1
        deliveredBytes += Int64(bytes)
        if mediaNow.isFinite {
            lastLatencyMs = max(0, (mediaNow - Double(timestampUs) / 1_000_000) * 1000)
        }
        let notify = isTcp && delivered % 30 == 1
        stopLock.unlock()
        if notify { onDelivery?() }
    }
}
