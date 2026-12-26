import Foundation
import CoreMedia

enum NetworkTime {
    static func pack(_ unix: Double) -> UInt64 {
        let seconds = floor(unix)
        return UInt64(UInt32(truncatingIfNeeded: Int64(seconds) + 2_208_988_800)) << 32 |
            UInt64((unix - seconds) * 4_294_967_296)
    }

    static func unpack(_ value: UInt64, near unix: Double) -> Double {
        let raw = Double(value >> 32) - 2_208_988_800 + Double(value & 0xffffffff) / 4_294_967_296
        return raw + ((unix - raw) / 4_294_967_296).rounded() * 4_294_967_296
    }

    static func read(_ data: Data, at offset: Int) -> UInt64 {
        data[offset..<(offset + 8)].reduce(0) { ($0 << 8) | UInt64($1) }
    }

    static func bytes<T: FixedWidthInteger>(_ number: T) -> Data {
        withUnsafeBytes(of: number.bigEndian) { Data($0) }
    }

    static func extensionHeader(_ stamp: UInt64) -> Data {
        // RFC 8285 one-byte header, local ID 1, eight-byte RFC 6051 time.
        Data([0xbe,0xde,0,3,0x17]) + bytes(stamp) + Data([0,0,0])
    }
}

struct ClockSample {
    let time: Double
    let offset: Double
    let delay: Double

    static func parse(_ data: Data, sent: Double, received: Double, cookie: UInt64,
                      base: Double) -> ClockSample? {
        guard data.count >= 48, data[0] & 7 == 4, data[0] >> 6 != 3,
              (3...4).contains((data[0] >> 3) & 7), (1...15).contains(data[1]),
              NetworkTime.read(data, at: 24) == cookie else { return nil }
        let rx = NetworkTime.read(data, at: 32), tx = NetworkTime.read(data, at: 40)
        guard rx != 0, tx != 0 else { return nil }
        let t2 = NetworkTime.unpack(rx, near: base + sent)
        let t3 = NetworkTime.unpack(tx, near: base + sent)
        let delay = received - sent - (t3 - t2)
        let offset = ((t2 - (base + sent)) + (t3 - (base + received))) / 2
        guard t3 >= t2, delay >= -0.00001, delay < 0.15, abs(offset) < 86400 else { return nil }
        return ClockSample(time: (sent + received) / 2, offset: offset, delay: max(delay,0))
    }
}

// Affine host-time mapping. Limit corrections during PLAY so media time never steps.
struct ClockFit {
    private(set) var points: [ClockSample] = []
    private(set) var drift = 0.0
    private(set) var jitter = 0.0
    private var anchor = 0.0
    private var origin = 0.0
    private var correction = 0.0

    func offset(at t: Double) -> Double {
        let elapsed = t - anchor
        let slew = min(abs(correction), max(0,elapsed) * 0.001)
        return origin + elapsed * drift + (correction < 0 ? -slew : slew)
    }

    func remainingCorrection(at time: Double) -> Double {
        max(0, abs(correction) - max(0, time - anchor) * 0.001)
    }

    // Between PLAY sessions no active timeline needs gradual correction.
    mutating func settle() {
        origin += correction
        correction = 0
    }

    mutating func changeSource(at now: Double) {
        let previous = offset(at: now)
        self = ClockFit()
        origin = previous
        anchor = now
    }

    /// One-off setting without a time server.
    mutating func set(_ target: Double, now: Double, live: Bool) {
        let current = offset(at: now)
        self = ClockFit()
        anchor = now
        origin = live ? current : target
        correction = target - origin
    }

