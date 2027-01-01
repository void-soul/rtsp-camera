import Foundation
import AVFoundation
import UIKit

extension CaptureDirection {
    var captureOrientation: AVCaptureVideoOrientation {
        switch self {
        case .landscapeRight: return .landscapeRight
        case .landscapeLeft: return .landscapeLeft
        case .portrait: return .portrait
        case .portraitUpsideDown: return .portraitUpsideDown
        }
    }
}

class CameraManager: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate, AVCaptureAudioDataOutputSampleBufferDelegate {
    @Published var isRunning = false
    @Published private(set) var framing = CaptureFraming()
    let motion = HorizonSensor()
    var rotated180: Bool { framing.rotated180 }
    var onDirectionChanged: (() -> Void)?
    private var foreground = false

    // Queue-local snapshots. Never read SwiftUI state from a video callback.
    private var sessionDirection = CaptureDirection.landscapeRight
    private var requestedDirection = CaptureDirection.landscapeRight
    private var rotation: ((CVPixelBuffer) -> CVPixelBuffer?)?

    var outputSize: (width: Int, height: Int) {
        let settings = SettingsManager.shared
        return framing.direction.dimensions(width: settings.getWidth(), height: settings.getHeight())
    }

    func setCameraForeground(_ active: Bool) {
        foreground = active
        resumeOrientationTracking()
    }

    func lockOrientation(_ locked: Bool) {
        framing.locked = locked
        resumeOrientationTracking()
    }

    func setOrientation(_ mode: CaptureOrientation) {
        guard !framing.locked, mode != framing.mode else { return }
        let previous = framing.direction
        framing.select(mode)
        resumeOrientationTracking(previous: previous)
    }

    private func resumeOrientationTracking(previous: CaptureDirection? = nil) {
        let before = previous ?? framing.direction
        motion.tracksGravity = foreground && framing.tracksGravity
        // The visible horizon may already have a stable gravity reading. Use
        // it immediately if a controller sets Auto just before starting.
        if motion.tracksGravity, let turn = motion.stableDirection { framing.follow(turn) }
        if framing.direction != before { updateDirection() }
    }

    func setRotated180(_ enabled: Bool) {
        guard rotated180 != enabled else { return }
        UserDefaults.standard.set(enabled, forKey: "rotated180")
        framing.rotated180 = enabled
        updateDirection()
    }

    private func updateDirection() {
        let direction = framing.direction
        let live = framing.locked
        videoDataQueue.async {
            self.requestedDirection = direction
            self.onDirectionChanged?()
            self.onLensFrame?()
        }
        sessionQueue.async {
            self.sessionDirection = direction
            // Keep live 180° flips off the connection to avoid stalling PLAY.
            if #available(iOS 16, *), live { return }
            self.applyCaptureRotation()
        }
    }

    private func applyCaptureRotation() {
        guard let connection = videoOutput.connection(with: .video),
              connection.isVideoOrientationSupported else { return }
        let direction = sessionDirection.captureOrientation
        if connection.videoOrientation != direction { connection.videoOrientation = direction }
    }

    // Drop transitional buffers already queued in the old shape. In
    // particular, they must not size a new preview pool or start an MP4.
    private func oriented(_ source: CVPixelBuffer, connection: AVCaptureConnection) -> CVPixelBuffer? {
        let portrait = CVPixelBufferGetHeight(source) > CVPixelBufferGetWidth(source)
        guard portrait == (requestedDirection.orientation == .portrait) else { return nil }
        guard #available(iOS 16, *), connection.isVideoOrientationSupported,
              connection.videoOrientation == requestedDirection.reversed.captureOrientation else {
            rotation = nil
            return source
        }
        if rotation == nil { rotation = LiveRotation().rotate }
        if let result = rotation?(source) { return result }
        // Unsupported pixel format or memory pressure: fall back to capture.
        rotation = nil
        sessionQueue.async { self.applyCaptureRotation() }
        onVideoDrop?("Rotation")
        return nil
    }
    @Published var activeCameraPosition: AVCaptureDevice.Position = .back
    @Published var zoomFactor: CGFloat = 1.0
    @Published var exposureBias: Float = 0.0
    @Published var isTorchOn = false
    @Published var focusMode: AVCaptureDevice.FocusMode = .continuousAutoFocus
    @Published var lensPosition: Float = 0.0 // For manual focus slider (0.0 to 1.0)
    @Published var whiteBalanceMode: AVCaptureDevice.WhiteBalanceMode = .continuousAutoWhiteBalance
    @Published var currentWBMode: String = "AUTO"
    @Published private(set) var activeLensID = ""
    @Published private(set) var changingLens = false
    @Published private(set) var primaryLens: LocalizedMessage?
    @Published private(set) var highPressure = false
    @Published private(set) var hdr = false
    @Published private(set) var aeLocked = false
    @Published private(set) var awbLocked = false
    var aeLockSupported: Bool {
        !exposure.supportsISO && controlDevice?.isExposureModeSupported(.locked) == true
    }
    var awbLockSupported: Bool {
        currentWBMode == "AUTO" && controlDevice?.isWhiteBalanceModeSupported(.locked) == true
    }
    @Published private(set) var exposure = CameraExposure.auto
    @Published private(set) var exposureLimits = ExposureLimits()
    @Published private(set) var exposureNotice: LocalizedMessage?
    var shutter: Int {
        if exposure == .sports { return 500 }
        if case let .fixed(speed) = exposure { return speed }
        return 0
    }

    static func isSDR(_ format: AVCaptureDevice.Format) -> Bool {
        CMFormatDescriptionGetMediaSubType(format.formatDescription) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
    }

    static func isHLG(_ f: AVCaptureDevice.Format) -> Bool {
        CMFormatDescriptionGetMediaSubType(f.formatDescription) == kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange &&
            f.supportedColorSpaces.contains(.HLG_BT2020)
    }

    func supportsHDR(_ device: AVCaptureDevice, fps: Int) -> Bool {
        let s = SettingsManager.shared
        return device.formats.contains {
            Self.isHLG($0) && CameraCapabilities.matches($0, width: s.getWidth(), height: s.getHeight(), fps: fps)
        }
    }

