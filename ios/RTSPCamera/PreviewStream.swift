import Foundation
import VideoToolbox
import Network

/// Sample by capture time so that 24, 30, 60 and 120 fps sources all stay
/// close to 15 fps. Never try to make up missed frames after a camera switch.
struct PreviewCadence {
    private var next: Int64?
    private let step: Int64 = 66_667

    mutating func accept(_ pts: Int64) -> Bool {
        if let next, abs(pts - next) < 2 * step {
            guard pts + 2_000 >= next else { return false }
            self.next = max(next + step, pts + 2_001)
        } else {
            next = pts + step
        }
        return true
    }
}

/// One pipeline per preview PLAY. No scaling, pool or second encoder at DESCRIBE.
@available(iOS 17.4, *)
final class PreviewPipeline {
    private let encoder = H264Encoder(requireHardware: true)
    fileprivate let frames = FrameProvider<EncodedVideo>(capacity: 3, byteLimit: 512 * 1024)
    private let work = DispatchQueue(label: "com.gld.rtsp_camera.preview", qos: .utility)
    private let slot = DispatchSemaphore(value: 1)
    private var cadence = PreviewCadence()
    private var transfer: VTPixelTransferSession?
    private var pool: CVPixelBufferPool?
    private var failed = false
    private let hdr: Bool
    private let onFailure: () -> Void
    private let limit = [kCVPixelBufferPoolAllocationThresholdKey: 4] as CFDictionary

    init(hdr: Bool, onFailure: @escaping () -> Void, send: @escaping (EncodedVideo, Int64) -> Void) {
        self.hdr = hdr
        self.onFailure = onFailure
        frames.keyframeRequester = { [weak encoder] in encoder?.requestKeyframe() }
        frames.setConsumer { send($0.data, $0.timestampUs) }
        encoder.setCallback(onDrop: { [weak frames] in frames?.recordEncoderDrop() }) { [weak frames] data, key, pts in
            frames?.add(data, timestampUs: pts, isKeyFrame: key)
        }
    }

    // Called on the serial camera queue, after submitting the main frame.
    func offer(_ source: CVPixelBuffer, pts: Int64) {
        guard cadence.accept(pts) else { return }
        guard slot.wait(timeout: .now()) == .success else { frames.recordEncoderDrop(); return }
        work.async {
            defer { self.slot.signal() }
            guard !self.failed, self.frames.hasConsumer else { return }
            autoreleasepool {
                if !self.process(source, pts: pts) {
                    self.failed = true
                    self.onFailure()
                }
            }
        }
    }

    private func process(_ source: CVPixelBuffer, pts: Int64) -> Bool {
        if transfer == nil {
            let w = CVPixelBufferGetWidth(source), h = CVPixelBufferGetHeight(source)
            let (width, height) = PreviewStream.dimensions(width: w, height: h)
            let format = hdr ? kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
                             : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
            let attributes: [CFString: Any] = [
                kCVPixelBufferWidthKey: width, kCVPixelBufferHeightKey: height,
                kCVPixelBufferPixelFormatTypeKey: format, kCVPixelBufferIOSurfacePropertiesKey: [:] as NSDictionary
            ]
            guard VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &transfer) == noErr,
                  CVPixelBufferPoolCreate(nil, nil, attributes as CFDictionary, &pool) == kCVReturnSuccess,
                  encoder.configure(width: Int32(width), height: Int32(height), codec: hdr ? "h265" : "h264",
                                    fps: 15, bitrateMbps: 1, gop: 15, hdr: hdr) else { return false }
        }
        guard let pool, let transfer else { return false }
        var destination: CVPixelBuffer?
        let status = CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(nil, pool, limit, &destination)
        if status == kCVReturnWouldExceedAllocationThreshold { frames.recordEncoderDrop(); return true }
        guard status == kCVReturnSuccess, let destination else { return false }
        // Never stretch a queued frame from another format to fit this PLAY.
        guard CVPixelBufferGetWidth(source) * CVPixelBufferGetHeight(destination) ==
              CVPixelBufferGetHeight(source) * CVPixelBufferGetWidth(destination) else { return true }
        guard VTPixelTransferSessionTransferImage(transfer, from: source, to: destination) == noErr else { return false }
        encoder.encode(pixelBuffer: destination, timestampUs: pts)
        return true
    }

    func stop() {
        frames.setConsumer(nil)
        work.async {
            self.encoder.stop()
            if let transfer = self.transfer { VTPixelTransferSessionInvalidate(transfer) }
            self.transfer = nil
            self.pool = nil
        }
    }
}

