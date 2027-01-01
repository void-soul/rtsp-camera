import Foundation
import UIKit
import Network
import Combine
import QuartzCore
import CoreMedia
import AVFoundation

class StreamManager: NSObject, ObservableObject {
    static let shared = StreamManager()

    @Published private(set) var isStopping = false
    @Published var remoteSettingsRevision = 0
    private(set) var listening = false
    // The existing capture controls use isServerRunning for both active pipelines.
    @Published var isServerRunning = false
    @Published private(set) var recording = false
    @Published private(set) var movieName = ""
    let finder = DirectorViewfinder()
    private(set) var takeStats = TakeStats()
    private(set) var matchName: String?

    func endForegroundControl() {
        finder.clear()
        if !isServerRunning { UIDevice.current.isBatteryMonitoringEnabled = false }
    }

    @Published var movieStorage: MovieStorage?
    var movieSpace: MovieSpace? { movieStorage?.space }
    var movieFolderReady: Bool { movieStorage?.available ?? (MovieFolder.current.bookmark == nil) }
    var movieFolderIssue: String? {
        guard movieStorage?.available == false else { return nil }
        return movieSpace?.free == 0 ? "disk_full" : "disk_unavailable"
    }
    private(set) var movieStorageRevision = 0
    @Published private(set) var moviePart = 0
    @Published private(set) var movieSeconds = 0
    @Published var movieResult: LocalizedMessage?
    @Published private(set) var savedMovie: String?
    private(set) var movieError = ""
    private(set) var movieBytes: Int64 = 0
    private(set) var movieDuration = 0.0
    private(set) var finishingMovie = false
    private var movieStarted: TimeInterval = 0
    private var movieFrames: Int64 = 0
    private var movieStall = 0
    private var movieTask: UIBackgroundTaskIdentifier = .invalid
    var recordToDisk: Bool { UserDefaults.standard.bool(forKey: "recordToDisk") }
    @Published var isClientConnected = false
    @Published var clientIp: String?
    /// "UDP" or "TCP" as chosen by the connected player; nil until one plays.
    @Published var transportMode: String?
    @Published private(set) var memoryPressure = false
    private var lastMemoryWarning: TimeInterval = -.infinity
    @Published var networkError: LocalizedMessage?
    @Published private(set) var thermalState = ProcessInfo.processInfo.thermalState
    @Published private(set) var lowBattery = false
    @Published private(set) var lowPower = false
    @Published private(set) var slowCapture = false
    @Published private(set) var sendDelayMs = 0.0
    @Published private(set) var actualMbps = 0.0
    private var slowTicks = 0
    private var videoWatchdog = VideoWatchdog()
    private var previousBytes: Int64 = 0
    private var previousSample = 0.0
    @Published var streamUrl = ""
    @Published var currentFps = 0.0
    @Published var clientDisconnected = false

    @Published var totalSentFrames: Int64 = 0
    @Published var totalDroppedFrames: Int64 = 0
    private var previousDrops: FrameProvider<EncodedVideo>.DropStats?
    @Published var currentLossPercent: Double = 0.0
    @Published var abrTargetBitrateMbps: Double = 0.0
    
    @Published var perfCpu = "--"
    @Published var perfMem = "--"
    @Published var perfNet = "--"
    @Published var perfBat = "--"
    
    let cameraManager = CameraManager()
    private var rtspServer: SimpleRTSPServer?
    private var listenerReady = false
    private var previewBindFailed = false
    private var mainRate = DeliveryRate()
    private let peakMeter = AudioPeakMeter()
    @Published private(set) var audioPeakDb: Double?
    @Published private(set) var writeMbps: Double?

    let remotePreview = PreviewStream()
    @Published private(set) var previewPlaying = false
    @Published private(set) var previewPaused = false
    @Published private(set) var previewUrl = ""
    private let videoEncoder = H264Encoder()
    private let audioEncoder = AudioEncoder()

    let videoFrameProvider = FrameProvider<EncodedVideo>(capacity: 10, byteLimit: 8 * 1024 * 1024)
    let audioFrameProvider = FrameProvider<Data>(capacity: 12, byteLimit: 64 * 1024)
    let perfMonitor = PerformanceMonitor()
    
    private var videoSender: RTPSender?
    private var audioSender: RTPSender?
    @Published private(set) var hasReceiverReport = false
    
    override init() {
        super.init()
        SyncService.shared.cameraHandler = { [weak self] command in
            self?.controlCamera(command) ?? .busy
        }
        setupCallbacks()
        NotificationCenter.default.addObserver(self, selector: #selector(releaseQueuedFrames),
            name: UIApplication.didReceiveMemoryWarningNotification, object: nil)
        // Keep the HUD current during preview and while cooling after a thermal stop.
        thermalObserver = NotificationCenter.default.addObserver(
            forName: ProcessInfo.thermalStateDidChangeNotification, object: nil, queue: .main
        ) { [weak self] _ in
            self?.applyThermalState(ProcessInfo.processInfo.thermalState)
        }
    }

    deinit {
        if let thermalObserver { NotificationCenter.default.removeObserver(thermalObserver) }
    }
    
    @objc private func releaseQueuedFrames() {
        videoFrameProvider.setRecoveryWindow(frames: 0)
        audioFrameProvider.setRecoveryWindow(frames: 0)
        videoFrameProvider.discardPending()
        audioFrameProvider.discardPending()
        lastMemoryWarning = CACurrentMediaTime()
        memoryPressure = true
        protectPreview()
    }

