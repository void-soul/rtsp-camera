import AVFoundation
import SwiftUI

extension CameraExposure {
    var localizedLabel: String {
        if self == .sports { return consoleText("1/500 · 自动 ISO", "1/500 · Auto ISO") }
        return self == .auto ? L.tr("control_auto") : label
    }
}

/// A bounded panel leaves the viewfinder visible for checking motion and banding.
/// Only the selected section scrolls. Closing and switching sections stay reachable.
struct ImageSettings: View {
    @ObservedObject var camera: CameraManager
    let device: AVCaptureDevice?
    let canHDR: Bool
    let streaming: Bool
    let useManualSettings: () -> Void
    let setStabilization: (Bool) -> Void
    let dismiss: () -> Void

    private enum Tab: String, CaseIterable {
        case motion = "motion_tab", fixed = "shutter", lights = "flicker", image = "other_tab"
    }
    @State private var tab = Tab.motion
    @State private var fine = 500
    @State private var fast = true
    private var limits: ExposureLimits { camera.exposureLimits }

    var body: some View {
        ZStack(alignment: .trailing) {
            Color.black.opacity(0.18).ignoresSafeArea().onTapGesture(perform: dismiss)
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 10) {
                    Text(L.tr("image_title")).font(.headline)
                    Spacer(minLength: 0)
                    if let device {
                        ExposureReadout(device: device)
                    }
                    Button(action: dismiss) {
                        Image(systemName: "xmark.circle.fill").font(.title2).frame(width: 40, height: 40)
                    }
                    .accessibilityLabel(L.tr("close"))
                }
                Picker(L.tr("image_title"), selection: $tab) {
                    ForEach(Tab.allCases, id: \.self) { item in
                        Text(L.tr(item.rawValue)).tag(item)
                    }
                }.pickerStyle(.segmented)
                ScrollView {
                    VStack(alignment: .leading, spacing: 10) {
                        if let notice = camera.exposureNotice {
                            Text(notice.text).font(.caption).foregroundColor(Theme.accent)
                        }
                        switch tab {
                        case .motion: sports
                        case .fixed: manual
                        case .lights: lighting
                        case .image: other
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.vertical, 2)
                }
                .id(tab)
                .disabled(camera.changingLens)
                Divider()
                HStack {
                    Label(camera.exposure.localizedLabel, systemImage: "timer")
                        .font(.system(size: 14, weight: .semibold, design: .monospaced))
                        .foregroundColor(Theme.accent)
                    Spacer()
                    Button(L.tr("restore_auto")) { chooseExposure(.auto) }
                        .buttonStyle(.bordered)
                        .disabled(!limits.auto || camera.exposure == .auto || camera.changingLens)
                }
            }
            .padding(.horizontal, 16).padding(.vertical, 10)
            .frame(maxWidth: 414, maxHeight: 370)
            .background(Color(white: 0.09), in: RoundedRectangle(cornerRadius: 18))
            .overlay(RoundedRectangle(cornerRadius: 18).stroke(Theme.hairline))
            .padding(8)
            .foregroundColor(.white)
            .tint(Theme.accent)
        }
        .onAppear {
            switch camera.exposure {
            case let .fixed(speed):
                tab = .fixed
                fast = speed >= 250
            case .lowLight: tab = .image
            default: tab = .motion
            }
        }
        .onChange(of: tab) { next in
            if next == .lights { seedFine() }
            if next == .fixed, case let .fixed(speed) = camera.exposure { fast = speed >= 250 }
        }
        .onChange(of: camera.activeLensID) { _ in seedFine() }
    }

    private func note(_ key: String) -> some View {
        Text(L.tr(key)).font(.footnote).foregroundColor(.white.opacity(0.78))
            .fixedSize(horizontal: false, vertical: true)
    }

    private func chooseExposure(_ mode: CameraExposure) {
        guard limits.allows(mode), mode != camera.exposure else { return }
        useManualSettings()
        camera.setExposure(mode)
    }

    private func option(_ mode: CameraExposure, _ title: String, detail: String? = nil) -> some View {
        let selected = camera.exposure == mode
        let available = limits.allows(mode)
        return Button {
            chooseExposure(mode)
            if case let .fixed(speed) = mode { fine = speed }
        } label: {
            VStack(spacing: 3) {
                Text(title).font(.system(size: 14, weight: .semibold, design: .monospaced))
                if let detail { Text(detail).font(.caption) }
            }
            .multilineTextAlignment(.center)
            .frame(maxWidth: .infinity, minHeight: detail == nil ? 40 : 52)
            .padding(.horizontal, 3)
            .foregroundColor(selected ? .black : .white)
            .background(selected ? Theme.accent : Theme.chip, in: RoundedRectangle(cornerRadius: 10))
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!available)
        .opacity(available ? 1 : 0.4)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    @ViewBuilder private var sports: some View {
        note("motion_help")
        LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 2)) {
            ForEach(ExposureLimits.sports, id: \.self) { speed in
                option(.motion(speed), "≤ 1/\(speed) s", detail: L.tr("motion_\(speed)"))
            }
        }
        if !limits.auto { note("exposure_unavailable") }
    }

    @ViewBuilder private var manual: some View {
        if limits.custom {
            let supported = ExposureLimits.presets.filter { limits.allows(.fixed($0)) }
            let canFast = supported.contains { $0 >= 250 }
            let canSlow = supported.contains { $0 < 250 }
            let highSpeed = canFast && (fast || !canSlow)
            HStack(spacing: 12) {
                ForEach([true, false], id: \.self) { high in
                    Button(L.tr(high ? "fast_shutters" : "regular_shutters")) { fast = high }
                        .font(.subheadline.bold())
                        .foregroundColor(highSpeed == high ? Theme.accent : .secondary)
                        .frame(minHeight: 32)
                        .disabled(high ? !canFast : !canSlow)
                        .accessibilityAddTraits(highSpeed == high ? .isSelected : [])
                }
                Spacer(minLength: 0)
                Text(L.tr("iso_lock")).font(.caption).foregroundColor(.secondary)
            }
            LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 4), spacing: 6) {
                ForEach(supported.filter { ($0 >= 250) == highSpeed }, id: \.self) { speed in
                    option(.fixed(speed), "1/\(speed)")
                }
            }
        } else { note("manual_lens") }
    }

    private func seedFine() {
        guard let range = limits.fineRange else { return }
        let initial = camera.shutter > 0 ? camera.shutter : 500
        fine = min(range.upperBound, max(range.lowerBound, initial))
    }

    @ViewBuilder private var lighting: some View {
        if limits.custom {
            HStack(spacing: 8) {
                ForEach([50, 60], id: \.self) { hz in
                    let mode = ExposureLimits.mains(hz)
                    option(mode, "\(hz) Hz", detail: limits.allows(mode) ? mode.label + " s" : L.tr("fps_conflict"))
                }
            }
            note("flicker_help")
            if let range = limits.fineRange {
                Divider()
                HStack {
                    Stepper("LED  1/\(fine) s", value: $fine, in: range)
                        .font(.system(size: 14, weight: .semibold, design: .monospaced))
                    Button(L.tr("apply_shutter")) { chooseExposure(.fixed(fine)) }
                        .buttonStyle(.borderedProminent)
                        .foregroundColor(camera.exposure == .fixed(fine) ? .white : .black)
                        .disabled(!range.contains(fine) || camera.exposure == .fixed(fine))
                }
                note("led_help")
            }
        } else { note("manual_lens") }
    }

    @ViewBuilder private var other: some View {
        Toggle(L.tr("bar_stabilize"), isOn: Binding(
            get: { camera.isOISEnabled && camera.cameraCaps.stabilization }, set: setStabilization
        )).disabled(!camera.cameraCaps.stabilization)
        if camera.aeLockSupported {
            Toggle(consoleText("曝光锁定", "Lock exposure"), isOn: Binding(
                get: { camera.aeLocked }, set: { camera.setCaptureLock(exposure: true, enabled: $0) }
            ))
        }
        if camera.awbLockSupported {
            Toggle(consoleText("白平衡锁定", "Lock white balance"), isOn: Binding(
                get: { camera.awbLocked }, set: { camera.setCaptureLock(exposure: false, enabled: $0) }
            ))
        }
        Toggle(L.tr("rotate_180"), isOn: Binding(get: { camera.rotated180 }, set: camera.setRotated180))
        Divider()
        Toggle("HDR · HLG 10-bit", isOn: Binding(get: { camera.hdr }, set: camera.setHDR))
            .disabled(streaming || (!camera.hdr && !canHDR))
        if !canHDR || streaming { note("hdr_hint") }
        Divider()
        Toggle(L.tr("dim_scene"), isOn: Binding(
            get: { camera.exposure == .lowLight },
            set: { chooseExposure($0 ? .lowLight : .auto) }
        )).disabled(!limits.auto)
        note("lowlight_help")
    }
}

private struct ExposureReadout: View {
    let device: AVCaptureDevice
    var body: some View {
        TimelineView(.periodic(from: .now, by: 0.5)) { _ in
            let duration = device.exposureDuration.seconds
            if duration > 0, duration.isFinite {
                Text(String(format: "%.2f ms   ISO %.0f", duration * 1000, device.iso))
                    .font(.system(size: 12, weight: .medium, design: .monospaced))
                    .foregroundColor(.white.opacity(0.85)).lineLimit(1).minimumScaleFactor(0.75)
            }
        }
    }
}
