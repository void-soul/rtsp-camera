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

    func recordCaptureDrop() {
        lock.lock()
        if consumer != nil { captureDrops += 1 }
        lock.unlock()
    }

    var totalDroppedFrames: Int {
        lock.lock()
        defer { lock.unlock() }
        // Camera callbacks and encoder output run on different queues. Treat
        // both as estimates of the same upstream loss, then add queue losses.
        return dropped + max(captureDrops, timestampDrops)
    }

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