    private func setupCallbacks() {
        cameraManager.onMicrophoneFailure = { [weak self] in
            guard let self else { return }
            if let writer = self.videoEncoder.movie {
                writer.fail("audio_failed")
            } else {
                self.movieResult = LocalizedMessage("audio_failed")
                if self.audioSender != nil { self.stopServer() }
            }
        }
        finder.onActivityChanged = { [weak self] active in
            self?.cameraManager.setViewfinderActive(active)
        }
        cameraManager.onDirectionChanged = { [weak self] in self?.finder.invalidateFrame() }
        cameraManager.onLensFrame = { [weak self] in self?.videoEncoder.requestKeyframe() }
        cameraManager.onVideoDrop = { [weak self] reason in
            self?.videoFrameProvider.recordCaptureDrop(reason: reason)
        }
        // Prime SDP once. A listener with no viewers does not need continuous encoding.
        cameraManager.onVideoSampleBuffer = { [weak self] pixelBuffer, pts, clock in
            guard let self else { return }

            self.finder.offer(pixelBuffer)
            if let movie = self.videoEncoder.movie {
                if movie.admit(pts, clock: clock, sync: self.videoEncoder.requestKeyframe) {
                    self.videoEncoder.encode(pixelBuffer: pixelBuffer, timestampUs: Int64(pts.seconds * 1_000_000))
                }
                // Keep the local recording in the capture clock domain. Convert
                // to the RTP clock only if preview PLAY actually needs a frame.
                self.remotePreview.offer(pixelBuffer, pts: Int64(self.hostTime(pts, from: clock).seconds * 1_000_000))
                return
            }
            let timestampUs = Int64(self.hostTime(pts, from: clock).seconds * 1_000_000)
            if self.videoFrameProvider.hasConsumer || self.videoEncoder.shouldPrimeSDP() {
                self.videoEncoder.encode(pixelBuffer: pixelBuffer, timestampUs: timestampUs)
            }
            self.remotePreview.offer(pixelBuffer, pts: timestampUs)
        }

        // Local MP4 uses timestamped PCM. The network path receives encoded AAC.
        cameraManager.onAudioSampleBuffer = { [weak self] sampleBuffer, clock in
            guard let self else { return }
            self.peakMeter.measure(sampleBuffer)
            if let writer = self.videoEncoder.movie {
                writer.offer(sampleBuffer, video: false)
                return
            }
            guard self.audioFrameProvider.hasConsumer else { return }
            let pts = self.hostTime(sampleBuffer.presentationTimeStamp, from: clock)
            self.audioEncoder.encode(sampleBuffer: sampleBuffer, presentationTime: pts)
        }

        // Queue immutable encoder output without copying the frame.
        videoEncoder.setCallback(onDrop: { [weak self] in
            self?.videoFrameProvider.recordEncoderDrop()
        }) { [weak self] data, isKeyFrame, timestampUs in
            guard let self else { return }
            self.videoFrameProvider.add(data, timestampUs: timestampUs, isKeyFrame: isKeyFrame)
            if isKeyFrame && !self.videoFrameProvider.hasConsumer {
                DispatchQueue.main.async {
                    if self.priming { self.updateCaptureDemand() }
                }
            }
        }
        audioEncoder.setCallback { [weak self] data, timestampUs in
            self?.audioFrameProvider.add(data, timestampUs: timestampUs)
        }

        // Set up keyframe requester for overflow recovery
        videoFrameProvider.keyframeRequester = { [weak self] in
            self?.videoEncoder.requestKeyframe()
        }
    }
    
    func canSelectMode(_ mode: StreamMode) -> Bool {
        let s = SettingsManager.shared
        guard let exposure = mode.exposure(fps: s.fps) else { return true }
        return (!isServerRunning || s.videoCodec == "h265") && cameraManager.exposureLimits.allows(exposure)
    }

    func selectRecommendedMode(_ mode: StreamMode) -> Bool {
        let s = SettingsManager.shared
        guard let exposure = mode.exposure(fps: s.fps), canSelectMode(mode) else { return false }
        let previous = s.streamMode.exposure(fps: s.fps)
        s.streamMode = mode
        let reset = s.applyRecommendation(hdr: cameraManager.hdr)
        cameraManager.setOIS(false, persist: false)
        // Preserve an AE lock for identical targets, but supersede a pending mode change.
        if cameraManager.exposure != exposure || (previous != nil && previous != exposure) {
            cameraManager.setExposure(exposure, persist: false)
        }
        applyEncoderSettings(resetNetwork: reset)
        return true
    }

    func applyCaptureSettings(resetNetwork: Bool = false) {
        let s = SettingsManager.shared
        s.fps = cameraManager.cameraCaps.validatedFPS(s.fps, for: s.resolution)
        let reset = s.applyRecommendation(hdr: cameraManager.hdr)
        cameraManager.configureSession(width: s.getWidth(), height: s.getHeight(), fps: s.fps)
        applyEncoderSettings(resetNetwork: reset || resetNetwork)
    }

    private var outputBitrate: Int {
        let s = SettingsManager.shared
        return recording ? s.recordingBitrate : s.bitrate
    }

