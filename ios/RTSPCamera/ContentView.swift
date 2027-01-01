import SwiftUI
import AVFoundation
import UniformTypeIdentifiers

// MARK: - Camera Preview Wrapper
struct CameraPreviewView: UIViewRepresentable {
    // A format or lens change can replace the preview connection. Reapply its
    // state when the manager publishes the completed configuration.
    @ObservedObject var camera: CameraManager
    let enabled: Bool

    final class PreviewView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard let connection = previewLayer.connection, connection.isVideoOrientationSupported else { return }
            let orientation = connection.videoOrientation
            let portrait = orientation == .portrait || orientation == .portraitUpsideDown
            // If the OS keeps the window in the other orientation, show the
            // full image instead of zooming into a narrow strip of it.
            let fill = portrait == (bounds.height > bounds.width)
            let gravity: AVLayerVideoGravity = fill ? .resizeAspectFill : .resizeAspect
            if previewLayer.videoGravity != gravity { previewLayer.videoGravity = gravity }
        }
    }

    func makeUIView(context: Context) -> PreviewView {
        let view = PreviewView()
        let previewLayer = view.previewLayer
        previewLayer.videoGravity = .resizeAspectFill
        previewLayer.session = camera.captureSession
        return view
    }

    func updateUIView(_ view: PreviewView, context: Context) {
        guard let connection = view.previewLayer.connection else { return }
        if connection.isEnabled != enabled { connection.isEnabled = enabled }
        let direction = camera.framing.direction.captureOrientation
        if connection.isVideoOrientationSupported, connection.videoOrientation != direction {
            connection.videoOrientation = direction
            view.setNeedsLayout()
        }
    }
}

// MARK: - Theme (shared with the Android look)
enum Theme {
    static let accent = Color(red: 1, green: 0.84, blue: 0)         // #FFD700
    static let liveRed = Color(red: 1, green: 0.27, blue: 0.23)      // #FF453A
    static let liveGreen = Color(red: 0.19, green: 0.82, blue: 0.35) // #30D158
    static let chip = Color.white.opacity(0.15)
    static let hairline = Color.white.opacity(0.12)
    static let topScrim = LinearGradient(
        colors: [Color.black.opacity(0.7), Color.black.opacity(0.4), .clear],
        startPoint: .top, endPoint: .bottom)
    static let bottomScrim = LinearGradient(
        colors: [.clear, Color.black.opacity(0.5), Color.black.opacity(0.8)],
        startPoint: .top, endPoint: .bottom)
}

/// The player picks the transport: grey "Auto" until it has, then blue UDP or orange TCP.
struct TransportBadge: View {
    let mode: String?
    let size: CGFloat

    private var color: Color {
        switch mode {
        case "UDP": return Color(red: 0.04, green: 0.52, blue: 1)
        case "TCP": return Color(red: 0.85, green: 0.4, blue: 0.04)
        default: return Color(red: 0.28, green: 0.28, blue: 0.29)
        }
    }

    var body: some View {
        Text(mode ?? L.tr("transport_auto"))
            .font(.system(size: size, weight: .bold))
            .foregroundColor(.white)
            .lineLimit(1)
            .fixedSize()
            .padding(.horizontal, 7)
            .padding(.vertical, 2)
            .background(RoundedRectangle(cornerRadius: 6).fill(color))
    }
}

// MARK: - Parameter Popup Menu (inline, like Android PopupMenu)
struct ParamMenu: View {
    let title: String
    let options: [String]
    @Binding var selection: String
    var isActive: Bool = false
    var disabled: Bool = false
    var menuHeading: String?
    /// Maps a raw option value to its display string in the dropdown.
    var optionLabel: ((String) -> String)?
    /// Maps a raw value to the collapsed button label text (defaults to `displayValue`).
    var buttonLabel: ((String) -> String)?
    var onSelect: ((String) -> Void)?

    var body: some View {
        Menu {
            if let menuHeading { Text(menuHeading) }
            ForEach(options, id: \.self) { opt in
                Button(action: {
                    selection = opt
                    onSelect?(opt)
                }) {
                    HStack {
                        Text(optionLabel?(opt) ?? opt)
                        if opt == selection {
                            Image(systemName: "checkmark")
                        }
                    }
                }
            }
        } label: {
            VStack(spacing: 1) {
                Text(title)
                    .font(.system(size: 8, weight: .semibold))
                    .tracking(0.5)
                    .foregroundColor(.white.opacity(0.55))
                Text(buttonLabel?(selection) ?? displayValue)
                    .font(.system(size: 11, weight: .semibold, design: .monospaced))
                    .foregroundColor(isActive ? Theme.accent : .white)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(Theme.chip))
            .contentShape(Rectangle())
        }
        .disabled(disabled)
        .opacity(disabled ? 0.35 : 1.0)
    }

    private var displayValue: String {
        if title == "BITRATE" { return selection }
        if title == "FPS" { return selection }
        if title == "GOP" { return "K:\(selection)" }
        return selection
    }
}

// MARK: - Bottom Control Button
struct ControlButton: View {
    let label: String
    let value: String
    var isActive: Bool = false
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            ControlLabel(label: label, value: value, isActive: isActive)
        }
        .buttonStyle(.plain)
    }
}

private struct ControlLabel: View {
    let label: String
    let value: String
    let isActive: Bool

    var body: some View {
        VStack(spacing: 2) {
            Text(label)
                .font(.system(size: 10, weight: .semibold))
                .tracking(0.5)
                .foregroundColor(isActive ? Theme.accent : .white.opacity(0.85))
            Text(value)
                .font(.system(size: 12, weight: .semibold, design: .monospaced))
                .foregroundColor(Theme.accent)
        }
        .lineLimit(1).minimumScaleFactor(0.75)
        .frame(maxWidth: .infinity, minHeight: 44)
        .background(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(isActive ? Theme.chip : .clear)
                .padding(.horizontal, 4)
        )
        .contentShape(Rectangle())
    }
}

// MARK: - Divider
struct VerticalDivider: View {
    var body: some View {
        // The parameter chips carry their own background now, so this is just a gap.
        Color.clear
            .frame(width: 4, height: 14)
    }
}

// MARK: - LabelValueView
struct LabelValueView: View {
    let label: String
    let value: String
    var color: Color = .white
    
    var body: some View {
        HStack(spacing: 4) {
            Text("\(label):")
                .foregroundColor(.white.opacity(0.5))
            Text(value)
                .foregroundColor(color)
                .fontWeight(.semibold)
        }
        .font(.system(size: 10, design: .monospaced))
    }
}

/// The camera and console use the same start/stop affordance.
struct CameraShutter: View {
    let running: Bool
    let size: CGFloat

    var body: some View {
        let unit = size / 68
        let inner = (running ? 28 : 52) * unit
        ZStack {
            Circle().strokeBorder(Color.white, lineWidth: 3 * unit)
            RoundedRectangle(cornerRadius: (running ? 7 : 26) * unit, style: .continuous)
                .fill(Theme.liveRed)
                .frame(width: inner, height: inner)
        }
        .frame(width: size, height: size)
        .shadow(color: .black.opacity(0.35), radius: 6 * unit, y: 2 * unit)
        .animation(.spring(response: 0.3, dampingFraction: 0.75), value: running)
    }
}

// MARK: - Main Content View
struct ContentView: View {
    @State private var editingCameraName = false
    private struct StorageCheck: Equatable {
        let bookmark: Data?
        let foreground: Bool
    }

    @ObservedObject private var streamManager = StreamManager.shared
    @ObservedObject private var cameraManager = StreamManager.shared.cameraManager
    @StateObject private var shootingTools = ShootingTools()
    @Environment(\.scenePhase) private var scenePhase
    @AppStorage("cameraRole") private var role = "camera"
    @State private var showCameraLog = false

    @State private var showCopiedToast = false
    @AppStorage("recordToDisk") private var recordToDisk = false
    @AppStorage("movieSegment") private var movieSegment = MovieSegment.gb2.rawValue
    @AppStorage("movieFolder") private var movieBookmark: Data?
    @State private var showingLANNotice = false
    @AppStorage("movieFolderName") private var movieFolder = "RTSPCamera"
    @State private var pickingFolder = false
    @State private var askingDestination = false
    @State private var startAfterPicking = false
    @State private var showNetworkDialog = false
    @State private var showHelpDialog = false
    @State private var showCapturePresets = false
    @State private var showImageSettings = false
    @State private var isUiVisible = true
    @State private var editIP = ""
    @State private var interfaces: [Utils.Address] = []
    @State private var streamMode = SettingsManager.shared.streamMode
    @State private var adaptive = SettingsManager.shared.adaptiveBitrate
    // Refresh menus and status labels without detaching the camera preview.
    @State private var uiLangId = 0

    // Active bottom control mode: nil, "zoom", "ev", "focus"
    @State private var activeControl: String? = nil

