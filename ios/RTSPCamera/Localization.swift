import Foundation

// MARK: - Lightweight i18n string table
//
// Provides a tiny translation layer without relying on SwiftUI's system localization
// (which would require bundle-based .strings files and a relaunch to switch languages).
// Instead we keep a [key: [lang: value]] table and resolve against the user's chosen
// language at call time. Switching the language just flips a @State that forces the view
// tree to re-render with new strings. Mirrors Android's runtime locale switching.

enum AppLanguage: String {
    case auto, zh, en

    /// Resolve "auto" to a concrete language using the device's preferred language.
    var resolved: String {
        switch self {
        case .auto:
            let preferredLangs = Locale.preferredLanguages
            // e.g. "zh-Hans-CN" -> "zh"
            if let first = preferredLangs.first, first.hasPrefix("zh") { return "zh" }
            return "en"
        case .zh: return "zh"
        case .en: return "en"
        }
    }
}

enum L {
    /// Current active language code ("zh" or "en"). Set by the UI when the user picks
    /// a language; read by `tr()` on every string lookup.
    static var language: String = SettingsManager.shared.resolvedLanguage

    /// English / Chinese translations keyed by a stable identifier.
    /// Only user-visible strings are listed here; technical labels (RES/BITRATE/FPS/GOP/
    /// CODEC, abbreviations like CPU/MEM/NET/BAT) intentionally stay in English on both.
    private static let table: [String: [String: String]] = [
        "encode_config_error": ["en": "Encoder unavailable. Disable HDR or lower the resolution.", "zh": "编码器无法启用，请关闭 HDR 或降低分辨率。"],
        "video_timeout": ["en": "Video stopped. Let the phone cool down or lower the resolution before retrying.", "zh": "长时间没有视频输出，推流已停止。请等手机降温或降低分辨率后重试。"],
        "hdr_hint": ["en": "Select H.265 and a supported format before starting", "zh": "停推后选择 H.265 和支持 HDR 的规格"],
        "dim_30": ["en": "Low light · switch to 30 FPS", "zh": "暗光 · 切换到 30 FPS 延长曝光"],
        "dim_scene": ["en": "Low light · Auto +0.5 EV", "zh": "暗光 · 自动曝光 +0.5 EV"],
        "flicker": ["en": "Anti-flicker · fixed shutter", "zh": "抗频闪 · 固定快门"],
        "shutter": ["en": "Shutter · locks ISO", "zh": "曝光时间 · 同时锁定 ISO"],
        "manual_lens": ["en": "Select a physical camera for manual exposure", "zh": "手动曝光请切换到物理镜头"],
        "d_rate": ["en": "STAB toggles standard stabilization. ABR follows receiver reports. TARGET ignores loss. Both respect thermal limits.", "zh": "STAB 开关标准防抖。RATE 的 ABR 根据接收端丢包调整，TARGET 保持用户目标，两者均受温控限制。"],
        "packet_loss": ["en": "Packet loss > 5%", "zh": "丢包超过 5%"],
        "low_power": ["en": "Low power mode", "zh": "低电量模式"],
        "battery_low": ["en": "Battery ≤ 20%", "zh": "电量 ≤ 20%"],
        "slow_capture": ["en": "Low FPS", "zh": "持续低帧率"],
        "pressure": ["en": "Camera under pressure", "zh": "相机负载过高"],
        "critical": ["en": "Critical heat · retry after cooling", "zh": "严重过热，已暂停采集，请降温后重试"],
        "hot_preview": ["en": "High temperature · preview paused", "zh": "设备高温，预览已暂停"],
        "hot": ["en": "High temperature", "zh": "设备高温"],
        "warm": ["en": "Warm", "zh": "温度升高"],
        "show_controls": ["en": "Show controls", "zh": "恢复控制栏"],
        "hide_controls": ["en": "Hide controls", "zh": "收起控制栏"],
        "copy_url": ["en": "Copy URL", "zh": "复制地址"],
        "all_interfaces": ["en": "Auto · all interfaces", "zh": "自动 · 所有接口"],
        "interface": ["en": "Listen address", "zh": "监听地址"],
        "no_interface": ["en": "Address unavailable · ", "zh": "地址不可用 · "],
        "lens_failed": ["en": "Lens switch failed. Check camera settings.", "zh": "镜头切换失败，请检查相机设置"],
        "lens_wide": ["en": "Wide", "zh": "广角"],
        "lens_tele": ["en": "Tele", "zh": "长焦"],
        "lens_ultra": ["en": "Ultra wide", "zh": "超广角"],
        "lens_auto": ["en": "Auto · rear", "zh": "自动多摄"],
        "lens_front": ["en": "Front", "zh": "前置"],
        "stop_stream": ["en": "Stop streaming", "zh": "停止推流"],
        "start_stream": ["en": "Start streaming", "zh": "开始推流"],
        "memory_pressure": ["en": "Low memory · queue cleared", "zh": "内存紧张，已清理队列"],
        "press_to_start":   ["en": "Press play to start streaming", "zh": "点击播放按钮开始推流"],
        "network_settings": ["en": "Network Settings",              "zh": "网络设置"],
        "rtsp_port":        ["en": "RTSP Port",                     "zh": "RTSP 端口"],
        "rtsp_path":        ["en": "RTSP Path",                     "zh": "RTSP 路径"],
        "cancel":           ["en": "Cancel",                        "zh": "取消"],
        "ok":               ["en": "OK",                            "zh": "确定"],
        "help":             ["en": "Help",                          "zh": "帮助"],
        "close":            ["en": "Close",                         "zh": "关闭"],
        "url_copied":       ["en": "URL Copied",                    "zh": "地址已复制"],
        // Camera diagnostics
        "cam_err_denied":      ["en": "Camera access is denied. Allow it in Settings > Privacy & Security > Camera.",
                                "zh": "相机权限被拒绝，请在 设置 > 隐私与安全性 > 相机 中允许"],
        "cam_err_restricted":  ["en": "Camera access is restricted (Screen Time or device management).",
                                "zh": "相机被限制使用（屏幕使用时间或设备管理）"],
        "cam_err_no_device":   ["en": "No camera device was found.",         "zh": "未找到相机设备"],
        "cam_err_input":       ["en": "The camera could not be opened (video input rejected).",
                                "zh": "无法打开相机（视频输入被拒绝）"],
        "cam_err_start":       ["en": "The capture session did not start.",   "zh": "相机采集会话未能启动"],
        "cam_err_interrupted": ["en": "Camera interrupted",                   "zh": "相机被中断"],
        "cam_err_runtime":     ["en": "Camera error",                         "zh": "相机错误"],
        "cam_starting":        ["en": "Starting camera…",                     "zh": "正在启动相机…"],
        "cam_open_settings":   ["en": "Open Settings",                        "zh": "打开设置"],
        "cam_retry":           ["en": "Retry",                                "zh": "重试"],
        "thermal_limited":     ["en": "Hot: bitrate limited",                 "zh": "温度过高：已限制码率"],
        "cam_show_log":        ["en": "Show camera log",                      "zh": "显示相机日志"],
        "cam_hide_log":        ["en": "Hide camera log",                      "zh": "隐藏相机日志"],
        "cam_copy_log":        ["en": "Copy log",                             "zh": "复制日志"],
        "white_balance":    ["en": "White Balance",                 "zh": "白平衡"],
        "filter":           ["en": "Filter",                        "zh": "滤镜"],
        "continuous_af":    ["en": "Continuous Auto Focus",         "zh": "持续自动对焦"],

        // Help items
        "h_camera_preview": ["en": "Camera Preview", "zh": "相机预览"],
        "h_start_stop":     ["en": "Start/Stop",     "zh": "开始/停止"],
        "h_resolution":     ["en": "Resolution",     "zh": "分辨率"],
        "h_bitrate":        ["en": "Bitrate",        "zh": "码率"],
        "h_fps":            ["en": "Frame Rate",     "zh": "帧率"],
        "transport_auto": ["en": "Auto UDP/TCP", "zh": "自动 UDP/TCP"],
        "recommend": ["en": "Auto", "zh": "推荐"],
        "d_recommend": ["en": "Choose HEVC, adaptive bitrate and GOP based on resolution, FPS and HDR. Turns stabilization off. Editing a managed setting switches to manual. Stop H.264 streaming before enabling.", "zh": "按分辨率、帧率和 HDR 自动设置码率和 GOP，使用 HEVC、开启 ABR、关闭防抖。手动修改这些参数即退出推荐。H.264 推流时需先停止推流。"],
        "h_gop":            ["en": "Keyframe Interval", "zh": "关键帧间隔"],
        "h_codec":          ["en": "Codec",          "zh": "编码格式"],
        "h_zoom":           ["en": "Zoom",           "zh": "变焦"],
        "h_exposure":       ["en": "Exposure",       "zh": "曝光"],
        "h_focus":          ["en": "Focus",          "zh": "对焦"],
        "h_wb":             ["en": "White Balance",  "zh": "白平衡"],
        "h_filter":         ["en": "Filter",         "zh": "滤镜"],
        "h_audio":          ["en": "Audio",          "zh": "音频"],
        "h_flash":          ["en": "Flash",          "zh": "闪光灯"],
        "h_flip":           ["en": "Camera Flip",    "zh": "切换镜头"],
        "h_preview_off":    ["en": "Preview Off",    "zh": "关闭预览"],
        "h_perf":           ["en": "Performance",    "zh": "性能监控"],
        "h_network":        ["en": "Network Settings", "zh": "网络设置"],

        "d_camera_preview": ["en": "Always visible. Toggle with eye icon in top bar.", "zh": "始终可见，用顶部栏的眼睛图标切换。"],
        "d_start_stop":     ["en": "Red button on right edge starts/stops RTSP streaming.", "zh": "右侧红色按钮开始/停止 RTSP 推流。"],
        "d_resolution":     ["en": "Tap RES to change (4K/1080p/720p).", "zh": "点击 RES 切换分辨率 (4K/1080p/720p)。"],
        "d_bitrate":        ["en": "Tap BITRATE to adjust (5-60 Mbps).", "zh": "点击 BITRATE 调整码率 (5-60 Mbps)。"],
        "d_fps":            ["en": "Tap FPS to set frame rate (24/30/60/120).", "zh": "点击 FPS 设置帧率 (24/30/60/120)。"],
        "d_gop":            ["en": "Tap GOP to set keyframe interval.", "zh": "点击 GOP 设置关键帧间隔。"],
        "d_codec":          ["en": "Tap CODEC to switch H.264/H.265 (only when not streaming).", "zh": "点击 CODEC 切换 H.264/H.265（仅未推流时）。"],
        "d_zoom":           ["en": "Tap ZOOM, then use slider (1x-10x).", "zh": "点击变焦，然后用滑块 (1x-10x)。"],
        "d_exposure":       ["en": "Tap EV, then use slider (-3 to +3).", "zh": "点击曝光，然后用滑块 (-3 到 +3)。"],
        "d_focus":          ["en": "Tap FOCUS, then AF/MF toggle + slider.", "zh": "点击对焦，切换自动/手动 + 滑块。"],
        "d_wb":             ["en": "Tap WB for presets.", "zh": "点击白平衡选择预设。"],
        "d_filter":         ["en": "Tap FILTER for effects.", "zh": "点击滤镜选择效果。"],
        "d_audio":          ["en": "Toggle microphone with speaker icon.", "zh": "用扬声器图标开关麦克风。"],
        "d_flash":          ["en": "Toggle torch with flashlight icon.", "zh": "用闪光灯图标开关手电筒。"],
        "d_flip":           ["en": "Choose a physical lens or automatic switching. While streaming, only compatible lenses are available.", "zh": "点镜头图标选择物理镜头或自动多摄。推流中只允许同分辨率、同帧率切换。"],
        "d_preview_off":    ["en": "Hide preview to save battery.", "zh": "隐藏预览以省电。"],
        "d_perf":           ["en": "RTP is video throughput. TX is capture to local send completion, excluding playback. LOSS requires receiver reports.", "zh": "RTP 是视频发送速率，TX 是采集到本机完成发送的耗时，不含客户端播放。LOSS 无接收报告时显示横线。"],
        "d_network":        ["en": "Choose a local address, port and path before streaming. Tap an address to copy its URL.", "zh": "推流前选择监听地址、端口和路径。推流中可点网卡地址复制链接。"],

        // Performance HUD title
        "perf_title":       ["en": "PERFORMANCE MONITOR", "zh": "性能监控"],

        // Filters / White balance presets (short labels)
        "f_none":           ["en": "None",        "zh": "原图"],
        "f_bw":             ["en": "B&W",         "zh": "黑白"],
        "f_vivid":          ["en": "VIVID",       "zh": "鲜艳"],
        "f_warm":           ["en": "WARM",        "zh": "暖色"],
        "f_cool":           ["en": "COOL",        "zh": "冷色"],
        "wb_use_lens": ["en": "Switch to physical lens for presets", "zh": "切换到物理镜头以使用预设"],
        "wb_auto_only": ["en": "This camera only supports automatic white balance. Try a physical lens.", "zh": "当前镜头仅支持自动白平衡，可尝试切换物理镜头"],
        "wb_auto":          ["en": "AUTO",        "zh": "自动"],
        "wb_incandescent":  ["en": "INCANDESCENT","zh": "白炽灯"],
        "wb_fluorescent":   ["en": "FLUORESCENT", "zh": "荧光灯"],
        "wb_daylight":      ["en": "DAYLIGHT",    "zh": "日光"],
        "wb_cloudy":        ["en": "CLOUDY",      "zh": "多云"],
    ]

    /// Translate a key for the current language. Falls back to English, then the key.
    static func tr(_ key: String) -> String {
        if let entry = table[key] {
            return entry[language] ?? entry["en"] ?? key
        }
        return key
    }
}

// MARK: - SettingsManager language support
extension SettingsManager {
    /// Stored language preference: "auto", "zh", or "en".
    var language: String {
        get { defaults.string(forKey: "language") ?? "auto" }
        set { defaults.set(newValue, forKey: "language") }
    }

    /// Resolve the stored preference to a concrete language code ("zh"/"en").
    var resolvedLanguage: String {
        return AppLanguage(rawValue: language)?.resolved ?? "en"
    }
}