    func applyEncoderSettings(resetNetwork: Bool, wifiStart: Bool = false) {
        guard isServerRunning else { return }
        let s = SettingsManager.shared
        if resetNetwork {
            tcpPressure = TCPBackpressure(wifiStart: wifiStart && s.adaptiveBitrate)
            networkTarget = outputBitrate * 1_000_000
            abrZeroLossDuration = 0
            abrLastLossCheckTime = CACurrentMediaTime()
        }
        updateRecoveryWindow()
        let size = cameraManager.outputSize
        guard videoEncoder.configure(width: Int32(size.width), height: Int32(size.height),
                               codec: s.videoCodec, fps: s.fps, bitrateMbps: outputBitrate, gop: s.gop, hdr: cameraManager.hdr) else {
            networkError = LocalizedMessage("encode_config_error")
            stopServer()
            return
        }
        updateTarget()
        videoEncoder.requestKeyframe()
        if videoSender == nil { updateCaptureDemand() }
    }

    // Main queue. Only a successful PLAY or local recording needs continuous
    // data delivery. Keep the capture session and the phone preview intact.
    private var priming = false

    private func updateCaptureDemand() {
        priming = isServerRunning && !recording && videoSender == nil && videoEncoder.shouldPrimeSDP(ifBusy: true)
        cameraManager.setCaptureDemand(CaptureDemand(
            main: videoSender != nil, preview: remotePreview.playing, recording: recording,
            audio: audioSender != nil || (recording && SettingsManager.shared.audioEnabled),
            priming: priming))
    }

