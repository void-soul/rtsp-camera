import SwiftUI
import AVFoundation

// MARK: - Camera Preview Wrapper
struct CameraPreviewView: UIViewRepresentable {
    // A format or lens change can replace the preview connection. Reapply its
    // state when the manager publishes the completed configuration.
    @ObservedObject var camera: CameraManager
    let enabled: Bool

    final class PreviewView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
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
        if connection.isVideoOrientationSupported,
           connection.videoOrientation != .landscapeRight {
            connection.videoOrientation = .landscapeRight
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
    /// Maps a raw option value to its display string in the dropdown.
    var optionLabel: ((String) -> String)?
    /// Maps a raw value to the collapsed button label text (defaults to `displayValue`).
    var buttonLabel: ((String) -> String)?
    var onSelect: ((String) -> Void)?

    var body: some View {
        Menu {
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
            VStack(spacing: 2) {
                Text(label)
                    .font(.system(size: 10, weight: .semibold))
                    .tracking(0.5)
                    .foregroundColor(isActive ? Theme.accent : .white.opacity(0.85))
                Text(value)
                    .font(.system(size: 12, weight: .semibold, design: .monospaced))
                    .foregroundColor(Theme.accent)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 6)
            .background(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .fill(isActive ? Theme.chip : .clear)
                    .padding(.horizontal, 4)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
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

// MARK: - Main Content View
struct ContentView: View {
    @ObservedObject private var streamManager = StreamManager.shared
    @ObservedObject private var cameraManager = StreamManager.shared.cameraManager
    @Environment(\.scenePhase) private var scenePhase
    @State private var showCameraLog = false

    @State private var showCopiedToast = false
    @State private var showSync = false
    @State private var showNetworkDialog = false
    @State private var showHelpDialog = false
    @State private var isUiVisible = true
    @State private var editIP = ""
    @State private var interfaces: [Utils.Address] = []
    @State private var recommended = SettingsManager.shared.recommended
    @State private var adaptive = SettingsManager.shared.adaptiveBitrate
    /// Monotonic id bumped whenever the UI language changes; applied via `.id()` on the
    /// root so the whole view tree is rebuilt and all `L.tr()` lookups re-resolve.
    @State private var uiLangId = 0

    // Active bottom control mode: nil, "zoom", "ev", "focus"
    @State private var activeControl: String? = nil

    // Local slider values
    @State private var localZoom: CGFloat = 1.0
    @State private var localExposure: Float = 0.0
    @State private var localLensPosition: Float = 0.5
    @State private var isManualFocus = false

    // Settings (inline, directly editable)
    @State private var resolution = SettingsManager.shared.resolution
    @State private var bitrate = "\(SettingsManager.shared.bitrate)"
    @State private var fps = "\(SettingsManager.shared.fps)"
    @State private var gop = "\(SettingsManager.shared.gop)"
    @State private var codec = SettingsManager.shared.videoCodec
    @State private var audioEnabled = SettingsManager.shared.audioEnabled
    @State private var previewEnabled = SettingsManager.shared.previewEnabled
    @State private var perfEnabled = SettingsManager.shared.perfMonitorEnabled

    // Device-backed resolution list (matches Android: labels like "4K 16:9")
    private var resolutionOptions: [ResolutionEntry] {
        cameraManager.cameraCaps.resolvedResolutions
    }
    private var resolutionDisplayOptions: [String] {
        let s = SettingsManager.shared
        return resolutionOptions.map { s.resolutionDisplayLabel(for: $0) }
    }

    // Only offer presets the selected lens can apply.
    private var availableWbPresets: [String] {
        let all = ["AUTO", "INCANDESCENT", "FLUORESCENT", "DAYLIGHT", "CLOUDY"]
        return all.filter { cameraManager.cameraCaps.isWbPresetSupported($0) }
    }
    private var minZoom: CGFloat { cameraManager.cameraCaps.minZoom }
    private var maxZoom: CGFloat { cameraManager.cameraCaps.maxZoom }

    private var bitrates: [String] {
        let choices = [1, 2, 3, 4, 5, 6, 8, 10, 12, 15, 20, 25, 30, 35, 40, 50, 60]
        return Set(choices + [Int(bitrate) ?? 30]).sorted().map(String.init)
    }
    private var fpsList: [String] {
        let rates = cameraManager.cameraCaps.frameRates(for: resolution)
        guard cameraManager.hdr, let lens = activeLens else { return rates.map(String.init) }
        return rates.filter { cameraManager.supportsHDR(lens, fps: $0) }.map(String.init)
    }
    private let gopList = ["1", "5", "10", "15", "20", "24", "25", "30", "40", "50", "60", "80", "100", "120"]
    private let codecs = ["h264", "h265"]

    private var visiblePreview: Bool { previewEnabled && !streamManager.pausePreview }

    var body: some View {
        ZStack {
            // Keep the preview attached so toggling visibility does not rebuild
            // the capture graph and interrupt the encoder's frame delivery.
            CameraPreviewView(camera: cameraManager, enabled: visiblePreview)
                .ignoresSafeArea()
                .allowsHitTesting(false)
            if !visiblePreview { Color.black.ignoresSafeArea() }

            // Layer 2: Camera status with the reason and a log when the camera is not running;
            // otherwise the stream address when the preview is turned off.
            if !cameraManager.isRunning {
                cameraStatusView
            } else if !visiblePreview {
                centerStatusView
            }

            // Layer 3-6: UI overlay
            if isUiVisible {
                VStack(spacing: 0) {
                    topBar
                    Spacer()
                    if activeControl != nil {
                        rulerSlider
                    }
                    bottomBar
                }
            }

            if perfEnabled && streamManager.isServerRunning && isUiVisible {
                perfOverlay.allowsHitTesting(false)
            }
            if streamManager.clientDisconnected {
                alertBorderOverlay.allowsHitTesting(false)
            }
            if !warnings.isEmpty {
                Text(warnings.joined(separator: " · "))
                    .font(.caption.bold()).foregroundColor(.white)
                    .multilineTextAlignment(.center)
                    .padding(7).background(Color.red.opacity(0.85), in: Capsule())
                    .frame(maxWidth: 420)
                    .padding(.top, 44)
                    .frame(maxHeight: .infinity, alignment: .top)
                    .allowsHitTesting(false)
            }
            startStopButton
        }
        .statusBarHidden(true)
        .preferredColorScheme(.dark)
        .id(uiLangId)
        .onChange(of: cameraManager.shutter) { _ in
            if activeControl == "ev" { activeControl = nil }
        }
        .onChange(of: cameraManager.exposureBias) { value in
            if cameraManager.lowLight && activeControl == "ev" { activeControl = nil }
            if activeControl != "ev" { localExposure = value }
        }
        .onChange(of: cameraManager.activeLensID) { _ in
            activeControl = nil
            isManualFocus = false
            localExposure = cameraManager.exposureBias
        }
        .sheet(isPresented: $showSync) { SyncSettings() }
        .overlay(alignment: .topLeading) { SyncBadge().allowsHitTesting(false)
                // Below the performance panel when that is showing.
                .padding(.top, perfEnabled && streamManager.isServerRunning && isUiVisible ? 230 : 52) }
        .overlay {
            if showNetworkDialog {
                networkDialogOverlay
            }
        }
        .overlay {
            if showHelpDialog {
                helpDialogOverlay
            }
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
        .onAppear {
            UIApplication.shared.isIdleTimerDisabled = true
            // Sync the in-memory language table with the persisted preference on launch.
            L.language = SettingsManager.shared.resolvedLanguage

            // Preview does not need microphone access.
            cameraManager.ensureAuthorized(includeAudio: false) { granted in
                if granted { startCameraPreview() }
            }
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active { isUiVisible = true }
            // Coming back from Settings (permission granted) or from another app that held
            // the camera: bring the camera back without needing a relaunch.
            if phase == .active && !cameraManager.isRunning && cameraManager.cameraError != nil {
                cameraManager.retry(streaming: streamManager.isServerRunning)
            }
        }
        .onReceive(cameraManager.$cameraCaps) { caps in
            if activeControl == "zoom" { localZoom = min(caps.maxZoom, max(caps.minZoom, localZoom)) }
            // The camera may have replaced an unsupported saved resolution; keep RES in sync
            resolution = SettingsManager.shared.resolution
            fps = String(SettingsManager.shared.fps)
            syncRecommendation()
        }
        .onChange(of: cameraManager.hdr) { _ in syncRecommendation() }
    }

    private func syncRecommendation() {
        let s = SettingsManager.shared
        guard s.recommended else { return }
        if !streamManager.isServerRunning { s.applyRecommendation(hdr: cameraManager.hdr) }
        bitrate = String(s.bitrate)
        gop = String(s.gop)
        codec = s.videoCodec
        adaptive = s.adaptiveBitrate
    }

    private func useManualSettings() {
        if recommended {
            recommended = false
            SettingsManager.shared.recommended = false
        }
    }

    private func toggleRecommendation() {
        if recommended { useManualSettings(); return }
        let s = SettingsManager.shared
        s.recommended = true
        recommended = true
        let reset = s.applyRecommendation(hdr: cameraManager.hdr)
        cameraManager.setOIS(false)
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
                Text(error)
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
                    Button(L.tr("cam_retry")) { cameraManager.retry(streaming: streamManager.isServerRunning) }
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
            if streamManager.isServerRunning {
                Text(streamManager.streamUrl)
                    .font(.system(size: 18, design: .monospaced))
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
                
                Text(placeholderUrl)
                    .font(.system(size: 16, design: .monospaced))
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
        .padding(.horizontal, 28)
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

    private var topBar: some View {
        HStack(spacing: 0) {
            // Left: inline parameter labels
            ParamMenu(title: "RES",
                      options: resolutionOptions.map { $0.resolutionKey },
                      selection: $resolution,
                      disabled: cameraManager.hdr || streamManager.isClientConnected || streamManager.isStopping || cameraManager.changingLens,
                      optionLabel: { key in
                          let s = SettingsManager.shared
                          if let entry = resolutionOptions.first(where: { $0.resolutionKey == key }) {
                              return s.resolutionDisplayLabel(for: entry)
                          }
                          return key
                      },
                      buttonLabel: { key in
                          if let entry = resolutionOptions.first(where: { $0.resolutionKey == key }) {
                              return entry.label
                          }
                          return key
                      }) { val in
                SettingsManager.shared.resolution = val
                streamManager.applyCaptureSettings()
                syncRecommendation()
                fps = String(SettingsManager.shared.fps)
            }
            VerticalDivider()
            ParamMenu(title: "BITRATE", options: bitrates.map { "\($0) Mbps" },
                      selection: Binding(
                        get: { "\(bitrate) Mbps" },
                        set: { bitrate = $0.replacingOccurrences(of: " Mbps", with: "") }
                      ), onSelect: { val in
                useManualSettings()
                SettingsManager.shared.bitrate = Int(val.replacingOccurrences(of: " Mbps", with: "")) ?? 30
                streamManager.applyEncoderSettings(resetNetwork: true)
            })
            VerticalDivider()
            ParamMenu(title: "FPS", options: fpsList, selection: $fps,
                      isActive: true, disabled: streamManager.isStopping || cameraManager.changingLens, onSelect: { val in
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

            Spacer(minLength: 8)

            // Center: RTSP URL
            if streamManager.isServerRunning {
                HStack(spacing: 6) {
                    Text(streamManager.streamUrl)
                        .font(.system(size: 10, design: .monospaced))
                        .foregroundColor(.white)
                        .lineLimit(1)
                        .truncationMode(.middle)
                    TransportBadge(mode: streamManager.transportMode, size: 11)
                    if let client = streamManager.clientIp {
                        Text("● \(client)")
                            .font(.system(size: 9, weight: .semibold))
                            .foregroundColor(Theme.liveGreen)
                    }
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(
                    Capsule().fill(Theme.chip)
                        .overlay(Capsule().stroke(Theme.hairline, lineWidth: 1))
                )
                .contentShape(Capsule())
                .onTapGesture {
                    UIPasteboard.general.string = streamManager.streamUrl
                    showCopiedToast = true
                }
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

                // Audio toggle
                topBarButton(
                    icon: audioEnabled ? "speaker.wave.2.fill" : "speaker.slash.fill",
                    isActive: audioEnabled,
                    disabled: streamManager.isServerRunning
                ) {
                    audioEnabled.toggle()
                    SettingsManager.shared.audioEnabled = audioEnabled
                }

                // Flash
                topBarButton(
                    icon: cameraManager.isTorchOn ? "flashlight.on.fill" : "flashlight.off.fill",
                    isActive: cameraManager.isTorchOn, disabled: !cameraManager.cameraCaps.torch
                ) {
                    cameraManager.toggleTorch()
                }

                lensMenu

                // Network settings
                topBarButton(icon: "network") {
                    showNetworkDialog = true
                }

                // Perf toggle
                topBarButton(icon: "chart.bar.fill", isActive: perfEnabled) {
                    perfEnabled.toggle()
                    SettingsManager.shared.perfMonitorEnabled = perfEnabled
                }

                // Language switch (Auto / 中文 / EN) — flips the table language and
                // bumps uiLangId so the whole view tree re-renders with new strings.
                Menu {
                    Button("Auto") { setLanguage("auto") }
                    Button("中文")  { setLanguage("zh") }
                    Button("EN")   { setLanguage("en") }
                } label: {
                    Image(systemName: "globe")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundColor(.white.opacity(0.85))
                        .frame(width: 32, height: 32)
                }

                // Help button
                topBarButton(icon: "questionmark.circle") {
                    showHelpDialog = true
                }
            }
        }
        .padding(.horizontal, 10)
        .padding(.top, 6)
        .padding(.bottom, 18)
        .background(Theme.topScrim.ignoresSafeArea(edges: .top))
    }

    private func topBarButton(icon: String, isActive: Bool = false, disabled: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 15, weight: .medium))
                .foregroundColor(isActive ? Theme.accent : .white.opacity(0.85))
                .frame(width: 32, height: 32)
                .background(Circle().fill(isActive ? Theme.accent.opacity(0.18) : .clear))
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .disabled(disabled)
        .opacity(disabled ? 0.35 : 1.0)
    }

    // MARK: - Bottom Bar

    private var bottomBar: some View {
        HStack(spacing: 0) {
            ControlButton(label: "ZOOM", value: String(format: "%.1fx", cameraManager.zoomFactor),
                          isActive: activeControl == "zoom") {
                toggleControl("zoom")
            }
            .disabled(minZoom >= maxZoom)
            ControlButton(label: "EV", value: String(format: "%+.1f", cameraManager.exposureBias),
                          isActive: activeControl == "ev") {
                toggleControl("ev")
            }
            .disabled(cameraManager.shutter != 0 || cameraManager.lowLight || cameraManager.cameraCaps.minEV >= cameraManager.cameraCaps.maxEV)
            ControlButton(label: "FOCUS", value: isManualFocus ? "MF" : "AF",
                          isActive: activeControl == "focus") {
                toggleControl("focus")
            }
            .disabled(!cameraManager.cameraCaps.manualFocus)
            whiteBalanceMenu
            ControlButton(label: "STAB", value: cameraManager.isOISEnabled && cameraManager.cameraCaps.stabilization ? "ON" : "OFF") {
                useManualSettings()
                cameraManager.setOIS(!cameraManager.isOISEnabled)
            }
            .disabled(!cameraManager.cameraCaps.stabilization)
            imageMenu
            ControlButton(label: L.tr("recommend"), value: recommended ? "ON" : "OFF",
                          isActive: recommended, action: toggleRecommendation)
                .disabled(!cameraManager.isRunning || cameraManager.changingLens || streamManager.isStopping ||
                          (!recommended && streamManager.isServerRunning && codec != "h265"))
                .accessibilityHint(L.tr("d_recommend"))
            ControlButton(label: "RATE", value: adaptive ? "ABR" : "TARGET") {
                useManualSettings()
                adaptive.toggle()
                SettingsManager.shared.adaptiveBitrate = adaptive
                streamManager.applyEncoderSettings(resetNetwork: true)
            }
        }
        .frame(height: 48)
        .padding(.horizontal, 8)
        .padding(.top, 22)
        .padding(.bottom, 8)
        .background(Theme.bottomScrim.ignoresSafeArea(edges: .bottom))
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
                    Button(L.tr("wb_use_lens") + " · " + cameraManager.lensName(lens)) {
                        cameraManager.selectLens(lens, streaming: streamManager.isServerRunning)
                    }
                }
            }
        } label: {
            VStack(spacing: 2) {
                Text("WB ▾").font(.system(size: 10, weight: .semibold)).foregroundColor(.white)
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
                        helpItem(L.tr("h_focus"),          L.tr("d_focus"))
                        helpItem(L.tr("h_wb"),             L.tr("d_wb"))
                        helpItem("STAB / RATE", L.tr("d_rate"))
                        helpItem(L.tr("h_audio"),          L.tr("d_audio"))
                        helpItem(L.tr("h_flash"),          L.tr("d_flash"))
                        helpItem(L.tr("h_flip"),           L.tr("d_flip"))
                        helpItem(L.tr("h_preview_off"),    L.tr("d_preview_off"))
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
            .frame(width: 320, height: 400)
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
                Slider(value: $localZoom, in: minZoom...maxZoom)
                    .onChange(of: localZoom) { cameraManager.setZoom($0) }
                Text(String(format: "%.1fx", localZoom))
                    .font(.caption2).foregroundColor(.white.opacity(0.6))
                    .frame(width: 36)
            } else if activeControl == "ev" {
                Text(String(format: "%.1f", cameraManager.cameraCaps.minEV))
                    .font(.caption2).foregroundColor(.white.opacity(0.6))
                Slider(value: $localExposure, in: cameraManager.cameraCaps.minEV...cameraManager.cameraCaps.maxEV)
                    .onChange(of: localExposure) { cameraManager.setExposureBias($0) }
                Text(String(format: "%+.1f", cameraManager.cameraCaps.maxEV))
                    .font(.caption2).foregroundColor(.white.opacity(0.6))
                    .frame(width: 28)
            } else if activeControl == "focus" {
                HStack(spacing: 8) {
                    Button(action: toggleFocusMode) {
                        Text(isManualFocus ? "MF" : "AF")
                            .font(.caption2.bold())
                            .foregroundColor(.white)
                            .frame(width: 28, height: 28)
                            .background(isManualFocus ? Color.orange : Color.blue)
                            .clipShape(Circle())
                    }
                    .buttonStyle(.plain)

                    if isManualFocus {
                        Text("0")
                            .font(.caption2).foregroundColor(.white.opacity(0.6))
                        Slider(value: $localLensPosition, in: 0...1)
                            .onChange(of: localLensPosition) { if isManualFocus { cameraManager.setLensPosition($0) } }
                        Text("1")
                            .font(.caption2).foregroundColor(.white.opacity(0.6))
                            .frame(width: 28)
                    } else {
                        Text("Continuous Auto Focus")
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
                    } else {
                        applySettingsAndStart()
                    }
                }) {
                    // Record-style button: red dot to start, red rounded square to stop.
                    let running = streamManager.isServerRunning
                    ZStack {
                        Circle()
                            .strokeBorder(Color.white, lineWidth: 3)
                            .frame(width: 68, height: 68)
                        RoundedRectangle(cornerRadius: running ? 7 : 26, style: .continuous)
                            .fill(Theme.liveRed)
                            .frame(width: running ? 28 : 52, height: running ? 28 : 52)
                    }
                    .shadow(color: .black.opacity(0.35), radius: 6, y: 2)
                    .animation(.spring(response: 0.3, dampingFraction: 0.75), value: running)
                }
                .buttonStyle(.plain)
                .disabled(streamManager.isStopping || (!streamManager.isServerRunning && (!cameraManager.isRunning || cameraManager.changingLens || fpsList.isEmpty)))
                .accessibilityLabel(L.tr(streamManager.isServerRunning ? "stop_stream" : "start_stream"))
            }
            .padding(.trailing, 16)
        }
        .frame(maxHeight: .infinity)
    }

    // MARK: - Performance HUD

    private var perfOverlay: some View {
        VStack(alignment: .leading, spacing: 6) {
            // Header
            Text(L.tr("perf_title"))
                .font(.system(size: 9, weight: .bold))
                .foregroundColor(Color(red: 1.0, green: 0.84, blue: 0.0)) // Gold
                .tracking(1.0)

            // Build version
            Text("V\(Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?")（\(Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "?")）")
                .font(.system(size: 8, design: .monospaced))
                .foregroundColor(.white.opacity(0.4))
            
            // Section 1: System Resources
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
            
            // Section 2: Streaming Telemetry (Only when client is connected)
            if streamManager.isClientConnected {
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
                            value: String(format: "%.1f/%d M", streamManager.abrTargetBitrateMbps, SettingsManager.shared.bitrate), 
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
        .background(
            RoundedRectangle(cornerRadius: 8)
                .fill(Color.black.opacity(0.65))
                .overlay(
                    RoundedRectangle(cornerRadius: 8)
                        .stroke(Color.white.opacity(0.15), lineWidth: 1)
                )
        )
        .padding(.top, 40)
        .padding(.leading, 8)
        .frame(maxWidth: 220, alignment: .topLeading)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
    }

    // MARK: - Network Dialog

    @State private var editPort = ""
    @State private var editPath = ""

    private var networkDialogOverlay: some View {
        ZStack {
            Color.black.opacity(0.4)
                .ignoresSafeArea()
                .onTapGesture { showNetworkDialog = false }

            VStack(spacing: 12) {
                HStack {
                    Text(L.tr("network_settings")).font(.headline)
                    Spacer()
                    Button { showSync = true } label: {
                        Label(L.language == "zh" ? "多机同步" : "Sync", systemImage: "clock.arrow.circlepath")
                    }
                }

                if streamManager.isServerRunning {
                    Text(streamManager.streamUrl).font(.caption.monospaced())
                    Button(L.tr("copy_url")) {
                        UIPasteboard.general.string = streamManager.streamUrl
                        showCopiedToast = true
                    }
                } else {
                    Picker(L.tr("interface"), selection: $editIP) {
                        Text(L.tr("all_interfaces")).tag("")
                        ForEach(interfaces) { item in Text(item.label).tag(item.ip) }
                        if !editIP.isEmpty && !interfaces.contains(where: { $0.ip == editIP }) {
                            Text(L.tr("no_interface") + editIP).tag(editIP)
                        }
                    }
                    .pickerStyle(.menu)
                }
                ForEach(interfaces.filter { !streamManager.isServerRunning || editIP.isEmpty || editIP == $0.ip }) { item in
                    Button {
                        UIPasteboard.general.string = "rtsp://\(item.ip):\(editPort)\(editPath)"
                        showCopiedToast = true
                    } label: {
                        Label(item.label, systemImage: "doc.on.doc").font(.caption.monospaced())
                    }
                }
                if !streamManager.isServerRunning {
                    HStack {
                        Text(L.tr("rtsp_port"))
                            .frame(width: 80, alignment: .leading)
                        TextField("Port", text: $editPort)
                            .textFieldStyle(.roundedBorder)
                            .keyboardType(.numberPad)
                    }

                    HStack {
                        Text(L.tr("rtsp_path"))
                            .frame(width: 80, alignment: .leading)
                        TextField("Path", text: $editPath)
                            .textFieldStyle(.roundedBorder)
                    }

                }
                HStack(spacing: 20) {
                    Button(L.tr("cancel")) { showNetworkDialog = false }
                        .keyboardShortcut(.cancelAction)
                    Button(L.tr("ok")) {
                        if !streamManager.isServerRunning, let p = Int(editPort), p > 0, p < 65536, editPath.hasPrefix("/") {
                            SettingsManager.shared.bindIP = editIP
                            streamManager.networkError = ""
                            SettingsManager.shared.rtspPort = p
                            SettingsManager.shared.rtspPath = editPath
                        }
                        showNetworkDialog = false
                    }
                    .disabled(!streamManager.isServerRunning && (UInt16(editPort) ?? 0 == 0 || !editPath.hasPrefix("/") || editPath.contains(where: { $0.isWhitespace })))
                    .keyboardShortcut(.defaultAction)
                }
            }
            .padding(24)
            .background(Color(.systemBackground))
            .cornerRadius(12)
            .frame(width: 340)
        }
        .onAppear {
            interfaces = Utils.addresses()
            editIP = SettingsManager.shared.bindIP
            editPort = "\(SettingsManager.shared.rtspPort)"
            editPath = SettingsManager.shared.rtspPath
        }
    }

    // MARK: - Helpers
    
    private var activeLens: AVCaptureDevice? {
        cameraManager.lenses.first { $0.uniqueID == cameraManager.activeLensID }
    }

    private var imageMenu: some View {
        let c = cameraManager
        let options = c.shutterOptions
        let canHDR = codec == "h265" && activeLens.map { c.supportsHDR($0, fps: Int(fps) ?? 30) } == true
        return Menu {
            Button(c.hdr ? "✓ HDR · HLG 10-bit" : "HDR · HLG 10-bit") { c.setHDR(!c.hdr) }
                .disabled(streamManager.isServerRunning || !canHDR)
            if !canHDR || streamManager.isServerRunning { Text(L.tr("hdr_hint")) }
            Button(c.lowLight || c.shutter != 0 ? "AUTO" : "✓ AUTO") { c.setExposure(shutter: 0) }
            Button((c.lowLight ? "✓ " : "") + L.tr("dim_scene")) {
                c.setExposure(shutter: 0, lowLight: !c.lowLight)
            }
            if fps == "60" && fpsList.contains("30") {
                Button(L.tr("dim_30")) {
                    fps = "30"
                    SettingsManager.shared.fps = 30
                    streamManager.applyCaptureSettings()
                    syncRecommendation()
                    c.setExposure(shutter: 0, lowLight: true)
                }
            }
            Menu(L.tr("flicker")) {
                ForEach([50, 60], id: \.self) { hz in
                    let speed = options.contains(hz * 2) ? hz * 2 : hz
                    Button("\(hz) Hz · 1/\(speed) s") { c.setExposure(shutter: speed) }
                        .disabled(!options.contains(speed))
                }
            }.disabled(options.isEmpty)
            Menu(L.tr("shutter")) {
                ForEach(options, id: \.self) { speed in
                    Button((c.shutter == speed ? "✓ " : "") + "1/\(speed) s") { c.setExposure(shutter: speed) }
                }
            }.disabled(options.isEmpty)
            if options.isEmpty { Text(L.tr("manual_lens")) }
        } label: {
            VStack(spacing: 3) {
                Text(c.hdr ? "HDR" : "IMAGE").font(.system(size: 10, weight: .medium))
                Text(c.lowLight ? "+0.5 EV" : (c.shutter == 0 ? "AUTO" : "1/\(c.shutter)"))
                    .font(.system(size: 12, weight: .bold)).foregroundColor(.yellow)
            }.frame(maxWidth: .infinity, minHeight: 44).foregroundColor(.white)
        }.disabled(c.changingLens || streamManager.isStopping)
    }

    private var lensMenu: some View {
        Menu {
            ForEach(cameraManager.lenses, id: \.uniqueID) { device in
                let s = SettingsManager.shared
                let compatible = !streamManager.isServerRunning || cameraManager.supportsStream(device)
                Button {
                    cameraManager.selectLens(device, streaming: streamManager.isServerRunning)
                } label: {
                    Text(cameraManager.lensName(device))
                    if cameraManager.activeLensID == device.uniqueID { Image(systemName: "checkmark") }
                }.disabled(!compatible || (cameraManager.hdr && !cameraManager.supportsHDR(device, fps: s.fps)))
            }
        } label: {
            VStack(spacing: 1) {
                Image(systemName: "camera.rotate.fill").font(.caption)
                Text((cameraManager.autoLens ? "A · " : "") + cameraManager.primaryLens).font(.system(size: 9)).lineLimit(1)
            }.foregroundColor(.white).frame(minWidth: 36, minHeight: 32)
        }
        .disabled(cameraManager.changingLens || streamManager.isStopping)
    }

    private var warnings: [String] {
        if !streamManager.networkError.isEmpty { return [streamManager.networkError] }
        guard streamManager.isServerRunning else { return [] }
        var items = [String]()
        if !cameraManager.lensWarning.isEmpty { items.append(cameraManager.lensWarning) }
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
            localLensPosition = cameraManager.currentLensPosition
            cameraManager.setLensPosition(localLensPosition)
        }
        isManualFocus.toggle()
    }

    private func toggleControl(_ name: String) {
        withAnimation(.easeInOut(duration: 0.2)) {
            if activeControl == name {
                activeControl = nil
            } else {
                activeControl = name
                // Sync local slider state from camera before showing slider
                switch name {
                case "zoom": localZoom = cameraManager.zoomFactor
                case "ev":   localExposure = cameraManager.exposureBias
                default: break
                }
            }
        }
    }

    /// Switch the interface language. Persists the choice, updates the in-memory lookup
    /// table language, and bumps uiLangId so SwiftUI rebuilds the entire view tree and
    /// every L.tr() call re-resolves (runtime switching, no app relaunch needed).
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

    private func startCameraPreview() {
        // Use the user's configured resolution for the preview session so that changing
        // RES is reflected immediately and the next streaming session starts at the right
        // format (previously this was hardcoded to 1280x720, which left the capture
        // session stuck at 720p even after the user selected 1080p/4K).
        let settings = SettingsManager.shared
        streamManager.cameraManager.configureSession(
            width: settings.getWidth(),
            height: settings.getHeight(),
            fps: settings.fps,
            audioEnabled: false // No audio needed for preview only
        )
        streamManager.cameraManager.start()
    }

    private func applySettingsAndStart() {
        let s = SettingsManager.shared
        s.resolution = resolution
        s.fps = Int(fps) ?? 30
        s.bitrate = Int(bitrate) ?? 30
        s.gop = Int(gop) ?? 30
        s.videoCodec = codec
        s.audioEnabled = audioEnabled
        cameraManager.ensureAuthorized(includeAudio: audioEnabled) { granted in
            if granted && scenePhase != .background { streamManager.startServer() }
        }
    }

}
