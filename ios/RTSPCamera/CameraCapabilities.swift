import Foundation
import AVFoundation

/// A resolution entry with human-readable label matching Android's style.
struct ResolutionEntry {
    let width: Int
    let height: Int
    let label: String      // e.g. "4K 16:9"
    let aspectRatio: String // e.g. "16:9"

    var resolutionKey: String { "\(width)x\(height)" }
}

/// Device camera capabilities queried from AVCaptureDevice.
/// - resolvedResolutions: device-validated resolution list with labels
/// - supportedWbModes: AWB modes the device actually supports
/// - supportedEffects: effect/filter modes (iOS has no Camera2-style effects; we map WB presets)
class CameraCapabilities {
    private var rates: [String: [Int]] = [:]
    private(set) var resolvedResolutions: [ResolutionEntry] = []
    private(set) var supportedWbModes: Set<AVCaptureDevice.WhiteBalanceMode> = []
    private(set) var supportedWbPresets: Set<String> = []

    /// Device zoom range (e.g. 0.5x on devices with ultra-wide lens, 1.0x otherwise).
    private(set) var minEV: Float = 0
    private(set) var maxEV: Float = 0
    private(set) var manualFocus = false
    private(set) var stabilization = false
    private(set) var torch = false
    private(set) var zoomScale: CGFloat = 1
    let minZoom: CGFloat
    let maxZoom: CGFloat

    /// All possible resolutions the app can offer, in the same order as Android's
    /// `arrays.xml`. Each is validated against the device's activeFormat list.
    private static let candidateResolutions: [(Int, Int, String, String)] = [
        (3840, 2160, "4K 16:9",   "16:9"),
        (4032, 3024, "12MP 4:3",  "4:3"),
        (2560, 1440, "2K 16:9",   "16:9"),
        (2560, 1920, "5MP 4:3",   "4:3"),
        (1920, 1080, "1080p 16:9","16:9"),
        (1280, 720,  "720p 16:9", "16:9"),
        (1280, 960,  "SXGA 4:3",  "4:3"),
        (640,  480,  "VGA 4:3",   "4:3"),
    ]

    /// Largest frame the H.264/HEVC hardware encoders accept for streaming (4K UHD).
    /// 12MP 4032x3024 photo formats exceed H.264 level 5.2 and fail to encode.
    static let maxEncodablePixels = 3840 * 2160

    /// Safe fallback used when no camera device is available (e.g. Simulator, restricted camera).
    static let fallbackResolutions: [ResolutionEntry] = [
        ResolutionEntry(width: 1920, height: 1080, label: "1080p 16:9", aspectRatio: "16:9"),
        ResolutionEntry(width: 1280, height: 720, label: "720p 16:9", aspectRatio: "16:9"),
    ]

    init(device: AVCaptureDevice?, formats: CameraCapabilities? = nil) {
        guard let device = device else {
            self.minZoom = 1.0
            self.maxZoom = 1.0
            resolvedResolutions = Self.fallbackResolutions
            supportedWbPresets = ["AUTO"]
            supportedWbModes = [.continuousAutoWhiteBalance]
            return
        }
        minEV = max(-3, device.minExposureTargetBias)
        maxEV = min(3, device.maxExposureTargetBias)
        manualFocus = device.isLockingFocusWithCustomLensPositionSupported
        stabilization = device.activeFormat.isVideoStabilizationModeSupported(.standard)
        torch = device.hasTorch
        if #available(iOS 18, *) { zoomScale = device.displayVideoZoomFactorMultiplier }
        else if device.isVirtualDevice, device.constituentDevices.contains(where: { $0.deviceType == .builtInUltraWideCamera }),
                let wide = device.virtualDeviceSwitchOverVideoZoomFactors.first, wide.doubleValue > 0 {
            zoomScale = 1 / CGFloat(wide.doubleValue)
        }
        let minZ = device.minAvailableVideoZoomFactor * zoomScale
        self.minZoom = minZ
        self.maxZoom = max(minZ, min(device.maxAvailableVideoZoomFactor * zoomScale, 10.0))
        // Reuse only the format list for this same configuration transaction.
        // Zoom and stabilization above must reflect the newly active format.
        if let formats {
            rates = formats.rates
            resolvedResolutions = formats.resolvedResolutions
        } else {
            resolveResolutions(device: device)
        }
        resolveWhiteBalance(device: device)
    }

