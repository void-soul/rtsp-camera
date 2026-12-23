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
