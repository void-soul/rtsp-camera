import SwiftUI

private func trSync(_ zh: String, _ en: String) -> String { L.language == "zh" ? zh : en }

struct SyncBadge: View {
    @ObservedObject private var service = SyncService.shared

    var body: some View {
        let s = service.status
        if s.state != "off" {
            let names = ["locked":"已锁定", "waiting":"等待校时",
                         "holdover":"失联保持", "poor":"偏差大", "fair":"一般"]
            let label = trSync(names[s.state] ?? s.state, s.state)
            let metric = s.state == "holdover" ? s.ageSeconds.map { String(format:" %.0fs", $0) } :
                s.estimateMS.map { String(format:" ~%.1fms", $0) }
            Text("\(s.cameraID) · \(label)\(metric ?? "")")
                .font(.caption.monospacedDigit())
                .foregroundColor(s.state == "locked" ? .green : .yellow)
                .padding(5).background(.black.opacity(0.7)).cornerRadius(6)
        }
    }
}

struct SyncSettings: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject private var service = SyncService.shared
    @ObservedObject private var stream = StreamManager.shared
    @State private var camera = SyncService.shared.cameraID
    @State private var enabled = SyncService.shared.enabled
    @State private var source = SyncService.shared.source
    @State private var port = String(SyncService.shared.port)
    @State private var http = !SyncService.shared.token.isEmpty

    private var valid: Bool {
        SyncService.validID(camera) &&
            (!enabled || source.isEmpty || (SyncService.local(source) && (UInt16(port) ?? 0) > 0))
    }

    var body: some View {
        NavigationView {
            Form {
                Section {
                    Toggle(trSync("多机同步", "Camera sync"), isOn: $enabled)
                    if enabled {
                        TextField("Camera ID (A-Z, a-z, 0-9, _, -)", text: $camera)
                        if !SyncService.validID(camera) {
                            Text(trSync("相机 ID 限 1–32 个英文字母、数字、_ 或 -", "ID must use 1–32 letters (A–Z, a–z), digits, _ or -"))
                        }
                        TextField(trSync("PC 的 NTP 地址（可通过 HTTP 设置）", "PC NTP IPv4 or configure via HTTP"), text: $source)
                        HStack {
                            Text(trSync("UDP 端口", "UDP port"))
                            TextField("123", text: $port).keyboardType(.numberPad)
                        }
                    }
                } footer: {
                    Text(trSync("所有手机填写同一台 PC 的局域网 IPv4。推流中可以通过 HTTP 更改 NTP。", "Use the same PC on all phones. HTTP can change NTP during streaming."))
                }
                .disabled(stream.isServerRunning)
                .textInputAutocapitalization(.never).disableAutocorrection(true)
                Section {
                    Toggle(trSync("HTTP 远程校时（仅本次运行）", "HTTP control (this launch)"), isOn: $http)
                    Button(trSync("应用设置", "Apply")) {
                        service.configure(id: camera, enabled: enabled, source: source,
                                          port: enabled && !source.isEmpty ? UInt16(port) ?? 123 : service.port, http: http)
                    }.disabled(!valid)
                    if !service.token.isEmpty {
                        Text(service.status.httpReady ? "HTTP :9124" : "HTTP …")
                        Button(trSync("复制访问令牌", "Copy bearer token")) {
                            UIPasteboard.general.setItems([["public.utf8-plain-text": service.token]],
                                options: [.expirationDate: Date().addingTimeInterval(120)])
                        }
                    }
                } footer: {
                    Text(trSync("HTTP 明文传输，仅用于可信局域网。", "Plain HTTP. Trusted LAN only."))
                }
                Section {
                    SyncBadge()
                    let s = service.status
                    if let offset = s.offsetMS {
                        Text(String(format:"Δ %+.2f ms · RTT %.2f ms · %+.1f ppm · %.1f s",
                                    offset, s.rttMS ?? 0, s.driftPPM ?? 0, s.ageSeconds ?? 0))
                    }
                    if let error = s.error { Text(error).foregroundColor(.red) }
                    if service.enabled {
                        Button(trSync("立即校时", "Sync now")) { service.resync() }
                    }
                }
            }
            .onChange(of: service.status.server) { _ in
                source = service.source
                port = String(service.port)
            }
            .navigationTitle(trSync("多机同步", "Camera sync"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(trSync("完成", "Done")) { dismiss() } }
        }.navigationViewStyle(.stack)
    }
}