    /// Whether `key` ("WxH") is one of the resolutions this device can stream.
    func supports(_ key: String) -> Bool {
        resolvedResolutions.contains { $0.resolutionKey == key }
    }

    /// The resolution to use when the saved one is not supported: 1080p if available, else the closest smaller one.
    var defaultResolution: ResolutionEntry {
        resolvedResolutions.first { $0.width == 1920 && $0.height == 1080 }
            ?? resolvedResolutions.first { $0.width * $0.height <= 1920 * 1080 }
            ?? resolvedResolutions.last ?? Self.fallbackResolutions[0]
    }

    // MARK: - Resolution Detection

    func frameRates(for key: String) -> [Int] {
        rates[key] ?? []
    }

    func validatedFPS(_ requested: Int, for key: String) -> Int {
        Self.selectFPS(requested, from: frameRates(for: key))
    }

    static func selectFPS(_ requested: Int, from options: [Int]) -> Int {
        options.first { $0 <= requested } ?? options.last ?? 30
    }

    static func matches(_ format: AVCaptureDevice.Format, width: Int, height: Int, fps: Int) -> Bool {
        let size = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
        return size.width == width && size.height == height &&
            format.videoSupportedFrameRateRanges.contains {
                $0.minFrameRate <= Double(fps) && Double(fps) <= $0.maxFrameRate
            }
    }

    private func resolveResolutions(device: AVCaptureDevice) {
        let formats = device.formats
        for (w, h, label, ar) in Self.candidateResolutions where w * h <= Self.maxEncodablePixels {
            let options = [120, 60, 30, 24].filter { fps in
                formats.contains { Self.matches($0, width: w, height: h, fps: fps) }
            }
            guard !options.isEmpty else { continue }
            let entry = ResolutionEntry(width: w, height: h, label: label, aspectRatio: ar)
            rates[entry.resolutionKey] = options
            resolvedResolutions.append(entry)
        }
    }

    // MARK: - White Balance Detection

    private func resolveWhiteBalance(device: AVCaptureDevice) {
        // ContinuousAutoWhiteBalance is always supported.
        supportedWbModes.insert(.continuousAutoWhiteBalance)

        if device.isWhiteBalanceModeSupported(.locked) {
            supportedWbModes.insert(.locked)
        }

        supportedWbPresets = ["AUTO"]
        if device.isLockingWhiteBalanceWithCustomDeviceGainsSupported {
            supportedWbPresets.formUnion(["INCANDESCENT", "FLUORESCENT", "DAYLIGHT", "CLOUDY"])
        }
    }

    /// Whether a given white balance preset is supported by this device.
    func isWbPresetSupported(_ preset: String) -> Bool {
        supportedWbPresets.contains(preset)
    }

    // MARK: - Helpers

    /// Best matching ResolutionEntry for a given resolution key, falling back to the
    /// first entry.
    func bestMatch(for key: String) -> ResolutionEntry {
        resolvedResolutions.first { $0.resolutionKey == key } ?? defaultResolution
    }
}

#if os(iOS)
import VideoToolbox
import UIKit

/// A read-only snapshot built off the capture queues. Never create an input or a
/// compression session to probe inactive cameras while another camera is live.
final class CapabilityCatalog {
    static func names(for kind: String) -> (zh: String, en: String) {
        switch kind {
        case "auto": return ("自动多摄", "Auto")
        case "front": return ("前置摄像头", "Front")
        case "ultra": return ("超广角", "Ultra Wide")
        case "tele": return ("长焦", "Telephoto")
        case "wide": return ("后置主摄", "Wide")
        default: return ("其他摄像头", "Other")
        }
    }

    struct State: Equatable {
        let lens: String
        let ready, streaming, recording: Bool
        let resolution: String
        let fps: Int
        let codec: String
        let hdr: Bool
        let maxRecordingBitrate: Int
    }

    private struct Entry {
        let info: [String: Any]
        let formats: [CapabilityRates]
    }
    private let entries: [Entry]
    private let model: String
    private var cached: (State, CameraReply)?

