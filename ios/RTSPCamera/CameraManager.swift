import Foundation
import AVFoundation
import UIKit

class CameraManager: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate, AVCaptureAudioDataOutputSampleBufferDelegate {
    @Published var isRunning = false
    @Published var activeCameraPosition: AVCaptureDevice.Position = .back
    @Published var zoomFactor: CGFloat = 1.0
    @Published var exposureBias: Float = 0.0
    @Published var isTorchOn = false
    @Published var focusMode: AVCaptureDevice.FocusMode = .continuousAutoFocus
    @Published var lensPosition: Float = 0.0 // For manual focus slider (0.0 to 1.0)
    @Published var whiteBalanceMode: AVCaptureDevice.WhiteBalanceMode = .continuousAutoWhiteBalance
    @Published var currentWBMode: String = "AUTO"
    @Published var currentFilter: String = "None"
    @Published var isOISEnabled = true
    @Published var isEISEnabled = true

    // MARK: Diagnostics (shown on screen when the camera is not running)

    /// Short user-facing reason the camera is not running, or nil when everything is fine.
    @Published var cameraError: String?
    /// True when the error is a permission problem (the UI then offers "Open Settings").
    @Published var cameraErrorIsPermission = false
    /// Recent camera log lines, newest last.
    @Published var diagnostics: [String] = []

    let captureSession = AVCaptureSession()
    private let videoOutput = AVCaptureVideoDataOutput()

    /// Device capabilities — refreshed each time configureSession selects a device.
    /// Published so SwiftUI re-reads it on the main thread after a device change.
    @Published private(set) var cameraCaps = CameraCapabilities(device: AVCaptureDevice.default(for: .video))
    private let audioOutput = AVCaptureAudioDataOutput()

    private var videoDeviceInput: AVCaptureDeviceInput?
    private var audioDeviceInput: AVCaptureDeviceInput?

    private let sessionQueue = DispatchQueue(label: "com.gld.rtsp_camera.sessionQueue")
    private let videoDataQueue = DispatchQueue(label: "com.gld.rtsp_camera.videoDataQueue", qos: .userInteractive)
    private let audioDataQueue = DispatchQueue(label: "com.gld.rtsp_camera.audioDataQueue", qos: .userInteractive)

    /// Read only on sessionQueue.
    private var position: AVCaptureDevice.Position = .back

