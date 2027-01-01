import Foundation
import AVFoundation
import CoreImage

struct TakePlan: Equatable, Decodable {
    let sessionID: String
    let startAt: Int64       // Controller UTC in milliseconds.
    let offsetMs: Double     // Controller UTC minus camera host time.
    let uncertaintyMs: Double
    var matchName: String? = nil
    var deadline: Double { Double(startAt) - offsetMs }

    static func parse(_ data: Data, now: Double) -> Self? {
        guard var spec = try? JSONDecoder().decode(Self.self, from: data),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              json.count == (spec.matchName == nil ? 4 : 5),
              spec.sessionID.range(of: #"\A[A-Za-z0-9_-]{1,40}\z"#, options: .regularExpression) != nil,
              (0...100).contains(spec.uncertaintyMs), (100...5000).contains(spec.deadline - now),
              (1_500_000_000_000...4_000_000_000_000).contains(spec.startAt) else { return nil }
        if let raw = spec.matchName {
            guard let match = RecordingNames.parse(raw) else { return nil }
            spec.matchName = match
        }
        return spec
    }
}

// One outstanding conversion. Polling faster never queues more work on the capture thread.
final class DirectorViewfinder {
    private let lock = NSLock()
    private let work = DispatchQueue(label: "camera.director.thumbnail", qos: .utility)
    private lazy var context = CIContext(options: [.cacheIntermediates: false])
    private struct Cache {
        var requested = 0.0
        var stamp = 0.0
        var jpeg = ""

        func due(_ now: Double, interval: Double) -> Bool {
            requested > 0 && now - requested < DirectorViewfinder.lifetime && now - stamp >= interval
        }

        mutating func store(_ image: String?, at now: Double) {
            guard let image, !image.isEmpty else { return }
            stamp = now
            jpeg = image
        }
    }

    private var low = Cache(), high = Cache()
    private var busy = false
    private var epoch = 0

    // Reads and clearing run on main. Only active preview requests need
    // video output. All viewers renew the same expiry timer.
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
        low = Cache()
        high = Cache()
    }

    // Keep the viewer lease alive, but discard both queued and cached JPEGs
    // when the capture direction changes.
    func invalidateFrame() {
        lock.lock(); defer { lock.unlock() }
        epoch += 1
        low = Cache(requested: low.requested)
        high = Cache(requested: high.requested)
    }

    func read(small: Bool) -> Data {
        lock.lock()
        let now = SyncClock.now
        if small { low.requested = now } else { high.requested = now }
        let cached = small ? low : high
        let stamp = cached.stamp
        let jpg = now - stamp < 1 ? cached.jpeg : ""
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

    static func thumbnail(_ image: CIImage, longEdge: Int) -> CIImage {
        let edge = max(image.extent.width, image.extent.height)
        let scale = min(1, CGFloat(longEdge) / edge)
        return image.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
    }

    func offer(_ pixel: CVPixelBuffer) {
        let now = SyncClock.now
        lock.lock()
        let generation = epoch
        let small = low.due(now, interval: 0.19)
        let large = high.due(now, interval: 0.063)
        guard !busy, small || large else { lock.unlock(); return }
        busy = true
        lock.unlock()
        work.async {
            let heat = ProcessInfo.processInfo.thermalState
            let hot = heat == .serious
            self.lock.lock()
            let eligible = self.epoch == generation && heat != .critical
            let needLow = eligible && small && (!hot || now - self.low.stamp >= 0.45)
            let needHigh = eligible && large && (!hot || now - self.high.stamp >= 0.45)
            self.lock.unlock()
            var lowJPEG: String?, highJPEG: String?
            if needLow || needHigh {
                autoreleasepool {
                    let image = CIImage(cvPixelBuffer: pixel)
                    let option = CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String)
                    func encode(_ edge: Int) -> String? {
                        let scaled = Self.thumbnail(image, longEdge: edge)
                        return self.context.jpegRepresentation(of: scaled, colorSpace: CGColorSpaceCreateDeviceRGB(),
                            options: [option: 0.48])?.base64EncodedString()
                    }
                    if needLow || hot { lowJPEG = encode(320) }
                    if needHigh { highJPEG = hot ? lowJPEG : encode(640) }
                }
            }
            self.lock.lock()
            if self.epoch == generation {
                if needLow { self.low.store(lowJPEG, at: now) }
                if needHigh { self.high.store(highJPEG, at: now) }
            }
            self.busy = false
            self.lock.unlock()
        }
    }
}

// These counters refer to MP4 samples, independently of packet or preview delivery.
final class TakeStats {
    let plan: TakePlan?
    let takeID: String
    private let fps: Double
    private let lock = NSLock()
    private var first = 0.0, previous = 0.0, partStart = 0.0
    private var frames = 0, gaps = 0, maxGap = 0.0
    init(_ plan: TakePlan? = nil, fps: Int = 60, takeID: String = "") {
        self.plan = plan
        self.takeID = plan?.sessionID ?? takeID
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
        json["takeID"] = takeID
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
    func director(_ body: Data?) -> CameraReply {
        let camera = cameraManager
        let s = SettingsManager.shared
        let lens = camera.lenses.first { $0.uniqueID == camera.activeLensID }
        if let body {
            guard let lens else { return .busy }
            guard let obj = try? JSONSerialization.jsonObject(with: body) as? [String: Any] else {
                return CameraReply(code: "400 Bad Request")
            }
            if obj["startAt"] != nil {
                guard let plan = TakePlan.parse(body, now: SyncClock.now * 1000) else { return .unsupported }
                if takeStats.plan?.sessionID == plan.sessionID {
                    return recording && plan.matchName == matchName ? .accepted : .busy
                }
                guard !isServerRunning, !isStopping, !camera.changingLens, camera.isRunning, captureFormatReady, recordToDisk, movieFolderReady,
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
                if s.streamMode == .sports { camera.setExposure(.fixed(500), iso: lens.iso) }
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
        state["cameraName"] = RecordingNames.cameraName
        state["matchName"] = matchName ?? ""
        state["heat"] = ProcessInfo.processInfo.thermalState.rawValue
        state["battery"] = Int((device.batteryLevel * 100).rounded())
        state["charging"] = device.batteryState == .charging || device.batteryState == .full
        state["actualFps"] = currentFps
        state["mbps"] = actualMbps
        // A camera starting up or waiting for camera access can still report
        // battery and thermal state without touching an unavailable lens.
        if let lens {
            let ready = !camera.changingLens && !isStopping
            state["iso"] = Int(lens.iso)
            if camera.exposure == .sports {
                let seconds = lens.exposureDuration.seconds
                if seconds.isFinite && seconds > 0 { state["exposureTimeNs"] = Int64((seconds * 1e9).rounded()) }
            }
            state["ev"] = camera.exposureBias
            state["shutter"] = camera.exposure.label
            state["shutterDenominator"] = camera.exposure.shutterDenominator
            state["shutterOptions"] = camera.exposureLimits.shutterOptions
            let format = lens.activeFormat
            state["stabilizationSupported"] = format.isVideoStabilizationModeSupported(.standard)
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
        }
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