    init(_ devices: [AVCaptureDevice]) {
        var system = utsname()
        uname(&system)
        model = withUnsafeBytes(of: &system.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
        var list: CFArray?
        VTCopyVideoEncoderList(nil, &list)
        let codecs = Set((list as? [[String: Any]] ?? []).compactMap {
            ($0[kVTVideoEncoderList_CodecType as String] as? NSNumber)?.uint32Value
        })
        var switches: [String: Double] = [:]
        if let auto = devices.first(where: { $0.isVirtualDevice }) {
            let caps = CameraCapabilities(device: auto)
            let factors = auto.virtualDeviceSwitchOverVideoZoomFactors
            for (i, lens) in auto.constituentDevices.enumerated() where i <= factors.count {
                let z = i == 0 ? caps.minZoom : CGFloat(factors[i - 1].doubleValue) * caps.zoomScale
                if z >= caps.minZoom && z <= caps.maxZoom { switches[lens.uniqueID] = Double(z) }
            }
        }
        let discovered: [Entry] = devices.map { device in
            let caps = CameraCapabilities(device: device)
            let kind = CameraManager.kind(of: device)
            let names = Self.names(for: kind)
            let all = device.formats
            var usable: [AVCaptureDevice.Format] = []
            let formats = caps.resolvedResolutions.compactMap { size -> CapabilityRates? in
                let matches = all.filter {
                    let dim = CMVideoFormatDescriptionGetDimensions($0.formatDescription)
                    return dim.width == size.width && dim.height == size.height
                }
                let sdr = matches.filter { CameraManager.isSDR($0) }
                let hdr = matches.filter { CameraManager.isHLG($0) }
                usable += sdr + hdr
                func rates(_ candidates: [AVCaptureDevice.Format]) -> [Int] {
                    caps.frameRates(for: size.resolutionKey).filter { rate in
                        candidates.contains { CameraCapabilities.matches($0, width: size.width, height: size.height, fps: rate) }
                    }
                }
                let normal = rates(sdr), ten = rates(hdr)
                let capture = caps.frameRates(for: size.resolutionKey).filter { normal.contains($0) || ten.contains($0) }
                guard !capture.isEmpty else { return nil }
                let hevc = codecs.contains(kCMVideoCodecType_HEVC)
                return CapabilityRates(resolution: size.resolutionKey, capture: capture,
                    avc: codecs.contains(kCMVideoCodecType_H264) ? normal : [],
                    hevc: hevc ? normal : [], hlg: hevc ? ten : []) { fps, codec, _ in
                    RecordingRate.maximum(width: size.width, height: size.height, fps: fps, codec: codec)
                }
            }
            var info: [String: Any] = [
                "id": device.uniqueID, "kind": kind, "name": names.zh, "nameEn": names.en,
                "position": device.position == .front ? "front" : "back",
                "minZoom": caps.minZoom, "maxZoom": caps.maxZoom,
                "manualFocus": caps.manualFocus, "autoFocus": device.isFocusModeSupported(.continuousAutoFocus),
                "whiteBalances": caps.supportedWbPresets.sorted(), "torch": caps.torch,
                "hdr": formats.contains { !$0.hlg.isEmpty },
                "stabilization": usable.contains { $0.isVideoStabilizationModeSupported(.standard) },
                "lowLightBoost": device.isLowLightBoostSupported, "manualExposure": device.isExposureModeSupported(.custom),
                "minEV": caps.minEV, "maxEV": caps.maxEV
            ]
            info["switchZoom"] = switches[device.uniqueID]
            if !device.isVirtualDevice {
                let field = usable.map(\.videoFieldOfView).filter { $0.isFinite && $0 > 0 && $0 < 180 }.max()
                if let field {
                    info["horizontalFovDegrees"] = field
                    info["equivalentFocalLengthMm"] = 18 / tan(Double(field) * .pi / 360)
                    info["focalLengthEstimated"] = true
                }
                #if compiler(>=6.2)
                if #available(iOS 26, *) {
                    let mm = device.nominalFocalLengthIn35mmFilm
                    if mm.isFinite && mm > 0 {
                        info["equivalentFocalLengthMm"] = mm
                        info["focalLengthEstimated"] = false
                    }
                }
                #endif
            }
            info["minISO"] = usable.map(\.minISO).filter { $0.isFinite && $0 > 0 }.min()
            info["maxISO"] = usable.map(\.maxISO).filter { $0.isFinite && $0 > 0 }.max()
            func nanos(_ t: CMTime) -> Int64? {
                guard t.isNumeric && t.seconds > 0 else { return nil }
                return CMTimeConvertScale(t, timescale: 1_000_000_000, method: .default).value
            }
            info["minExposureNs"] = usable.compactMap { nanos($0.minExposureDuration) }.min()
            info["maxExposureNs"] = usable.compactMap { nanos($0.maxExposureDuration) }.max()
            return Entry(info: info, formats: formats)
        }
        let wide = discovered.first { $0.info["kind"] as? String == "wide" }
        let reference = (wide?.info["equivalentFocalLengthMm"] as? NSNumber)?.doubleValue
        entries = discovered.map { entry in
            guard let reference, reference > 0, entry.info["position"] as? String == "back",
                  let mm = entry.info["equivalentFocalLengthMm"] as? NSNumber else { return entry }
            var info = entry.info
            info["opticalZoom"] = mm.doubleValue / reference
            return Entry(info: info, formats: entry.formats)
        }
    }