    func setHDR(_ enabled: Bool) {
        let s = SettingsManager.shared
        guard !changingLens, let d = lenses.first(where: { $0.uniqueID == activeLensID }),
              !enabled || (s.videoCodec == "h265" && supportsHDR(d, fps: s.fps)) else { return }
        changingLens = true
        hdr = enabled
        configureSession(width: s.getWidth(), height: s.getHeight(), fps: s.fps)
    }

    // Only sessionQueue mutates the pending input. Do not persist the new
    // lens until the first frame from its capture connection arrives.
    private var pendingLens: AVCaptureDeviceInput?
    private var previousLens: AVCaptureDeviceInput?
    private var firstFrame: ((AVCaptureConnection, CMSampleBuffer) -> Void)?
    var onLensFrame: (() -> Void)?
    @Published private(set) var lensWarning: LocalizedMessage?
    private var selectedID = UserDefaults.standard.string(forKey: "lensID") ?? ""

    // Preserve the original physical wide camera by default. Automatic switching
    // is opt-in through the most capable virtual rear camera.
    @Published private(set) var lenses: [AVCaptureDevice] = []
    // Only sessionQueue reads the discovery result before the UI receives it.
    private lazy var sessionLenses: [AVCaptureDevice] = {
        let devices = AVCaptureDevice.DiscoverySession(
            deviceTypes: [.builtInWideAngleCamera, .builtInUltraWideCamera, .builtInTelephotoCamera,
                          .builtInTripleCamera, .builtInDualWideCamera, .builtInDualCamera],
            mediaType: .video, position: .unspecified).devices
        let physical = devices.filter { !$0.isVirtualDevice }
        if let auto = devices.first(where: { $0.position == .back && $0.isVirtualDevice }) {
            return [auto] + physical
        }
        return physical
    }()

    private(set) var catalog: CapabilityCatalog?

    static func kind(of device: AVCaptureDevice) -> String {
        if device.position == .front { return "front" }
        if device.isVirtualDevice { return "auto" }
        switch device.deviceType {
        case .builtInUltraWideCamera: return "ultra"
        case .builtInTelephotoCamera: return "tele"
        default: return "wide"
        }
    }

    func lensName(_ device: AVCaptureDevice) -> LocalizedMessage {
        LocalizedMessage("lens_" + Self.kind(of: device))
    }

    private var primaryObservation: NSKeyValueObservation?
    var autoLens: Bool { lenses.contains { $0.uniqueID == activeLensID && $0.isVirtualDevice } }

    func refreshPressure() {
        guard let device = lenses.first(where: { $0.uniqueID == activeLensID }) else { return }
        let primary = device.activePrimaryConstituent ?? device
        let name = lensName(primary)
        if primaryLens != name { primaryLens = name }
        let pressure = device.systemPressureState
        // A system-temperature-only warning duplicates ProcessInfo. Keep the
        // warning there and reserve this flag for independent capture stress.
        let high = pressure.level == .critical || pressure.level == .shutdown ||
            (pressure.level == .serious && pressure.factors != [.systemTemperature])
        if highPressure != high { highPressure = high }
    }
    @Published var isOISEnabled = SettingsManager.shared.streamMode == .manual

    // MARK: Diagnostics (shown on screen when the camera is not running)

    /// Short user-facing reason the camera is not running, or nil when everything is fine.
    @Published private(set) var cameraError: LocalizedMessage?
    // Main queue, alongside cameraError. An interruption leaves the inputs intact.
    private var interruptedSession = false
    /// True when the error is a permission problem (the UI then offers "Open Settings").
    @Published var cameraErrorIsPermission = false
    /// Recent camera log lines, newest last.
    @Published var diagnostics: [String] = []

    let captureSession = AVCaptureSession()
    private let videoOutput = AVCaptureVideoDataOutput()

    /// Device capabilities — refreshed each time configureSession selects a device.
    /// Published so SwiftUI re-reads it on the main thread after a device change.
    @Published private(set) var cameraCaps = CameraCapabilities(device: nil)
    private let audioOutput = AVCaptureAudioDataOutput()

    private var videoDeviceInput: AVCaptureDeviceInput?
    private var audioDeviceInput: AVCaptureDeviceInput?

    private let sessionQueue = DispatchQueue(label: "com.gld.rtsp_camera.sessionQueue", qos: .userInitiated)
    private let videoDataQueue = DispatchQueue(label: "com.gld.rtsp_camera.videoDataQueue", qos: .userInteractive)
    private let audioDataQueue = DispatchQueue(label: "com.gld.rtsp_camera.audioDataQueue", qos: .userInteractive)

    /// Read only on sessionQueue.
    private var position: AVCaptureDevice.Position = .back

    var onVideoDrop: ((String?) -> Void)?
    var onVideoSampleBuffer: ((CVPixelBuffer, CMTime, CMClock) -> Void)?
    var onMicrophoneFailure: (() -> Void)?
    var onAudioSampleBuffer: ((CMSampleBuffer, CMClock) -> Void)?
    private var videoClock = CMClockGetHostTimeClock()
    private var audioClock = CMClockGetHostTimeClock()

    // The session can change clocks when its microphone changes. Read the
    // graph on sessionQueue, never from the sample buffer callbacks.
    private func refreshCaptureClock() {
        let clock: CMClock?
        if #available(iOS 15.4, *) { clock = captureSession.synchronizationClock }
        else { clock = captureSession.masterClock }
        let source = clock ?? CMClockGetHostTimeClock()
        videoDataQueue.async { self.videoClock = source }
        audioDataQueue.async { self.audioClock = source }
    }