    private var isManualFocus: Bool { cameraManager.cameraCaps.manualFocus && cameraManager.focusMode == .locked }

    // Settings (inline, directly editable)
    @State private var resolution = SettingsManager.shared.resolution
    @State private var fps = "\(SettingsManager.shared.fps)"
    @State private var gop = "\(SettingsManager.shared.gop)"
    @State private var codec = SettingsManager.shared.videoCodec
    @State private var audioEnabled = SettingsManager.shared.audioEnabled
    @State private var previewEnabled = SettingsManager.shared.previewEnabled
    @AppStorage("horizonEnabled") private var horizonEnabled = true
    @State private var perfEnabled = SettingsManager.shared.perfMonitorEnabled

    // Device-backed resolution list (matches Android: labels like "4K 16:9")
    private var resolutionOptions: [ResolutionEntry] {
        cameraManager.cameraCaps.resolvedResolutions
    }

    private func resolutionLabel(_ key: String, expanded: Bool) -> String {
        guard let entry = resolutionOptions.first(where: { $0.resolutionKey == key }) else { return key }
        return SettingsManager.shared.resolutionDisplayLabel(for: entry, direction: cameraManager.framing.direction,
                                                            expanded: expanded)
    }

    // Only offer presets the selected lens can apply.
    private var availableWbPresets: [String] {
        let all = ["AUTO", "INCANDESCENT", "FLUORESCENT", "DAYLIGHT", "CLOUDY"]
        return all.filter { cameraManager.cameraCaps.isWbPresetSupported($0) }
    }
    private var minZoom: CGFloat { cameraManager.cameraCaps.minZoom }
    private var maxZoom: CGFloat { cameraManager.cameraCaps.maxZoom }

    private var bitrateLimit: Int {
        let s = SettingsManager.shared
        return recordToDisk ? s.maxRecordingBitrate : s.maxBitrate
    }

    private var bitrates: [String] {
        let s = SettingsManager.shared
        return RecordingRate.options(bitrateLimit, current: recordToDisk ? s.recordingBitrate : s.bitrate).map(String.init)
    }
    private var fpsList: [String] {
        let rates = cameraManager.cameraCaps.frameRates(for: resolution)
        guard cameraManager.hdr, let lens = activeLens else { return rates.map(String.init) }
        return rates.filter { cameraManager.supportsHDR(lens, fps: $0) }.map(String.init)
    }
    private let gopList = ["1", "5", "10", "15", "20", "24", "25", "30", "40", "50", "60", "80", "100", "120"]
    private let codecs = ["h264", "h265"]

    private var visiblePreview: Bool { previewEnabled && !streamManager.pausePreview }
    private var showsPerformance: Bool { perfEnabled && isUiVisible }
    private let performanceWidth: CGFloat = 220

    var body: some View {
        GeometryReader { bounds in
            cameraView(portrait: bounds.size.height > bounds.size.width)
        }
        .onAppear {
            CameraInterface.update(cameraManager.framing)
            cameraManager.setCameraForeground(scenePhase == .active)
        }
        .onChange(of: cameraManager.framing.mode) { _ in CameraInterface.update(cameraManager.framing) }
        .onChange(of: cameraManager.framing.automatic) { _ in CameraInterface.update(cameraManager.framing) }
        .onDisappear {
            cameraManager.setCameraForeground(false)
            CameraInterface.update()
        }
    }