    var onVideoSampleBuffer: ((CMSampleBuffer) -> Void)?
    var onAudioSampleBuffer: ((CMSampleBuffer) -> Void)?

    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f
    }()

    override init() {
        super.init()
        setupSessionNotifications()
    }

    // MARK: - Logging

    func log(_ message: String) {
        print("[Camera] \(message)")
        let line = "\(Self.timeFormatter.string(from: Date())) \(message)"
        DispatchQueue.main.async {
            self.diagnostics.append(line)
            if self.diagnostics.count > 40 { self.diagnostics.removeFirst(self.diagnostics.count - 40) }
        }
    }

    private func setError(_ message: String?, permission: Bool = false) {
        if let message = message { log("ERROR: \(message)") }
        DispatchQueue.main.async {
            self.cameraError = message
            self.cameraErrorIsPermission = permission
        }
    }

    // MARK: - Permission

    /// Checks camera (and optionally microphone) permission, asking if needed.
    /// Calls `completion(true)` on the main thread when the camera may be used.
    func ensureAuthorized(includeAudio: Bool, completion: @escaping (Bool) -> Void) {
        let status = AVCaptureDevice.authorizationStatus(for: .video)
        log("Camera authorization: \(Self.describe(status))")
        switch status {
        case .authorized:
            requestAudioIfNeeded(includeAudio) { DispatchQueue.main.async { completion(true) } }
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                self.log("Camera access \(granted ? "granted" : "denied") by user")
                if granted {
                    self.requestAudioIfNeeded(includeAudio) { DispatchQueue.main.async { completion(true) } }
                } else {
                    self.setError(L.tr("cam_err_denied"), permission: true)
                    DispatchQueue.main.async { completion(false) }
                }
            }
        case .denied:
            setError(L.tr("cam_err_denied"), permission: true)
            completion(false)
        case .restricted:
            setError(L.tr("cam_err_restricted"), permission: true)
            completion(false)
        @unknown default:
            setError("Camera authorization status \(status.rawValue)")
            completion(false)
        }
    }

    private func requestAudioIfNeeded(_ includeAudio: Bool, then: @escaping () -> Void) {
        guard includeAudio, AVCaptureDevice.authorizationStatus(for: .audio) == .notDetermined else {
            then(); return
        }
        AVCaptureDevice.requestAccess(for: .audio) { granted in
            self.log("Microphone access \(granted ? "granted" : "denied")")
            then()
        }
    }

    private static func describe(_ s: AVAuthorizationStatus) -> String {
        switch s {
        case .authorized: return "authorized"
        case .denied: return "denied"
        case .restricted: return "restricted"
        case .notDetermined: return "not determined"
        @unknown default: return "unknown(\(s.rawValue))"
        }
    }

    // MARK: - Session configuration

    func configureSession(width: Int, height: Int, fps: Int, audioEnabled: Bool) {
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized else {
                self.log("configureSession skipped: camera not authorized")
                return
            }

            self.log("Configuring \(width)x\(height)@\(fps)fps, audio=\(audioEnabled), position=\(self.position == .front ? "front" : "back")")

            let wasRunning = self.captureSession.isRunning
            if wasRunning {
                self.captureSession.stopRunning()
            }

            self.captureSession.beginConfiguration()

            // Turn off automatic audio configuration so we can configure it ourselves
            self.captureSession.automaticallyConfiguresApplicationAudioSession = false

            // Find appropriate video device
            guard let videoDevice = self.findVideoDevice(for: self.position) else {
                self.captureSession.commitConfiguration()
                self.setError(L.tr("cam_err_no_device"))
                return
            }
            self.log("Using device: \(videoDevice.localizedName)")

            // Refresh capabilities whenever the active device changes
            let caps = CameraCapabilities(device: videoDevice)

            // Never configure a resolution this device cannot stream (e.g. a saved 12MP or
            // a 4K choice after switching to the front camera): fall back and persist it.
            var targetW = width, targetH = height
            if !caps.supports("\(width)x\(height)") {
                let fallback = caps.defaultResolution
                self.log("Resolution \(width)x\(height) not supported by this camera, using \(fallback.resolutionKey)")
                targetW = fallback.width; targetH = fallback.height
                SettingsManager.shared.resolution = fallback.resolutionKey
            }

            // Configure video input (reuse if possible). The input is added before the preset
            // is chosen so canSetSessionPreset reflects this device's real capabilities.
            if let currentInput = self.videoDeviceInput, currentInput.device != videoDevice {
                self.captureSession.removeInput(currentInput)
                self.videoDeviceInput = nil
            }
            if self.videoDeviceInput == nil {
                do {
                    let videoInput = try AVCaptureDeviceInput(device: videoDevice)
                    if self.captureSession.canAddInput(videoInput) {
                        self.captureSession.addInput(videoInput)
                        self.videoDeviceInput = videoInput
                        self.log("Video input added")
                    } else {
                        // Usually a preset the device cannot do; reset to a neutral one and retry
                        self.captureSession.sessionPreset = .high
                        if self.captureSession.canAddInput(videoInput) {
                            self.captureSession.addInput(videoInput)
                            self.videoDeviceInput = videoInput
                            self.log("Video input added after resetting preset")
                        } else {
                            self.log("canAddInput returned false for \(videoDevice.localizedName)")
                        }
                    }
                } catch {
                    self.log("Could not create video input: \(error.localizedDescription)")
                }
            } else {
                self.log("Reusing existing video input")
            }

            guard self.videoDeviceInput != nil else {
                self.captureSession.commitConfiguration()
                self.setError(L.tr("cam_err_input"))
                return
            }

            // Set session preset (resolution), then pick an exact format + FPS
            self.setSessionPreset(width: targetW, height: targetH)
            self.configureFPS(device: videoDevice, targetWidth: targetW, targetHeight: targetH, fps: fps)

            // Configure audio input (reuse or add if enabled)
            if audioEnabled && AVCaptureDevice.authorizationStatus(for: .audio) == .authorized {
                if self.audioDeviceInput == nil {
                    if let audioDevice = AVCaptureDevice.default(for: .audio) {
                        do {
                            let audioInput = try AVCaptureDeviceInput(device: audioDevice)
                            if self.captureSession.canAddInput(audioInput) {
                                self.captureSession.addInput(audioInput)
                                self.audioDeviceInput = audioInput
                                self.log("Audio input added")
                            } else {
                                self.log("Failed to add audio input")
                            }
                        } catch {
                            self.log("Could not create audio input: \(error.localizedDescription)")
                        }
                    }
                }
            } else if let currentAudioInput = self.audioDeviceInput {
                self.captureSession.removeInput(currentAudioInput)
                self.audioDeviceInput = nil
                self.log("Audio input removed")
            }

            // Configure video output (reuse if already added)
            if !self.captureSession.outputs.contains(self.videoOutput) {
                if self.captureSession.canAddOutput(self.videoOutput) {
                    self.captureSession.addOutput(self.videoOutput)
                    self.log("Video output added")
                } else {
                    self.log("Failed to add video output")
                }
            }
            // Always apply settings and delegate to ensure they are active (especially after graph rebuilds)
            self.videoOutput.alwaysDiscardsLateVideoFrames = true
            self.videoOutput.videoSettings = [
                kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange) // NV12
            ]
            self.videoOutput.setSampleBufferDelegate(self, queue: self.videoDataQueue)

            // Configure audio output
            if self.audioDeviceInput != nil {
                if !self.captureSession.outputs.contains(self.audioOutput) {
                    if self.captureSession.canAddOutput(self.audioOutput) {
                        self.captureSession.addOutput(self.audioOutput)
                    } else {
                        self.log("Failed to add audio output")
                    }
                }
                self.audioOutput.setSampleBufferDelegate(self, queue: self.audioDataQueue)
            } else {
                if self.captureSession.outputs.contains(self.audioOutput) {
                    self.captureSession.removeOutput(self.audioOutput)
                }
                self.audioOutput.setSampleBufferDelegate(nil, queue: nil)
            }

            self.captureSession.commitConfiguration()

            // Configure connection properties AFTER committing configuration
            if let connection = self.videoOutput.connection(with: .video) {
                connection.isEnabled = true
                if connection.isVideoOrientationSupported {
                    connection.videoOrientation = .landscapeRight
                }
                if connection.isVideoStabilizationSupported {
                    connection.preferredVideoStabilizationMode = self.isOISEnabled ? .auto : .off
                }
            } else {
                self.log("Warning: video connection not found after commitConfiguration")
            }

            let dims = CMVideoFormatDescriptionGetDimensions(videoDevice.activeFormat.formatDescription)
            self.log("Active format \(dims.width)x\(dims.height), preset \(self.captureSession.sessionPreset.rawValue)")

            if wasRunning {
                self.startRunningLocked()
            }

            // Reset state trackers on main thread — sync zoom to device minimum
            // (0.5x on ultra-wide devices, 1.0x otherwise).
            DispatchQueue.main.async {
                self.cameraCaps = caps
                self.zoomFactor = caps.minZoom
                self.exposureBias = 0.0
                self.isTorchOn = false
                self.focusMode = .continuousAutoFocus
            }
        }
    }

    private func setSessionPreset(width: Int, height: Int) {
        let maxDim = max(width, height)
        let candidates: [AVCaptureSession.Preset]
        if maxDim >= 3840 {
            candidates = [.hd4K3840x2160, .hd1920x1080, .hd1280x720, .high]
        } else if maxDim >= 1920 {
            candidates = [.hd1920x1080, .hd1280x720, .high]
        } else {
            candidates = [.hd1280x720, .high, .medium]
        }
        for preset in candidates where captureSession.canSetSessionPreset(preset) {
            captureSession.sessionPreset = preset
            return
        }
        log("No session preset accepted for \(width)x\(height)")
    }

    private func findVideoDevice(for position: AVCaptureDevice.Position) -> AVCaptureDevice? {
        let discoverySession = AVCaptureDevice.DiscoverySession(
            deviceTypes: [.builtInWideAngleCamera, .builtInDualCamera, .builtInTripleCamera],
            mediaType: .video,
            position: position
        )
        return discoverySession.devices.first ?? AVCaptureDevice.default(for: .video)
    }

    private func configureFPS(device: AVCaptureDevice, targetWidth: Int, targetHeight: Int, fps: Int) {
        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }

            let targetFps = Double(fps)
            let currentFormat = device.activeFormat

            // Check the current format's resolution against the target. If the user changed
            // RES we must re-select a format even when the current one already supports the
            // target FPS, otherwise the session stays stuck at the old resolution.
            let curDims = CMVideoFormatDescriptionGetDimensions(currentFormat.formatDescription)
            let curW = Int(curDims.width)
            let curH = Int(curDims.height)
            let targetPixels = targetWidth * targetHeight
            let curPixels = curW * curH
            // Allow a small tolerance so we don't needlessly re-select identical formats.
            let resolutionMatches = abs(curPixels - targetPixels) <= max(targetPixels / 50, 1)

            let currentSupportsFps = currentFormat.videoSupportedFrameRateRanges.contains {
                $0.minFrameRate <= targetFps && $0.maxFrameRate >= targetFps
            }

            if !(currentSupportsFps && resolutionMatches) {
                // Find the smallest format that covers the target size and supports the FPS
                var bestFormat: AVCaptureDevice.Format?
                var bestPixelDiff = Int.max
                let tw = max(targetWidth, targetHeight)
                let th = min(targetWidth, targetHeight)

                for format in device.formats {
                    let supportsFps = format.videoSupportedFrameRateRanges.contains {
                        $0.minFrameRate <= targetFps && $0.maxFrameRate >= targetFps
                    }
                    guard supportsFps else { continue }
                    let dims = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
                    let w = Int(dims.width)
                    let h = Int(dims.height)
                    let fw = max(w, h)
                    let fh = min(w, h)
                    guard fw >= tw && fh >= th else { continue }
                    // Same aspect ratio only, so a 16:9 request never gets a 4:3 sensor crop
                    guard abs(Double(fw) / Double(fh) - Double(tw) / Double(th)) < 0.05 else { continue }

                    let diff = (fw * fh) - targetPixels
                    if diff < bestPixelDiff {
                        bestPixelDiff = diff
                        bestFormat = format
                    }
                }

                if let newFormat = bestFormat {
                    device.activeFormat = newFormat
                } else {
                    log("No format supports \(targetWidth)x\(targetHeight)@\(fps); keeping \(curW)x\(curH)")
                }
            }

            // Set the frame rate on the active format, clamped to what it supports
            let ranges = device.activeFormat.videoSupportedFrameRateRanges
            var useFps = targetFps
            if !ranges.contains(where: { $0.minFrameRate <= targetFps && $0.maxFrameRate >= targetFps }),
               let best = ranges.max(by: { $0.maxFrameRate < $1.maxFrameRate }) {
                useFps = max(best.minFrameRate, min(best.maxFrameRate, targetFps))
                log("FPS \(fps) not supported by active format, using \(Int(useFps))")
            }
            let duration = CMTime(value: 1, timescale: CMTimeScale(useFps.rounded()))
            device.activeVideoMinFrameDuration = duration
            device.activeVideoMaxFrameDuration = duration
        } catch {
            log("Error locking device for FPS configuration: \(error.localizedDescription)")
        }
    }

    // MARK: - Start / stop

    func start() {
        sessionQueue.async { [weak self] in
            self?.startRunningLocked()
        }
    }

    /// Must run on sessionQueue.
    private func startRunningLocked() {
        guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized else { return }
        guard videoDeviceInput != nil else {
            setError(L.tr("cam_err_input"))
            return
        }
        if !captureSession.isRunning {
            log("Starting capture session")
            captureSession.startRunning()
        }
        // startRunning is synchronous; if it is still not running something failed and the
        // runtime-error notification carries the reason.
        let running = captureSession.isRunning
        if running {
            setError(nil)
        } else {
            log("Capture session did not start")
            DispatchQueue.main.async {
                if self.cameraError == nil { self.cameraError = L.tr("cam_err_start") }
            }
        }
        DispatchQueue.main.async { self.isRunning = running }
    }

    func stop() {
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            if self.captureSession.isRunning {
                self.captureSession.stopRunning()
            }
            DispatchQueue.main.async { self.isRunning = false }
        }
    }

    /// Re-run the whole setup with the current settings (used by the "Retry" button).
    func retry() {
        DispatchQueue.main.async {
            self.cameraError = nil
        }
        ensureAuthorized(includeAudio: false) { ok in
            guard ok else { return }
            let s = SettingsManager.shared
            self.configureSession(width: s.getWidth(), height: s.getHeight(), fps: s.fps, audioEnabled: false)
            self.start()
        }
    }

    func toggleCamera() {
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            self.position = (self.position == .back) ? .front : .back
            let newPosition = self.position
            DispatchQueue.main.async { self.activeCameraPosition = newPosition }
            let settings = SettingsManager.shared
            self.configureSession(
                width: settings.getWidth(),
                height: settings.getHeight(),
                fps: settings.fps,
                audioEnabled: settings.audioEnabled
            )
        }
    }

    // MARK: - Manual Controls

    func setZoom(_ factor: CGFloat) {
        guard let input = videoDeviceInput else { return }
        let device = input.device

        do {
            try device.lockForConfiguration()
            let minZoom = device.minAvailableVideoZoomFactor
            let maxZoom = min(device.maxAvailableVideoZoomFactor, 10.0) // cap zoom at 10x
            let clampZoom = max(minZoom, min(factor, maxZoom))
            device.videoZoomFactor = clampZoom
            device.unlockForConfiguration()

            DispatchQueue.main.async { self.zoomFactor = clampZoom }
        } catch {
            log("Failed to set zoom: \(error.localizedDescription)")
        }
    }

    func setExposureBias(_ bias: Float) {
        guard let input = videoDeviceInput else { return }
        let device = input.device

        do {
            try device.lockForConfiguration()
            let minBias = device.minExposureTargetBias
            let maxBias = device.maxExposureTargetBias
            let clampBias = max(minBias, min(bias, maxBias))
            device.setExposureTargetBias(clampBias, completionHandler: nil)
            device.unlockForConfiguration()

            DispatchQueue.main.async { self.exposureBias = clampBias }
        } catch {
            log("Failed to set exposure bias: \(error.localizedDescription)")
        }
    }

    func setFocusMode(_ mode: AVCaptureDevice.FocusMode) {
        guard let input = videoDeviceInput else { return }
        let device = input.device

        guard device.isFocusModeSupported(mode) else { return }

        do {
            try device.lockForConfiguration()
            device.focusMode = mode
            device.unlockForConfiguration()
            DispatchQueue.main.async { self.focusMode = mode }
        } catch {
            log("Failed to set focus mode: \(error.localizedDescription)")
        }
    }

    func setLensPosition(_ position: Float) {
        guard let input = videoDeviceInput else { return }
        let device = input.device
        guard device.isLockingFocusWithCustomLensPositionSupported else { return }

        do {
            try device.lockForConfiguration()
            device.setFocusModeLocked(lensPosition: position) { _ in }
            device.unlockForConfiguration()
            DispatchQueue.main.async {
                self.focusMode = .locked
                self.lensPosition = position
            }
        } catch {
            log("Failed to set lens position: \(error.localizedDescription)")
        }
    }

    func toggleTorch() {
        guard let input = videoDeviceInput else { return }
        let device = input.device

        guard device.hasTorch && device.isTorchAvailable else { return }

        do {
            try device.lockForConfiguration()
            if device.torchMode == .on {
                device.torchMode = .off
                DispatchQueue.main.async { self.isTorchOn = false }
            } else {
                try device.setTorchModeOn(level: AVCaptureDevice.maxAvailableTorchLevel)
                DispatchQueue.main.async { self.isTorchOn = true }
            }
            device.unlockForConfiguration()
        } catch {
            log("Failed to toggle torch: \(error.localizedDescription)")
        }
    }

    // MARK: - White Balance

    func setWhiteBalance(mode: AVCaptureDevice.WhiteBalanceMode) {
        guard let input = videoDeviceInput else { return }
        let device = input.device
        guard device.isWhiteBalanceModeSupported(mode) else { return }

        do {
            try device.lockForConfiguration()
            device.whiteBalanceMode = mode
            device.unlockForConfiguration()
            DispatchQueue.main.async { self.whiteBalanceMode = mode }
        } catch {
            log("Failed to set white balance: \(error.localizedDescription)")
        }
    }

    func applyWhiteBalancePreset(_ preset: String) {
        // iOS doesn't have named WB presets like Android; use auto for all
        setWhiteBalance(mode: .continuousAutoWhiteBalance)
        DispatchQueue.main.async { self.currentWBMode = preset }
    }

    // MARK: - Filters

    func applyFilter(_ filter: String) {
        // AVCaptureDevice has no built-in effect modes like Android's CONTROL_EFFECT_MODE.
        // Only the selection is tracked for now.
        DispatchQueue.main.async { self.currentFilter = filter }
    }

    // MARK: - Stabilization

    func setOIS(_ enabled: Bool) {
        guard let connection = videoOutput.connection(with: .video) else { return }

        if connection.isVideoStabilizationSupported {
            let mode: AVCaptureVideoStabilizationMode = enabled ? .auto : .off
            connection.preferredVideoStabilizationMode = mode
        }

        DispatchQueue.main.async { self.isOISEnabled = enabled }
    }

    func setEIS(_ enabled: Bool) {
        // On iOS, OIS and EIS are controlled together via the connection's stabilization mode
        setOIS(enabled)
        DispatchQueue.main.async { self.isEISEnabled = enabled }
    }

    // MARK: - AVCaptureDataOutput SampleBuffer Delegates

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        if output == videoOutput {
            onVideoSampleBuffer?(sampleBuffer)
        } else if output == audioOutput {
            onAudioSampleBuffer?(sampleBuffer)
        }
    }

    // MARK: - Session notifications (start/stop, interruptions, runtime errors)

    private func setupSessionNotifications() {
        let nc = NotificationCenter.default
        nc.addObserver(self, selector: #selector(sessionDidStartRunning(_:)),
                       name: .AVCaptureSessionDidStartRunning, object: captureSession)
        nc.addObserver(self, selector: #selector(sessionDidStopRunning(_:)),
                       name: .AVCaptureSessionDidStopRunning, object: captureSession)
        nc.addObserver(self, selector: #selector(sessionWasInterrupted(_:)),
                       name: .AVCaptureSessionWasInterrupted, object: captureSession)
        nc.addObserver(self, selector: #selector(sessionInterruptionEnded(_:)),
                       name: .AVCaptureSessionInterruptionEnded, object: captureSession)
        nc.addObserver(self, selector: #selector(sessionRuntimeError(_:)),
                       name: .AVCaptureSessionRuntimeError, object: captureSession)
    }

    @objc private func sessionDidStartRunning(_ notification: Notification) {
        log("Capture session running")
        DispatchQueue.main.async {
            self.isRunning = true
            self.cameraError = nil
        }
    }

    @objc private func sessionDidStopRunning(_ notification: Notification) {
        log("Capture session stopped")
        DispatchQueue.main.async { self.isRunning = false }
    }

    @objc private func sessionWasInterrupted(_ notification: Notification) {
        var reasonText = "unknown"
        if let value = notification.userInfo?[AVCaptureSessionInterruptionReasonKey] as? Int,
           let reason = AVCaptureSession.InterruptionReason(rawValue: value) {
            switch reason {
            case .videoDeviceNotAvailableInBackground: reasonText = "app in background"
            case .audioDeviceInUseByAnotherClient: reasonText = "microphone in use by another app"
            case .videoDeviceInUseByAnotherClient: reasonText = "camera in use by another app"
            case .videoDeviceNotAvailableWithMultipleForegroundApps: reasonText = "camera unavailable in Split View / Slide Over"
            case .videoDeviceNotAvailableDueToSystemPressure: reasonText = "device too hot (system pressure)"
            @unknown default: reasonText = "reason \(value)"
            }
        }
        log("Session interrupted: \(reasonText)")
        DispatchQueue.main.async {
            self.isRunning = false
            self.cameraError = L.tr("cam_err_interrupted") + " (\(reasonText))"
            self.cameraErrorIsPermission = false
        }
    }

    @objc private func sessionInterruptionEnded(_ notification: Notification) {
        log("Session interruption ended")
        sessionQueue.async { [weak self] in
            self?.startRunningLocked()
        }
    }

    @objc private func sessionRuntimeError(_ notification: Notification) {
        let error = notification.userInfo?[AVCaptureSessionErrorKey] as? AVError
        let text = error?.localizedDescription ?? "unknown error"
        log("Session runtime error: \(text) (code \(error?.code.rawValue ?? 0))")
        setError(L.tr("cam_err_runtime") + ": \(text)")
        // Media services reset (or a transient failure): try to bring the session back once
        sessionQueue.asyncAfter(deadline: .now() + 1.0) { [weak self] in
            guard let self = self else { return }
            if error?.code == .mediaServicesWereReset || !self.captureSession.isRunning {
                self.log("Restarting capture session after runtime error")
                self.startRunningLocked()
            }
        }
    }
}