    mutating func update(_ batch: [ClockSample], now: Double, live: Bool) {
        guard batch.count >= 3 else { return }
        let best = batch.sorted { $0.delay < $1.delay }.prefix(3).sorted { $0.offset < $1.offset }
        let sample = best[1]
        let spread = best[2].offset - best[0].offset
        guard spread < 0.01 else { return }
        let current = offset(at: now)
        // The host clock stops while the phone sleeps, and the PC clock can be set. Neither
        // is oscillator drift, so do not fit a line through such a step.
        if let last = points.last, now - last.time > 120 || abs(sample.offset - last.offset) > 0.2 {
            points.removeAll()
            drift = 0
        }
        points.append(sample)
        points.removeAll { now - $0.time > 300 }
        if points.count > 32 { points.removeFirst() }
        jitter = spread / 2
        if let first = points.first, sample.time - first.time >= 40 {
            let n = Double(points.count)
            let mx = points.reduce(0) { $0 + $1.time } / n
            let my = points.reduce(0) { $0 + $1.offset } / n
            var xx = 0.0, xy = 0.0
            for p in points {
                xx += (p.time-mx) * (p.time-mx)
                xy += (p.time-mx) * (p.offset-my)
            }
            drift = min(0.00015, max(-0.00015, xy / xx))
        }
        let target = sample.offset + drift * (now - sample.time)
        anchor = now
        origin = live ? current : target
        correction = target - origin
    }
}

final class SyncClock {
    static let shared = SyncClock()
    static var now: Double { CMClockGetTime(CMClockGetHostTimeClock()).seconds }
    let base = Date().timeIntervalSince1970 - SyncClock.now
    private let lock = NSLock()
    private var fit = ClockFit()
    private var live = false
    private var active = false

    /// The PC has set the time or an NTP server. New players then get capture times.
    var synced: Bool {
        get { lock.lock(); defer { lock.unlock() }; return active }
        set { lock.lock(); defer { lock.unlock() }; active = newValue }
    }

    func set(unix: Double, at host: Double) {
        lock.lock(); defer { lock.unlock() }
        fit.set(unix - base - host, now: host, live: live)
    }

    func setLive(_ value: Bool) {
        lock.lock(); defer { lock.unlock() }
        if live && !value {
            if active { fit.settle() } else { fit = ClockFit() }
        }
        live = value
    }

    func changeSource() {
        lock.lock(); defer { lock.unlock() }
        fit.changeSource(at: Self.now)
    }

    func reset() {
        lock.lock(); defer { lock.unlock() }
        if live {
            // Stop following the old source without stepping an active stream.
            fit.changeSource(at: Self.now)
        } else { fit = ClockFit() }
    }

    func update(_ samples: [ClockSample]) {
        lock.lock(); defer { lock.unlock() }
        fit.update(samples, now: Self.now, live: live)
    }

    func snapshot() -> ClockFit {
        lock.lock(); defer { lock.unlock() }
        return fit
    }

    func stamp(_ host: Double) -> UInt64 {
        NetworkTime.pack(base + host + snapshot().offset(at: host))
    }
}

struct SenderReports {
    var packets: UInt32 = 0
    var octets: UInt32 = 0
    var next = 0.0

    mutating func record(count: Int, payload: Int, ssrc: UInt32, timestamp: UInt32,
                         rate: UInt32, pts: Double, clock: CMClock, cname: String) -> Data? {
        packets &+= UInt32(count)
        octets &+= UInt32(payload)
        let host = SyncClock.now
        guard host >= next else { return nil }
        next = host + 1
        let media = CMSyncConvertTime(CMTime(seconds: host, preferredTimescale: 1_000_000_000),
                                     from: CMClockGetHostTimeClock(), to: clock).seconds
        guard media.isFinite else { return nil }
        let delta = Int64(((media - pts) * Double(rate)).rounded())
        let rtp = timestamp &+ UInt32(truncatingIfNeeded: delta)
        var sr = Data([0x80,200,0,6])
        sr.append(NetworkTime.bytes(ssrc))
        sr.append(NetworkTime.bytes(SyncClock.shared.stamp(host)))
        for field in [rtp,packets,octets] { sr.append(NetworkTime.bytes(field)) }
        let id = Data(cname.utf8.prefix(255))
        var sdes = Data([0x81,202,0,0])
        sdes.append(NetworkTime.bytes(ssrc))
        sdes.append(contentsOf: [1,UInt8(id.count)])
        sdes.append(id)
        repeat { sdes.append(0) } while sdes.count % 4 != 0
        sdes[3] = UInt8(sdes.count / 4 - 1)
        sr.append(sdes)
        return sr
    }
}