    private func cameraView(portrait: Bool) -> some View {
        ZStack {
            // Keep the preview attached so toggling visibility does not rebuild
            // the capture graph and interrupt the encoder's frame delivery.
            CameraPreviewView(camera: cameraManager, enabled: visiblePreview)
                .ignoresSafeArea()
                .allowsHitTesting(false)
            if !visiblePreview { Color.black.ignoresSafeArea() }
            ShootingOverlay(tools: shootingTools, stream: streamManager, visible: visiblePreview)

            // Layer 2: Camera status with the reason and a log when the camera is not running;
            // otherwise the stream address when the preview is turned off.
            if !cameraManager.isRunning {
                cameraStatusView
            } else if !visiblePreview {
                centerStatusView
                    .padding(.leading, showsPerformance && !portrait ? performanceWidth + 16 : 0)
                    .padding(.trailing, showsPerformance || portrait ? 88 : 0)
            } else if horizonEnabled && scenePhase == .active {
                HorizonLevel(sensor: cameraManager.motion, portrait: portrait)
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
            }

            // Layer 3-6: UI overlay
            if isUiVisible {
                VStack(spacing: 0) {
                    topBar(portrait: portrait)
                    Spacer()
                    if activeControl != nil {
                        rulerSlider
                    }
                    bottomBar(portrait: portrait)
                }
                .id(uiLangId)
            }

            if streamManager.clientDisconnected {
                alertBorderOverlay.allowsHitTesting(false)
            }
            startStopButton
        }
        .statusBarHidden(true)
        .preferredColorScheme(.dark)
        .onChange(of: cameraManager.exposure) { _ in
            if activeControl == "ev" { activeControl = nil }
        }
        .onChange(of: cameraManager.activeLensID) { _ in activeControl = nil }
        .overlay(alignment: .topLeading) {
            HStack(alignment: .top, spacing: 8) {
                VStack(alignment: .leading, spacing: 4) {
                    if showsPerformance { perfOverlay }
                    SyncBadge().id(uiLangId)
                }
                if let file = streamManager.savedMovie {
                    Text(LocalizedMessage("disk_saved", detail: file).text)
                        .font(.caption.bold()).lineLimit(2).foregroundColor(.white)
                        .padding(8).background(.black.opacity(0.75), in: Capsule())
                }
                if !warnings.isEmpty {
                    Text(warnings.joined(separator: " · "))
                        .font(.caption.bold()).foregroundColor(.white)
                        .multilineTextAlignment(.center)
                        .padding(7).background(Color.red.opacity(0.85), in: Capsule())
                        .frame(maxWidth: 420)
                        .frame(maxWidth: .infinity)
                }
            }
            .padding(.top, portrait ? 92 : 52)
            .padding(.horizontal, 8)
            .allowsHitTesting(false)
        }
        .overlay {
            if showImageSettings {
                ImageSettings(camera: cameraManager, device: activeLens,
                              canHDR: codec == "h265" && activeLens.map {
                                  cameraManager.supportsHDR($0, fps: Int(fps) ?? 30)
                              } == true, streaming: streamManager.isServerRunning,
                              useManualSettings: { useManualSettings(restoreExposure: false) }) {
                    showImageSettings = false
                }
                .id(uiLangId)
            }
        }
        .overlay {
            if showNetworkDialog {
                networkDialogOverlay(portrait: portrait)
            }
        }
        .overlay {
            if showHelpDialog {
                helpDialogOverlay
            }
        }
        .sheet(isPresented: $showCapturePresets) {
            NavigationView { CapturePresets() }.navigationViewStyle(.stack)
        }
        .overlay {
            if showCopiedToast {
                VStack {
                    Spacer()
                    Text(L.tr("url_copied"))
                        .font(.caption)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 8)
                        .background(.ultraThinMaterial)
                        .cornerRadius(8)
                        .padding(.bottom, 80)
                }
                .allowsHitTesting(false)
                .transition(.opacity)
                .onAppear {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                        showCopiedToast = false
                    }
                }
            }
        }
        .overlay(alignment: .bottom) {
            if showingLANNotice && scenePhase == .active {
                LANSharingNotice(pending: $showingLANNotice)
                    .padding(.bottom, 72)
                    .allowsHitTesting(false)
            }
        }
        .sheet(isPresented: $editingCameraName) {
            RecordingNameEditor(title: consoleText("相机名称", "Camera name"),
                hint: SyncService.shared.cameraID, value: RecordingNames.cameraName) { RecordingNames.cameraName = $0 }
        }
        .sheet(isPresented: $shootingTools.details) {
            ShootingStatus(stream: streamManager, tools: shootingTools)
        }
        .overlay {
            if shootingTools.locked {
                ZStack {
                    Color.black.opacity(shootingTools.dim ? 1 : 0.18).ignoresSafeArea()
                    Text(consoleText("长按解除锁定","Hold to unlock")).foregroundColor(shootingTools.dim ? .gray : .white)
                }.contentShape(Rectangle()).onLongPressGesture { shootingTools.unlock() }
            }
        }
        .onDisappear { shootingTools.unlock() }
        .onAppear {
            UIApplication.shared.isIdleTimerDisabled = true
            interfaces = Utils.addresses()
            if scenePhase == .active { startCameraService() }

            // Preview does not need microphone access.
            cameraManager.ensureAuthorized(includeAudio: false) { granted in
                if granted && role == "camera" { startCameraPreview() }
            }
        }
        .onReceive(Timer.publish(every: 4, on: .main, in: .common).autoconnect()) { _ in
            guard showNetworkDialog || !streamManager.isServerRunning else { return }
            let current = Utils.addresses()
            if current.map(\.label) != interfaces.map(\.label) { interfaces = current }
        }
        .task(id: StorageCheck(bookmark: movieBookmark, foreground: scenePhase == .active)) {
            streamManager.movieStorage = nil
            // Both output modes report the selected recording volume. Poll
            // once for all LAN viewers, never from an HTTP or capture callback.
            guard role == "camera", scenePhase == .active else { return }
            let folder = MovieFolder.current
            while !Task.isCancelled {
                let revision = streamManager.movieStorageRevision
                let storage = await Task.detached(priority: .utility) { folder.inspect() }.value
                guard !Task.isCancelled else { return }
                if revision == streamManager.movieStorageRevision && streamManager.movieStorage != storage {
                    streamManager.movieStorage = storage
                }
                try? await Task.sleep(nanoseconds: 5_000_000_000)
            }
        }
        .confirmationDialog(L.tr(streamManager.movieFolderIssue ?? "disk_pick"), isPresented: $askingDestination, titleVisibility: .visible) {
            if streamManager.movieFolderReady {
                Button(L.tr("disk_start") + " · " + (UUID(uuidString: movieFolder) == nil ? movieFolder : L.tr("disk_external"))) { applySettingsAndStart() }
            }
            Button(L.tr("disk_pick")) { startAfterPicking = true; pickingFolder = true }
            Button(L.tr("cancel"), role: .cancel) {}
        }
        .fileImporter(isPresented: $pickingFolder, allowedContentTypes: [.folder]) { result in
            defer { startAfterPicking = false }
            do {
                try selectMovieFolder(result.get())
                if startAfterPicking && !streamManager.isServerRunning { applySettingsAndStart() }
            }
            catch where (error as NSError).code == NSUserCancelledError { }
            catch { streamManager.movieResult = LocalizedMessage("disk_error") }
        }
        .alert(streamManager.movieResult?.text ?? "", isPresented: Binding(
            get: { streamManager.movieResult != nil }, set: { if !$0 { streamManager.movieResult = nil } }
        )) { Button("OK") { streamManager.movieResult = nil } }
        .onChange(of: scenePhase) { phase in
            if phase != .active { shootingTools.unlock() }
            cameraManager.setCameraForeground(phase == .active)
            if phase == .active {
                isUiVisible = true
                startCameraService()
                cameraManager.resumeAfterForeground()
            } else if phase == .background {
                streamManager.endForegroundControl()
                if streamManager.recording { streamManager.stopServer() }
                if !streamManager.isServerRunning { SyncService.shared.pause() }
            }
        }
        .onChange(of: streamManager.remoteSettingsRevision) { _ in
            let s = SettingsManager.shared
            resolution = s.resolution
            fps = String(s.fps)
            gop = String(s.gop)
            streamMode = s.streamMode
            codec = s.videoCodec
            adaptive = s.adaptiveBitrate
        }
        .onReceive(cameraManager.$cameraCaps) { _ in
            // The camera may have replaced an unsupported saved resolution; keep RES in sync
            resolution = SettingsManager.shared.resolution
            fps = String(SettingsManager.shared.fps)
            syncRecommendation()
        }
        .onChange(of: cameraManager.hdr) { _ in syncRecommendation() }
        .onChange(of: cameraManager.exposureNotice) { notice in
            if notice != nil, let expected = streamMode.exposure(fps: SettingsManager.shared.fps),
               cameraManager.exposure != expected { useManualSettings() }
        }
    }

    private func syncRecommendation() {
        let s = SettingsManager.shared
        guard s.streamMode != .manual else { return }
        if !streamManager.isServerRunning { s.applyRecommendation(hdr: cameraManager.hdr) }
        gop = String(s.gop)
        codec = s.videoCodec
        adaptive = s.adaptiveBitrate
    }

    private func useManualSettings(restoreExposure: Bool = true) {
        guard streamMode != .manual else { return }
        streamMode = .manual
        SettingsManager.shared.streamMode = .manual
        cameraManager.restoreManualSettings(exposure: restoreExposure)
    }

    private func canSelect(_ mode: StreamMode) -> Bool {
        guard let exposure = mode.exposure(fps: SettingsManager.shared.fps) else { return true }
        return (!streamManager.isServerRunning || codec == "h265") &&
            cameraManager.exposureLimits.allows(exposure)
    }

    private func selectMode(_ mode: StreamMode) {
        guard mode != streamMode, canSelect(mode) else { return }
        let s = SettingsManager.shared
        activeControl = nil
        guard let exposure = mode.exposure(fps: s.fps) else {
            useManualSettings()
            return
        }
        s.streamMode = mode
        streamMode = mode
        let reset = s.applyRecommendation(hdr: cameraManager.hdr)
        cameraManager.setOIS(false, persist: false)
        if cameraManager.exposure != exposure { cameraManager.setExposure(exposure, persist: false) }
        syncRecommendation()
        streamManager.applyEncoderSettings(resetNetwork: reset)
    }

    // MARK: - Camera Status (camera not running: reason, actions, log)

    private var cameraStatusView: some View {
        VStack(spacing: 12) {
            if let error = cameraManager.cameraError {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(.system(size: 28))
                    .foregroundColor(.yellow)
                Text(error.text)
                    .font(.system(size: 15, weight: .medium))
                    .foregroundColor(.white)
                    .multilineTextAlignment(.center)
                    .frame(maxWidth: 520)
                HStack(spacing: 12) {
                    if cameraManager.cameraErrorIsPermission {
                        Button(L.tr("cam_open_settings")) {
                            if let url = URL(string: UIApplication.openSettingsURLString) {
                                UIApplication.shared.open(url)
                            }
                        }
                        .buttonStyle(.borderedProminent)
                    }
                    Button(L.tr("cam_retry")) { cameraManager.retry() }
                        .buttonStyle(.bordered)
                }
            } else {
                ProgressView().tint(.white)
                Text(L.tr("cam_starting"))
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.6))
            }

            Button(showCameraLog ? L.tr("cam_hide_log") : L.tr("cam_show_log")) {
                showCameraLog.toggle()
            }
            .font(.caption)
            .foregroundColor(.white.opacity(0.7))

            if showCameraLog {
                ScrollView {
                    VStack(alignment: .leading, spacing: 2) {
                        ForEach(Array(cameraManager.diagnostics.enumerated()), id: \.offset) { _, line in
                            Text(line)
                                .font(.system(size: 10, design: .monospaced))
                                .foregroundColor(.white.opacity(0.8))
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                    .padding(8)
                }
                .frame(maxWidth: 560, maxHeight: 160)
                .background(Color.white.opacity(0.08))
                .cornerRadius(6)
                Button(L.tr("cam_copy_log")) {
                    UIPasteboard.general.string = cameraManager.diagnostics.joined(separator: "\n")
                    showCopiedToast = true
                }
                .font(.caption)
            }
        }
        .padding()
    }

    // MARK: - Center Status (idle / preview off)

    private var centerStatusView: some View {
        VStack(spacing: 12) {
            if recordToDisk {
                movieBadge
                if streamManager.recording {
                    Text(streamManager.movieName).font(.caption.monospaced()).foregroundColor(.secondary)
                }
            } else if streamManager.isServerRunning {
                Text(verbatim: streamManager.streamUrl)
                    .font(.system(size: 18, design: .monospaced))
                    .lineLimit(2).minimumScaleFactor(0.7).multilineTextAlignment(.center)
                    .foregroundColor(.white.opacity(0.6))
                    .onTapGesture {
                        UIPasteboard.general.string = streamManager.streamUrl
                        showCopiedToast = true
                    }
                if let client = streamManager.clientIp {
                    Text("● \(client)")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(Theme.liveGreen)
                }
                TransportBadge(mode: streamManager.transportMode, size: 14)
            } else {
                // Show placeholder URL when server is not running
                let settings = SettingsManager.shared
                let ip = settings.bindIP.isEmpty ? Utils.getIPAddress() : settings.bindIP
                let placeholderUrl = "rtsp://\(ip):\(settings.rtspPort)\(settings.rtspPath)"
                
                Text(verbatim: placeholderUrl)
                    .font(.system(size: 16, design: .monospaced))
                    .lineLimit(2).minimumScaleFactor(0.7).multilineTextAlignment(.center)
                    .foregroundColor(.white.opacity(0.4))
                    .onTapGesture {
                        UIPasteboard.general.string = placeholderUrl
                        showCopiedToast = true
                    }
                
                Text(L.tr("press_to_start"))
                    .font(.caption)
                    .foregroundColor(.white.opacity(0.3))
            }
        }
        .padding(.horizontal, showsPerformance ? 12 : 28)
        .padding(.vertical, 18)
        .background(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .fill(Color(white: 0.08).opacity(0.75))
                .overlay(
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .stroke(Theme.hairline, lineWidth: 1)
                )
        )
    }

    // MARK: - Top Bar

    private var parameterBar: some View {
        HStack(spacing: 0) {
            ParamMenu(title: "RES",
                      options: resolutionOptions.map { $0.resolutionKey },
                      selection: $resolution,
                      disabled: streamManager.recording || cameraManager.hdr || streamManager.isClientConnected || streamManager.previewPlaying || streamManager.isStopping || cameraManager.changingLens,
                      optionLabel: { resolutionLabel($0, expanded: true) },
                      buttonLabel: { resolutionLabel($0, expanded: false) }) { val in
                SettingsManager.shared.resolution = val
                streamManager.applyCaptureSettings()
                syncRecommendation()
                fps = String(SettingsManager.shared.fps)
            }
            VerticalDivider()
            ParamMenu(title: "BITRATE", options: bitrates.map { "\($0) Mbps" },
                      selection: Binding(get: {
                          let s = SettingsManager.shared
                          return "\(recordToDisk ? s.recordingBitrate : s.bitrate) Mbps"
                      }, set: { _ in }), disabled: streamManager.recording || streamManager.isStopping,
                      menuHeading: (recordToDisk ? "MP4" : "RTSP") + " · ≤ \(bitrateLimit) Mbps", onSelect: { val in
                guard let rate = Int(val.components(separatedBy: " ")[0]), rate <= bitrateLimit else { return }
                if recordToDisk {
                    SettingsManager.shared.recordingBitrate = rate
                    streamManager.remoteSettingsRevision &+= 1
                } else {
                    useManualSettings()
                    SettingsManager.shared.bitrate = rate
                    streamManager.remoteSettingsRevision &+= 1
                    streamManager.applyEncoderSettings(resetNetwork: true)
                }
            })
            VerticalDivider()
            ParamMenu(title: "FPS", options: fpsList, selection: $fps,
                      isActive: true, disabled: streamManager.recording || streamManager.isStopping || cameraManager.changingLens, onSelect: { val in
                SettingsManager.shared.fps = Int(val) ?? 30
                streamManager.applyCaptureSettings()
                syncRecommendation()
            })
            VerticalDivider()
            ParamMenu(title: "GOP", options: gopList, selection: $gop, onSelect: { val in
                useManualSettings()
                SettingsManager.shared.gop = Int(val) ?? 30
                streamManager.applyEncoderSettings(resetNetwork: false)
            })
            VerticalDivider()
            ParamMenu(title: "CODEC", options: codecs.map { $0.uppercased() },
                      selection: Binding(
                        get: { codec.uppercased() },
                        set: { codec = $0.lowercased() }
                      ),
                      disabled: streamManager.isServerRunning || cameraManager.hdr || cameraManager.changingLens, onSelect: { val in
                useManualSettings()
                SettingsManager.shared.videoCodec = val.lowercased()
            })
        }
        .lineLimit(1)
        .minimumScaleFactor(0.7)
    }

    private var cameraActions: some View {
        HStack(spacing: 0) {
            if recordToDisk {
                Menu { outputChoices } label: { movieBadge }
                    .disabled(streamManager.isServerRunning || streamManager.isStopping)
            } else {
                cameraAddress
            }
            Spacer(minLength: 8)

            // Right: icon buttons
            HStack(spacing: 4) {
                // Preview toggle
                topBarButton(
                    icon: visiblePreview ? "eye.fill" : "eye.slash.fill",
                    isActive: visiblePreview,
                    disabled: streamManager.pausePreview
                ) {
                    previewEnabled.toggle()
                    SettingsManager.shared.previewEnabled = previewEnabled
                }
                .accessibilityLabel(L.tr("h_camera_preview"))

                lensMenu
                    .accessibilityLabel(L.tr("h_flip"))

                topBarButton(icon: "network", isActive: streamManager.previewPlaying) {
                    showNetworkDialog = true
                }
                .accessibilityLabel(L.tr("h_network"))

                moreMenu
            }
            .fixedSize(horizontal: true, vertical: false)
        }
    }

    private func topBar(portrait: Bool) -> some View {
        Group {
            if portrait {
                VStack(spacing: 6) {
                    cameraActions
                    parameterBar
                }
            } else {
                HStack(spacing: 8) {
                    parameterBar
                    Spacer(minLength: 0)
                    cameraActions
                }
            }
        }
        .padding(.horizontal, 10)
        .padding(.top, 6)
        .padding(.bottom, 18)
        .background(Theme.topScrim.ignoresSafeArea(edges: .top))
    }

    // Keep the local address separate from receiver details and URL paths.
    private var cameraAddress: some View {
        let running = streamManager.isServerRunning
        let endpoint = running ? URLComponents(string: streamManager.streamUrl) : nil
        let selected = SettingsManager.shared.bindIP
        let ip = endpoint?.host ?? (selected.isEmpty ? interfaces.first?.ip : selected)
        let port = endpoint?.port ?? SettingsManager.shared.rtspPort
        return Button {
            if running {
                UIPasteboard.general.string = streamManager.streamUrl
                showCopiedToast = true
            } else {
                showNetworkDialog = true
            }
        } label: {
            VStack(spacing: 2) {
                Text(verbatim: ip.map { "\($0):\(port)" } ?? L.tr("network_settings"))
                    .font(.system(size: 14, weight: .bold, design: .monospaced))
                    .foregroundColor(.white).lineLimit(1).minimumScaleFactor(0.55)
                HStack(spacing: 5) {
                    if running { TransportBadge(mode: streamManager.transportMode, size: 10) }
                    if let client = streamManager.clientIp {
                        Text("→ " + client).font(.system(size: 10, design: .monospaced))
                            .foregroundColor(Theme.liveGreen).lineLimit(1).minimumScaleFactor(0.6)
                    } else {
                        Text(L.tr("camera_address")).font(.system(size: 10)).foregroundColor(.secondary)
                    }
                }
            }
            .padding(.horizontal, 6)
            .frame(maxWidth: 226, minHeight: 40)
            .background(.black.opacity(0.5), in: RoundedRectangle(cornerRadius: 10))
            .overlay(RoundedRectangle(cornerRadius: 10).stroke(Theme.hairline))
        }
        .buttonStyle(.plain)
        .accessibilityHint(L.tr(running ? "copy_url" : "network_settings"))
    }

    private func selectMovieFolder(_ url: URL?) throws {
        guard !streamManager.isServerRunning && !streamManager.isStopping else { return }
        let previous = MovieFolder.current.bookmark
        try MovieFolder.select(url)
        if previous != MovieFolder.current.bookmark { streamManager.movieStorage = nil }
        recordToDisk = true
        streamManager.networkError = nil
    }

    private var movieBadge: some View {
        let time = streamManager.movieSeconds
        let status = streamManager.isStopping ? L.tr("disk_finishing") :
            (streamManager.movieName.isEmpty ? L.tr("disk_starting") :
                String(format: "● REC  %02d:%02d:%02d", time / 3600, time / 60 % 60, time % 60))
        return VStack(spacing: 2) {
            Text(streamManager.recording || streamManager.isStopping ? status + "  #\(streamManager.moviePart)" :
                 "MP4 · " + (UUID(uuidString: movieFolder) == nil ? movieFolder : L.tr("disk_external")))
                .font(.system(size: 13, weight: .bold, design: .monospaced))
                .foregroundColor(streamManager.recording ? Theme.liveRed : .white)
            if let issue = streamManager.movieFolderIssue {
                Text(L.tr(issue)).font(.caption2).foregroundColor(.orange)
            } else {
                Text(streamManager.movieSpace.map { L.tr("disk_free") + " " + $0.label } ?? L.tr("disk_unknown"))
                    .font(.caption2).foregroundColor(.white.opacity(0.85))
            }
        }
        .lineLimit(1).minimumScaleFactor(0.6).padding(.horizontal, 8)
        .frame(maxWidth: 226, minHeight: 40)
        .background(.black.opacity(0.55), in: RoundedRectangle(cornerRadius: 10))
    }

    @ViewBuilder private var outputChoices: some View {
        Button { recordToDisk = false; streamManager.networkError = nil } label: {
            Label(L.tr("disk_rtsp"), systemImage: recordToDisk ? "network" : "checkmark")
        }
        Button {
            do { try selectMovieFolder(nil) }
            catch { streamManager.movieResult = LocalizedMessage("disk_error") }
        } label: { Label(L.tr("disk_phone"), systemImage: recordToDisk && MovieFolder.current.bookmark == nil ? "checkmark" : "iphone") }
        if MovieFolder.current.bookmark != nil {
            Button { recordToDisk = true } label: {
                Label(movieFolder, systemImage: recordToDisk ? "checkmark" : "folder")
            }
        }
        Button { startAfterPicking = false; pickingFolder = true } label: { Label(L.tr("disk_pick"), systemImage: "externaldrive") }
        Menu {
            ForEach(MovieSegment.allCases, id: \.rawValue) { option in
                Button {
                    if !streamManager.isServerRunning && !streamManager.isStopping { movieSegment = option.rawValue }
                } label: {
                    if movieSegment == option.rawValue { Label(option.title, systemImage: "checkmark") }
                    else { Text(option.title) }
                }
            }
        } label: {
            Label(L.tr("disk_segment") + " · " + (MovieSegment(rawValue: movieSegment) ?? .gb2).title, systemImage: "scissors")
        }
    }

    private var moreMenu: some View {
        Menu {
            ShootingMenu(tools: shootingTools, camera: cameraManager)
            Button { editingCameraName = true } label: {
                Label(consoleText("相机名称", "Camera name") + " · " + RecordingNames.cameraName, systemImage: "tag")
            }.disabled(streamManager.isServerRunning || streamManager.isStopping || streamManager.finishingMovie)
            Button {
                guard !streamManager.isServerRunning, !streamManager.isStopping, !streamManager.finishingMovie else { return }
                streamManager.endForegroundControl()
                SyncService.shared.pause()
                role = "console"
                cameraManager.stop()
            } label: {
                Label(consoleText("多机控制台", "Multi-camera console"), systemImage: "rectangle.split.2x1")
            }.disabled(streamManager.isServerRunning || streamManager.isStopping || streamManager.finishingMovie)
            Menu { outputChoices } label: {
                Label(L.tr("disk_output") + (recordToDisk ? " · MP4" : " · RTSP"), systemImage: "arrow.up.forward.app")
            }.disabled(streamManager.isServerRunning || streamManager.isStopping)
            Menu {
                Picker(L.tr("capture_orientation"), selection: Binding(
                    get: { cameraManager.framing.mode }, set: cameraManager.setOrientation
                )) {
                    ForEach(CaptureOrientation.allCases, id: \.self) { mode in
                        Text(mode.title).tag(mode)
                    }
                }
            } label: {
                let framing = cameraManager.framing
                let title = framing.mode == .auto ? framing.mode.title + " · " + framing.direction.orientation.title : framing.mode.title
                Label(L.tr("capture_orientation") + " · " + title, systemImage: "rectangle.portrait.rotate")
            }
            .disabled(streamManager.isServerRunning || streamManager.isStopping || cameraManager.changingLens)
            Menu {
                Toggle(L.tr("h_horizon"), isOn: $horizonEnabled)
                Toggle(L.tr("rotate_180"), isOn: Binding(
                    get: { cameraManager.rotated180 }, set: cameraManager.setRotated180))
                Toggle(L.tr("h_perf"), isOn: Binding(
                    get: { perfEnabled },
                    set: { perfEnabled = $0; SettingsManager.shared.perfMonitorEnabled = $0 }
                ))
            } label: { Label(L.tr("display_menu"), systemImage: "rectangle.on.rectangle") }
            Menu {
                Toggle(L.tr("h_audio"), isOn: Binding(
                    get: { audioEnabled },
                    set: { audioEnabled = $0; SettingsManager.shared.audioEnabled = $0 }
                ))
                .disabled(streamManager.isServerRunning)
                Toggle(L.tr("h_flash"), isOn: Binding(
                    get: { cameraManager.isTorchOn },
                    set: { if $0 != cameraManager.isTorchOn { cameraManager.toggleTorch() } }
                ))
                .disabled(!cameraManager.cameraCaps.torch || cameraManager.changingLens)
            } label: { Label(L.tr("devices_menu"), systemImage: "mic") }
            Menu {
                Picker(L.tr("language_menu"), selection: Binding(
                    get: { SettingsManager.shared.language }, set: setLanguage
                )) {
                    Text(L.tr("language_auto")).tag("auto")
                    Text("中文").tag("zh")
                    Text("English").tag("en")
                }
            } label: { Label(L.tr("language_menu"), systemImage: "globe") }
            Button { showCapturePresets = true } label: {
                Label(consoleText("拍摄预设", "Capture presets"), systemImage: "slider.horizontal.3")
            }
            Button { showHelpDialog = true } label: {
                Label(L.tr("help"), systemImage: "questionmark.circle")
            }
        } label: {
            Image(systemName: "ellipsis.circle")
                .font(.system(size: 19, weight: .medium))
                .foregroundColor(cameraManager.isTorchOn ? Theme.accent : .white)
                .frame(width: 38, height: 38)
                .contentShape(Rectangle())
        }
        .accessibilityLabel(L.tr("more_menu"))
    }

    private func topBarButton(icon: String, isActive: Bool = false, disabled: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 15, weight: .medium))
                .foregroundColor(isActive ? Theme.accent : .white.opacity(0.85))
                .frame(width: 38, height: 38)
                .background(Circle().fill(isActive ? Theme.accent.opacity(0.18) : .clear))
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .disabled(disabled)
        .opacity(disabled ? 0.35 : 1.0)
    }

    // MARK: - Bottom Bar

    private var lensControls: some View {
        HStack(spacing: 0) {
            ControlButton(label: L.tr("h_zoom"), value: String(format: "%.1fx", cameraManager.zoomFactor),
                          isActive: activeControl == "zoom") {
                toggleControl("zoom")
            }
            .disabled(minZoom >= maxZoom)
            ControlButton(label: L.tr("bar_ev"), value: String(format: "%+.1f", cameraManager.exposureBias),
                          isActive: activeControl == "ev") {
                toggleControl("ev")
            }
            .disabled(!cameraManager.exposure.supportsBias || cameraManager.cameraCaps.minEV >= cameraManager.cameraCaps.maxEV)
            ControlButton(label: L.tr("h_focus"), value: L.tr(isManualFocus ? "control_manual" : "control_auto"),
                          isActive: activeControl == "focus") {
                toggleControl("focus")
            }
            .disabled(!cameraManager.cameraCaps.manualFocus)
            whiteBalanceMenu
        }
    }

    private var captureControls: some View {
        HStack(spacing: 0) {
            ControlButton(label: L.tr("bar_stabilize"),
                          value: L.tr(cameraManager.isOISEnabled && cameraManager.cameraCaps.stabilization ? "control_on" : "control_off")) {
                let enable = !cameraManager.isOISEnabled
                useManualSettings()
                cameraManager.setOIS(enable)
            }
            .disabled(!cameraManager.cameraCaps.stabilization)
            .accessibilityHint(L.tr("d_stabilize"))
            imageMenu
            recommendationMenu.disabled(streamManager.recording)
            ControlButton(label: L.tr("bar_rate"), value: L.tr(adaptive ? "rate_adaptive" : "rate_target")) {
                useManualSettings()
                adaptive.toggle()
                SettingsManager.shared.adaptiveBitrate = adaptive
                streamManager.applyEncoderSettings(resetNetwork: true)
            }
            .accessibilityHint(L.tr("d_rate"))
        }
    }

    private func bottomBar(portrait: Bool) -> some View {
        Group {
            if portrait {
                VStack(spacing: 0) {
                    lensControls
                    captureControls
                }
            } else {
                HStack(spacing: 0) {
                    lensControls
                    captureControls
                }
            }
        }
        .frame(height: portrait ? 92 : 48)
        .padding(.horizontal, 8)
        .padding(.top, 22)
        .padding(.bottom, 8)
        .background(Theme.bottomScrim.ignoresSafeArea(edges: .bottom))
    }
    
    private func modeSummary(_ mode: StreamMode) -> String {
        let s = SettingsManager.shared
        guard let profile = s.profile(for: mode, hdr: cameraManager.hdr),
              let exposure = mode.exposure(fps: s.fps) else { return L.tr("profile_keep") }
        return "\(s.profileBitrate(profile, local: recordToDisk)) Mbps · GOP \(profile.gop) · \(exposure.localizedLabel)"
    }

    private var recommendationMenu: some View {
        Menu {
            ForEach(StreamMode.allCases, id: \.self) { mode in
                Button { selectMode(mode) } label: {
                    Text(L.tr("profile_" + mode.rawValue))
                    Text(modeSummary(mode))
                    if mode == streamMode { Image(systemName: "checkmark") }
                }
                .disabled(!canSelect(mode))
            }
            if streamManager.isServerRunning && codec != "h265" {
                Text(L.tr("profile_stop_h264"))
            }
        } label: {
            ControlLabel(label: L.tr("recommend") + " ▾", value: L.tr("profile_" + streamMode.rawValue),
                         isActive: streamMode != .manual)
        }
        .disabled(!cameraManager.isRunning || cameraManager.changingLens || streamManager.isStopping)
        .accessibilityHint(L.tr("d_recommend"))
    }

    private var whiteBalanceMenu: some View {
        Menu {
            ForEach(availableWbPresets, id: \.self) { mode in
                Button {
                    cameraManager.applyWhiteBalancePreset(mode)
                } label: {
                    Text(wbDisplayLabel(mode))
                    if mode == cameraManager.currentWBMode { Image(systemName: "checkmark") }
                }
            }
            if availableWbPresets == ["AUTO"] {
                Text(L.tr("wb_auto_only"))
                if cameraManager.autoLens, let lens = activeLens?.activePrimaryConstituent,
                   lens.isLockingWhiteBalanceWithCustomDeviceGainsSupported,
                   cameraManager.supportsStream(lens) {
                    Button(L.tr("wb_use_lens") + " · " + cameraManager.lensName(lens).text) {
                        cameraManager.selectLens(lens, streaming: streamManager.isServerRunning)
                    }
                }
            }
        } label: {
            VStack(spacing: 2) {
                Text(L.tr("bar_wb") + " ▾").font(.system(size: 10, weight: .semibold)).foregroundColor(.white)
                Text(wbDisplayLabel(cameraManager.currentWBMode))
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundColor(Theme.accent).lineLimit(1).minimumScaleFactor(0.6)
            }
            .frame(maxWidth: .infinity, minHeight: 44)
            .contentShape(Rectangle())
        }
        .accessibilityLabel(L.tr("white_balance"))
        .disabled(cameraManager.changingLens || streamManager.isStopping)
    }

    // MARK: - Alert Border (Client Disconnect)
    
    private var alertBorderOverlay: some View {
        ZStack {
            // Animated red border that flashes
            RoundedRectangle(cornerRadius: 0)
                .stroke(Color.red, lineWidth: 4)
                .ignoresSafeArea()
                .opacity(alertBorderOpacity)
                .animation(
                    Animation.easeInOut(duration: 0.8)
                        .repeatForever(autoreverses: true),
                    value: alertBorderOpacity
                )
        }
        .onAppear {
            alertBorderOpacity = 1.0
        }
        .onDisappear {
            alertBorderOpacity = 0.0
        }
    }
    
    @State private var alertBorderOpacity: Double = 0.0
    
    // MARK: - Help Dialog
    
    private static let appVersion = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
    private static let appBuild = Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "?"
    private static let repository = URL(string: "https://github.com/void-soul/rtsp-camera")

    private var helpDialogOverlay: some View {
        ZStack {
            Color.black.opacity(0.4)
                .ignoresSafeArea()
                .onTapGesture { showHelpDialog = false }
            
            VStack(spacing: 0) {
                Text(L.tr("help"))
                    .font(.headline)
                    .padding()

                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(verbatim: "\(L.tr("app_version")) \(Self.appVersion) · \(L.tr("app_build")) \(Self.appBuild)")
                                .fontWeight(.semibold)
                            if let url = Self.repository {
                                Button {
                                    if streamManager.isServerRunning || streamManager.isStopping || streamManager.finishingMovie {
                                        UIPasteboard.general.string = url.absoluteString
                                        showCopiedToast = true
                                    } else {
                                        UIApplication.shared.open(url)
                                    }
                                } label: {
                                    Text(verbatim: url.absoluteString).underline()
                                }
                                .accessibilityLabel(L.tr("repository"))
                            }
                        }
                        .font(.footnote)
                        Divider()
                        helpItem(L.tr("h_camera_preview"), L.tr("d_camera_preview"))
                        helpItem(L.tr("h_start_stop"),     L.tr("d_start_stop"))
                        helpItem(L.tr("h_resolution"),     L.tr("d_resolution"))
                        helpItem(L.tr("recommend"), L.tr("d_recommend"))
                        helpItem(L.tr("h_bitrate"),        L.tr("d_bitrate"))
                        helpItem(L.tr("h_fps"),            L.tr("d_fps"))
                        helpItem(L.tr("h_gop"),            L.tr("d_gop"))
                        helpItem(L.tr("h_codec"),          L.tr("d_codec"))
                        helpItem(L.tr("h_zoom"),           L.tr("d_zoom"))
                        helpItem(L.tr("h_exposure"),       L.tr("d_exposure"))
                        helpItem(L.tr("motion_tab"),       L.tr("motion_help"))
                        helpItem(L.tr("shutter"),          L.tr("fixed_help"))
                        helpItem(L.tr("flicker"),          L.tr("flicker_help"))
                        helpItem(L.tr("h_focus"),          L.tr("d_focus"))
                        helpItem(L.tr("h_wb"),             L.tr("d_wb"))
                        helpItem(L.tr("bar_stabilize"), L.tr("d_stabilize"))
                        helpItem(L.tr("bar_rate"), L.tr("d_rate"))
                        helpItem(L.tr("h_audio"),          L.tr("d_audio"))
                        helpItem(L.tr("h_flash"),          L.tr("d_flash"))
                        helpItem(L.tr("h_flip"),           L.tr("d_flip"))
                        helpItem(L.tr("h_preview_off"),    L.tr("d_preview_off"))
                        helpItem(L.tr("capture_orientation"), L.tr("d_orientation"))
                        helpItem(L.tr("h_horizon"),        L.tr("d_horizon"))
                        helpItem(L.tr("h_perf"),           L.tr("d_perf"))
                        helpItem(L.tr("h_network"),        L.tr("d_network"))
                    }
                    .padding(.horizontal, 16)
                }

                Divider()

                Button(L.tr("close")) { showHelpDialog = false }
                    .padding()
            }
            .background(Color(.systemBackground))
            .cornerRadius(12)
            .frame(maxWidth: 360, maxHeight: 400)
            .padding(.vertical, 8)
        }
    }
    
    private func helpItem(_ title: String, _ description: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.system(size: 12, weight: .semibold))
                .foregroundColor(.primary)
            Text(description)
                .font(.system(size: 11))
                .foregroundColor(.secondary)
        }
    }

    // MARK: - Ruler Slider (replaces RulerWheelView)

    private var rulerSlider: some View {
        HStack(spacing: 8) {
            if activeControl == "zoom" {
                Text(String(format: "%.1fx", minZoom))
                    .font(.caption2).foregroundColor(.white.opacity(0.6))
                Slider(value: Binding(get: { cameraManager.zoomFactor }, set: cameraManager.setZoom),
                       in: minZoom...maxZoom)
                Text(String(format: "%.1fx", cameraManager.zoomFactor))
                    .font(.caption2).foregroundColor(.white.opacity(0.6))
                    .frame(width: 36)
            } else if activeControl == "ev" {
                Text(String(format: "%.1f", cameraManager.cameraCaps.minEV))
                    .font(.caption2).foregroundColor(.white.opacity(0.6))
                Slider(value: Binding(get: { cameraManager.exposureBias }, set: cameraManager.setExposureBias),
                       in: cameraManager.cameraCaps.minEV...cameraManager.cameraCaps.maxEV)
                Text(String(format: "%+.1f", cameraManager.cameraCaps.maxEV))
                    .font(.caption2).foregroundColor(.white.opacity(0.6))
                    .frame(width: 28)
            } else if activeControl == "focus" {
                HStack(spacing: 8) {
                    Button(action: toggleFocusMode) {
                        Text(L.tr(isManualFocus ? "control_manual" : "control_auto"))
                            .font(.caption2.bold())
                            .foregroundColor(.white)
                            .padding(.horizontal, 10)
                            .frame(minHeight: 32)
                            .background(isManualFocus ? Color.orange : Color.blue)
                            .clipShape(Capsule())
                    }
                    .buttonStyle(.plain)

                    if isManualFocus {
                        Text("0")
                            .font(.caption2).foregroundColor(.white.opacity(0.6))
                        Slider(value: Binding(get: { cameraManager.lensPosition }, set: cameraManager.setLensPosition),
                               in: 0...1)
                        Text("1")
                            .font(.caption2).foregroundColor(.white.opacity(0.6))
                            .frame(width: 28)
                    } else {
                        Text(L.tr("continuous_af"))
                            .font(.caption2)
                            .foregroundColor(.white.opacity(0.5))
                        Spacer()
                    }
                }
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .background(Color.black.opacity(0.67))
    }

    // MARK: - Start/Stop Button (right edge, like Android fabAction)

    private var startStopButton: some View {
        HStack {
            Spacer()
            VStack(spacing: 20) {
                Button {
                    isUiVisible.toggle()
                    activeControl = nil
                } label: {
                    Image(systemName: isUiVisible ? "chevron.down.circle" : "slider.horizontal.3")
                        .font(.system(size: 20)).frame(width: 44, height: 44)
                        .background(.black.opacity(0.6), in: Circle())
                }
                .foregroundColor(.white)
                .accessibilityLabel(L.tr(isUiVisible ? "hide_controls" : "show_controls"))
                Button(action: {
                    if streamManager.isServerRunning {
                        streamManager.stopServer()
                    } else if recordToDisk {
                        askingDestination = true
                    } else {
                        applySettingsAndStart()
                    }
                }) {
                    CameraShutter(running: streamManager.isServerRunning, size: 68)
                }
                .buttonStyle(.plain)
                .disabled(streamManager.isStopping || (!streamManager.isServerRunning && (!cameraManager.isRunning || cameraManager.changingLens || fpsList.isEmpty)))
                .accessibilityLabel(L.tr(recordToDisk ? (streamManager.recording ? "disk_stop" : "disk_start") :
                    (streamManager.isServerRunning ? "stop_stream" : "start_stream")))
            }
            .padding(.trailing, 16)
        }
        .frame(maxHeight: .infinity)
    }

    // MARK: - Performance HUD

    private var thermalStatus: (title: String, color: Color) {
        switch streamManager.thermalState {
        case .nominal: return (L.tr("temp_normal"), .green)
        case .fair: return (L.tr("temp_warm"), .yellow)
        case .serious: return (L.tr("temp_hot"), .orange)
        case .critical: return (L.tr("temp_critical"), .red)
        @unknown default: return (L.tr("temp_unknown"), .secondary)
        }
    }

    private var perfOverlay: some View {
        let status = thermalStatus
        return VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(L.tr("perf_title"))
                    .font(.system(size: 9, weight: .bold))
                    .foregroundColor(Color(red: 1.0, green: 0.84, blue: 0.0))
                    .tracking(1.0)
                Spacer(minLength: 2)
                Text("V\(Self.appVersion) (\(Self.appBuild))")
                    .font(.system(size: 8, design: .monospaced))
                    .foregroundColor(.white.opacity(0.6))
            }
            HStack(spacing: 4) {
                Image(systemName: "thermometer").accessibilityHidden(true)
                Text(status.title)
                Spacer(minLength: 2)
                if streamManager.thermalState == .critical {
                    Text(L.tr("temp_cool"))
                } else if streamManager.isServerRunning {
                    if let percent = streamManager.thermalLimitPercent {
                        Text(String(format: L.tr("temp_cap"), percent))
                    } else {
                        Text(L.tr("temp_uncapped")).foregroundColor(.white.opacity(0.8))
                    }
                }
            }
            .font(.system(size: 11, weight: .semibold))
            .foregroundColor(status.color)
            .lineLimit(1).minimumScaleFactor(0.85)
            .accessibilityElement(children: .combine)

            if streamManager.isServerRunning {
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 12) {
                        LabelValueView(label: "CPU", value: streamManager.perfCpu, color: .cyan)
                        LabelValueView(label: "MEM", value: streamManager.perfMem, color: .cyan)
                    }
                    HStack(spacing: 12) {
                        LabelValueView(label: "NET", value: streamManager.perfNet, color: .cyan)
                        LabelValueView(label: "BAT", value: streamManager.perfBat, color: .cyan)
                    }
                }
            }

            if streamManager.recording {
                Divider().background(Color.white.opacity(0.2))
                HStack(spacing: 10) {
                    LabelValueView(label: "FPS", value: String(format: "%.1f", streamManager.currentFps), color: .white)
                    LabelValueView(label: "MP4", value: String(format: "%.1f Mbps", streamManager.actualMbps), color: .cyan)
                }
            } else if streamManager.isClientConnected {
                Divider()
                    .background(Color.white.opacity(0.2))
                    .padding(.vertical, 2)
                
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 12) {
                        LabelValueView(
                            label: "FPS", 
                            value: String(format: "%.1f / %d", streamManager.currentFps, SettingsManager.shared.fps), 
                            color: streamManager.currentFps < Double(SettingsManager.shared.fps) * 0.9 ? .orange : .green
                        )
                        LabelValueView(
                            label: "ABR", 
                            value: String(format: "%.1f/%d M", streamManager.abrTargetBitrateMbps, streamManager.recording ? SettingsManager.shared.recordingBitrate : SettingsManager.shared.bitrate),
                            color: .green
                        )
                    }
                    HStack(spacing: 12) {
                        LabelValueView(
                            label: "LOSS", 
                            value: streamManager.hasReceiverReport ? String(format: "%.1f%%", streamManager.currentLossPercent) : "—",
                            color: streamManager.currentLossPercent > 2.0 ? .red : (streamManager.currentLossPercent > 0.0 ? .orange : .green)
                        )
                        LabelValueView(
                            label: "DROP", 
                            value: "\(streamManager.totalDroppedFrames)", 
                            color: streamManager.totalDroppedFrames > 0 ? .red : .white
                        )
                    }
                    HStack(spacing: 10) {
                        LabelValueView(label: "RTP", value: String(format: "%.1f M", streamManager.actualMbps), color: .cyan)
                        LabelValueView(label: "TX", value: String(format: "%.0f ms", streamManager.sendDelayMs),
                                       color: streamManager.sendDelayMs > 250 ? .orange : .cyan)
                    }
                    LabelValueView(
                        label: "SENT", 
                        value: "\(streamManager.totalSentFrames)", 
                        color: .white
                    )
                }
            }
        }
        .font(.system(size: 10, design: .monospaced))
        .padding(10)
        .frame(width: performanceWidth, alignment: .leading)
        .background(
            RoundedRectangle(cornerRadius: 8)
                .fill(Color.black.opacity(0.65))
                .overlay(
                    RoundedRectangle(cornerRadius: 8)
                        .stroke(Color.white.opacity(0.15), lineWidth: 1)
                )
        )
    }

    // MARK: - Network Dialog

    @State private var editPort = ""
    @State private var editPath = ""

    @State private var editPreviewPath = ""
    @State private var editRemotePreview = true

    private var validPaths: Bool {
        guard let main = RTSPMount.normalize(editPath) else { return false }
        guard editRemotePreview else { return true }
        guard let preview = RTSPMount.normalize(editPreviewPath) else { return false }
        return RTSPMount.distinct(main, preview)
    }

    private func streamLink(_ title: String, _ url: String) -> some View {
        Button {
            UIPasteboard.general.string = url
            showCopiedToast = true
        } label: {
            HStack {
                Text(title).font(.caption.bold()).foregroundColor(.white).fixedSize()
                Text(verbatim: url).font(.system(size: 12, design: .monospaced))
                    .lineLimit(nil).multilineTextAlignment(.leading)
                    .fixedSize(horizontal: false, vertical: true).layoutPriority(1)
                Spacer(minLength: 2)
                Image(systemName: "doc.on.doc").font(.footnote).fixedSize()
            }
            .padding(9)
            .background(Theme.chip, in: RoundedRectangle(cornerRadius: 8))
        }
    }

    @ViewBuilder private var networkFields: some View {
        HStack(spacing: 2) {
            Text(L.tr("interface")).fixedSize()
            Spacer(minLength: 0)
            Picker(L.tr("interface"), selection: $editIP) {
                Text(L.tr("all_interfaces")).tag("")
                ForEach(interfaces) { item in Text(item.label).tag(item.ip) }
                if !editIP.isEmpty && !interfaces.contains(where: { $0.ip == editIP }) {
                    Text(L.tr("no_interface") + editIP).tag(editIP)
                }
            }.pickerStyle(.menu).labelsHidden().font(.subheadline)
                .lineLimit(1).minimumScaleFactor(0.65)
        }
        HStack {
            Text(L.tr("rtsp_port")).frame(width: 96, alignment: .leading)
            TextField("9527", text: $editPort).keyboardType(.numberPad)
        }
        HStack {
            Text(L.tr("main_path")).frame(width: 96, alignment: .leading)
            TextField("/live", text: $editPath)
        }
        if #available(iOS 17.4, *) {
            HStack {
                Toggle(L.tr("preview_path"), isOn: $editRemotePreview)
                    .labelsHidden().accessibilityLabel(L.tr("preview_path"))
                Text(L.tr("preview_path"))
                TextField("/preview", text: $editPreviewPath).disabled(!editRemotePreview)
            }
        } else {
            Text(L.tr("preview_os")).font(.caption)
        }
        if !validPaths { Text(L.tr("invalid_paths")).font(.caption).foregroundColor(.orange) }
    }

    private var networkLinks: some View {
        let bound = interfaces.filter { editIP.isEmpty || editIP == $0.ip }
        return VStack(alignment: .leading, spacing: 12) {
            if bound.isEmpty {
                Text(L.tr("no_interface") + editIP).font(.callout).foregroundColor(.orange)
            }
            ForEach(bound) { item in
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text(item.name).font(.caption.monospaced()).foregroundColor(Theme.accent)
                        Text(verbatim: item.ip).font(.system(size: 18, weight: .bold, design: .monospaced))
                            .minimumScaleFactor(0.8).lineLimit(1)
                    }
                    if let port = UInt16(editPort), port > 0, let path = RTSPMount.normalize(editPath) {
                        let base = "rtsp://\(item.ip):\(port)"
                        if !recordToDisk { streamLink(L.tr("main_path"), base + path) }
                        if editRemotePreview, validPaths, let preview = RTSPMount.normalize(editPreviewPath) {
                            streamLink(L.tr("preview_path"), base + preview)
                        }
                    }
                }
            }
            if editRemotePreview { Text(L.tr("preview_help")).font(.caption).foregroundColor(.secondary) }
        }.frame(maxWidth: .infinity, alignment: .leading)
    }

    private var streamFields: some View {
        VStack(alignment: .leading, spacing: 10) { networkFields }
            .textFieldStyle(.roundedBorder)
            .textInputAutocapitalization(.never)
            .disableAutocorrection(true)
    }

    private func networkDialogOverlay(portrait: Bool) -> some View {
        let running = streamManager.isServerRunning
        return ZStack {
            Color.black.opacity(0.4)
                .ignoresSafeArea()
                .onTapGesture { showNetworkDialog = false }
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Text(L.tr("network_settings")).font(.headline)
                    Spacer()
                    if running && !streamManager.previewUrl.isEmpty {
                        let state = streamManager.previewPaused ? "preview_paused" :
                            (streamManager.previewPlaying ? "preview_live" : "preview_idle")
                        Text(L.tr(state)).font(.caption)
                            .foregroundColor(streamManager.previewPaused ? .orange : .secondary)
                    }
                }
                if portrait {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 14) {
                            if !running {
                                streamFields
                                Divider()
                            }
                            networkLinks
                        }
                    }
                } else {
                    HStack(alignment: .top, spacing: 14) {
                        if !running {
                            ScrollView { streamFields }.frame(maxWidth: 290)
                            Divider()
                        }
                        ScrollView { networkLinks }
                    }
                }
                HStack {
                    if !running {
                        Button(L.tr("cancel")) { showNetworkDialog = false }
                            .keyboardShortcut(.cancelAction)
                    }
                    Spacer()
                    Button(L.tr("ok")) {
                        if !running, let port = UInt16(editPort), port > 0, let main = RTSPMount.normalize(editPath) {
                            let s = SettingsManager.shared
                            s.bindIP = editIP
                            streamManager.networkError = nil
                            s.rtspPort = Int(port)
                            s.rtspPath = main
                            s.remotePreviewEnabled = editRemotePreview
                            if let path = RTSPMount.normalize(editPreviewPath) { s.previewPath = path }
                        }
                        showNetworkDialog = false
                    }
                    .disabled(!running && ((UInt16(editPort) ?? 0) == 0 || !validPaths))
                    .keyboardShortcut(.defaultAction)
                }
            }
            .padding(16)
            .frame(maxWidth: running ? 500 : 744, maxHeight: portrait ? 620 : 350)
            .background(Color(white: 0.09), in: RoundedRectangle(cornerRadius: 14))
            .padding(8)
        }
        .onAppear {
            interfaces = Utils.addresses()
            let s = SettingsManager.shared
            editIP = s.bindIP
            editPort = "\(s.rtspPort)"
            editPath = s.rtspPath
            editPreviewPath = s.previewPath
            if #available(iOS 17.4, *) { editRemotePreview = s.remotePreviewEnabled }
            else { editRemotePreview = false }
        }
    }

    // MARK: - Helpers
    
    private var activeLens: AVCaptureDevice? {
        cameraManager.lenses.first { $0.uniqueID == cameraManager.activeLensID }
    }

    private var imageMenu: some View {
        ControlButton(label: L.tr("bar_image") + (cameraManager.hdr ? " HDR" : ""), value: cameraManager.exposure.localizedLabel,
                      isActive: showImageSettings) {
            activeControl = nil
            showImageSettings = true
        }
        .disabled(cameraManager.changingLens || streamManager.isStopping)
    }

    private var lensMenu: some View {
        Menu {
            ForEach(cameraManager.lenses, id: \.uniqueID) { device in
                Button {
                    cameraManager.selectLens(device, streaming: streamManager.isServerRunning)
                } label: {
                    Text(cameraManager.lensName(device).text)
                    if cameraManager.activeLensID == device.uniqueID { Image(systemName: "checkmark") }
                }.disabled(!cameraManager.canSelect(device, streaming: streamManager.isServerRunning))
            }
        } label: {
            VStack(spacing: 1) {
                Image(systemName: "camera.rotate.fill").font(.caption)
                Text((cameraManager.autoLens ? "A · " : "") + (cameraManager.primaryLens?.text ?? "")).font(.system(size: 9)).lineLimit(1)
            }.foregroundColor(.white).frame(minWidth: 36, minHeight: 32)
        }
        .disabled(cameraManager.changingLens || streamManager.isStopping)
    }

    private var warnings: [String] {
        if let error = streamManager.networkError { return [error.text] }
        guard streamManager.isServerRunning else { return [] }
        var items = [String]()
        if let warning = cameraManager.lensWarning { items.append(warning.text) }
        switch streamManager.thermalState {
        case .fair: items.append(L.tr("warm"))
        case .serious: items.append(L.tr(previewEnabled ? "hot_preview" : "hot"))
        case .critical: items.append(L.tr("critical"))
        default: break
        }
        if streamManager.thermalState != .nominal {
            items.append(String(format: "%.1f Mbps", streamManager.abrTargetBitrateMbps))
        }
        if streamManager.memoryPressure { items.append(L.tr("memory_pressure")) }
        if cameraManager.highPressure { items.append(L.tr("pressure")) }
        if streamManager.slowCapture { items.append(L.tr("slow_capture")) }
        if streamManager.lowBattery { items.append(L.tr("battery_low")) }
        if streamManager.lowPower { items.append(L.tr("low_power")) }
        if streamManager.currentLossPercent > 5 { items.append(L.tr("packet_loss")) }
        return items
    }

    private func toggleFocusMode() {
        if isManualFocus {
            cameraManager.setFocusMode(.continuousAutoFocus)
        } else {
            // Start manual focus where AF settled, avoiding a jump to mid-range.
            cameraManager.setLensPosition(cameraManager.currentLensPosition)
        }
    }

    private func toggleControl(_ name: String) {
        withAnimation(.easeInOut(duration: 0.2)) {
            activeControl = activeControl == name ? nil : name
        }
    }

    private func setLanguage(_ code: String) {
        SettingsManager.shared.language = code
        L.language = SettingsManager.shared.resolvedLanguage
        uiLangId += 1
    }

    /// Map an internal white-balance preset value to its localized display label.
    /// The internal value (e.g. "INCANDESCENT") is still passed to applyWhiteBalancePreset.
    private func wbDisplayLabel(_ mode: String) -> String {
        switch mode {
        case "AUTO":        return L.tr("wb_auto")
        case "INCANDESCENT":return L.tr("wb_incandescent")
        case "FLUORESCENT": return L.tr("wb_fluorescent")
        case "DAYLIGHT":    return L.tr("wb_daylight")
        case "CLOUDY":      return L.tr("wb_cloudy")
        default:            return mode
        }
    }

    private func startCameraService() {
        guard role == "camera" else { return }
        if SyncService.shared.resume() { showingLANNotice = true }
    }

    private func startCameraPreview() {
        // Use the user's configured resolution for the preview session so that changing
        // RES is reflected immediately and the next streaming session starts at the right
        // format (previously this was hardcoded to 1280x720, which left the capture
        // session stuck at 720p even after the user selected 1080p/4K).
        let settings = SettingsManager.shared
        streamManager.cameraManager.configureSession(
            width: settings.getWidth(),
            height: settings.getHeight(),
            fps: settings.fps
        )
        streamManager.cameraManager.start()
    }

    private func applySettingsAndStart() {
        let s = SettingsManager.shared
        s.resolution = resolution
        s.fps = Int(fps) ?? 30
        s.gop = Int(gop) ?? 30
        s.videoCodec = codec
        s.audioEnabled = audioEnabled
        cameraManager.ensureAuthorized(includeAudio: audioEnabled) { granted in
            if granted && role == "camera" && scenePhase != .background { streamManager.startServer(local: recordToDisk) }
        }
    }

}

// Wait for a real listener and an active scene. A system permission
// prompt can briefly make the scene inactive while the listener starts.
private struct LANSharingNotice: View {
    @ObservedObject var service = SyncService.shared
    @Binding var pending: Bool

    var body: some View {
        if service.status.httpReady {
            Label(L.tr("lan_sharing_notice"), systemImage: "network")
                .font(.subheadline.weight(.medium))
                .foregroundColor(.white)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 16).padding(.vertical, 12)
                .frame(maxWidth: 510)
                .background(.black.opacity(0.82), in: RoundedRectangle(cornerRadius: 12))
                .padding(.horizontal, 28)
                .task {
                    do { try await Task.sleep(nanoseconds: 6_000_000_000) }
                    catch { return }
                    pending = false
                }
        }
    }
}
