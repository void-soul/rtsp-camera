import Foundation
import Network
import CoreMedia

// One clock origin per PLAY, shared by the two serial sender queues.
final class SharedStreamState {
    let clock: CMClock
    let includeCaptureTime: Bool
    let cname = UUID().uuidString
    private var startPts: Int64?
    private let lock = NSLock()

    init(clock: CMClock, includeCaptureTime: Bool) {
        self.clock = clock
        self.includeCaptureTime = includeCaptureTime
    }

    func getOrSetStartPts(_ pts: Int64) -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        if let startPts { return startPts }
        startPts = pts
        return pts
    }
}

/// Write directly into one TCP frame or an owned datagram per UDP packet.
/// All byte counters exclude the interleaved framing. RTCP also excludes RTP headers.
struct RTPFrame {
    var sequence: UInt16
    let timestamp: UInt32
    let ssrc: UInt32
    let tcpChannel: Int?
    var stamp: UInt64?
    private(set) var data = Data()
    private(set) var packets = 0
    private(set) var bytes = 0
    private(set) var payloadBytes = 0
    private static let maxPayload = 1400
    // Interleaved header, sender report and SDES with a 255-byte CNAME and padding.
    private static let reportReserve = 300

    init(sequence: UInt16, timestamp: UInt32, ssrc: UInt32, tcpChannel: Int?, stamp: UInt64?) {
        self.sequence = sequence
        self.timestamp = timestamp
        self.ssrc = ssrc
        self.tcpChannel = tcpChannel
        self.stamp = stamp
    }

    private mutating func header(payload: Int, type: UInt8, marker: Bool) {
        let size = payload + (stamp == nil ? 12 : 28)
        if let channel = tcpChannel {
            data.append(0x24)
            data.append(UInt8(channel))
            data.append(UInt8(size >> 8))
            data.append(UInt8(truncatingIfNeeded: size))
        } else {
            data = Data(capacity: size)
        }
        data.append(stamp == nil ? 0x80 : 0x90)
        data.append((marker ? 0x80 : 0) | type)
        withUnsafeBytes(of: sequence.bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: timestamp.bigEndian) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: ssrc.bigEndian) { data.append(contentsOf: $0) }
        if let stamp {
            data.append(NetworkTime.extensionHeader(stamp))
            self.stamp = nil
        }
        sequence &+= 1
        packets += 1
        bytes += size
        payloadBytes += payload
    }

    mutating func audio(_ aac: Data, sendUDP: (Data, Int) -> Void) {
        // RFC 3640, one AU per RTP packet.
        let size = 4 + aac.count
        if tcpChannel != nil { data.reserveCapacity(size + 16 + Self.reportReserve) }
        header(payload: size, type: 97, marker: true)
        data.append(0)
        data.append(16)
        let au = UInt16(truncatingIfNeeded: aac.count << 3)
        data.append(UInt8(au >> 8))
        data.append(UInt8(truncatingIfNeeded: au))
        data.append(aac)
        if tcpChannel == nil { sendUDP(data, size) }
    }

    mutating func video(_ video: EncodedVideo, sendUDP: (Data, Int) -> Void) {
        let hevc = video.hevc
        let headerBytes = hevc ? 2 : 1
        let overhead = headerBytes + 1
        if tcpChannel != nil {
            let estimatedPackets = video.units.count + video.count / (Self.maxPayload - overhead)
            data.reserveCapacity(video.count + estimatedPackets * (16 + overhead) + 16 + Self.reportReserve)
        }
        for (index, unit) in video.units.enumerated() {
            let finalUnit = index == video.units.count - 1
            if unit.count <= Self.maxPayload {
                header(payload: unit.count, type: 96, marker: finalUnit)
                data.append(unit)
                if tcpChannel == nil { sendUDP(data, unit.count) }
                continue
            }
            let firstByte = unit[unit.startIndex]
            let indicator: UInt8 = hevc ? (firstByte & 0x81) | 0x62 : (firstByte & 0x60) | 28
            let type = hevc ? (firstByte >> 1) & 0x3f : firstByte & 0x1f
            let firstPayload = unit.startIndex + headerBytes
            var offset = firstPayload
            while offset < unit.endIndex {
                let next = min(unit.endIndex, offset + Self.maxPayload - overhead)
                let size = next - offset + overhead
                header(payload: size, type: 96, marker: finalUnit && next == unit.endIndex)
                data.append(indicator)
                if hevc { data.append(unit[unit.startIndex + 1]) }
                data.append(type | (offset == firstPayload ? 0x80 : 0) | (next == unit.endIndex ? 0x40 : 0))
                data.append(unit[offset..<next])
                if tcpChannel == nil { sendUDP(data, size) }
                offset = next
            }
        }
    }

    /// Append before sharing the wire buffer with the TCP writer. RTCP does
    /// not contribute to the RTP packet, payload or throughput counters.
    mutating func appendReport(_ report: Data) {
        guard let channel = tcpChannel else { return }
        data.append(0x24)
        data.append(UInt8(channel + 1))
        data.append(UInt8(report.count >> 8))
        data.append(UInt8(truncatingIfNeeded: report.count))
        data.append(report)
    }
}