struct DeliveryRate {
    private var previous: (frames: Int64, bytes: Int64, time: Double)?
    private(set) var fps = 0.0
    private(set) var mbps = 0.0

    mutating func update(frames: Int64, bytes: Int64, at time: Double) {
        defer { previous = (frames, bytes, time) }
        guard let previous, time > previous.time, frames >= previous.frames, bytes >= previous.bytes else {
            fps = 0
            mbps = 0
            return
        }
        fps = Double(frames - previous.frames) / (time - previous.time)
        mbps = Double(bytes - previous.bytes) * 8e-6 / (time - previous.time)
    }
}

/// Control and telemetry run on main. The camera queue only takes a snapshot
/// of the current input closure and never waits for a player or encoder.
final class PreviewStream {
    // Both supported aspect ratios (16:9, 4:3) produce exact, even NV12
    // dimensions at 640 pixels on the long edge, in either orientation.
    static func dimensions(width: Int, height: Int) -> (width: Int, height: Int) {
        let edge = max(width, height)
        let target = min(640, edge)
        return (width * target / edge, height * target / edge)
    }

    private let lock = NSLock()
    private var input: ((CVPixelBuffer, Int64) -> Void)?
    private var teardown: (() -> Void)?
    private var sender: RTPSender?
    private weak var frames: FrameProvider<EncodedVideo>?
    private(set) var rate = DeliveryRate()
    private(set) var failureReason = ""
    var droppedFrames: Int64 { Int64(frames?.totalDroppedFrames ?? 0) + (sender?.deliveryStats.failedFrames ?? 0) }
    var queueDepth: Int { frames?.queueDepth ?? 0 }
    private weak var server: SimpleRTSPServer?
    private var lastFrames: Int64 = 0
    private var stalledTicks = 0
    private var resumeAfter = 0.0
    private(set) var paused = false
    var playing: Bool { sender != nil }
    var sentFrames: Int64 { sender?.deliveryStats.frames ?? 0 }
    var sentBytes: Int64 { sender?.deliveryStats.bytes ?? 0 }

    func offer(_ buffer: CVPixelBuffer, pts: @autoclosure () -> Int64) {
        guard lock.try() else { return }
        let current = input
        lock.unlock()
        current?(buffer, pts())
    }

