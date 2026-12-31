import Foundation
import AVFoundation
import CoreImage

import CryptoKit

// Pairing by address lasts one foreground session. Remembered consoles must
// prove possession of the approved key even when connecting from that same IP.
final class DirectorAccess {
    static let shared = DirectorAccess()
    private let lock = NSLock()
    private var revision: UInt64 = 0
    var generation: UInt64 {
        lock.lock(); defer { lock.unlock() }
        return revision
    }
    private var address = ""
    private var trusted = ""
    private var signer: P256.Signing.PublicKey?
    private var request = (ip: "", key: "", time: 0.0)
    private var current: Window?
    private var previous: Window?

    private final class Window {
        let born: Double
        let value: String
        var used = Set<String>()
        init(now: Double) {
            born = now
            var generator = SystemRandomNumberGenerator()
            value = String(format: "%016llx%016llx", generator.next() as UInt64, generator.next() as UInt64)
        }
    }

    var recent: String {
        lock.lock(); defer { lock.unlock() }
        return SyncClock.now - request.time < 10 ? request.ip : ""
    }

    func candidate(_ ip: String) -> String {
        lock.lock(); defer { lock.unlock() }
        return ip == request.ip && SyncClock.now - request.time < 10 ? request.key : ""
    }

    var peer: String {
        get { lock.lock(); defer { lock.unlock() }; return address }
        set { configure(peer: newValue, key: "") }
    }

    func configure(peer: String, key: String) {
        lock.lock(); defer { lock.unlock() }
        revision &+= 1
        address = peer
        trusted = key
        signer = Data(base64Encoded: key).flatMap { try? P256.Signing.PublicKey(derRepresentation: $0) }
        current = nil
        previous = nil
        request = ("", "", 0)
    }

    struct Decision {
        // nil denies the request. Empty permits a public GET with no storage grant.
        let caller: String?
        let challenge: String?
        init(_ caller: String?, _ challenge: String? = nil) {
            self.caller = caller
            self.challenge = challenge
        }
    }

    func permits(_ caller: String, path: String) -> Bool {
        authorize(caller, lines: [path], body: Data()).caller != nil
    }

    func authorize(_ caller: String, lines: [String], body: Data, now: Double = SyncClock.now) -> Decision {
        let line = lines[0]
        let director = line == "GET /v1/director HTTP/1.1"
        func header(_ name: String) -> String {
            let prefix = "x-console-" + name + ":"
            let matches = lines.dropFirst().filter { $0.lowercased().hasPrefix(prefix) }
            guard matches.count == 1 else { return "" }
            return matches[0].dropFirst(prefix.count).trimmingCharacters(in: .whitespaces)
        }
        let key = director ? header("key") : ""
        let restricted = line.contains("/v1/director ") || line.contains("/v1/preview ") || line.contains("/v1/probe ")
        let write = line.hasPrefix("PUT ")
        lock.lock(); defer { lock.unlock() }
        if director && SyncService.local(caller) {
            request = (caller, key == trusted || !ConsoleIdentity.fingerprint(key).isEmpty ? key : "", now)
        }
        if trusted.isEmpty {
            if restricted { return Decision(!address.isEmpty && address == caller ? caller : nil) }
            if write && ((!address.isEmpty && address != caller) || !header("signature").isEmpty) { return Decision(nil) }
            return Decision(caller)
        }
        let sensitive = restricted || write || line.hasPrefix("POST ")
        guard sensitive || line == "GET /v1/recording HTTP/1.1" else { return Decision("") }
        let denied: String? = sensitive ? nil : ""
        guard !address.isEmpty, let signer else { return Decision(denied) }
        if current == nil || now - current!.born >= 60 || current!.used.count >= 2048 {
            previous = current
            current = Window(now: now)
        }
        let challenge = director ? current?.value : nil
        let token = header("challenge")
        let nonce = header("nonce")
        let encoded = header("signature")
        guard !director || key == trusted,
              let window = current?.value == token ? current : previous, window.value == token,
              now - window.born < 75, window.used.count < 2048,
              ConsoleChallenge.valid(nonce), !window.used.contains(nonce),
              (88...96).contains(encoded.utf8.count), let der = Data(base64Encoded: encoded),
              let signature = try? P256.Signing.ECDSASignature(derRepresentation: der),
              line.hasSuffix(" HTTP/1.1") else { return Decision(denied,challenge) }
        let route = line.dropLast(" HTTP/1.1".count)
        var message = Data("RTSPCamera-1\n\(token)\n\(nonce)\n\(route)\n".utf8)
        message.append(body)
        guard signer.isValidSignature(signature, for: message) else { return Decision(denied,challenge) }
        window.used.insert(nonce)
        return Decision(address,challenge)
    }
}