/// All callbacks for this frame run on its NWConnection's serial sender queue.
final class UDPFrame {
    let writes = DispatchGroup()
    private(set) var sent = 0
    private(set) var bytes = 0
    private(set) var payloadBytes = 0
    private(set) var errors = 0

    func record(success: Bool, size: Int, payload: Int) {
        guard success else { errors += 1; return }
        sent += 1
        bytes += size
        payloadBytes += payload
    }
}

struct UDPFailurePolicy {
    private var firstFailure: TimeInterval?

    mutating func shouldDisconnect(failed: Bool, now: TimeInterval) -> Bool {
        guard failed else { firstFailure = nil; return false }
        guard let firstFailure else { self.firstFailure = now; return false }
        return now - firstFailure >= 2
    }
}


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
    var onFailure: ((String) -> Void)?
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
    /// Checked before accepting each frame and after waiting for a slot.
    private var isStopped = false
    private let stopLock = NSLock()

    private var sequenceNumber: UInt16 = UInt16.random(in: 0...65535)
    private var ssrc: UInt32 = UInt32.random(in: 0...UInt32.max)
    private let sharedState: SharedStreamState
    
    private var rtcpSender: RTCPSender?
    private var reports = SenderReports()
    private var udpFailures = UDPFailurePolicy()
    private var waitingSince: TimeInterval?
    private var lastLatencyMs: Double = 0
    private var delivered: Int64 = 0
    private var deliveredBytes: Int64 = 0
    private var failedFrames: Int64 = 0
    var deliveryStats: (frames: Int64, bytes: Int64, latencyMs: Double, failedFrames: Int64) {
        stopLock.lock()
        defer { stopLock.unlock() }
        return (delivered, deliveredBytes, lastLatencyMs, failedFrames)
    }

    // A slot remains occupied until Network.framework consumes the frame.
    private let frameSlot = DispatchSemaphore(value: 4)

    // Config params
    private let clockRate: UInt32
    
    init(clientHost: String,
         clientPort: UInt16,
         localPort: UInt16? = nil,
         codec: String,
         isTcp: Bool,
         tcpConnection: NWConnection?,
         tcpChannel: Int,
         clockRate: UInt32 = 90000,
         sharedState: SharedStreamState) {
        
        self.clientHost = clientHost
        self.clientPort = clientPort
        self.localPort = localPort
        self.codec = codec.lowercased()
        self.isTcp = isTcp
        self.tcpConnection = tcpConnection
        self.tcpChannel = tcpChannel
        self.clockRate = clockRate
        self.sharedState = sharedState
    }
    
    func start() {
        print("[RTSPCamera] RTPSender \(codec) start() called, isTcp=\(isTcp), tcpConnection=\(tcpConnection != nil ? "valid" : "nil")")
        queue.async { [weak self] in
            guard let self, !self.isStoppedFlag() else { return }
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
                        self.waitingSince = nil
                        print("[RTSPCamera] RTPSender \(self.codec) UDP connection to \(self.clientHost):\(self.clientPort) ready")
                    case .failed(let error):
                        self.stop(reason: "UDP \(self.codec) failed: \(error)")
                    case .waiting(let error):
                        guard self.waitingSince == nil else { return }
                        let started = ProcessInfo.processInfo.systemUptime
                        self.waitingSince = started
                        print("[RTSPCamera] RTPSender \(self.codec) UDP connection waiting: \(error)")
                        self.queue.asyncAfter(deadline: .now() + 5) { [weak self] in
                            guard let self, self.waitingSince == started else { return }
                            self.stop(reason: "UDP \(self.codec) still waiting for a network path")
                        }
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
    
    func stop(reason: String? = nil) {
        // Mark stopped immediately so in-flight sendFrame calls
        // short-circuit instead of queueing more work onto a connection we're tearing down.
        stopLock.lock()
        guard !isStopped else { stopLock.unlock(); return }
        isStopped = true
        stopLock.unlock()
        if let reason { onFailure?(reason) }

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
    
    // MARK: - Sending frames

    enum Payload {
        case video(EncodedVideo)
        case audio(Data)
    }

    func sendFrame(_ payload: Payload, timestampUs: Int64) {
        if isStoppedFlag() { return }
        // Hold the slot until all datagrams or the one TCP write complete.
        frameSlot.wait()
        if isStoppedFlag() { frameSlot.signal(); return }

        queue.async { [weak self] in
            guard let self else { return }
            if self.isStoppedFlag() { self.frameSlot.signal(); return }
            let start = self.sharedState.getOrSetStartPts(timestampUs)
            let relative = timestampUs - start
            let audio = self.codec == "aac"
            let ticks = audio
                ? Int64((Double(relative) * Double(self.clockRate) / 1_000_000).rounded())
                : relative * Int64(self.clockRate) / 1_000_000
            let timestamp = UInt32(truncatingIfNeeded: ticks)
            var stamp: UInt64?
            if !audio && self.sharedState.includeCaptureTime {
                let pts = CMTime(value: timestampUs, timescale: 1_000_000)
                let host = CMSyncConvertTime(pts, from: self.sharedState.clock, to: CMClockGetHostTimeClock()).seconds
                if host.isFinite { stamp = SyncClock.shared.stamp(host) }
            }

            var frame = RTPFrame(sequence: self.sequenceNumber, timestamp: timestamp,
                                 ssrc: self.ssrc, tcpChannel: self.isTcp ? self.tcpChannel : nil, stamp: stamp)
            let batch = self.isTcp ? nil : UDPFrame()
            var submitted = 0
            let write: (Data, Int) -> Void = { packet, payload in
                guard let batch else { return }
                self.sendUDP(packet, payload: payload, batch: batch)
                submitted += 1
                if submitted.isMultiple(of: 32) { usleep(150) }
            }
            switch payload {
            case .audio(let data):
                frame.audio(data, sendUDP: write)
            case .video(let video):
                frame.video(video, sendUDP: write)
            }
            self.sequenceNumber = frame.sequence
            if let batch {
                self.finishUDP(batch, timestamp: timestamp, timestampUs: timestampUs)
            } else {
                self.finishTCP(&frame, timestampUs: timestampUs)
            }
        }
    }

    private func sendUDP(_ packet: Data, payload: Int, batch: UDPFrame) {
        guard let connection = rtpUdpConnection else {
            batch.record(success: false, size: 0, payload: 0)
            return
        }
        let size = packet.count
        batch.writes.enter()
        connection.send(content: packet, completion: .contentProcessed { error in
            batch.record(success: error == nil, size: size, payload: payload)
            batch.writes.leave()
        })
    }

    private func finishUDP(_ batch: UDPFrame, timestamp: UInt32, timestampUs: Int64) {
        batch.writes.notify(queue: queue) { [weak self] in
            guard let self else { return }
            defer { self.frameSlot.signal() }
            guard !self.isStoppedFlag() else { return }
            // Count only locally accepted RTP packets in sender reports.
            if batch.sent > 0, let report = self.reports.record(
                count: batch.sent, payload: batch.payloadBytes, ssrc: self.ssrc,
                timestamp: timestamp, rate: self.clockRate, pts: Double(timestampUs)/1e6,
                clock: self.sharedState.clock, cname: self.sharedState.cname) {
                self.rtcpSender?.send(report)
            }
            let failed = batch.errors > 0
            self.recordResult(bytes: batch.bytes, timestampUs: timestampUs, complete: !failed)
            if self.udpFailures.shouldDisconnect(failed: failed, now: ProcessInfo.processInfo.systemUptime) {
                self.stop(reason: "Repeated UDP \(self.codec) send errors")
            }
        }
    }

    private func finishTCP(_ frame: inout RTPFrame, timestampUs: Int64) {
        guard let connection = tcpConnection else {
            frameSlot.signal()
            stop(reason: "Missing TCP connection")
            return
        }
        if let report = reports.record(count: frame.packets, payload: frame.payloadBytes, ssrc: ssrc,
            timestamp: frame.timestamp, rate: clockRate, pts: Double(timestampUs)/1e6,
            clock: sharedState.clock, cname: sharedState.cname) {
            frame.appendReport(report)
        }
        let bytes = frame.bytes
        let data = frame.data
        RTPSender.sharedTcpWriteQueue.async { [weak self, data] in
            guard let self, !self.isStoppedFlag() else { return }
            connection.send(content: data, completion: .contentProcessed { [weak self] error in
                guard let self else { return }
                defer { self.frameSlot.signal() }
                guard !self.isStoppedFlag() else { return }
                self.recordResult(bytes: error == nil ? bytes : 0, timestampUs: timestampUs, complete: error == nil)
                if let error { self.stop(reason: "TCP \(self.codec) write failed: \(error)") }
            })
        }
    }

    private func recordResult(bytes: Int, timestampUs: Int64, complete: Bool) {
        // AVCapture PTS and the host clock can drift apart during a long PLAY.
        let mediaNow = CMClockGetTime(sharedState.clock).seconds
        stopLock.lock()
        deliveredBytes += Int64(bytes)
        guard complete else {
            failedFrames += 1
            stopLock.unlock()
            return
        }
        delivered += 1
        if mediaNow.isFinite {
            lastLatencyMs = max(0, (mediaNow - Double(timestampUs) / 1_000_000) * 1000)
        }
        let notify = isTcp && delivered % 30 == 1
        stopLock.unlock()
        if notify { onDelivery?() }
    }
}