    private static let timeFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "HH:mm:ss"
        return f
    }()

    override init() {
        super.init()
        sessionDirection = framing.direction
        requestedDirection = framing.direction
        motion.onTurn = { [weak self] direction in
            guard let self, self.framing.tracksGravity, self.framing.automatic != direction else { return }
            self.framing.follow(direction)
            self.updateDirection()
        }
        setupSessionNotifications()
        sessionQueue.async {
            let devices = self.sessionLenses
            DispatchQueue.main.async { self.lenses = devices }
            DispatchQueue.global(qos: .utility).async {
                let catalog = CapabilityCatalog(devices)
                DispatchQueue.main.async { self.catalog = catalog }
            }
        }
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

    private func setError(_ message: LocalizedMessage?, permission: Bool = false) {
        if let message = message { log("ERROR: \(message.key) \(message.detail ?? "")") }
        DispatchQueue.main.async {
            self.interruptedSession = false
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
            requestAudioIfNeeded(includeAudio, completion: completion)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                self.log("Camera access \(granted ? "granted" : "denied") by user")
                if granted {
                    self.requestAudioIfNeeded(includeAudio, completion: completion)
                } else {
                    self.setError(LocalizedMessage("cam_err_denied"), permission: true)
                    DispatchQueue.main.async { completion(false) }
                }
            }
        case .denied:
            setError(LocalizedMessage("cam_err_denied"), permission: true)
            completion(false)
        case .restricted:
            setError(LocalizedMessage("cam_err_restricted"), permission: true)
            completion(false)
        @unknown default:
            setError(LocalizedMessage("cam_auth_status", detail: String(status.rawValue)))
            completion(false)
        }
    }

    private func requestAudioIfNeeded(_ includeAudio: Bool, completion: @escaping (Bool) -> Void) {
        let finish: (Bool) -> Void = { granted in
            DispatchQueue.main.async {
                if !granted { self.onMicrophoneFailure?() }
                completion(granted)
            }
        }
        let status = AVCaptureDevice.authorizationStatus(for: .audio)
        if includeAudio && status == .notDetermined {
            AVCaptureDevice.requestAccess(for: .audio, completionHandler: finish)
        } else {
            finish(!includeAudio || status == .authorized)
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

    func configureSession(width: Int, height: Int, fps: Int, demand: CaptureDemand? = nil) {
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            if let demand { self.demand = demand }
            if self.pendingLens != nil {
                self.videoDataQueue.async { self.firstFrame = nil }
                self.finishSwitch(failed: false)
            }
            defer { DispatchQueue.main.async { self.changingLens = false } }
            guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized else {
                self.log("configureSession skipped: camera not authorized")
                return
            }

            self.log("Configuring \(width)x\(height)@\(fps)fps, audio=\(self.demand.microphone), position=\(self.position == .front ? "front" : "back")")

            // Commit input changes atomically so toggling audio keeps the preview attached.
            self.activateAudioSession()
            defer { self.releaseUnusedAudioSession() }
            self.captureSession.beginConfiguration()
            self.captureSession.automaticallyConfiguresCaptureDeviceForWideColor = false

            // Turn off automatic audio configuration so we can configure it ourselves
            self.captureSession.automaticallyConfiguresApplicationAudioSession = false

            // Find appropriate video device
            guard let videoDevice = self.findVideoDevice(for: self.position) else {
                self.captureSession.commitConfiguration()
                self.setError(LocalizedMessage("cam_err_no_device"))
                return
            }
            self.log("Using device: \(videoDevice.localizedName)")

            // Refresh capabilities whenever the active device changes
            let caps = CameraCapabilities(device: videoDevice)
            let newLens = self.videoDeviceInput?.device != videoDevice

            // Never configure a resolution this device cannot stream (e.g. a saved 12MP or
            // a 4K choice after switching to the front camera): fall back and persist it.
            var targetW = width, targetH = height
            if !caps.supports("\(width)x\(height)") {
                let fallback = caps.defaultResolution
                self.log("Resolution \(width)x\(height) not supported by this camera, using \(fallback.resolutionKey)")
                targetW = fallback.width; targetH = fallback.height
                SettingsManager.shared.resolution = fallback.resolutionKey
            }

            // Keep the previous input until the replacement has been accepted.
            let previous = self.videoDeviceInput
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
                        if self.captureSession.canSetSessionPreset(.high) { self.captureSession.sessionPreset = .high }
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
                if let previous, self.captureSession.canAddInput(previous) {
                    self.captureSession.addInput(previous)
                    self.videoDeviceInput = previous
                    self.selectedID = previous.device.uniqueID
                    self.position = previous.device.position
                }
                self.captureSession.commitConfiguration()
                self.setError(LocalizedMessage("cam_err_input"))
                return
            }

            let key = "\(targetW)x\(targetH)"
            let rate = caps.validatedFPS(fps, for: key)
            if rate != fps {
                self.log("Unsupported \(key)@\(fps), using \(rate) fps")
                SettingsManager.shared.fps = rate
            }
            guard self.configureFPS(device: videoDevice, width: targetW, height: targetH, fps: rate) else {
                self.captureSession.commitConfiguration()
                self.setError(LocalizedMessage("cam_err_input"))
                return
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
            // Camera and VideoToolbox share IOSurfaces directly. Request
            // lossless packed 10-bit surfaces only when advertised by this output.
            let packed = kCVPixelFormatType_Lossless_420YpCbCr10PackedBiPlanarVideoRange
            let hdrType = self.videoOutput.availableVideoPixelFormatTypes.contains(packed)
                ? packed : kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
            let pixelType = self.hdr ? hdrType : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
            guard self.videoOutput.availableVideoPixelFormatTypes.contains(pixelType) else {
                self.captureSession.commitConfiguration()
                self.setError(LocalizedMessage("cam_err_input"))
                return
            }
            self.videoOutput.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: Int(pixelType)]
            self.videoOutput.setSampleBufferDelegate(self, queue: self.videoDataQueue)

            self.commitCaptureConfiguration()

            self.configureConnection(videoDevice)
            self.publishLens(videoDevice, newLens: newLens, formats: caps)
        }
    }

    let effects = VideoEffects()
    // sessionQueue owns demand across capture retries and input replacements.
    private var demand = CaptureDemand()
    private var viewfinderActive = false
    private var audioSessionActive = false

    func setCaptureDemand(_ demand: CaptureDemand) {
        sessionQueue.async {
            guard self.demand != demand else { return }
            let changeAudio = self.demand.microphone != demand.microphone
            self.demand = demand
            self.updateVideoOutput()
            if changeAudio {
                // Resume video before audio route activation. Avoid holding
                // the capture graph open while waiting for a Bluetooth mic.
                self.activateAudioSession()
                self.captureSession.beginConfiguration()
                self.commitCaptureConfiguration()
                self.updateVideoOutput()
                self.releaseUnusedAudioSession()
            }
        }
    }

    private func commitCaptureConfiguration() {
        let hadMicrophone = audioDeviceInput != nil
        configureMicrophone()
        captureSession.commitConfiguration()
        refreshCaptureClock()
        // Queue the new clock before the first PCM sample establishes AAC's origin.
        if !hadMicrophone && audioDeviceInput != nil {
            audioOutput.setSampleBufferDelegate(self, queue: audioDataQueue)
        }
    }

    // Only change the microphone input/output. Reconfiguring formats or
    // replacing the video device here would interrupt the other RTSP path.
    private func configureMicrophone() {
        defer {
            if demand.microphone && audioDeviceInput == nil {
                DispatchQueue.main.async { self.onMicrophoneFailure?() }
            }
        }
        guard demand.microphone, AVCaptureDevice.authorizationStatus(for: .audio) == .authorized else {
            if let audioDeviceInput {
                audioOutput.setSampleBufferDelegate(nil, queue: nil)
                captureSession.removeOutput(audioOutput)
                captureSession.removeInput(audioDeviceInput)
                self.audioDeviceInput = nil
            }
            return
        }
        guard audioSessionActive, audioDeviceInput == nil,
              let device = AVCaptureDevice.default(for: .audio) else { return }
        do {
            let input = try AVCaptureDeviceInput(device: device)
            guard captureSession.canAddInput(input) else { log("Failed to add audio input"); return }
            captureSession.addInput(input)
            guard captureSession.canAddOutput(audioOutput) else {
                captureSession.removeInput(input)
                log("Failed to add audio output")
                return
            }
            captureSession.addOutput(audioOutput)
            audioDeviceInput = input
        } catch {
            log("Could not start microphone: \(error.localizedDescription)")
        }
    }

    private func activateAudioSession() {
        guard demand.microphone, !audioSessionActive,
              AVCaptureDevice.authorizationStatus(for: .audio) == .authorized else { return }
        do {
            let session = AVAudioSession.sharedInstance()
            #if compiler(>=6.2)
            let bluetooth: AVAudioSession.CategoryOptions = .allowBluetoothHFP
            #else
            let bluetooth: AVAudioSession.CategoryOptions = .allowBluetooth
            #endif
            try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker, bluetooth])
            try? session.setPreferredSampleRate(44100)
            try session.setActive(true)
            audioSessionActive = true
        } catch {
            log("Could not activate audio session: \(error.localizedDescription)")
        }
    }

    private func releaseUnusedAudioSession() {
        guard audioSessionActive, audioDeviceInput == nil else { return }
        // Deactivation can report a busy route even when it has already
        // deactivated. Always reactivate explicitly on the next audio PLAY.
        audioSessionActive = false
        do {
            try AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        } catch {
            log("Could not deactivate microphone session: \(error.localizedDescription)")
        }
    }

    func setViewfinderActive(_ active: Bool) {
        sessionQueue.async {
            self.viewfinderActive = active
            self.updateVideoOutput()
        }
    }

    private func updateVideoOutput() {
        guard let connection = videoOutput.connection(with: .video) else { return }
        let enabled = demand.needsVideo(viewfinder: viewfinderActive, switchingLens: pendingLens != nil)
        if connection.isEnabled != enabled { connection.isEnabled = enabled }
    }

    private func configureConnection(_ videoDevice: AVCaptureDevice) {
        if let connection = self.videoOutput.connection(with: .video) {
            applyCaptureRotation()
            updateVideoOutput()
            if connection.isVideoStabilizationSupported && videoDevice.activeFormat.isVideoStabilizationModeSupported(.standard) {
                let enabled = SettingsManager.shared.streamMode == .manual && LensSettings(videoDevice.uniqueID).stabilization
                connection.preferredVideoStabilizationMode = enabled ? .standard : .off
            }
        } else {
            self.log("Warning: video connection not found")
        }
    }

    private func publishLens(_ videoDevice: AVCaptureDevice, newLens: Bool, formats: CameraCapabilities? = nil) {
        if newLens {
            UserDefaults.standard.set(videoDevice.uniqueID, forKey: "lensID")
        }
        let activeCaps = CameraCapabilities(device: videoDevice, formats: formats)
        let saved = LensSettings(videoDevice.uniqueID)
        let limits = Self.limits(videoDevice)
        let settings = SettingsManager.shared
        let manual = saved.exposure
        let stabilization = settings.streamMode == .manual && saved.stabilization
        let requested = settings.streamMode.exposure(fps: settings.fps) ?? manual.mode
        var applied = CameraExposure.auto
        var wb = "AUTO"
        var position: Float?
        var ev = videoDevice.exposureTargetBias
        do {
            try videoDevice.lockForConfiguration()
            defer { videoDevice.unlockForConfiguration() }
            if let zoom = saved.zoom {
                applyZoomLocked(zoom, to: videoDevice, caps: activeCaps)
            }
            if let value = saved.focus, activeCaps.manualFocus {
                videoDevice.setFocusModeLocked(lensPosition: value, completionHandler: nil)
                position = value
            } else if videoDevice.isFocusModeSupported(.continuousAutoFocus) {
                videoDevice.focusMode = .continuousAutoFocus
            }
            let preset = saved.whiteBalance
            // Entering a stream/recording on the same lens should not reset
            // temporary AE/AWB holds. A new lens restores its own preferences.
            if !newLens && preset == "AUTO" && videoDevice.whiteBalanceMode == .locked {
                wb = preset
            } else if applyWhiteBalanceLocked(preset, to: videoDevice) {
                wb = preset
            } else {
                _ = applyWhiteBalanceLocked("AUTO", to: videoDevice)
            }
            let mode: CameraExposure = limits.allows(requested) ? requested : .auto
            if !newLens && mode != .sports && !mode.supportsISO && videoDevice.exposureMode == .locked {
                applied = mode
            } else if limits.allows(mode) {
                ev = applyExposureLocked(mode, to: videoDevice, iso: manual.iso, bias: saved.bias).bias
                applied = mode
            }
        } catch {
            log("Failed to restore lens controls: \(error.localizedDescription)")
        }
        updateSportsMeter(applied, device: videoDevice)
        let zoom = videoDevice.videoZoomFactor * activeCaps.zoomScale
        let focus = position == nil ? videoDevice.focusMode : .locked
        let focusPosition = position ?? videoDevice.lensPosition
        let wbMode = videoDevice.whiteBalanceMode
        let aeHeld = videoDevice.exposureMode == .locked
        let wbHeld = wb == "AUTO" && wbMode == .locked
        let torch = videoDevice.isTorchActive
        DispatchQueue.main.async {
            self.activeCameraPosition = videoDevice.position
            self.activeLensID = videoDevice.uniqueID
            self.primaryObservation = videoDevice.isVirtualDevice ? videoDevice.observe(\.activePrimaryConstituent, options: [.new]) { [weak self] _, _ in
                DispatchQueue.main.async { self?.refreshPressure() }
            } : nil
            self.refreshPressure()
            self.cameraCaps = activeCaps
            self.zoomFactor = zoom
            self.exposureBias = ev
            self.isTorchOn = torch
            self.isOISEnabled = stabilization
            self.focusMode = focus
            self.exposureLimits = limits
            self.exposure = applied
            self.exposureNotice = applied == requested ? nil : LocalizedMessage("exposure_reset")
            self.lensPosition = focusPosition
            self.currentWBMode = wb
            self.whiteBalanceMode = wbMode
            self.aeLocked = aeHeld
            self.awbLocked = wbHeld
        }
    }

    private func findVideoDevice(for position: AVCaptureDevice.Position) -> AVCaptureDevice? {
        sessionLenses.first { $0.uniqueID == selectedID } ??
            sessionLenses.first { $0.position == position && $0.deviceType == .builtInWideAngleCamera } ??
            AVCaptureDevice.default(for: .video)
    }

    func supportsStream(_ device: AVCaptureDevice) -> Bool {
        let s = SettingsManager.shared
        return streamFormat(device, width: s.getWidth(), height: s.getHeight(), fps: s.fps) != nil
    }

    func streamRates(_ device: AVCaptureDevice, _ size: ResolutionEntry) -> [Int] {
        cameraCaps.frameRates(for: size.resolutionKey).filter {
            streamFormat(device, width: size.width, height: size.height, fps: $0) != nil
        }
    }

    // configureSession clears changingLens after it publishes the new capabilities.
    func beginRemoteFormatChange() { changingLens = true }

    private func streamFormat(_ device: AVCaptureDevice, width: Int, height: Int, fps: Int) -> AVCaptureDevice.Format? {
        device.formats.first {
            CameraCapabilities.matches($0, width: width, height: height, fps: fps) &&
                (hdr ? Self.isHLG($0) : Self.isSDR($0))
        }
    }

    private func configureFPS(device: AVCaptureDevice, width: Int, height: Int, fps: Int) -> Bool {
        guard let format = streamFormat(device, width: width, height: height, fps: fps) else { return false }
        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }
            let duration = CMTime(value: 1, timescale: CMTimeScale(fps))
            if device.activeFormat == format && (!hdr || device.activeColorSpace == .HLG_BT2020) &&
                device.activeVideoMinFrameDuration == duration &&
                device.activeVideoMaxFrameDuration == duration { return true }
            if device.exposureMode == .custom && device.isExposureModeSupported(.continuousAutoExposure) {
                device.exposureMode = .continuousAutoExposure
            }
            device.activeFormat = format
            if hdr { device.activeColorSpace = .HLG_BT2020 }
            else if format.supportedColorSpaces.contains(.sRGB) { device.activeColorSpace = .sRGB }
            // AVFoundation raises an Objective-C exception for out-of-range
            // durations. Validate the actual format after the color-space change.
            guard device.activeFormat == format,
                  format.videoSupportedFrameRateRanges.contains(where: {
                      $0.minFrameDuration <= duration && duration <= $0.maxFrameDuration
                  }) else { return false }
            if #available(iOS 18.0, *), device.isAutoVideoFrameRateEnabled {
                device.isAutoVideoFrameRateEnabled = false
            }
            if device.activeVideoMaxFrameDuration < duration {
                device.activeVideoMaxFrameDuration = duration
            }
            if device.activeVideoMinFrameDuration != duration {
                device.activeVideoMinFrameDuration = duration
            }
            if device.activeVideoMaxFrameDuration != duration {
                device.activeVideoMaxFrameDuration = duration
            }
            return true
        } catch {
            log("Error locking device for FPS configuration: \(error.localizedDescription)")
            return false
        }
    }

    // MARK: - Start / stop

    func start(completion: (() -> Void)? = nil) {
        sessionQueue.async { [weak self] in
            self?.startRunningLocked()
            if let completion { DispatchQueue.main.async { completion() } }
        }
    }

    /// Must run on sessionQueue.
    private func startRunningLocked() {
        guard UserDefaults.standard.string(forKey: "cameraRole") != "console" else { return }
        guard ProcessInfo.processInfo.thermalState != .critical else {
            if captureSession.isRunning { captureSession.stopRunning() }
            setError(LocalizedMessage("critical"))
            DispatchQueue.main.async { self.isRunning = false }
            return
        }
        guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized else { return }
        guard videoDeviceInput != nil else {
            setError(LocalizedMessage("cam_err_input"))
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
            refreshCaptureClock()
            updateVideoOutput()
            setError(nil)
        } else {
            log("Capture session did not start")
            DispatchQueue.main.async {
                if self.cameraError == nil { self.cameraError = LocalizedMessage("cam_err_start") }
            }
        }
        DispatchQueue.main.async { self.isRunning = running }
    }

    func stopForHeat() {
        setError(LocalizedMessage("critical"))
        stop()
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

    func resumeAfterForeground() {
        guard !isRunning, cameraError != nil else { return }
        guard interruptedSession else {
            retry()
            return
        }
        // The scene may become active before or after interruptionEnded. Never
        // tear down an input that AVFoundation has just resumed for a live client.
        resumeInterruptedSession()
    }

    private func resumeInterruptedSession() {
        sessionQueue.async { [weak self] in
            guard let self, !self.captureSession.isInterrupted else { return }
            self.startRunningLocked()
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
            self.configureSession(width: s.getWidth(), height: s.getHeight(), fps: s.fps)
            self.start()
        }
    }

    func canSelect(_ device: AVCaptureDevice, streaming: Bool) -> Bool {
        if streaming { return supportsStream(device) } // includes the active HDR requirement
        return !hdr || supportsHDR(device, fps: SettingsManager.shared.fps)
    }

    func selectLens(_ device: AVCaptureDevice, streaming: Bool) {
        guard !changingLens, device.uniqueID != activeLensID else { return }
        let s = SettingsManager.shared
        guard canSelect(device, streaming: streaming) else { return }
        changingLens = true
        lensWarning = nil
        if streaming {
            sessionQueue.async { self.switchLive(to: device) }
            return
        }
        let id = device.uniqueID
        sessionQueue.async {
            self.selectedID = id
            self.position = device.position
        }
        configureSession(width: s.getWidth(), height: s.getHeight(), fps: s.fps)
    }

    // Replace only the video input. Audio, the encoder and the RTSP session
    // must survive the switch, including an unsuccessful one.
    private func switchLive(to device: AVCaptureDevice) {
        guard let old = videoDeviceInput, pendingLens == nil,
              let next = try? AVCaptureDeviceInput(device: device) else {
            finishSwitch(failed: true)
            return
        }
        pendingLens = next
        previousLens = old
        guard replaceVideoInput(with: next) else { restoreLens(); return }
        guard let connection = videoOutput.connection(with: .video) else { restoreLens(); return }
        let settings = SettingsManager.shared
        let (width, height) = sessionDirection.dimensions(width: settings.getWidth(), height: settings.getHeight())
        videoDataQueue.async {
            self.firstFrame = { [weak self] actual, sample in
                guard let self, actual === connection,
                      let image = CMSampleBufferGetImageBuffer(sample),
                      CVPixelBufferGetWidth(image) == width,
                      CVPixelBufferGetHeight(image) == height else { return }
                self.firstFrame = nil
                self.onLensFrame?()
                self.sessionQueue.async {
                    guard self.pendingLens === next else { return }
                    self.selectedID = device.uniqueID
                    self.position = device.position
                    self.publishLens(device, newLens: true)
                    self.finishSwitch(failed: false)
                }
            }
        }
        sessionQueue.asyncAfter(deadline: .now() + 1.5) {
            if self.pendingLens === next { self.restoreLens() }
        }
    }

    private func replaceVideoInput(with input: AVCaptureDeviceInput) -> Bool {
        let s = SettingsManager.shared
        captureSession.beginConfiguration()
        let old = videoDeviceInput
        if let old { captureSession.removeInput(old) }
        videoDeviceInput = nil
        guard captureSession.canAddInput(input) else {
            if let old, captureSession.canAddInput(old) {
                captureSession.addInput(old)
                videoDeviceInput = old
            }
            captureSession.commitConfiguration()
            return false
        }
        captureSession.addInput(input)
        videoDeviceInput = input
        let valid = configureFPS(device: input.device, width: s.getWidth(), height: s.getHeight(), fps: s.fps)
        // Apply rotation and stabilization in the same transaction as the input.
        if valid { configureConnection(input.device) }
        captureSession.commitConfiguration()
        refreshCaptureClock()
        guard valid, videoOutput.connection(with: .video) != nil else { return false }
        if !captureSession.isRunning && !captureSession.isInterrupted { startRunningLocked() }
        return captureSession.isRunning
    }

    private func restoreLens() {
        guard let old = previousLens else { return }
        videoDataQueue.async { self.firstFrame = nil }
        let restored = replaceVideoInput(with: old)
        if restored {
            publishLens(old.device, newLens: false)
            onLensFrame?()
        } else {
            setError(LocalizedMessage("cam_err_input"))
        }
        finishSwitch(failed: true)
    }

    private func finishSwitch(failed: Bool) {
        pendingLens = nil
        previousLens = nil
        updateVideoOutput()
        DispatchQueue.main.async {
            self.changingLens = false
            if failed { self.lensWarning = LocalizedMessage("lens_failed") }
        }
    }

    // MARK: - Manual Controls

    private var controlDevice: AVCaptureDevice? {
        guard !changingLens else { return nil }
        return lenses.first { $0.uniqueID == activeLensID }
    }

    // A temporary hold never overwrites the user's manual lens presets.
    func setCaptureLock(exposure: Bool, enabled: Bool) {
        guard let device = controlDevice, (exposure ? aeLockSupported : awbLockSupported) else { return }
        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }
            if exposure {
                if enabled {
                    device.exposureMode = .locked
                } else {
                    guard Self.limits(device).allows(self.exposure) else { return }
                    _ = applyExposureLocked(self.exposure, to: device, iso: nil, bias: exposureBias)
                }
                aeLocked = enabled
            } else {
                if enabled { device.whiteBalanceMode = .locked }
                else if !applyWhiteBalanceLocked("AUTO", to: device) { return }
                whiteBalanceMode = device.whiteBalanceMode
                awbLocked = enabled
            }
        } catch { log("Camera lock failed: \(error.localizedDescription)") }
    }

    private func applyZoomLocked(_ factor: CGFloat, to device: AVCaptureDevice, caps: CameraCapabilities) {
        let zoom = min(caps.maxZoom, max(caps.minZoom, factor)) / caps.zoomScale
        device.videoZoomFactor = max(device.minAvailableVideoZoomFactor, min(zoom, device.maxAvailableVideoZoomFactor))
    }

    func setZoom(_ factor: CGFloat) {
        guard factor.isFinite, let device = controlDevice else { return }
        do {
            try device.lockForConfiguration()
            applyZoomLocked(factor, to: device, caps: cameraCaps)
            let value = device.videoZoomFactor * cameraCaps.zoomScale
            device.unlockForConfiguration()
            LensSettings(device.uniqueID).zoom = value
            zoomFactor = value
        } catch {
            log("Failed to set zoom: \(error.localizedDescription)")
        }
    }

    private static func limits(_ device: AVCaptureDevice) -> ExposureLimits {
        let f = device.activeFormat
        return ExposureLimits(shortest: f.minExposureDuration.seconds,
                              longest: min(f.maxExposureDuration.seconds, device.activeVideoMinFrameDuration.seconds),
                              auto: device.isExposureModeSupported(.continuousAutoExposure),
                              custom: device.isExposureModeSupported(.custom))
    }

    // Only sessionQueue touches the timer. Metering does not require a video data output.
    private var sportsTimer: DispatchSourceTimer?

    private func updateSportsMeter(_ mode: CameraExposure, device: AVCaptureDevice) {
        sportsTimer?.cancel()
        sportsTimer = nil
        guard mode == .sports else { return }
        let timer = DispatchSource.makeTimerSource(queue: sessionQueue)
        timer.schedule(deadline: .now() + .milliseconds(250), repeating: .milliseconds(200))
        timer.setEventHandler { [weak self, weak device] in
            guard let self, let device, self.videoDeviceInput?.device === device,
                  SettingsManager.shared.streamMode == .sports, self.captureSession.isRunning,
                  device.exposureMode == .custom else { return }
            let format = device.activeFormat
            guard let next = SportsMeter.next(iso: device.iso, offset: device.exposureTargetOffset,
                                              minISO: format.minISO, maxISO: format.maxISO) else { return }
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                guard device.exposureMode == .custom, Self.limits(device).allows(.sports) else { return }
                device.setExposureModeCustom(duration: CMTime(value: 1, timescale: 500),
                                             iso: next, completionHandler: nil)
            } catch {
                self.log("Cannot update sports ISO: \(error.localizedDescription)")
            }
        }
        sportsTimer = timer
        timer.resume()
    }

    // Caller owns the configuration lock and has checked the current format.
    private func applyExposureLocked(_ mode: CameraExposure, to d: AVCaptureDevice,
                                     iso savedISO: Float?, bias: Float) -> (iso: Float?, bias: Float) {
        if d.isLowLightBoostSupported {
            d.automaticallyEnablesLowLightBoostWhenAvailable = mode == .lowLight
        }
        switch mode {
        case .sports, .fixed:
            let speed = mode.shutterDenominator
            let f = d.activeFormat
            let duration = CMTime(value: 1, timescale: CMTimeScale(speed))
            let current = d.iso * Float(d.exposureDuration.seconds / duration.seconds)
            let target = mode == .sports ? current : (savedISO ?? current)
            let iso = min(f.maxISO, max(f.minISO, target))
            if d.exposureMode == .continuousAutoExposure { d.activeMaxExposureDuration = .invalid }
            d.setExposureModeCustom(duration: duration, iso: iso, completionHandler: nil)
            return (iso, d.exposureTargetBias)
        case .motion, .auto, .lowLight:
            d.exposureMode = .continuousAutoExposure
            if case let .motion(speed) = mode {
                d.activeMaxExposureDuration = CMTime(value: 1, timescale: CMTimeScale(speed))
            } else {
                d.activeMaxExposureDuration = .invalid
            }
            let value = min(d.maxExposureTargetBias, max(d.minExposureTargetBias, mode == .lowLight ? 0.5 : bias))
            d.setExposureTargetBias(value, completionHandler: nil)
            return (nil, value)
        }
    }

    func restoreManualSettings(exposure: Bool) {
        guard !changingLens, !activeLensID.isEmpty else { return }
        let saved = LensSettings(activeLensID)
        setOIS(saved.stabilization, persist: false)
        if exposure {
            let previous = saved.exposure
            setExposure(exposureLimits.allows(previous.mode) ? previous.mode : .auto, persist: false, iso: previous.iso)
        }
    }

    func setExposure(_ mode: CameraExposure, persist: Bool = true, iso: Float? = nil) {
        guard !changingLens else { return }
        let id = activeLensID
        sessionQueue.async {
            guard let device = self.videoDeviceInput?.device, device.uniqueID == id else { return }
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                guard Self.limits(device).allows(mode) else {
                    DispatchQueue.main.async { self.exposureNotice = LocalizedMessage("exposure_unavailable") }
                    return
                }
                let saved = LensSettings(id)
                let result = self.applyExposureLocked(mode, to: device, iso: iso, bias: saved.bias)
                self.updateSportsMeter(mode, device: device)
                if persist { saved.exposure = .init(mode: mode, iso: result.iso) }
                DispatchQueue.main.async {
                    guard self.activeLensID == id else { return }
                    self.exposure = mode
                    self.aeLocked = false
                    self.exposureBias = result.bias
                    self.exposureNotice = nil
                }
            } catch {
                self.log("Exposure change failed: \(error.localizedDescription)")
                DispatchQueue.main.async { self.exposureNotice = LocalizedMessage("exposure_unavailable") }
            }
        }
    }

    func setExposureBias(_ bias: Float) {
        guard exposure.supportsBias, bias.isFinite, let device = controlDevice else { return }

        do {
            try device.lockForConfiguration()
            let minBias = device.minExposureTargetBias
            let maxBias = device.maxExposureTargetBias
            let clampBias = max(minBias, min(bias, maxBias))
            if aeLocked {
                _ = applyExposureLocked(exposure, to: device, iso: nil, bias: clampBias)
                aeLocked = false
            } else {
                device.setExposureTargetBias(clampBias, completionHandler: nil)
            }
            device.unlockForConfiguration()

            LensSettings(device.uniqueID).bias = clampBias
            exposureBias = clampBias
        } catch {
            log("Failed to set exposure bias: \(error.localizedDescription)")
        }
    }

    func setFocusMode(_ mode: AVCaptureDevice.FocusMode) {
        guard let device = controlDevice, device.isFocusModeSupported(mode) else { return }

        do {
            try device.lockForConfiguration()
            device.focusMode = mode
            device.unlockForConfiguration()
            LensSettings(device.uniqueID).focus = nil
            focusMode = mode
        } catch {
            log("Failed to set focus mode: \(error.localizedDescription)")
        }
    }

    var currentLensPosition: Float {
        lenses.first { $0.uniqueID == activeLensID }?.lensPosition ?? lensPosition
    }

    func setLensPosition(_ position: Float) {
        guard let device = controlDevice, device.isLockingFocusWithCustomLensPositionSupported,
              (0...1).contains(position) else { return }
        do {
            try device.lockForConfiguration()
            device.setFocusModeLocked(lensPosition: position, completionHandler: nil)
            device.unlockForConfiguration()
            LensSettings(device.uniqueID).focus = position
            focusMode = .locked
            lensPosition = position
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
            defer { device.unlockForConfiguration() }
            if device.torchMode == .on {
                device.torchMode = .off
                DispatchQueue.main.async { self.isTorchOn = false }
            } else {
                try device.setTorchModeOn(level: AVCaptureDevice.maxAvailableTorchLevel)
                DispatchQueue.main.async { self.isTorchOn = true }
            }
        } catch {
            log("Failed to toggle torch: \(error.localizedDescription)")
        }
    }

    // MARK: - White Balance

    private func applyWhiteBalanceLocked(_ preset: String, to device: AVCaptureDevice) -> Bool {
        let temperatures: [String: Float] = ["INCANDESCENT": 3000, "FLUORESCENT": 4200,
                                            "DAYLIGHT": 5500, "CLOUDY": 6500]
        if preset == "AUTO" && device.isWhiteBalanceModeSupported(.continuousAutoWhiteBalance) {
            device.whiteBalanceMode = .continuousAutoWhiteBalance
        } else if let kelvin = temperatures[preset], device.isLockingWhiteBalanceWithCustomDeviceGainsSupported {
            let value = AVCaptureDevice.WhiteBalanceTemperatureAndTintValues(temperature: kelvin, tint: 0)
            var gains = device.deviceWhiteBalanceGains(for: value)
            let limit = device.maxWhiteBalanceGain
            gains.redGain = min(limit, max(1, gains.redGain))
            gains.greenGain = min(limit, max(1, gains.greenGain))
            gains.blueGain = min(limit, max(1, gains.blueGain))
            device.setWhiteBalanceModeLocked(with: gains)
        } else { return false }
        return true
    }

    func applyWhiteBalancePreset(_ preset: String) {
        guard let device = controlDevice else { return }
        do {
            try device.lockForConfiguration()
            defer { device.unlockForConfiguration() }
            guard applyWhiteBalanceLocked(preset, to: device) else { return }
            LensSettings(device.uniqueID).whiteBalance = preset
            currentWBMode = preset
            awbLocked = false
            whiteBalanceMode = device.whiteBalanceMode
        } catch { log("White balance: \(error.localizedDescription)") }
    }

    // MARK: - Stabilization

    func setOIS(_ enabled: Bool, persist: Bool = true) {
        guard !changingLens, let device = controlDevice, let connection = videoOutput.connection(with: .video) else { return }

        if connection.isVideoStabilizationSupported && cameraCaps.stabilization {
            let mode: AVCaptureVideoStabilizationMode = enabled ? .standard : .off
            connection.preferredVideoStabilizationMode = mode
        }

        if persist { LensSettings(device.uniqueID).stabilization = enabled }
        isOISEnabled = enabled
    }

    // MARK: - AVCaptureDataOutput SampleBuffer Delegates

    func captureOutput(_ output: AVCaptureOutput, didDrop sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard output == videoOutput else { return }
        let reason = CMGetAttachment(sampleBuffer, key: kCMSampleBufferAttachmentKey_DroppedFrameReason,
                                     attachmentModeOut: nil) as? String
        onVideoDrop?(reason)
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        if output == videoOutput {
            firstFrame?(connection, sampleBuffer)
            guard let buffer = CMSampleBufferGetImageBuffer(sampleBuffer),
                  let frame = oriented(buffer, connection: connection) else { return }
            onVideoSampleBuffer?(effects.apply(frame), CMSampleBufferGetPresentationTimeStamp(sampleBuffer), videoClock)
        } else if output == audioOutput {
            onAudioSampleBuffer?(sampleBuffer, audioClock)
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
            self.interruptedSession = false
            self.isRunning = true
            self.cameraError = nil
        }
    }

    @objc private func sessionDidStopRunning(_ notification: Notification) {
        log("Capture session stopped")
        DispatchQueue.main.async { self.isRunning = false }
    }

    @objc private func sessionWasInterrupted(_ notification: Notification) {
        let value = notification.userInfo?[AVCaptureSessionInterruptionReasonKey] as? Int
        let message: LocalizedMessage
        switch value.flatMap(AVCaptureSession.InterruptionReason.init(rawValue:)) {
        case .videoDeviceNotAvailableInBackground: message = LocalizedMessage("cam_background")
        case .audioDeviceInUseByAnotherClient: message = LocalizedMessage("cam_mic_busy")
        case .videoDeviceInUseByAnotherClient: message = LocalizedMessage("cam_busy")
        case .videoDeviceNotAvailableWithMultipleForegroundApps: message = LocalizedMessage("cam_multitasking")
        case .videoDeviceNotAvailableDueToSystemPressure: message = LocalizedMessage("cam_pressure")
        default: message = LocalizedMessage("cam_err_interrupted", detail: value.map(String.init))
        }
        log("Session interrupted: \(message.key)")
        DispatchQueue.main.async {
            self.interruptedSession = true
            self.isRunning = false
            self.cameraError = message
            self.cameraErrorIsPermission = false
        }
    }

    @objc private func sessionInterruptionEnded(_ notification: Notification) {
        log("Session interruption ended")
        resumeInterruptedSession()
    }

    @objc private func sessionRuntimeError(_ notification: Notification) {
        let error = notification.userInfo?[AVCaptureSessionErrorKey] as? AVError
        let text = error?.localizedDescription ?? "unknown error"
        log("Session runtime error: \(text) (code \(error?.code.rawValue ?? 0))")
        sessionQueue.async {
            if self.pendingLens != nil {
                self.restoreLens()
            } else {
                self.setError(LocalizedMessage("cam_err_runtime", detail: error.map { "\($0.localizedDescription) (\($0.code.rawValue))" }))
            }
        }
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