struct TakePlan: Equatable, Decodable {
    let sessionID: String
    let startAt: Int64       // Controller UTC in milliseconds.
    let offsetMs: Double     // Controller UTC minus camera host time.
    let uncertaintyMs: Double
    var deadline: Double { Double(startAt) - offsetMs }

    static func parse(_ data: Data, now: Double) -> Self? {
        guard let spec = try? JSONDecoder().decode(Self.self, from: data),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any], json.count == 4,
              spec.sessionID.range(of: #"\A[A-Za-z0-9_-]{1,40}\z"#, options: .regularExpression) != nil,
              (0...100).contains(spec.uncertaintyMs), (100...5000).contains(spec.deadline - now),
              (1_500_000_000_000...4_000_000_000_000).contains(spec.startAt) else { return nil }
        return spec
    }
}

// One outstanding conversion. Polling faster never queues more work on the capture thread.
final class DirectorViewfinder {
    private let lock = NSLock()
    private let work = DispatchQueue(label: "camera.director.thumbnail", qos: .utility)
    private lazy var context = CIContext(options: [.cacheIntermediates: false])
    private var requested = 0.0
    private var last = 0.0
    private var busy = false
    private var frame = ""
    private var width = 640
    private var epoch = 0

    // Reads and revocation run on main. A paired control-only console needs
    // no video output. Renew one timer while the console polls for pictures.
    private static let lifetime = 1.2
    private var expiry: Timer?
    var onActivityChanged: ((Bool) -> Void)?

    func clear() {
        if let expiry {
            expiry.invalidate()
            self.expiry = nil
            onActivityChanged?(false)
        }
        lock.lock(); defer { lock.unlock() }
        epoch += 1
        frame = ""
        requested = 0
    }

    func read(small: Bool) -> Data {
        lock.lock()
        requested = SyncClock.now
        width = small ? 320 : 640
        let stamp = last
        let jpg = requested - last < 1 ? frame : ""
        lock.unlock()
        if let expiry {
            expiry.fireDate = Date(timeIntervalSinceNow: Self.lifetime)
        } else {
            let timer = Timer(timeInterval: Self.lifetime, repeats: false) { [weak self] _ in
                self?.clear()
            }
            expiry = timer
            RunLoop.main.add(timer, forMode: .common)
            onActivityChanged?(true)
        }
        return (try? JSONSerialization.data(withJSONObject: ["jpeg": jpg, "stamp": stamp])) ?? Data()
    }

    func offer(_ pixel: CVPixelBuffer) {
        let now = SyncClock.now
        lock.lock()
        let size = width, generation = epoch, elapsed = now - last
        guard !busy, requested > 0, now - requested < Self.lifetime, now - last >= (size == 320 ? 0.19 : 0.063)
        else { lock.unlock(); return }
        busy = true
        lock.unlock()
        work.async {
            let heat = ProcessInfo.processInfo.thermalState
            let jpeg: String = autoreleasepool {
                if heat == .critical || (heat == .serious && elapsed < 0.45) { return "" }
                let image = CIImage(cvPixelBuffer: pixel)
                let scale = CGFloat(heat == .serious ? 320 : size) / image.extent.width
                let scaled = image.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
                let option = CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String)
                return self.context.jpegRepresentation(of: scaled, colorSpace: CGColorSpaceCreateDeviceRGB(),
                    options: [option: 0.48])?.base64EncodedString() ?? ""
            }
            self.lock.lock()
            if self.epoch == generation && !jpeg.isEmpty {
                self.frame = jpeg
                self.last = now
            }
            self.busy = false
            self.lock.unlock()
        }
    }
}

