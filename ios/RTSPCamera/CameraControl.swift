import Foundation

/// One change per request. A lens change restores its own saved controls asynchronously.
enum CameraCommand: Equatable {
    case recording(Bool?), segment(MovieSegment), startTake(String), stopTake(String), preflight
    case director(Data?), viewfinder(Bool)
    case stream(StreamUpdate?)
    case orientation(CaptureOrientation)
    case capabilities, snapshot, lens(String), zoom(Double), focus(Double?), whiteBalance(String), rotated180(Bool)

    // RTSP may keep the clock service alive in the background. Only
    // read-only public status endpoints remain available in that case.
    var requiresForeground: Bool {
        switch self {
        case .snapshot, .capabilities, .stream(nil), .recording(nil): return false
        default: return true
        }
    }

    static func recordingAccess(foreground: Bool, storage: MovieStorage?) -> [String: Any] {
        // Older consoles treat consolePaired as a capability flag.
        var result: [String: Any] = ["consolePaired": foreground, "controlAccess": "lan"]
        if let storage { result["folderAvailable"] = storage.available }
        if foreground, let space = storage?.space {
            result["freeBytes"] = space.free
            result["totalBytes"] = space.total
        }
        return result
    }

    static func parseRecording(_ data: Data) -> CameraCommand? {
        guard let text = String(data: data, encoding: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        if let raw = json["matchName"] as? String {
            // A valid component contains no colons. Count separators to reject repeated keys.
            guard json.count == 2, text.unicodeScalars.filter({ $0 == ":" }).count == 2,
                  let value = json["recording"] as? NSNumber, CFGetTypeID(value) == CFBooleanGetTypeID(),
                  value.boolValue, let name = RecordingNames.parse(raw) else { return nil }
            return .startTake(name)
        }
        if let id = json["takeID"] as? String {
            guard json.count == 2, text.filter({ $0 == "," }).count == 1,
                  id.range(of: #"\A[A-Za-z0-9_-]{1,40}\z"#, options: .regularExpression) != nil,
                  let value = json["recording"] as? NSNumber, CFGetTypeID(value) == CFBooleanGetTypeID(),
                  !value.boolValue else { return nil }
            return .stopTake(id)
        }
        guard singleField.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) != nil else { return nil }
        if let value = json["recording"] as? NSNumber, CFGetTypeID(value) == CFBooleanGetTypeID() {
            return .recording(value.boolValue)
        }
        if let value = json["segment"] as? String, let mode = MovieSegment(rawValue: value) {
            return .segment(mode)
        }
        return nil
    }

    // JSONSerialization collapses duplicate keys. Require a single scalar before decoding.
    private static let singleField = try! NSRegularExpression(pattern: #"\A\s*\{\s*"[A-Za-z0-9]+"\s*:\s*(?:"(?:[^"\\\x00-\x1f]|\\.)*"|true|false|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[Ee][+-]?[0-9]+)?)\s*\}\s*\z"#)

    func inRange(minZoom: Double, maxZoom: Double) -> Bool {
        switch self {
        case .zoom(let ratio): return ratio >= minZoom && ratio <= maxZoom
        case .focus(let position?): return (0...1).contains(position)
        default: return true
        }
    }

    static func parse(_ data: Data) -> CameraCommand? {
        guard let text = String(data: data, encoding: .utf8),
              singleField.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)) != nil,
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              json.count == 1, let (key, value) = json.first else { return nil }
        if let text = value as? String, !text.isEmpty {
            switch key {
            case "orientation": return CaptureOrientation(rawValue: text).map(CameraCommand.orientation)
            case "lens": return .lens(text)
            case "whiteBalance": return .whiteBalance(text)
            case "focus" where text == "auto": return .focus(nil)
            default: return nil
            }
        }
        guard let number = value as? NSNumber, number.doubleValue.isFinite else { return nil }
        if CFGetTypeID(number) == CFBooleanGetTypeID() {
            return key == "rotated180" ? .rotated180(number.boolValue) : nil
        }
        switch key {
        case "zoom": return .zoom(number.doubleValue)
        case "focus": return .focus(number.doubleValue)
        default: return nil
        }
    }
}