    func startServer(local: Bool = false, plan: TakePlan? = nil, match: String? = nil) {
        guard local == recordToDisk else { return }
        guard !isServerRunning, !isStopping else { return }
        if local, let issue = movieFolderIssue {
            movieResult = LocalizedMessage(issue)
            return
        }
        guard ProcessInfo.processInfo.thermalState != .critical else {
            networkError = nil
            cameraManager.stopForHeat()
            return
        }

        let settings = SettingsManager.shared
        guard !settings.audioEnabled || AVCaptureDevice.authorizationStatus(for: .audio) == .authorized else {
            movieResult = LocalizedMessage("audio_failed")
            return
        }
        // The encoder and the camera must agree on the size: never encode a resolution the
        // current camera cannot deliver (e.g. a saved 12MP / 4:3 choice).
        let caps = cameraManager.cameraCaps
        // The placeholder capabilities have no verified frame rates. A slow
        // camera startup must not persist the placeholder 1080p over saved 4K.
        guard !caps.frameRates(for: caps.defaultResolution.resolutionKey).isEmpty else { return }
        if !caps.supports(settings.resolution) {
            let fallback = caps.defaultResolution.resolutionKey
            cameraManager.log("Saved resolution \(settings.resolution) not supported, streaming at \(fallback)")
            settings.resolution = fallback
        }
        guard !caps.frameRates(for: settings.resolution).isEmpty else { return }
        settings.fps = caps.validatedFPS(settings.fps, for: settings.resolution)
        settings.applyRecommendation(hdr: cameraManager.hdr)
        networkError = nil
        previewBindFailed = false
        if local {
            recording = true
            movieName = ""
            moviePart = 0
            movieError = ""
            movieBytes = 0
            movieDuration = 0
            movieResult = nil
            savedMovie = nil
            movieSeconds = 0
            movieStall = 0
            movieFrames = 0
            previousSample = 0
            previousBytes = 0
            takeStats = TakeStats(plan, fps: settings.fps, takeID: UUID().uuidString)
            matchName = plan?.matchName ?? match
            videoEncoder.movie = MovieRecorder(folder: .current, audio: settings.audioEnabled, segment: .current,
                stats: takeStats, matchName: matchName,
                onStart: { [weak self] name in DispatchQueue.main.async {
                    guard let self, self.recording || self.finishingMovie else { return }
                    self.moviePart += 1
                    if self.movieName.isEmpty { self.movieStarted = CACurrentMediaTime() }
                    self.movieName = name
                } },
                onFailure: { [weak self] _ in DispatchQueue.main.async {
                    if self?.recording == true { self?.stopServer() }
                } })
            // The MP4 pipeline owns the primary encoder. A missing network,
            // unsupported preview, or listener failure must not stop the file.
            startCapture()
            guard isServerRunning, settings.remotePreviewEnabled else { return }
        }
        let ip = settings.bindIP.isEmpty ? Utils.getIPAddress() : settings.bindIP
        guard settings.bindIP.isEmpty || Utils.addresses().contains(where: { $0.ip == ip }) else {
            if local { previewBindFailed = true }
            else { networkError = LocalizedMessage("no_interface", detail: ip) }
            return
        }
        if !local { streamUrl = "rtsp://\(ip):\(settings.rtspPort)\(settings.rtspPath)" }

        var preview: RTSPMount?
        if #available(iOS 17.4, *), settings.remotePreviewEnabled,
           RTSPMount.distinct(settings.rtspPath, settings.previewPath) {
            preview = RTSPMount(path: settings.previewPath, videoCodec: cameraManager.hdr ? "h265" : "h264",
                                audioEnabled: false, udpBasePort: 50004)
            previewUrl = "rtsp://\(ip):\(settings.rtspPort)\(settings.previewPath)"
        }
        if local && preview == nil { return }
        rtspServer = SimpleRTSPServer(
            port: UInt16(settings.rtspPort),
            path: settings.rtspPath,
            videoCodec: settings.videoCodec,
            audioEnabled: settings.audioEnabled && !local, preview: preview, mainEnabled: !local
        )

        guard let server = rtspServer else { return }
        server.bindIP = settings.bindIP
        server.cameraID = SyncService.shared.cameraID
        server.onListening = { [weak self, weak server] in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                self.listenerReady = true
                self.listening = server.mainEnabled
            }
        }
        server.onFailure = { [weak self, weak server] message in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                if !server.mainEnabled {
                    self.previewBindFailed = true
                    self.listenerReady = false
                    self.previewPlaying = false
                    self.previewPaused = false
                    self.previewUrl = ""
                    self.remotePreview.reset()
                    self.rtspServer = nil
                    server.stop()
                    SyncClock.shared.setLive(false)
                    self.cameraManager.log(message)
                } else {
                    self.networkError = LocalizedMessage("rtsp_failure", detail: message)
                    self.stopServer()
                }
            }
        }
        server.onLocalAddress = { [weak self, weak server] local in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                let host = local.contains(":") ? "[\(local)]" : local
                let base = "rtsp://\(host):\(settings.rtspPort)"
                if server.mainEnabled { self.streamUrl = base + settings.rtspPath }
                if let preview = server.preview { self.previewUrl = base + preview.path }
            }
        }
        server.onTransportEvent = { [weak self] message in self?.cameraManager.log(message) }
        server.main.onVideoLoss = { [weak self, weak server] lost in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                self.handlePacketLoss(fractionLost: lost)
            }
        }
        server.main.getSps = { [weak self] in self?.videoEncoder.sps }
        server.main.getPps = { [weak self] in self?.videoEncoder.pps }
        server.main.getVps = { [weak self] in self?.videoEncoder.vps }

        server.main.onClientChange = { [weak self, weak server] ip in
            DispatchQueue.main.async {
                guard let server, self?.rtspServer === server else { return }
                let wasConnected = self?.isClientConnected ?? false
                self?.clientIp = ip
                if ip == nil { self?.transportMode = nil }
                self?.isClientConnected = (ip != nil)

                // Keep the red warning border visible the entire time a previously
                // connected client is gone (matching Android), and clear it as soon as a
                // new client connects. Previously this only flashed for 2 seconds.
                if wasConnected && ip == nil {
                    self?.clientDisconnected = true
                } else if ip != nil {
                    self?.clientDisconnected = false
                }
            }
        }

        server.main.onSessionPlay = { [weak self, weak server] host, video, audio, tcp, connection, vch, ach, captureTime, generation in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                guard server.mainEnabled, !self.recording else { return }
                self.startStreaming(clientHost: host, videoPort: video, audioPort: audio,
                                    isTcp: tcp, connection: connection, videoCh: vch, audioCh: ach,
                                    captureTime: captureTime, generation: generation)
            }
        }
        server.main.onSessionStop = { [weak self, weak server] in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                self.stopStreaming()
            }
        }

        preview?.onSessionPlay = { [weak self, weak server] host, port, _, tcp, connection, channel, _, captureTime, generation in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                self.remotePreview.play(server: server, host: host, port: port, tcp: tcp, connection: connection,
                                        channel: channel, state: self.streamState(captureTime: captureTime),
                                        generation: generation)
                self.previewPlaying = self.remotePreview.playing
                self.updateCaptureDemand()
                if self.previewPlaying { SyncClock.shared.setLive(true) }
            }
        }
        preview?.onSessionStop = { [weak self, weak server] in
            DispatchQueue.main.async {
                guard let self, let server, self.rtspServer === server else { return }
                self.remotePreview.stop()
                self.previewPlaying = false
                self.updateCaptureDemand()
                SyncClock.shared.setLive(self.videoSender != nil)
            }
        }

        if local { protectPreview() } else { startCapture() }
        if isServerRunning { rtspServer?.start() }
    }

    private func startCapture() {
        let settings = SettingsManager.shared
        // Freeze before SDP priming or recording. PLAY/teardown and live
        // capture reconfiguration must never change the encoded aspect.
        cameraManager.lockOrientation(true)
        isServerRunning = true
        networkTarget = outputBitrate * 1_000_000
        applyThermalState(ProcessInfo.processInfo.thermalState)
        guard isServerRunning else { return }
        UIDevice.current.isBatteryMonitoringEnabled = true
        startFpsMonitor()

        // Start camera and configure encoder immediately so SPS/PPS are available
        // before any client connects (matches Android's approach)
        cameraManager.configureSession(
            width: settings.getWidth(),
            height: settings.getHeight(),
            fps: settings.fps,
            demand: CaptureDemand(recording: recording, audio: settings.audioEnabled, priming: !recording)
        )
        cameraManager.start()

        applyEncoderSettings(resetNetwork: true)
    }
    
    func stopServer() {
        print("[RTSPCamera] stopServer called")
        guard isServerRunning else { return }

        // --- Immediate UI state update (main thread) ---
        // Explicitly clear client-connected state BEFORE tearing down the server.
        // stop() → close() → connection.cancel() triggers async handleDisconnect()
        // which calls clearSession() → onClientChange?(nil). But we are about to
        // null out rtspServer, and the session only has a weak ref to it — if the
        // weak ref goes nil before the async callback fires, isClientConnected
        // never gets cleared and the RES dropdown stays disabled forever.
        isClientConnected = false
        clientIp = nil
        transportMode = nil
        remotePreview.reset()
        previewUrl = ""
        previewPlaying = false
        previewPaused = false
        rtspServer?.stop()
        rtspServer = nil
        listening = false
        listenerReady = false
        previewBindFailed = false
        isStopping = true
        isServerRunning = false
        if UIApplication.shared.applicationState == .background { SyncService.shared.pause() }
        if recording {
            recording = false
            finishingMovie = true
            movieTask = UIApplication.shared.beginBackgroundTask(withName: "Finish MP4") { [weak self] in
                self?.endMovieTask()
            }
        }
        thermalPolicy = ThermalPolicy()
        stopFpsMonitor()
        UIDevice.current.isBatteryMonitoringEnabled = false
        clientDisconnected = false
        streamUrl = ""

        stopStreaming()

        // --- Heavy cleanup off main thread ---
        // VTCompressionSessionInvalidate, camera reconfiguration and encoder teardown
        // can block for hundreds of ms if VideoToolbox callbacks are in flight.
        // Doing this here keeps the UI responsive the instant user taps Stop.
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }

            self.videoEncoder.stop()
            if let movie = self.videoEncoder.movie {
                self.videoEncoder.movie = nil
                movie.finish { error, name, size, duration in
                    DispatchQueue.main.async {
                        self.movieError = error ?? ""
                        if error == "disk_error" {
                            // Ignore a metadata read begun before this write failed.
                            self.movieStorageRevision &+= 1
                            self.movieStorage = .unavailable
                        }
                        self.movieBytes = size
                        self.movieDuration = duration
                        self.movieSeconds = Int(duration)
                        self.finishingMovie = false
                        if let error {
                            self.movieResult = LocalizedMessage(error)
                        } else {
                            self.savedMovie = name
                            DispatchQueue.main.asyncAfter(deadline: .now() + 4) { [weak self] in
                                if self?.savedMovie == name { self?.savedMovie = nil }
                            }
                        }
                        self.endMovieTask()
                        self.restorePreview()
                    }
                }
                return
            }
            self.restorePreview()
        }
    }

    private func endMovieTask() {
        if movieTask != .invalid {
            UIApplication.shared.endBackgroundTask(movieTask)
            movieTask = .invalid
        }
    }

    private func restorePreview() {
        let settings = SettingsManager.shared
        cameraManager.configureSession(width: settings.getWidth(), height: settings.getHeight(), fps: settings.fps)
        cameraManager.start {
            self.cameraManager.lockOrientation(false)
            self.isStopping = false
        }
    }
    
    // ABR (Adaptive Bitrate) state
    private var networkTarget = 0
    private var abrTargetBitrate: Int = 0
    private var abrLastLossCheckTime: TimeInterval = 0
    private var abrZeroLossDuration: TimeInterval = 0
    // Share of the user bitrate allowed at the current temperature (1.0 = no limit)
    private var thermalPolicy = ThermalPolicy()
    var thermalLimitPercent: Int? { thermalPolicy.bitrateLimitPercent }
    var pausePreview: Bool { isServerRunning && thermalState == .serious }
    private var thermalObserver: NSObjectProtocol?

    // Attaching a microphone can change AVCapture's clock during preview
    // PLAY. Use a stable clock for both RTP paths across audio graph changes.
    private func hostTime(_ pts: CMTime, from clock: CMClock) -> CMTime {
        let time = CMSyncConvertTime(pts, from: clock, to: CMClockGetHostTimeClock())
        return time.isNumeric ? time : pts
    }

    private func streamState(captureTime: Bool) -> SharedStreamState {
        SharedStreamState(clock: CMClockGetHostTimeClock(), includeCaptureTime: captureTime)
    }

    func streamDiagnostics() -> [String: Any] {
        let s = SettingsManager.shared
        let local = recording || recordToDisk
        let listener: String
        if !isServerRunning { listener = "stopped" }
        else if previewBindFailed { listener = "bind_failed" }
        else { listener = listenerReady ? "" : "starting" }
        let previewReason: String
        if !s.remotePreviewEnabled { previewReason = "disabled" }
        else if #unavailable(iOS 17.4) { previewReason = "unsupported" }
        else if !RTSPMount.distinct(s.rtspPath, s.previewPath) { previewReason = "unsupported" }
        else if !listener.isEmpty { previewReason = listener }
        else { previewReason = remotePreview.failureReason }

        func mount(_ route: RTSPMount?, enabled: Bool, reason: String, active: Bool, encoding: Bool,
                   rate: DeliveryRate, frames: Int64, drops: Int64, queue: Int) -> [String: Any] {
            let state = route?.sessionState ?? "idle"
            let playing = active && state == "playing"
            return [
                "enabled": enabled, "available": enabled && reason.isEmpty && listenerReady && route != nil,
                "playing": playing, "paused": state == "paused", "client": route?.clientIP ?? "",
                "transport": route?.transport ?? "", "encoding": encoding, "fps": playing ? rate.fps : 0,
                "mbps": playing ? rate.mbps : 0, "frames": playing ? frames : 0,
                "droppedFrames": playing ? drops : 0, "queue": playing ? queue : 0, "reason": reason
            ]
        }
        let stats = videoSender?.deliveryStats
        let main = mount(rtspServer?.main, enabled: !local, reason: local ? "recording" : listener,
                         active: videoSender != nil, encoding: !local && (priming || videoSender != nil),
                         rate: mainRate, frames: stats?.frames ?? 0,
                         drops: Int64(videoFrameProvider.totalDroppedFrames) + (stats?.failedFrames ?? 0),
                         queue: videoFrameProvider.queueDepth)
        let preview = mount(rtspServer?.preview, enabled: s.remotePreviewEnabled, reason: previewReason,
                            active: remotePreview.playing, encoding: remotePreview.playing,
                            rate: remotePreview.rate, frames: remotePreview.sentFrames,
                            drops: remotePreview.droppedFrames, queue: remotePreview.queueDepth)
        return [
            "rtspPort": s.rtspPort, "mainPath": s.rtspPath, "previewPath": s.previewPath, "codec": s.videoCodec,
            "audioEnabled": s.audioEnabled, "previewEnabled": s.remotePreviewEnabled, "main": main, "preview": preview
        ]
    }

    private func protectPreview() {
        guard let server = rtspServer, server.preview != nil else { return }
        let reason: String
        if memoryPressure { reason = "memory" }
        else if slowCapture || videoEncoder.movie?.underPressure == true { reason = "slow" }
        else if thermalState.rawValue >= ProcessInfo.ThermalState.serious.rawValue ||
            cameraManager.highPressure { reason = "thermal" }
        else { reason = "" }
        remotePreview.protect(!reason.isEmpty, server: server, now: ProcessInfo.processInfo.systemUptime, reason: reason)
        if previewPaused != remotePreview.paused { previewPaused = remotePreview.paused }
        if previewPlaying && !remotePreview.playing {
            previewPlaying = false
            updateCaptureDemand()
            SyncClock.shared.setLive(videoSender != nil)
        }
    }

    private func startStreaming(
        clientHost: String,
        videoPort: UInt16,
        audioPort: UInt16,
        isTcp: Bool,
        connection: NWConnection,
        videoCh: Int,
        audioCh: Int,
        captureTime: Bool,
        generation: Int
    ) {
        let settings = SettingsManager.shared

        print("[RTSPCamera] startStreaming called: host=\(clientHost), videoPort=\(videoPort), audioPort=\(audioPort), isTcp=\(isTcp), videoCh=\(videoCh), audioCh=\(audioCh)")

        transportMode = isTcp ? "TCP" : "UDP"

        // Each PLAY owns a fresh clock shared by its video and audio senders.
        videoWatchdog = VideoWatchdog()
        SyncClock.shared.setLive(true)
        let sharedStreamState = streamState(captureTime: captureTime)
        mainRate = DeliveryRate()
        mainRate.update(frames: 0, bytes: 0, at: CACurrentMediaTime())
        previousDrops = nil
        previousSample = 0
        previousBytes = 0

        // Reset ABR & sent counters
        totalSentFrames = 0
        hasReceiverReport = false
        currentLossPercent = 0.0

        // Only create RTP senders for the connected client.
        videoSender = RTPSender(
            clientHost: clientHost,
            clientPort: videoPort,
            localPort: isTcp ? nil : 50000,
            codec: settings.videoCodec,
            isTcp: isTcp,
            tcpConnection: connection,
            tcpChannel: videoCh,
            clockRate: 90000,
            sharedState: sharedStreamState
        )
        // A resumed PLAY can reuse the same RTSP connection. Only callbacks
        // from this PLAY's senders may affect it.
        let onFailure: (String) -> Void = { [weak self, weak sender = videoSender, weak connection] reason in
            DispatchQueue.main.async {
                guard let self, let sender, self.videoSender === sender, let connection else { return }
                self.rtspServer?.failSession(connection, reason: reason, expected: generation)
            }
        }
        videoSender?.onFailure = onFailure
        videoSender?.onDelivery = { [weak self, weak sender = videoSender, weak connection] in
            DispatchQueue.main.async {
                guard let self, let sender, self.videoSender === sender, let connection else { return }
                self.rtspServer?.recordActivity(connection, expected: generation)
            }
        }

        videoSender?.onPacketLoss = { [weak self, weak sender = videoSender] lost in
            DispatchQueue.main.async {
                guard let self, let sender, self.videoSender === sender else { return }
                self.handlePacketLoss(fractionLost: lost)
            }
        }

        videoSender?.start()

        if settings.audioEnabled && audioCh >= 0 {
            audioEncoder.configure(sampleRate: 44100, channels: 1)
            audioSender = RTPSender(
                clientHost: clientHost,
                clientPort: audioPort,
                localPort: isTcp ? nil : 50002,
                codec: "aac",
                isTcp: isTcp,
                tcpConnection: connection,
                tcpChannel: audioCh,
                clockRate: 44100,
                sharedState: sharedStreamState
            )
            audioSender?.onFailure = onFailure
            audioSender?.start()
        }

        // The SDP priming frame may be seconds old. Start rate control with a
        // fresh timeline so idle time cannot turn into a burst on PLAY.
        videoEncoder.stop()
        wantsRecoveryWindow = isTcp && sharedStreamState.includeCaptureTime
        wifiPlayback = connection.currentPath?.usesInterfaceType(.wifi) == true
        applyEncoderSettings(resetNetwork: true, wifiStart: wantsRecoveryWindow && wifiPlayback)
        guard isServerRunning else { return }
        // Attach only after VT is ready. Otherwise the first frame waits on
        // session creation and AVCapture discards its immediate successors.
        videoFrameProvider.setConsumer { [weak sender = videoSender] frame in
            sender?.sendFrame(.video(frame.data), timestampUs: frame.timestampUs)
        }
        videoEncoder.requestKeyframe()
        if let audioSender {
            audioFrameProvider.setConsumer { [weak audioSender] frame in
                audioSender?.sendFrame(.audio(frame.data), timestampUs: frame.timestampUs)
            }
        }
        updateCaptureDemand()
    }

    /// A synchronized TCP session buffers short stalls, except while memory is tight.
    private var tcpPressure = TCPBackpressure()
    private var pressureTimer: Timer?
    private var wifiPlayback = false
    private var wantsRecoveryWindow = false {
        didSet {
            pressureTimer?.invalidate()
            pressureTimer = nil
            tcpPressure = TCPBackpressure()
            guard wantsRecoveryWindow else { return }
            let timer = Timer(timeInterval: 0.25, repeats: true) { [weak self] _ in
                self?.checkBackpressure()
            }
            pressureTimer = timer
            RunLoop.main.add(timer, forMode: .common)
        }
    }

    private func checkBackpressure() {
        guard let sender = videoSender, SettingsManager.shared.adaptiveBitrate else { return }
        let sync = SyncService.shared.status
        let healthy = sync.state == "off" || sync.state == "manual" ||
            ((sync.ageSeconds ?? 999) < 20 && (sync.rttMS ?? 999) < 16)
        if tcpPressure.sample(now: CACurrentMediaTime(), pendingMS: videoFrameProvider.queuedMilliseconds,
                              deliveryMS: sender.deliveryStats.latencyMs, target: abrTargetBitrate,
                              user: SettingsManager.shared.bitrate * 1_000_000, canGrow: !wifiPlayback || healthy,
                              timingCongested: wifiPlayback && sync.timingCongested) {
            updateTarget()
        }
    }

    private func updateRecoveryWindow() {
        let recover = wantsRecoveryWindow && !memoryPressure
        videoFrameProvider.setExpectedFPS(SettingsManager.shared.fps, recover: recover)
        audioFrameProvider.setRecoveryWindow(frames: recover ? 87 : 0)
    }

    // MARK: - Thermal protection
    // Lower the bitrate before iOS throttles the phone (dropped frames, stutter) or stops the
    // camera for overheating. ABR never climbs above this ceiling.

    /// Highest bitrate (bps) ABR may use: the user bitrate, lowered while the phone is hot.
    private func abrCeiling() -> Int {
        let user = outputBitrate * 1_000_000
        return max(user / 5, Int(Double(user) * thermalPolicy.factor))
    }

    private func applyThermalState(_ state: ProcessInfo.ThermalState) {
        if thermalState != state { thermalState = state }
        guard isServerRunning else { return }
        protectPreview()
        let previous = thermalPolicy.factor
        thermalPolicy.update(state, stressed: cameraManager.highPressure || slowCapture, now: CACurrentMediaTime())
        if thermalPolicy.factor == 0 {
            cameraManager.stopForHeat()
            stopServer()
        } else if previous != thermalPolicy.factor {
            updateTarget()
        }
    }

    private func updateTarget() {
        abrTargetBitrate = recording ? abrCeiling() : min(networkTarget, abrCeiling(), tcpPressure.ceiling)
        videoEncoder.updateDynamicBitrate(bps: abrTargetBitrate)
        abrTargetBitrateMbps = Double(abrTargetBitrate) / 1_000_000
    }

    private func handlePacketLoss(fractionLost: UInt8) {
        guard videoSender != nil else { return }
        let now = CACurrentMediaTime()
        let elapsed = now - abrLastLossCheckTime
        abrLastLossCheckTime = now
        hasReceiverReport = true
        currentLossPercent = Double(fractionLost) / 256 * 100
        let settings = SettingsManager.shared
        guard settings.adaptiveBitrate else { return }
        let user = settings.bitrate * 1_000_000
        if currentLossPercent > 5 {
            networkTarget = max(user / 5, abrTargetBitrate * 3 / 4)
            abrZeroLossDuration = 0
            updateTarget()
        } else if fractionLost == 0 {
            abrZeroLossDuration += min(elapsed, 5)
            if abrZeroLossDuration >= 15 && networkTarget < user {
                networkTarget = min(user, networkTarget * 11 / 10)
                abrZeroLossDuration = 0
                updateTarget()
            }
        } else {
            abrZeroLossDuration = 0
        }
    }

    private func stopStreaming() {
        SyncClock.shared.setLive(remotePreview.playing)
        wantsRecoveryWindow = false
        updateRecoveryWindow()
        // Retain the main compression session and its SDP parameter sets.
        videoSender?.stop()
        videoSender = nil

        audioSender?.stop()
        audioSender = nil

        videoFrameProvider.setConsumer(nil)
        audioFrameProvider.setConsumer(nil)
        audioEncoder.stop()
        mainRate = DeliveryRate()
        audioPeakDb = nil
        _ = peakMeter.consume()
        updateCaptureDemand()

        actualMbps = 0
        currentLossPercent = 0
        hasReceiverReport = false
        if isServerRunning {
            networkTarget = outputBitrate * 1_000_000
            updateTarget()
        }
    }
    
    // MARK: - Telemetry Timer

    private var telemetryTimer: Timer?

    private func startFpsMonitor() {
        telemetryTimer?.invalidate()
        telemetryTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in
            self?.tickTelemetry()
        }
    }

    private func stopFpsMonitor() {
        telemetryTimer?.invalidate()
        telemetryTimer = nil
        currentFps = 0
        writeMbps = nil
        slowTicks = 0
        slowCapture = false
    }

    // A media services reset can leave a running capture session feeding an
    // invalid compression session. Retry once per outage, never on TCP backpressure.
    private func recoverSilentVideo() {
        let silent = videoSender != nil && currentFps == 0 && !cameraManager.changingLens &&
            UIApplication.shared.applicationState == .active && !cameraManager.captureSession.isInterrupted
        let canRestart = thermalState.rawValue < ProcessInfo.ThermalState.serious.rawValue &&
            !cameraManager.highPressure && !memoryPressure
        switch videoWatchdog.tick(silent: silent, canRestart: canRestart) {
        case .wait:
            return
        case .stop:
            networkError = LocalizedMessage("video_timeout")
            stopServer()
            return
        case .restart:
            cameraManager.log("No encoded video. Restarting encoder for active RTSP client")
            if !cameraManager.captureSession.isRunning { cameraManager.retry() }
            videoEncoder.stop()
            videoFrameProvider.discardPending()
            applyEncoderSettings(resetNetwork: false)
        }
    }

    private func tickTelemetry() {
        // Handles a silent encoder, a late parameter set, or no camera frames.
        if priming { updateCaptureDemand() }
        let peak = peakMeter.consume()
        if audioPeakDb != peak { audioPeakDb = peak }
        let progress = videoEncoder.movie?.progress
        if let progress {
            let now = CACurrentMediaTime()
            movieSeconds = movieName.isEmpty ? 0 : Int(now - movieStarted)
            movieStall = progress.frames == movieFrames ? movieStall + 1 : 0
            currentFps = Double(progress.frames - movieFrames) / max(0.001, previousSample == 0 ? 1 : now - previousSample)
            movieFrames = progress.frames
            if movieStall >= (movieName.isEmpty && takeStats.plan != nil ? 11 : 6) {
                networkError = LocalizedMessage("video_timeout")
                stopServer()
                return
            }
        } else {
            currentFps = videoSender == nil ? 0 : videoEncoder.currentFps
        }
        let stats = videoSender?.deliveryStats
        totalSentFrames = progress?.frames ?? stats?.frames ?? 0
        sendDelayMs = stats?.latencyMs ?? 0
        let drops = videoFrameProvider.dropStats
        let failures = stats?.failedFrames ?? 0
        let total = Int64(drops.total) + failures
        if total > 0 && (drops != previousDrops || total != totalDroppedFrames) {
            print("Video drops: camera=\(drops.camera) lastReason=\(drops.lastCameraReason ?? "-") " +
                  "encoder=\(drops.encoder) ptsGaps=\(drops.gaps) queue=\(drops.queue) send=\(failures)")
        }
        previousDrops = drops
        totalDroppedFrames = total
        let now = CACurrentMediaTime()
        if memoryPressure && now - lastMemoryWarning > 15 {
            memoryPressure = false
            updateRecoveryWindow()
        }
        if let stats { mainRate.update(frames: stats.frames, bytes: stats.bytes, at: now) }
        if let bytes = progress?.bytes ?? stats?.bytes {
            if previousSample > 0 && now > previousSample {
                actualMbps = Double(bytes - previousBytes) * 8 / (now - previousSample) / 1_000_000
                if recording { writeMbps = actualMbps }
            }
            previousBytes = bytes
            previousSample = now
        }
        cameraManager.refreshPressure()
        let level = UIDevice.current.batteryLevel
        lowBattery = level >= 0 && level <= 0.2
        lowPower = ProcessInfo.processInfo.isLowPowerModeEnabled
        let expectingFrames = (recording && !movieName.isEmpty) || videoSender != nil
        slowTicks = expectingFrames && currentFps < Double(SettingsManager.shared.fps) * 0.9 ? slowTicks + 1 : 0
        slowCapture = slowTicks >= 4
        applyThermalState(ProcessInfo.processInfo.thermalState)
        guard isServerRunning else { return }
        let settings = SettingsManager.shared
        if !recording && !settings.bindIP.isEmpty && !Utils.addresses().contains(where: { $0.ip == settings.bindIP }) {
            networkError = LocalizedMessage("no_interface", detail: settings.bindIP)
            stopServer()
            return
        }
        if !recording && !isClientConnected && settings.bindIP.isEmpty {
            let url = "rtsp://\(Utils.getIPAddress()):\(settings.rtspPort)\(settings.rtspPath)"
            if streamUrl != url { streamUrl = url }
        }
        if recording && settings.bindIP.isEmpty && !previewPlaying, let preview = rtspServer?.preview {
            let url = "rtsp://\(Utils.getIPAddress()):\(settings.rtspPort)\(preview.path)"
            if previewUrl != url { previewUrl = url }
        }
        if !recording, let preview = rtspServer?.preview, let host = URLComponents(string: streamUrl)?.host {
            let authority = host.contains(":") && !host.hasPrefix("[") ? "[\(host)]" : host
            let url = "rtsp://\(authority):\(settings.rtspPort)\(preview.path)"
            if previewUrl != url { previewUrl = url }
        }
        remotePreview.checkProgress()
        recoverSilentVideo()
        guard isServerRunning, settings.perfMonitorEnabled else { return }
        perfCpu = perfMonitor.getAppCpuUsage()
        perfMem = perfMonitor.getMemoryUsage()
        perfNet = perfMonitor.getNetworkSpeed()
        perfBat = perfMonitor.getBatteryLevel()

    }
}
