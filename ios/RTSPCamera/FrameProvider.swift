import Foundation

protocol FramePayload {
    var count: Int { get }
}

extension Data: FramePayload {}

/// The encoder already owns an immutable Data buffer. Keep that storage until
/// packetization, without copying through a fixed-size intermediate buffer.
final class FrameProvider<Payload: FramePayload> {
    struct Frame {
        let data: Payload
        let timestampUs: Int64
        let isKeyFrame: Bool
    }

    private let lock = NSLock()
    private let reader = DispatchQueue(label: "com.gld.rtsp_camera.frames", qos: .userInitiated)
    private let maxCapacity: Int
    private var capacity: Int
    private var burstCapacity = 0
    private var highWater = 0

    // A synchronized TCP recording must tolerate brief transport stalls.
    // No prebuffer: retain compressed frames only while the reader is blocked.
    func setRecoveryWindow(frames: Int) {
        lock.lock()
        burstCapacity = min(240, max(0, frames))
        lock.unlock()
    }

    var queueDepth: Int {
        lock.lock(); defer { lock.unlock() }
        return frames.count
    }

    var queuedMilliseconds: Double {
        lock.lock()
        defer { lock.unlock() }
        guard let first = frames.first, let last = frames.last else { return 0 }
        return max(0, Double(last.timestampUs - first.timestampUs) / 1000)
    }

    func takePeakDepth() -> Int {
        lock.lock()
        defer { lock.unlock() }
        let peak = highWater
        highWater = frames.count
        return peak
    }

    private let byteLimit: Int
    private var frames: [Frame] = []
    private var bytes = 0
    private var draining = false
    private var consumer: ((Frame) -> Void)?
    private var dropped = 0
    private var expectedFPS = 0
    private var previousPTS: Int64?
    private var captureDrops = 0
    private var lastCaptureReason: String?
    private var encoderDrops = 0
    private var timestampDrops = 0

    func setExpectedFPS(_ fps: Int, recover: Bool = false) {
        lock.lock()
        defer { lock.unlock() }
        // A live rate change must update both queue limits in the same transaction.
        burstCapacity = recover ? min(240, fps * 2) : 0
        if expectedFPS != fps {
            // Match the 30 fps jitter budget at 60 fps without adding a
            // prebuffer. The reader still drains every frame immediately.
            capacity = min(maxCapacity, max(5, fps / 6))
            expectedFPS = fps
            previousPTS = nil
        }
    }
    private var waitingForKeyframe = false
    var keyframeRequester: (() -> Void)?

    init(capacity: Int, byteLimit: Int) {
        self.maxCapacity = capacity
        self.capacity = capacity
        self.byteLimit = byteLimit
    }

    var hasConsumer: Bool {
        lock.lock()
        defer { lock.unlock() }
        return consumer != nil
    }

    func recordCaptureDrop(reason: String? = nil) {
        lock.lock()
        defer { lock.unlock() }
        guard consumer != nil else { return }
        captureDrops += 1
        lastCaptureReason = reason
    }

    func recordEncoderDrop() {
        lock.lock()
        defer { lock.unlock() }
        if consumer != nil { encoderDrops += 1 }
    }

    struct DropStats: Equatable {
        let camera, encoder, gaps, queue: Int
        let lastCameraReason: String?

        // The same missing frame can appear in both a callback and a PTS gap.
        var total: Int { queue + max(camera + encoder, gaps) }
    }

    var dropStats: DropStats {
        lock.lock()
        defer { lock.unlock() }
        return DropStats(camera: captureDrops, encoder: encoderDrops, gaps: timestampDrops,
                         queue: dropped, lastCameraReason: lastCaptureReason)
    }

    var totalDroppedFrames: Int { dropStats.total }

    func discardPending() {
        lock.lock()
        dropped += frames.count
        frames.removeAll()
        bytes = 0
        waitingForKeyframe = keyframeRequester != nil
        lock.unlock()
        keyframeRequester?()
    }

    func setConsumer(_ consume: ((Frame) -> Void)?) {
        lock.lock()
        defer { lock.unlock() }
        frames.removeAll(keepingCapacity: true)
        bytes = 0
        dropped = 0
        previousPTS = nil
        captureDrops = 0
        lastCaptureReason = nil
        encoderDrops = 0
        timestampDrops = 0
        waitingForKeyframe = keyframeRequester != nil
        consumer = consume
    }