// These counters refer to MP4 samples, independently of packet or preview delivery.
final class TakeStats {
    let plan: TakePlan?
    private let fps: Double
    private let lock = NSLock()
    private var first = 0.0, previous = 0.0, partStart = 0.0
    private var frames = 0, gaps = 0, maxGap = 0.0
    init(_ plan: TakePlan? = nil, fps: Int = 60) {
        self.plan = plan
        self.fps = Double(max(1, fps))
    }
    func append(_ pts: Double, newPart: Bool) {
        lock.lock(); defer { lock.unlock() }
        if newPart { partStart = pts }
        if frames == 0 { first = pts }
        else {
            let delta = pts - previous
            maxGap = max(maxGap, delta)
            gaps += max(0, Int((delta * fps / 1000).rounded()) - 1)
        }
        frames += 1
        previous = pts
    }
    var snapshot: [String: Any] {
        lock.lock(); defer { lock.unlock() }
        var json: [String: Any] = ["frames": frames, "gaps": gaps, "maxGapMs": maxGap]
        if let plan {
            json["sessionID"] = plan.sessionID
            json["startAt"] = plan.startAt
            json["uncertaintyMs"] = plan.uncertaintyMs
            if frames > 0 {
                json["firstAt"] = first + plan.offsetMs
                json["partAt"] = partStart + plan.offsetMs
            }
        }
        return json
    }
}

#if os(iOS)
import UIKit

extension StreamManager {
    func director(_ body: Data?, from peer: String) -> CameraReply {
        guard !peer.isEmpty && peer == consoleIP && UIApplication.shared.applicationState == .active else {
            return CameraReply(code: "403 Forbidden")
        }
        let camera = cameraManager
        let s = SettingsManager.shared
        guard let lens = camera.lenses.first(where: { $0.uniqueID == camera.activeLensID }) else { return .busy }
        if let body {
            guard let obj = try? JSONSerialization.jsonObject(with: body) as? [String: Any] else {
                return CameraReply(code: "400 Bad Request")
            }
            if obj["startAt"] != nil {
                guard let plan = TakePlan.parse(body, now: SyncClock.now * 1000) else { return .unsupported }
                if takeStats.plan?.sessionID == plan.sessionID { return recording ? .accepted : .busy }
                guard !isServerRunning, !isStopping, !camera.changingLens, camera.isRunning, recordToDisk, movieFolderReady,
                      !s.audioEnabled || AVCaptureDevice.authorizationStatus(for: .audio) == .authorized else { return .busy }
                startServer(local: true, plan: plan)
                return recording ? .accepted : .busy
            }
            guard obj.count == 1, let (key, v) = obj.first, !camera.changingLens, !isStopping else { return .busy }
            let n = v as? NSNumber
            let toggle = n.flatMap { CFGetTypeID($0) == CFBooleanGetTypeID() ? $0.boolValue : nil }
            let x = toggle == nil ? n?.doubleValue ?? .nan : .nan
            switch key {
            case "shutter":
                guard (0...8000).contains(x), x.rounded() == x else { return .unsupported }
                let mode: CameraExposure = x == 0 ? .auto : .fixed(Int(x))
                guard camera.exposureLimits.allows(mode) else { return .unsupported }
                s.streamMode = .manual
                camera.setExposure(mode)
            case "iso":
                guard camera.exposure.supportsISO, x >= Double(lens.activeFormat.minISO),
                      x <= Double(lens.activeFormat.maxISO) else { return .unsupported }
                camera.setExposure(camera.exposure, iso: Float(x))
            case "ev":
                guard x.isFinite, camera.exposure.supportsBias, Float(x) >= lens.minExposureTargetBias,
                      Float(x) <= lens.maxExposureTargetBias else { return .unsupported }
                camera.setExposureBias(Float(x))
            case "stabilization":
                guard let toggle, !toggle || lens.activeFormat.isVideoStabilizationModeSupported(.standard) else { return .unsupported }
                s.streamMode = .manual
                camera.setOIS(toggle)
            case "hdr":
                guard !isServerRunning else { return .busy }
                guard let toggle, !toggle || (camera.supportsHDR(lens, fps: s.fps) && camera.effects.mode == 0) else { return .unsupported }
                if toggle { s.videoCodec = "h265" }
                if camera.hdr != toggle { camera.setHDR(toggle) }
            case "filter":
                guard !camera.hdr, x == 0 || x == 1 || x == 4 else { return .unsupported }
                camera.effects.mode = Int(x)
            default: return .unsupported
            }
            remoteSettingsRevision &+= 1
            return .accepted
        }
        let device = UIDevice.current
        device.isBatteryMonitoringEnabled = true
        var state = takeStats.snapshot
        state["cameraID"] = SyncService.shared.cameraID
        state["heat"] = ProcessInfo.processInfo.thermalState.rawValue
        state["battery"] = Int((device.batteryLevel * 100).rounded())
        state["charging"] = device.batteryState == .charging || device.batteryState == .full
        state["actualFps"] = currentFps
        state["mbps"] = actualMbps
        state["iso"] = Int(lens.iso)
        state["ev"] = camera.exposureBias
        state["shutter"] = camera.exposure.label
        state["shutterDenominator"] = camera.exposure.shutterDenominator
        state["shutterOptions"] = camera.exposureLimits.shutterOptions
        let ready = !camera.changingLens && !isStopping
        let format = lens.activeFormat
        // Round inwards so every integer offered by the console passes the device's floating-point limits.
        let minISO = format.minISO.rounded(.up), maxISO = format.maxISO.rounded(.down)
        let hasISO = minISO > 0 && minISO <= maxISO && maxISO.isFinite
        if hasISO {
            state["minISO"] = Int(minISO)
            state["maxISO"] = Int(maxISO)
        }
        state["isoAdjustable"] = ready && hasISO && camera.exposure.supportsISO
        state["minEV"] = lens.minExposureTargetBias
        state["maxEV"] = lens.maxExposureTargetBias
        state["evAdjustable"] = ready && camera.exposure.supportsBias && lens.minExposureTargetBias < lens.maxExposureTargetBias
        state["stabilization"] = camera.isOISEnabled
        state["hdr"] = camera.hdr
        state["filter"] = camera.effects.mode
        state["filters"] = camera.hdr ? [0] : [0, 1, 4]
        guard let data = try? JSONSerialization.data(withJSONObject: state) else { return .busy }
        return CameraReply(code: "200 OK", body: data)
    }
}

