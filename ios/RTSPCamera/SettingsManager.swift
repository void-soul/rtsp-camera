import Foundation

class SettingsManager {
    static let shared = SettingsManager()
    
    let defaults = UserDefaults.standard
    
    private init() {
        if defaults.object(forKey: "recordingBitrate") == nil {
            defaults.set(bitrate, forKey: "recordingBitrate")
        }
    }

    var maxRecordingBitrate: Int {
        RecordingRate.maximum(width: getWidth(), height: getHeight(), fps: fps, codec: videoCodec)
    }

    var recordingBitrate: Int {
        get { min(maxRecordingBitrate, max(1, defaults.integer(forKey: "recordingBitrate"))) }
        set { defaults.set(newValue, forKey: "recordingBitrate") }
    }
    
    var resolution: String {
        get { defaults.string(forKey: "resolution") ?? "1280x720" }
        set { defaults.set(newValue, forKey: "resolution") }
    }
    
    var fps: Int {
        get { defaults.integer(forKey: "fps") == 0 ? 30 : defaults.integer(forKey: "fps") }
        set { defaults.set(newValue, forKey: "fps") }
    }
    
    var streamMode: StreamMode {
        get {
            StreamMode.saved(defaults.string(forKey: "streamMode"),
                             legacyRecommended: defaults.bool(forKey: "recommended"))
        }
        set {
            defaults.set(newValue.rawValue, forKey: "streamMode")
            defaults.set(newValue != .manual, forKey: "recommended")
        }
    }

    func profile(for mode: StreamMode, hdr: Bool) -> StreamProfile? {
        StreamProfile(mode: mode, width: getWidth(), height: getHeight(), fps: fps, hdr: hdr)
    }

    @discardableResult
    func applyRecommendation(hdr: Bool) -> Bool {
        guard let profile = profile(for: streamMode, hdr: hdr) else { return false }
        let reset = bitrate != profile.bitrate || adaptiveBitrate != profile.adaptive
        if bitrate != profile.bitrate { bitrate = profile.bitrate }
        if gop != profile.gop { gop = profile.gop }
        if videoCodec != profile.codec { videoCodec = profile.codec }
        if adaptiveBitrate != profile.adaptive { adaptiveBitrate = profile.adaptive }
        return reset
    }

    var bitrate: Int {
        get { defaults.integer(forKey: "bitrate") == 0 ? 30 : defaults.integer(forKey: "bitrate") }
        set { defaults.set(newValue, forKey: "bitrate") } // in Mbps
    }
    
    var gop: Int {
        get { defaults.integer(forKey: "gop") == 0 ? 30 : defaults.integer(forKey: "gop") }
        set { defaults.set(newValue, forKey: "gop") }
    }
    
    var bindIP: String {
        get { defaults.string(forKey: "bindIP") ?? "" }
        set { defaults.set(newValue, forKey: "bindIP") }
    }

    var adaptiveBitrate: Bool {
        get { defaults.object(forKey: "adaptiveBitrate") as? Bool ?? true }
        set { defaults.set(newValue, forKey: "adaptiveBitrate") }
    }

    var rtspPort: Int {
        get { defaults.integer(forKey: "rtspPort") == 0 ? 9527 : defaults.integer(forKey: "rtspPort") }
        set { defaults.set(newValue, forKey: "rtspPort") }
    }
    
    var rtspPath: String {
        get { defaults.string(forKey: "rtspPath") ?? "/live" }
        set { defaults.set(newValue, forKey: "rtspPath") }
    }
    
    var videoCodec: String {
        get { defaults.string(forKey: "videoCodec") ?? "h264" }
        set { defaults.set(newValue, forKey: "videoCodec") }
    }
    
    var audioEnabled: Bool {
        get { defaults.object(forKey: "audioEnabled") as? Bool ?? true }
        set { defaults.set(newValue, forKey: "audioEnabled") }
    }
    
    var previewEnabled: Bool {
        get { defaults.object(forKey: "previewEnabled") as? Bool ?? true }
        set { defaults.set(newValue, forKey: "previewEnabled") }
    }

    var previewPath: String {
        get { defaults.string(forKey: "previewPath") ?? (rtspPath == "/preview" ? "/live" : "/preview") }
        set { defaults.set(newValue, forKey: "previewPath") }
    }

    var remotePreviewEnabled: Bool {
        get { defaults.object(forKey: "remotePreviewEnabled") as? Bool ?? true }
        set { defaults.set(newValue, forKey: "remotePreviewEnabled") }
    }
    
    var perfMonitorEnabled: Bool {
        get { defaults.bool(forKey: "perfMonitorEnabled") }
        set { defaults.set(newValue, forKey: "perfMonitorEnabled") }
    }

    // MARK: - Resolution Helpers

    /// Device-validated resolution entries with aspect-ratio labels (matching Android).
    /// Updated by CameraManager when the capture device changes.
    func supportedResolutions(caps: CameraCapabilities) -> [ResolutionEntry] {
        caps.resolvedResolutions
    }

    /// Build the display labels for the RES dropdown (e.g. "4K 16:9 (3840x2160)").
    func resolutionDisplayLabel(for entry: ResolutionEntry) -> String {
        "\(entry.label) (\(entry.width)x\(entry.height))"
    }
    
    func getWidth() -> Int {
        let parts = resolution.split(separator: "x")
        if parts.count == 2, let width = Int(parts[0]) {
            return width
        }
        return 1280
    }
    
    func getHeight() -> Int {
        let parts = resolution.split(separator: "x")
        if parts.count == 2, let height = Int(parts[1]) {
            return height
        }
        return 720
    }
}

// MARK: - SettingsManager language support
extension SettingsManager {
    /// Stored language preference: "auto", "zh", or "en".
    var language: String {
        get { defaults.string(forKey: "language") ?? "auto" }
        set { defaults.set(newValue, forKey: "language") }
    }

    /// Resolve the stored preference to a concrete language code ("zh"/"en").
    var resolvedLanguage: String {
        return AppLanguage(rawValue: language)?.resolved ?? "en"
    }
}