    func add(_ data: Payload, timestampUs: Int64, isKeyFrame: Bool = false) {
        lock.lock()
        guard consumer != nil else { lock.unlock(); return }
        // A capture graph interruption can skip time without a didDrop callback.
        if expectedFPS > 0, let previousPTS, timestampUs > previousPTS {
            let periods = Double(timestampUs - previousPTS) * Double(expectedFPS) / 1_000_000
            timestampDrops += max(0, Int(periods.rounded()) - 1)
        }
        previousPTS = timestampUs
        let limit = max(capacity, burstCapacity)
        if burstCapacity > 0, keyframeRequester != nil, data.count <= byteLimit,
           frames.count >= limit || bytes + data.count > byteLimit {
            // For synchronized TCP, retain the longest independently decodable
            // suffix that fits alongside the new frame. Audio already keeps a
            // rolling window. An ordinary low-latency queue still resets below.
            var remaining = bytes
            for index in frames.indices {
                if index > 0, frames[index].isKeyFrame,
                   frames.count - index < limit, remaining + data.count <= byteLimit {
                    dropped += index
                    frames.removeFirst(index)
                    bytes = remaining
                    break
                }
                remaining -= frames[index].data.count
            }
        }
        if frames.count >= limit || bytes + data.count > byteLimit {
            // After losing a reference frame, never send dependent frames until an IDR.
            if let request = keyframeRequester {
                dropped += frames.count
                frames.removeAll(keepingCapacity: true)
                bytes = 0
                waitingForKeyframe = true
                if !isKeyFrame || data.count > byteLimit {
                    dropped += 1
                    lock.unlock()
                    request()
                    return
                }
            } else {
                while !frames.isEmpty && (frames.count >= limit || bytes + data.count > byteLimit) {
                    bytes -= frames.removeFirst().data.count
                    dropped += 1
                }
            }
        }
        guard data.count <= byteLimit, !waitingForKeyframe || isKeyFrame else {
            // Dependent frames discarded during IDR recovery are also missing
            // from the receiver, even though their timestamps were continuous.
            dropped += 1
            lock.unlock()
            return
        }
        waitingForKeyframe = false
        frames.append(Frame(data: data, timestampUs: timestampUs, isKeyFrame: isKeyFrame))
        highWater = max(highWater, frames.count)
        bytes += data.count
        let schedule = !draining
        draining = true
        lock.unlock()
        if schedule { reader.async { self.drain() } }
    }

    private func drain() {
        while true {
            lock.lock()
            guard let consume = consumer, !frames.isEmpty else {
                draining = false
                lock.unlock()
                return
            }
            let frame = frames.removeFirst()
            bytes -= frame.data.count
            lock.unlock()
            autoreleasepool { consume(frame) }
        }
    }
}

// Interleaved TCP can stall without any RTCP loss report. Keep this ceiling
// independent of both the receiver's loss feedback and thermal protection.
struct TCPBackpressure {
    private(set) var ceiling: Int
    init(wifiStart: Bool = false) {
        // Simultaneous PLAY from several cameras can saturate the AP before
        // the first delivery callback. Probe available bandwidth from below.
        ceiling = wifiStart ? 13_000_000 : .max
    }
    private var busySince: Double?
    private var deepQueueSince: Double?
    private var clearSince: Double?
    private var lastCut = -Double.infinity

    // Sample on the main queue four times a second. Let short stalls drain
    // without sacrificing reference frames or permanently lowering quality.
    mutating func sample(now: Double, pendingMS: Double, deliveryMS: Double,
                         target: Int, user: Int, canGrow: Bool = true,
                         timingCongested: Bool = false) -> Bool {
        let delay = max(pendingMS, deliveryMS)
        // A short lens change can spike delivery time. Only break the usual
        // 20% floor when the backlog persists for a full second at that floor.
        let floor = user / 5
        if target <= floor && delay >= 750 {
            if deepQueueSince == nil { deepQueueSince = now }
        } else {
            deepQueueSince = nil
        }
        if delay >= 140 {
            clearSince = nil
            if busySince == nil { busySince = now }
            guard delay >= 350 || now - (busySince ?? now) >= 0.24,
                  now - lastCut >= 0.7 else { return false }
            let emergency = deepQueueSince.map { now - $0 >= 1 } ?? false
            let minimum = emergency ? max(1_000_000, user / 10) : floor
            let reduced = max(minimum, delay >= 350 ? target / 2 : target * 3 / 4)
            guard reduced < target else { return false }
            deepQueueSince = nil
            ceiling = reduced
            lastCut = now
            return true
        }
        busySince = nil
        if timingCongested {
            // Wi-Fi contention can starve the clock while TCP writes still
            // complete locally. Leave airtime for timing probes in small steps.
            clearSince = nil
            guard now - lastCut >= 8 else { return false }
            let reduced = max(13_000_000, target * 4 / 5)
            guard reduced < target else { return false }
            ceiling = reduced
            lastCut = now
            return true
        }
        guard canGrow, delay < 90, ceiling < user, target == ceiling else {
            clearSince = nil
            return false
        }
        if clearSince == nil { clearSince = now }
        let probing = !lastCut.isFinite
        guard now - (clearSince ?? now) >= (probing ? 6 : 20) else { return false }
        clearSince = now
        ceiling = min(user, ceiling + max(1, ceiling / (probing ? 4 : 10)))
        return true
    }
}
