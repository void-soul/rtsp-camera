import Foundation
import CoreMedia

// Store enabled/host/port as one value so an interrupted app update cannot
// combine a new host with the previous port. An empty host disables NTP.
enum SavedTimeSource {
    private static let key = "syncEndpoint"

    static func load(_ defaults: UserDefaults) -> (host: String, port: UInt16) {
        if let value = defaults.dictionary(forKey: key),
           let host = value["host"] as? String, let raw = value["port"] as? Int,
           let port = UInt16(exactly: raw), port > 0 {
            return (host, port)
        }
        let port = UInt16(exactly: defaults.integer(forKey: "syncPort")) ?? 123
        let host = defaults.bool(forKey: "syncEnabled") ? defaults.string(forKey: "syncSource") ?? "" : ""
        return (host, port == 0 ? 123 : port)
    }

    static func save(_ defaults: UserDefaults, host: String, port: UInt16) {
        defaults.set(["host": host, "port": Int(port)] as [String: Any], forKey: key)
        // Older builds still use the original three keys.
        defaults.set(!host.isEmpty, forKey: "syncEnabled")
        defaults.set(host, forKey: "syncSource")
        defaults.set(Int(port), forKey: "syncPort")
    }
}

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

    private(set) var candidate: ClockSample?
    private var confirmations = 0
    private(set) var rejectedBatches = 0

    // With asymmetric Wi-Fi congestion even a tight cluster can be tens of ms
    // wrong. Preserve the last good timeline and its age until a probe passes.
    @discardableResult
    mutating func update(_ batch: [ClockSample], now: Double, live: Bool) -> Bool {
        if accept(batch, now: now, live: live) { return true }
        rejectedBatches += 1
        return false
    }

    private mutating func accept(_ batch: [ClockSample], now: Double, live: Bool) -> Bool {
        let recent = points.filter { now - $0.time < 120 }
        let floorRTT = recent.map(\.delay).min()
        let limit = floorRTT.map { min(0.035, max(0.016, $0 + 0.012)) } ?? 0.035
        let fast = batch.filter { $0.delay <= limit }.sorted { $0.delay < $1.delay }
        guard fast.count >= 3 else { return false }
        // Permit a single asymmetric outlier among the fastest replies.
        let ordered = fast.sorted { $0.offset < $1.offset }
        let triples = (2..<ordered.count).map { Array(ordered[($0-2)...$0]) }
        guard let best = triples.filter({ $0[2].offset - $0[0].offset <= 0.006 })
            .min(by: { $0.map(\.delay).reduce(0,+) < $1.map(\.delay).reduce(0,+) }) else { return false }
        let sample = best[1]
        let spread = best[2].offset - best[0].offset
        let current = offset(at: now)
        if let last = points.last {
            guard sample.time > last.time else { return false }
            let age = sample.time - last.time
            let predicted = origin + correction + (sample.time - anchor) * drift
            let error = abs(sample.offset - predicted)
            if error > 0.005 + min(age, 120) * 0.00008 {
                // A sleeping phone can resume with a very large host-time step.
                // For smaller changes and during PLAY require confirmation on
                // three separate low-delay polls before replacing the fit.
                if live || error < 0.2 {
                    guard sample.delay <= min(0.018, (floorRTT ?? 0.012) + 0.006) else { return false }
                    if let prior = candidate, sample.time - prior.time <= 15,
                       abs(prior.offset - sample.offset) < 0.003 {
                        confirmations += 1
                    } else { confirmations = 1 }
                    candidate = sample
                    guard confirmations >= 3 else { return false }
                }
                points.removeAll()
                drift = 0
            } else if age > 120 {
                points.removeAll()
                drift = 0
            }
        }
        candidate = nil
        confirmations = 0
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
        // Project recent accepted observations to the same instant before
        // taking their median. One delayed poll cannot move the whole stream.
        let projected = points.suffix(5).map { $0.offset + drift * (now - $0.time) }.sorted()
        let target = (projected[(projected.count - 1) / 2] + projected[projected.count / 2]) / 2
        anchor = now
        origin = live ? current : target
        correction = target - origin
        return true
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

    func update(_ samples: [ClockSample]) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return fit.update(samples, now: Self.now, live: live)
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