    // Main thread after discovery. Keep only the most recent configuration.
    func reply(_ state: State) -> CameraReply {
        if let (key, response) = cached, key == state { return response }
        let list = entries.map { entry -> [String: Any] in
            var info = entry.info
            let matches = entry.formats.contains {
                $0.resolution == state.resolution && $0.available(state.codec, hdr: state.hdr).contains(state.fps)
            }
            info["selectable"] = state.ready && ((!state.streaming && !state.hdr) || matches)
            info["formats"] = entry.formats.map { $0.json(state.codec, hdr: state.hdr) }
            return info
        }
        var body: [String: Any] = [
            "cameraID": SyncService.shared.cameraID, "platform": "ios", "model": model,
            "deviceName": UIDevice.current.model, "osVersion": UIDevice.current.systemVersion,
            "appVersion": Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "",
            "lens": state.lens, "ready": state.ready, "streaming": state.streaming && !state.recording, "recording": state.recording,
            "resolution": state.resolution, "fps": state.fps, "codec": state.codec,
            "hdr": state.hdr, "lenses": list
        ]
        body.merge(RecordingRate.fields(state.maxRecordingBitrate)) { _, new in new }
        guard let data = try? JSONSerialization.data(withJSONObject: body) else { return .busy }
        let reply = CameraReply(code: "200 OK", capabilities: CapabilityResponse(data, streaming: state.streaming))
        cached = (state, reply)
        return reply
    }
}
#endif

extension RecordingRate {
    // Read encoder metadata once per format. Never open a second compression session.
    private static let limits = NSCache<NSString, NSNumber>()
    static func maximum(width: Int, height: Int, fps: Int, codec: String) -> Int {
        let key = "\(width)x\(height)-\(codec)" as NSString
        let hardware: Int
        if let cached = limits.object(forKey: key) {
            hardware = cached.intValue
        } else {
            var spec: CFDictionary?
            if #available(iOS 17.4, *) {
                spec = [kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder as String: true] as CFDictionary
            }
            var properties: CFDictionary?
            let status = VTCopySupportedPropertyDictionaryForEncoder(width: Int32(width), height: Int32(height),
                codecType: codec == "h265" ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264, encoderSpecification: spec, encoderIDOut: nil, supportedPropertiesOut: &properties)
            let rate = (properties as? [String: Any])?[kVTCompressionPropertyKey_AverageBitRate as String] as? [String: Any]
            let bps = (rate?[kVTPropertySupportedValueMaximumKey as String] as? NSNumber)?.int64Value ?? 0
            hardware = status != noErr ? 60 : bps > 0 ? max(1, Int(bps / 1_000_000)) : 200
            limits.setObject(NSNumber(value: hardware), forKey: key)
        }
        return ceiling(width: width, height: height, fps: fps, codec: codec, hardware: hardware)
    }
}
