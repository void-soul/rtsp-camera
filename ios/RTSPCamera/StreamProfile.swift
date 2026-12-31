/// Sample buffers are independent of the phone's AVCaptureVideoPreviewLayer.
struct CaptureDemand: Equatable {
    let video: Bool
    let microphone: Bool

    init(main: Bool = false, preview: Bool = false, recording: Bool = false,
         audio: Bool = false, priming: Bool = false) {
        video = main || preview || recording || priming
        microphone = audio && (main || recording)
    }

    func needsVideo(viewfinder: Bool, switchingLens: Bool) -> Bool {
        video || viewfinder || switchingLens
    }
}

enum StreamMode: String, CaseIterable {
    case endurance, balanced, sports, manual

    static func saved(_ value: String?, legacyRecommended: Bool) -> Self {
        guard let value else { return legacyRecommended ? .balanced : .manual }
        return Self(rawValue: value) ?? .manual
    }

    /// Motion limits continuous autoexposure without locking ISO.
    func exposure(fps: Int) -> CameraExposure? {
        switch self {
        case .manual: return nil
        case .endurance, .balanced: return .auto
        case .sports: return .motion(fps > 60 ? 1000 : 500)
        }
    }
}

/// Targets in Mbps, calculated after validating the active camera format.
struct StreamProfile {
    let bitrate: Int
    let gop: Int
    let codec = "h265"
    let adaptive = true

    init?(mode: StreamMode, width: Int, height: Int, fps: Int, hdr: Bool) {
        guard fps > 0, width > 0, height > 0 else { return nil }
        let rates: (normal: Int, fast: Int, highSpeed: Int)
        switch width * height {
        case ...(640 * 480):   rates = (1, 2, 4)
        case ...(1280 * 720):  rates = (3, 5, 10)
        case ...(1280 * 960):  rates = (4, 7, 14)
        case ...(1920 * 1080): rates = (6, 10, 20)
        case ...(2560 * 1440): rates = (10, 15, 30)
        case ...(2560 * 1920): rates = (12, 20, 40)
        default:               rates = (15, 25, 50)
        }
        let base = fps <= 30 ? rates.normal : (fps <= 60 ? rates.fast : rates.highSpeed)
        let target: Int
        switch mode {
        case .manual:
            return nil
        case .endurance:
            target = max(1, (base * 4 + 2) / 5)
            gop = min(fps, 60)
        case .balanced:
            target = base
            gop = min(fps, 30)
        case .sports:
            target = (base * 8 + 2) / 5
            gop = 5
        }
        // Reserve extra room for HLG while respecting the selectable rate range.
        let ceiling = mode == .sports && fps <= 60 ? 45 : 60
        bitrate = min(ceiling, hdr ? (target * 6 + 4) / 5 : target)
    }
}

/// Product limits, in Mbps. The encoder may impose a smaller limit.
enum RecordingRate {
    static let choices = [1, 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60, 80, 100, 120, 150, 200]

    static func options(_ maximum: Int, current: Int = 0, presets: [[Int]] = []) -> [Int] {
        var common = Set(presets.first ?? choices)
        for values in presets.dropFirst() { common.formIntersection(values) }
        // Older peers may only supply a ceiling. Non-preset integers are valid too.
        common.insert(maximum)
        common.insert(current)
        return common.filter { $0 > 0 && $0 <= maximum }.sorted()
    }

    static func fields(_ maximum: Int) -> [String: Any] {
        let rtsp = min(60, maximum)
        return ["maxBitrate": rtsp, "bitrateOptions": options(rtsp),
                "maxRecordingBitrate": maximum, "recordingBitrateOptions": options(maximum)]
    }

    static func ceiling(width: Int, height: Int, fps: Int, codec: String, hardware: Int) -> Int {
        let format: Int
        switch width * height {
        case ...1_300_000: format = 60
        case ...2_100_000: format = fps <= 30 ? 100 : 120
        case ...5_000_000: format = 150
        default: format = codec == "h265" ? 200 : 150
        }
        return min(format, hardware)
    }
}