// SDR effects are opt-in. Keep a bounded pixel pool, and leave the normal path untouched.
final class VideoEffects {
    private let lock = NSLock()
    private var selected = 0
    var mode: Int {
        get { lock.lock(); defer { lock.unlock() }; return selected }
        set { lock.lock(); selected = newValue; lock.unlock() }
    }
    private lazy var context = CIContext(options: [.cacheIntermediates: false])
    private var pool: CVPixelBufferPool?
    private var size = CGSize.zero
    func apply(_ input: CVPixelBuffer) -> CVPixelBuffer {
        let effect = mode
        guard effect != 0, CVPixelBufferGetPixelFormatType(input) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange else { return input }
        let image = CIImage(cvPixelBuffer: input)
        if size != image.extent.size || pool == nil {
            size = image.extent.size
            let attrs: [CFString: Any] = [kCVPixelBufferWidthKey: Int(size.width), kCVPixelBufferHeightKey: Int(size.height),
                kCVPixelBufferPixelFormatTypeKey: CVPixelBufferGetPixelFormatType(input), kCVPixelBufferIOSurfacePropertiesKey: [:]]
            CVPixelBufferPoolCreate(nil, nil, attrs as CFDictionary, &pool)
        }
        var output: CVPixelBuffer?
        guard let pool, CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(nil, pool,
             [kCVPixelBufferPoolAllocationThresholdKey: 6] as CFDictionary, &output) == kCVReturnSuccess, let output else { return input }
        CVBufferPropagateAttachments(input, output)
        let filtered = image.applyingFilter(effect == 1 ? "CIPhotoEffectMono" : "CISepiaTone")
        context.render(filtered, to: output)
        return output
    }
}
#endif