    func play(server: SimpleRTSPServer, host: String, port: UInt16, tcp: Bool, connection: NWConnection,
              channel: Int, state: SharedStreamState, generation: Int) {
        guard #available(iOS 17.4, *), !paused, let mount = server.preview else {
            server.failSession(connection, reason: "Preview unavailable", expected: generation)
            return
        }
        stop()
        self.server = server
        let sender = RTPSender(clientHost: host, clientPort: port, localPort: tcp ? nil : mount.udpBasePort,
                               codec: mount.videoCodec, isTcp: tcp, tcpConnection: connection,
                               tcpChannel: channel, sharedState: state)
        self.sender = sender
        failureReason = ""
        rate.update(frames: 0, bytes: 0, at: ProcessInfo.processInfo.systemUptime)
        let fail: (String) -> Void = { [weak self, weak server, weak connection, weak sender] reason in
            DispatchQueue.main.async {
                guard let self, let sender, sender === self.sender, let connection else { return }
                if reason == "encoder", let server {
                    self.protect(true, server: server, now: ProcessInfo.processInfo.systemUptime, reason: reason)
                } else {
                    server?.failSession(connection, reason: reason, expected: generation)
                }
            }
        }
        sender.onFailure = fail
        let activity: () -> Void = { [weak self, weak sender, weak server, weak connection] in
            DispatchQueue.main.async {
                guard let sender, sender === self?.sender, let connection else { return }
                server?.recordActivity(connection, expected: generation)
            }
        }
        sender.onDelivery = activity
        sender.onPacketLoss = { _ in activity() }
        sender.start()
        let pipeline = PreviewPipeline(hdr: mount.videoCodec == "h265", onFailure: {
            fail("encoder")
        }) { [weak sender] frame, pts in
            sender?.sendFrame(.video(frame), timestampUs: pts)
        }
        frames = pipeline.frames
        teardown = { pipeline.stop() }
        lock.lock()
        input = { pipeline.offer($0, pts: $1) }
        lock.unlock()
    }

    func stop() {
        lock.lock()
        input = nil
        lock.unlock()
        sender?.stop()
        sender = nil
        frames = nil
        rate = DeliveryRate()
        teardown?()
        teardown = nil
        server = nil
        lastFrames = 0
        stalledTicks = 0
    }

    func protect(_ stressed: Bool, server: SimpleRTSPServer, now: Double, reason: String = "thermal") {
        if stressed {
            resumeAfter = now + 15
            failureReason = reason
        }
        let suspend = now < resumeAfter
        guard suspend != paused else { return }
        paused = suspend
        if paused { stop() } else { failureReason = "" }
        server.pausePreview(paused)
    }

    func checkProgress() {
        guard let sender, let server else { return }
        let stats = sender.deliveryStats
        let count = stats.frames
        rate.update(frames: count, bytes: stats.bytes, at: ProcessInfo.processInfo.systemUptime)
        stalledTicks = count == lastFrames ? stalledTicks + 1 : 0
        lastFrames = count
        if stalledTicks >= 5 {
            protect(true, server: server, now: ProcessInfo.processInfo.systemUptime, reason: "stalled")
        }
    }

    func reset() {
        stop()
        paused = false
        failureReason = ""
        resumeAfter = 0
    }
}

/// Transient 180° correction while the active capture connection stays fixed.
@available(iOS 16, macOS 13, *)
final class LiveRotation {
    private var session: VTPixelRotationSession?
    private var pool: CVPixelBufferPool?
    private var layout: (Int, Int, OSType)?
    private let limit = [kCVPixelBufferPoolAllocationThresholdKey: 4] as CFDictionary

    deinit {
        if let session { VTPixelRotationSessionInvalidate(session) }
    }

    func rotate(_ source: CVPixelBuffer) -> CVPixelBuffer? {
        let format = CVPixelBufferGetPixelFormatType(source)
        let w = CVPixelBufferGetWidth(source), h = CVPixelBufferGetHeight(source)
        if session == nil {
            guard VTPixelRotationSessionCreate(nil, &session) == noErr,
                  let session, VTSessionSetProperty(session, key: kVTPixelRotationPropertyKey_Rotation,
                                                    value: kVTRotation_180) == noErr else { return nil }
        }
        if layout?.0 != w || layout?.1 != h || layout?.2 != format {
            let attributes: [CFString: Any] = [
                kCVPixelBufferWidthKey: w, kCVPixelBufferHeightKey: h,
                kCVPixelBufferPixelFormatTypeKey: format, kCVPixelBufferIOSurfacePropertiesKey: [:] as NSDictionary
            ]
            guard CVPixelBufferPoolCreate(nil, nil, attributes as CFDictionary, &pool) == kCVReturnSuccess else { return nil }
            layout = (w, h, format)
        }
        var output: CVPixelBuffer?
        guard let pool, let session,
              CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(nil, pool, limit, &output) == kCVReturnSuccess,
              let output, VTPixelRotationSessionRotateImage(session, source, output) == noErr
        else { return nil }
        CVBufferPropagateAttachments(source, output)
        return output
    }
}