/// One immutable representation per snapshot. Only the serial HTTP queue accesses the packets and rate limit.
final class CapabilityResponse {
    let tag = "\"\(UUID().uuidString)\""
    private let json: Data
    private var headers: String { "ETag: \(tag)\r\nCache-Control: private, no-cache\r\nConnection: close\r\n\r\n" }
    private lazy var full = Data("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: \(json.count)\r\n\(headers)".utf8) + json
    private lazy var unchanged = Data("HTTP/1.1 304 Not Modified\r\n\(headers)".utf8)

    private static let limited = Data(("HTTP/1.1 429 Too Many Requests\r\nRetry-After: 1\r\nCache-Control: no-store\r\n" +
        "Connection: close\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}").utf8)
    private let streaming: Bool
    private var next: UInt64 = 0

    init(_ json: Data, streaming: Bool) {
        self.json = json
        self.streaming = streaming
    }

    func packet(_ lines: [String], now: UInt64 = DispatchTime.now().uptimeNanoseconds) -> Data {
        for line in lines where line.lowercased().hasPrefix("if-none-match:") {
            for item in line.dropFirst("if-none-match:".count).split(separator: ",") {
                let value = item.trimmingCharacters(in: .whitespaces)
                if value == "*" || value == tag || value == "W/" + tag { return unchanged }
            }
        }
        // Allow a burst of three full downloads, then ten per second during streaming.
        if streaming {
            let start = max(next, now)
            guard start - now <= 200_000_000 else { return Self.limited }
            next = start + 100_000_000
        }
        return full
    }
}

struct CameraReply {
    let code: String
    var body = Data("{}".utf8)
    var capabilities: CapabilityResponse? = nil

    static let busy = CameraReply(code: "409 Conflict")
    static let unsupported = CameraReply(code: "422 Unprocessable Entity")
    static let accepted = CameraReply(code: "202 Accepted")
}

/// A nil update reads the stream. A lifecycle change must be sent separately.
struct StreamUpdate: Equatable {
    var streaming: Bool?
    var previewEnabled: Bool?
    var mode: StreamMode?
    var resolution: String?
    var fps: Int?
    var bitrate: Int?
    var recordingBitrate: Int?
    var gop: Int?
    var adaptiveBitrate: Bool?
    var manual: Bool { bitrate != nil || gop != nil || adaptiveBitrate != nil }

    var valid: Bool {
        (fps ?? 1) > 0 && (1...60).contains(bitrate ?? 1) && (1...120).contains(gop ?? 1) &&
            (1...200).contains(recordingBitrate ?? 1)
    }

