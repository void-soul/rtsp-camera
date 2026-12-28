import Foundation

/// One change per request. A lens change restores its own saved controls asynchronously.
enum CameraCommand: Equatable {
    case snapshot, lens(String), zoom(Double), focus(Double?), whiteBalance(String), rotated180(Bool)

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

struct CameraReply {
    let code: String
    var body = Data("{}".utf8)

    static let busy = CameraReply(code: "409 Conflict")
    static let unsupported = CameraReply(code: "422 Unprocessable Entity")
    static let accepted = CameraReply(code: "202 Accepted")
}

#if os(iOS)
import AVFoundation

extension StreamManager {
    /// Runs on the main queue alongside local UI events, never on the clock or video queue.
    func controlCamera(_ command: CameraCommand) -> CameraReply {
        let camera = cameraManager
        let caps = camera.cameraCaps
        let active = camera.lenses.first { $0.uniqueID == camera.activeLensID }
        let ready = camera.isRunning && active != nil && !isStopping && !camera.changingLens

        func selectable(_ lens: AVCaptureDevice) -> Bool {
            ready && camera.canSelect(lens, streaming: isServerRunning)
        }

        if command == .snapshot {
            let lenses: [[String: Any]] = camera.lenses.map { lens in
                var info: [String: Any] = ["id": lens.uniqueID, "kind": camera.lensKind(lens),
                                           "selectable": selectable(lens)]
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
                "cameraID": SyncService.shared.cameraID, "streaming": isServerRunning,
                "ready": ready, "switching": camera.changingLens, "lenses": lenses,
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
        case .snapshot: return .busy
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
        case .rotated180(let enabled):
            if camera.rotated180 != enabled { camera.setRotated180(enabled) }
        }
        return .accepted
    }
}
#endif