    // Accept only flat, typed scalar fields, including no duplicate keys.
    static func parse(_ data: Data) -> Self? {
        let ws = CharacterSet(charactersIn: " \t\r\n")
        guard let text = String(data: data, encoding: .utf8)?.trimmingCharacters(in: ws),
              text.first == "{", text.last == "}" else { return nil }
        var update = Self()
        var seen = Set<String>()
        for entry in text.dropFirst().dropLast().split(separator: ",", omittingEmptySubsequences: false) {
            let pair = entry.split(separator: ":", omittingEmptySubsequences: false).map { $0.trimmingCharacters(in: ws) }
            guard pair.count == 2, seen.insert(pair[0]).inserted else { return nil }
            let value = pair[1]
            switch pair[0] {
            case #""streaming""#, #""adaptiveBitrate""#, #""previewEnabled""#:
                guard let flag = Bool(value) else { return nil }
                if pair[0] == #""streaming""# { update.streaming = flag }
                else if pair[0] == #""previewEnabled""# { update.previewEnabled = flag }
                else { update.adaptiveBitrate = flag }
            case #""mode""#:
                guard value.first == "\"", value.last == "\"",
                      let mode = StreamMode(rawValue: String(value.dropFirst().dropLast())) else { return nil }
                update.mode = mode
            case #""resolution""#:
                guard value.range(of: #"\A"[0-9]+x[0-9]+"\z"#, options: .regularExpression) != nil else { return nil }
                update.resolution = String(value.dropFirst().dropLast())
            case #""fps""#, #""bitrate""#, #""recordingBitrate""#, #""gop""#:
                guard value.range(of: #"\A-?(0|[1-9][0-9]*)\z"#, options: .regularExpression) != nil,
                      let number = Int32(value) else { return nil }
                if pair[0] == #""fps""# { update.fps = Int(number) }
                else if pair[0] == #""bitrate""# { update.bitrate = Int(number) }
                else if pair[0] == #""recordingBitrate""# { update.recordingBitrate = Int(number) }
                else { update.gop = Int(number) }
            default: return nil
            }
        }
        let exclusive = update.streaming != nil || update.previewEnabled != nil || update.mode != nil
        guard !seen.isEmpty, !exclusive || seen.count == 1 else { return nil }
        return update
    }
}

struct CapabilityRates {
    let resolution: String
    let capture, avc, hevc, hlg: [Int]
    private let limits: [String: [String: Int]]

    init(resolution: String, capture: [Int], avc: [Int], hevc: [Int], hlg: [Int],
         limit: (Int, String, Bool) -> Int) {
        self.resolution = resolution
        self.capture = capture
        self.avc = avc
        self.hevc = hevc
        self.hlg = hlg
        func rates(_ fps: [Int], _ codec: String, hdr: Bool = false) -> [String: Int] {
            var result: [String: Int] = [:]
            for rate in fps { result[String(rate)] = limit(rate, codec, hdr) }
            return result
        }
        limits = ["h264": rates(avc, "h264"), "h265": rates(hevc, "h265"),
                  "hlg10": rates(hlg, "h265", hdr: true)]
    }

    func available(_ codec: String, hdr: Bool) -> [Int] {
        if hdr { return codec == "h265" ? hlg : [] }
        return codec == "h265" ? hevc : avc
    }

    func json(_ codec: String, hdr: Bool) -> [String: Any] {
        let fps = capture.filter { avc.contains($0) || hevc.contains($0) || hlg.contains($0) }
        return ["resolution": resolution, "fps": fps, "captureFps": capture,
                "recordingBitrateLimits": limits,
                "h264Fps": avc, "h265Fps": hevc, "hlg10Fps": hlg, "availableFps": available(codec, hdr: hdr)]
    }
}

#if os(iOS)
import AVFoundation
import UIKit

extension StreamManager {
    var captureFormatReady: Bool {
        guard let lens = cameraManager.lenses.first(where: { $0.uniqueID == cameraManager.activeLensID }) else { return false }
        return cameraManager.supportsStream(lens)
    }

    func preflight() -> [String: Any] {
        let settings = SettingsManager.shared
        let device = UIDevice.current
        device.isBatteryMonitoringEnabled = true
        let battery = Int((device.batteryLevel * 100).rounded())
        let clock = SyncService.shared.status
        let heat = ProcessInfo.processInfo.thermalState
        var errors = [String](), warnings = [String]()
        if UIApplication.shared.applicationState != .active || !cameraManager.isRunning ||
            AVCaptureDevice.authorizationStatus(for: .video) != .authorized { errors.append("camera") }
        if isServerRunning || isStopping || cameraManager.changingLens { errors.append("busy") }
        if !captureFormatReady { errors.append("format") }
        if settings.audioEnabled && AVCaptureDevice.authorizationStatus(for: .audio) != .authorized {
            errors.append("microphone")
        }
        if recordToDisk && !movieFolderReady { errors.append("storage") }
        if !recordToDisk && !settings.bindIP.isEmpty && !Utils.addresses().contains(where: { $0.ip == settings.bindIP }) {
            errors.append("network")
        }
        if heat == .critical { errors.append("overheat") }
        else if heat == .serious { warnings.append("hot") }
        if (0...15).contains(battery) { warnings.append("lowBattery") }
        if recordToDisk {
            if movieSpace == nil { warnings.append("storageUnknown") }
            if let free = movieSpace?.free, (1...2_000_000_000).contains(free) { warnings.append("lowStorage") }
        }
        if !["manual", "locked", "fair"].contains(clock.state) { warnings.append("clock") }
        let streams = streamDiagnostics()
        for key in ["main", "preview"] {
            if let track = streams[key] as? [String: Any], track["playing"] as? Bool == true {
                warnings.append(key + "Busy")
            }
        }
        var status: [String: Any] = [
            "cameraID": SyncService.shared.cameraID, "output": recordToDisk ? "file" : "rtsp",
            "ready": errors.isEmpty, "errors": errors, "warnings": warnings, "battery": battery,
            "charging": device.batteryState == .charging || device.batteryState == .full,
            "heat": heat.rawValue, "clockState": clock.state
        ]
        if let estimate = clock.estimateMS, estimate.isFinite { status["estimateMS"] = estimate }
        if let space = movieSpace {
            status["freeBytes"] = space.free
            let rate = (writeMbps ?? 0) > 0 ? (writeMbps ?? 0) : Double(settings.recordingBitrate)
            status["remainingSeconds"] = Int64(Double(space.free) / 125_000 / max(0.1, rate))
        }
        if let writeMbps { status["writeMbps"] = writeMbps }
        if let audioPeakDb { status["audioPeakDb"] = audioPeakDb }
        return status
    }

    private func controlRecording(_ enabled: Bool?, foreground: Bool, match: String? = nil) -> CameraReply {
        let folder = MovieFolder.current
        let ready = foreground && movieFolderReady && captureFormatReady && ProcessInfo.processInfo.thermalState != .critical &&
            !isServerRunning && !isStopping && !cameraManager.changingLens && cameraManager.isRunning &&
            (!SettingsManager.shared.audioEnabled || AVCaptureDevice.authorizationStatus(for: .audio) == .authorized)
        guard let enabled else {
            var status: [String: Any] = [
                "cameraID": SyncService.shared.cameraID, "ready": ready, "recording": recording && !movieName.isEmpty,
                "cameraName": RecordingNames.cameraName, "matchName": matchName ?? "",
                "starting": recording && movieName.isEmpty, "stopping": finishingMovie,
                "destination": folder.bookmark == nil ? "phone" : "folder", "folder": folder.name,
                "takeID": takeStats.takeID, "segment": MovieSegment.current.rawValue, "part": moviePart,
                "file": movieName, "seconds": movieSeconds, "error": movieError,
                "savedBytes": movieBytes, "durationMs": Int((movieDuration * 1000).rounded())
            ]
            if let writeMbps { status["writeMbps"] = writeMbps }
            if let audioPeakDb { status["audioPeakDb"] = audioPeakDb }
            // Keep the last take's receipt separate from current drive availability.
            status.merge(CameraCommand.recordingAccess(foreground: foreground, storage: movieStorage)) { _, new in new }
            guard let body = try? JSONSerialization.data(withJSONObject: status) else { return .busy }
            return CameraReply(code: "200 OK", body: body)
        }
        let ok = CameraReply(code: "200 OK")
        if !enabled {
            if finishingMovie { return .accepted }
            if !recording { return ok }
            stopServer()
            return .accepted
        }
        if recording, let match, match != matchName { return .busy }
        if recording { return movieName.isEmpty ? .accepted : ok }
        guard ready else { return .busy }
        UserDefaults.standard.set(true, forKey: "recordToDisk")
        startServer(local: true, match: match)
        return recording ? .accepted : .busy
    }

    private func controlStream(_ patch: StreamUpdate?) -> CameraReply {
        let s = SettingsManager.shared
        let capture = cameraManager
        let active = capture.lenses.first { $0.uniqueID == capture.activeLensID }
        let starting = isServerRunning && (recording ? movieName.isEmpty : !listening)
        let ready = UIApplication.shared.applicationState == .active && !starting && !isStopping &&
            capture.isRunning && !capture.changingLens && active != nil &&
            AVCaptureDevice.authorizationStatus(for: .video) == .authorized
        guard let patch else {
            var formats = [[String: Any]]()
            if let active {
                for size in capture.cameraCaps.resolvedResolutions {
                    let rates = capture.streamRates(active, size)
                    if !rates.isEmpty { formats.append(["resolution": size.resolutionKey, "fps": rates]) }
                }
            }
            let output = capture.outputSize
            var status: [String: Any] = [
                "cameraID": SyncService.shared.cameraID, "ready": ready, "streaming": listening,
                "orientation": capture.framing.mode.rawValue, "effectiveOrientation": capture.framing.direction.orientation.rawValue,
                "outputWidth": output.width, "outputHeight": output.height,
                "recording": recording && !starting, "output": recordToDisk ? "file" : "rtsp",
                "starting": starting, "stopping": isStopping, "resolution": s.resolution, "fps": s.fps,
                "recordingBitrate": s.recordingBitrate,
                "bitrate": s.bitrate, "gop": s.gop, "adaptiveBitrate": s.adaptiveBitrate,
                "mode": s.streamMode.rawValue, "modeWritable": true, "formats": formats
            ]
            status.merge(streamDiagnostics()) { _, new in new }
            status.merge(RecordingRate.fields(s.maxRecordingBitrate)) { _, new in new }
            guard let body = try? JSONSerialization.data(withJSONObject: status) else { return .busy }
            return CameraReply(code: "200 OK", body: body)
        }

        if recording { return .busy }
        let ok = CameraReply(code: "200 OK")
        if let enabled = patch.previewEnabled {
            guard !isServerRunning, !isStopping else { return .busy }
            if enabled {
                guard #available(iOS 17.4, *), RTSPMount.distinct(s.rtspPath, s.previewPath) else { return .unsupported }
            }
            s.remotePreviewEnabled = enabled
            remoteSettingsRevision &+= 1
            return ok
        }
        if patch.streaming == false {
            if isStopping { return .accepted }
            guard isServerRunning else { return ok }
            stopServer()
            return .accepted
        }
        if patch.streaming == true && isServerRunning { return starting ? .accepted : ok }
        guard ready, let active else { return .busy }
        if patch.streaming == true {
            guard !s.audioEnabled || AVCaptureDevice.authorizationStatus(for: .audio) == .authorized else { return .busy }
            UserDefaults.standard.set(false, forKey: "recordToDisk")
            startServer()
            return isServerRunning ? .accepted : .busy
        }

        if let mode = patch.mode {
            guard !isServerRunning else { return .busy }
            guard mode != s.streamMode else { return ok }
            if mode == .manual {
                let saved = LensSettings(capture.activeLensID)
                let target = s.streamMode.exposure(fps: s.fps) ?? capture.exposure
                saved.stabilization = capture.isOISEnabled
                s.streamMode = .manual
                if target == .sports {
                    // Freeze the current metered gain when leaving sports.
                    capture.setExposure(.fixed(500), iso: active.iso)
                } else {
                    saved.exposure = .init(mode: capture.exposureLimits.allows(target) ? target : capture.exposure)
                }
            } else {
                guard selectRecommendedMode(mode) else { return .unsupported }
            }
            remoteSettingsRevision &+= 1
            return .accepted
        }

        let key = patch.resolution ?? s.resolution
        let fps = patch.fps ?? s.fps
        if isServerRunning && (key != s.resolution || patch.recordingBitrate != nil) { return .busy }
        guard patch.valid, let size = capture.cameraCaps.resolvedResolutions.first(where: { $0.resolutionKey == key }),
              capture.streamRates(active, size).contains(fps) else { return .unsupported }

        let formatChanged = key != s.resolution || fps != s.fps
        if patch.recordingBitrate != nil || patch.bitrate != nil {
            let codec = formatChanged && !patch.manual && s.streamMode != .manual ? "h265" : s.videoCodec
            let limit = RecordingRate.maximum(width: size.width, height: size.height, fps: fps, codec: codec)
            guard (patch.recordingBitrate ?? 0) <= limit, (patch.bitrate ?? 0) <= min(60, limit)
                else { return .unsupported }
            if let rate = patch.recordingBitrate { s.recordingBitrate = rate }
        }
        let resetRate = (patch.bitrate ?? s.bitrate) != s.bitrate ||
            (patch.adaptiveBitrate ?? s.adaptiveBitrate) != s.adaptiveBitrate
        // An explicit target can equal the current cap but differ from the saved preference.
        if let bitrate = patch.bitrate { s.bitrate = bitrate }
        let leaveProfile = patch.manual && s.streamMode != .manual
        guard formatChanged || resetRate || leaveProfile || (patch.gop ?? s.gop) != s.gop else {
            if patch.recordingBitrate != nil { remoteSettingsRevision &+= 1 }
            return ok
        }
        if leaveProfile { s.streamMode = .manual }
        s.resolution = key
        s.fps = fps
        if let gop = patch.gop { s.gop = gop }
        if let adaptive = patch.adaptiveBitrate { s.adaptiveBitrate = adaptive }
        if formatChanged {
            capture.beginRemoteFormatChange()
            applyCaptureSettings(resetNetwork: resetRate)
        } else {
            if leaveProfile { capture.restoreManualSettings(exposure: true) }
            applyEncoderSettings(resetNetwork: resetRate)
        }
        remoteSettingsRevision &+= 1
        return .accepted
    }
}


extension StreamManager {
    /// Runs on the main queue alongside local UI events, never on the clock or video queue.
    func controlCamera(_ command: CameraCommand) -> CameraReply {
        guard UserDefaults.standard.string(forKey: "cameraRole") == "camera" else { return .busy }
        let foreground = UIApplication.shared.applicationState == .active
        guard foreground || !command.requiresForeground else { return .busy }
        if case .preflight = command {
            guard let data = try? JSONSerialization.data(withJSONObject: preflight()) else { return .busy }
            return CameraReply(code: "200 OK", body: data)
        }
        if case .startTake(let match) = command {
            return controlRecording(true, foreground: foreground, match: match)
        }
        if case .stopTake(let id) = command {
            guard id == takeStats.takeID else { return .busy }
            return controlRecording(false, foreground: foreground)
        }
        if case .director(let body) = command { return director(body) }
        if case .viewfinder(let small) = command {
            return CameraReply(code: "200 OK", body: finder.read(small: small))
        }
        if case .segment(let mode) = command {
            guard !isServerRunning && !isStopping && !finishingMovie else { return .busy }
            UserDefaults.standard.set(mode.rawValue, forKey: "movieSegment")
            return CameraReply(code: "200 OK")
        }
        if case .recording(let enabled) = command { return controlRecording(enabled, foreground: foreground) }
        if case .stream(let update) = command { return controlStream(update) }
        let camera = cameraManager
        let caps = camera.cameraCaps
        let active = camera.lenses.first { $0.uniqueID == camera.activeLensID }
        let ready = camera.isRunning && active != nil && !isStopping && !camera.changingLens

        func selectable(_ lens: AVCaptureDevice) -> Bool {
            ready && camera.canSelect(lens, streaming: isServerRunning)
        }

        if command == .capabilities {
            guard let catalog = camera.catalog, !camera.lenses.isEmpty else { return .busy }
            let settings = SettingsManager.shared
            return catalog.reply(.init(lens: camera.activeLensID, ready: ready, streaming: isServerRunning, recording: recording,
                resolution: settings.resolution, fps: settings.fps, codec: settings.videoCodec, hdr: camera.hdr,
                maxRecordingBitrate: settings.maxRecordingBitrate))
        }
        if command == .snapshot {
            let lenses: [[String: Any]] = camera.lenses.map { lens in
                let kind = CameraManager.kind(of: lens)
                let names = CapabilityCatalog.names(for: kind)
                var info: [String: Any] = ["id": lens.uniqueID, "kind": kind,
                                           "name": names.zh, "nameEn": names.en, "selectable": selectable(lens)]
                // On an automatic lens, a zoom request keeps the capture input open.
                if ready, let active, active.isVirtualDevice,
                   let index = active.constituentDevices.firstIndex(of: lens) {
                    let factors = active.virtualDeviceSwitchOverVideoZoomFactors
                    if index == 0 {
                        info["switchZoom"] = caps.minZoom
                    } else if index <= factors.count {
                        let ratio = CGFloat(factors[index - 1].doubleValue) * caps.zoomScale
                        if ratio >= caps.minZoom && ratio <= caps.maxZoom { info["switchZoom"] = ratio }
                    }
                }
                return info
            }
            var state: [String: Any] = [
                "cameraID": SyncService.shared.cameraID, "streaming": isServerRunning && !recording,
                "cameraName": RecordingNames.cameraName,
                "ready": ready, "switching": camera.changingLens, "lenses": lenses,
                "orientation": camera.framing.mode.rawValue, "effectiveOrientation": camera.framing.direction.orientation.rawValue,
                "lens": camera.activeLensID, "rotated180": camera.rotated180
            ]
            if ready, let active {
                state["physicalLens"] = active.isVirtualDevice ? active.activePrimaryConstituent?.uniqueID : active.uniqueID
                state["zoom"] = camera.zoomFactor
                state["minZoom"] = caps.minZoom
                state["maxZoom"] = caps.maxZoom
                state["manualFocusSupported"] = caps.manualFocus
                state["autoFocusSupported"] = active.isFocusModeSupported(.continuousAutoFocus)
                if caps.manualFocus && camera.focusMode == .locked {
                    state["focus"] = camera.lensPosition
                } else if active.isFocusModeSupported(.continuousAutoFocus) {
                    state["focus"] = "auto"
                }
                state["whiteBalance"] = camera.currentWBMode
                state["whiteBalances"] = caps.supportedWbPresets.sorted()
            }
            guard let body = try? JSONSerialization.data(withJSONObject: state) else { return .busy }
            return CameraReply(code: "200 OK", body: body)
        }

        guard ready, let active else { return .busy }
        guard command.inRange(minZoom: Double(caps.minZoom), maxZoom: Double(caps.maxZoom)) else {
            return .unsupported
        }
        switch command {
        case .capabilities, .snapshot, .stream, .recording, .startTake, .stopTake, .preflight, .segment, .director, .viewfinder: return .busy
        case .lens(let id):
            guard let lens = camera.lenses.first(where: { $0.uniqueID == id }), selectable(lens) else {
                return .unsupported
            }
            camera.selectLens(lens, streaming: isServerRunning)
        case .zoom(let ratio):
            camera.setZoom(CGFloat(ratio))
        case .focus(let position):
            if let position {
                guard caps.manualFocus else { return .unsupported }
                camera.setLensPosition(Float(position))
            } else {
                guard active.isFocusModeSupported(.continuousAutoFocus) else { return .unsupported }
                camera.setFocusMode(.continuousAutoFocus)
            }
        case .whiteBalance(let preset):
            guard caps.supportedWbPresets.contains(preset) else { return .unsupported }
            camera.applyWhiteBalancePreset(preset)
        case .orientation(let mode):
            guard !isServerRunning, !camera.framing.locked else { return .busy }
            camera.setOrientation(mode)
        case .rotated180(let enabled):
            if camera.rotated180 != enabled { camera.setRotated180(enabled) }
        }
        return .accepted
    }
}
#endif
