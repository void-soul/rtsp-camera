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

/// Keep the key and any device-provided detail until the view renders.
struct LocalizedMessage: Equatable {
    let key: String
    let detail: String?

    init(_ key: String, detail: String? = nil) {
        self.key = key
        self.detail = detail
    }

    var text: String {
        let title = L.tr(key)
        guard let detail, !detail.isEmpty else { return title }
        return title + " · " + detail
    }
}

enum L {
    /// Current active language code ("zh" or "en"). Set by the UI when the user picks
    /// a language; read by `tr()` on every string lookup.
    static var language = AppLanguage.auto.resolved

    /// English / Chinese translations keyed by a stable identifier.
    /// Only user-visible strings are listed here; technical labels (RES/BITRATE/FPS/GOP/
    /// CODEC, abbreviations like CPU/MEM/NET/BAT) intentionally stay in English on both.
    private static let table: [String: [String: String]] = [
        "encode_config_error": ["en": "Encoder unavailable. Disable HDR or lower the resolution.", "zh": "编码器无法启用，请关闭 HDR 或降低分辨率。"],
        "video_timeout": ["en": "Video stopped. Let the phone cool down or lower the resolution before retrying.", "zh": "长时间没有视频输出，推流已停止。请等手机降温或降低分辨率后重试。"],
        "hdr_hint": ["en": "Select H.265 and a supported format before starting", "zh": "停推后选择 H.265 和支持 HDR 的规格"],
        "more_menu": ["en": "More", "zh": "更多"],
        "display_menu": ["en": "Display", "zh": "显示"],
        "devices_menu": ["en": "Audio and torch", "zh": "音频与补光"],
        "language_menu": ["en": "Language", "zh": "语言"],
        "language_auto": ["en": "System", "zh": "跟随系统"],
        "image_title": ["en": "Image", "zh": "画面设置"],
        "restore_auto": ["en": "Auto exposure", "zh": "恢复自动曝光"],
        "motion_tab": ["en": "Sports", "zh": "运动"],
        "shutter": ["en": "Fixed", "zh": "固定快门"],
        "flicker": ["en": "Flicker", "zh": "抗频闪"],
        "other_tab": ["en": "More", "zh": "其他"],
        "motion_help": ["en": "Choose the longest exposure. iOS can shorten it and adjust ISO with the light. Faster settings may add noise in low light.", "zh": "选择最长曝光时间。iOS 可缩短曝光并自动调节 ISO。光线不足时，快门越快越容易出现噪点。"],
        "motion_250": ["en": "Jogging", "zh": "慢跑"],
        "motion_500": ["en": "Running", "zh": "奔跑"],
        "motion_1000": ["en": "Ball sports", "zh": "球类"],
        "motion_2000": ["en": "Fast action in daylight", "zh": "强光高速动作"],
        "fast_shutters": ["en": "Fast", "zh": "高速"],
        "regular_shutters": ["en": "Standard", "zh": "常规"],
        "iso_lock": ["en": "Locks ISO", "zh": "同时锁定 ISO"],
        "fixed_help": ["en": "Locks shutter and ISO. Selecting a speed adjusts ISO once to maintain brightness within the camera’s limits.", "zh": "锁定快门和 ISO。选择快门时会在镜头支持的范围内补偿一次 ISO，之后保持固定。"],
        "flicker_help": ["en": "Choose the local mains frequency. This locks shutter and ISO. Longer exposures can blur fast action.", "zh": "按场地供电频率选择。固定快门并锁定 ISO，曝光变长可能增加运动拖影。"],
        "led_help": ["en": "LED dimmers vary. Start near the measured flicker frequency in Hz, apply and check for bands. No automatic detection.", "zh": "若已知 LED 闪烁频率，可将快门分母调到该频率再应用，观察条纹。此处不自动检测灯频。"],
        "apply_shutter": ["en": "Apply", "zh": "应用"],
        "fps_conflict": ["en": "Unavailable at this format", "zh": "当前规格不支持"],
        "lowlight_help": ["en": "Auto exposure may slow the shutter. Frame rate is unchanged.", "zh": "暗光模式可能延长曝光，帧率保持不变。"],
        "exposure_reset": ["en": "Exposure reset for the new lens or format.", "zh": "镜头或规格已变更，已恢复自动曝光。"],
        "exposure_unavailable": ["en": "Exposure unavailable for this lens or format.", "zh": "当前镜头或规格无法应用此曝光设置。"],
        "manual_lens": ["en": "For fixed exposure, choose a supported physical camera.", "zh": "当前镜头无法固定曝光，请切换到支持的物理镜头。"],
        "d_horizon": ["en": "More → Display → Horizon level. Green means within 0.5° of level. Visible only on the phone.", "zh": "右上角更多 → 显示 → 水平仪。偏差在 0.5° 以内时变绿。仅在手机预览显示。"],
        "d_camera_preview": ["en": "Use the eye icon to show or hide the viewfinder.", "zh": "使用顶部眼睛图标开关本机预览。"],
        "d_audio": ["en": "More → Audio and torch → Audio. Stop streaming before changing the microphone.", "zh": "右上角更多 → 音频与补光 → 音频，停推后可切换。"],
        "h_flash": ["en": "Torch", "zh": "补光灯"],
        "d_flash": ["en": "More → Audio and torch → Torch.", "zh": "右上角更多 → 音频与补光 → 补光灯。"],
        "d_perf": ["en": "More → Display → Performance. Thermal shows the iOS heat level and any heat-related bitrate cap as a share of the configured target. TX measures capture to local send completion. LOSS requires receiver reports.", "zh": "右上角更多 → 显示 → 性能监控。温度显示系统热状态，温控上限表示热保护允许的码率占设置值的比例。TX 是采集到本机发送完成的时间，LOSS 需接收端报告。"],
        "dim_scene": ["en": "Low light · Auto +0.5 EV", "zh": "暗光 · 自动曝光 +0.5 EV"],
        "d_stabilize": ["en": "STAB turns on standard video stabilization to reduce camera shake. It cannot freeze a moving subject.", "zh": "使用系统标准视频防抖，减轻手持拍摄时的画面晃动。拍摄快速运动的物体时，可在画面设置中缩短曝光时间。"],
        "d_rate": ["en": "Adaptive responds to packet loss reported by the receiver. Target keeps the configured target regardless of loss. Both respect thermal protection.", "zh": "自适应模式根据接收端报告的丢包情况调整码率。目标码率模式忽略丢包，维持设定的编码目标。两种模式均受热保护限制。"],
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
        "no_interface": ["en": "Address unavailable", "zh": "地址不可用"],
        "lens_failed": ["en": "Lens switch failed. Check camera settings.", "zh": "镜头切换失败，请检查相机设置"],
        "lens_wide": ["en": "Wide", "zh": "广角"],
        "lens_tele": ["en": "Tele", "zh": "长焦"],
        "lens_ultra": ["en": "Ultra wide", "zh": "超广角"],
        "lens_auto": ["en": "Auto · rear", "zh": "自动多摄"],
        "lens_front": ["en": "Front", "zh": "前置"],
        "stop_stream": ["en": "Stop streaming", "zh": "停止推流"],
        "disk_external": ["en": "External folder", "zh": "外接存储目录"],
        "disk_segment": ["en": "Split recording", "zh": "录制分段"],
        "disk_single": ["en": "Single file", "zh": "不分段"],
        "disk_min": ["en": "min", "zh": "分钟"],
        "disk_sec": ["en": "sec", "zh": "秒"],
        "console_pair": ["en": "Pair console", "zh": "配对多机控制台"],
        "console_full": ["en": "View, control & storage", "zh": "取景、控制和容量"],
        "console_rtsp": ["en": "Live view and control", "zh": "取景和控制"],
        "console_code": ["en": "Console code", "zh": "控制台校验码"],
        "console_remember": ["en": "Remember this console", "zh": "记住此控制台"],
        "console_trusted": ["en": "Remembered console", "zh": "已记住控制台"],
        "console_wait": ["en": "To remember this console, add this camera on an updated console and leave it open.", "zh": "要记住控制台，请先在新版控制台添加本机并保持打开。"],
        "console_verify": ["en": "Check the code against the one on your console before enabling this option.", "zh": "请先核对控制台上显示的校验码，一致后再勾选。"],
        "console_changed": ["en": "The request changed or expired. Turn off Remember, verify the code, then enable it again.", "zh": "请求已更换或过期，请关闭记住选项，重新核对后再勾选。"],
        "console_temporary": ["en": "Pairing temporarily will forget the remembered console.", "zh": "改为临时配对将清除已记住的控制台。"],
        "console_trust_consent": ["en": "On a trusted LAN this console can reconnect when you reopen camera mode. Changing the output or folder ends storage sharing.", "zh": "请仅在可信局域网使用。重新进入相机模式可自动重连。切换输出或目录后需重新授权容量。"],
        "console_save_failed": ["en": "Could not change pairing. Check the console and try again.", "zh": "未能更改授权，请检查控制台后重试。"],
        "console_space_reset": ["en": "Storage is no longer shared. Pair again to share the new destination.", "zh": "容量共享已关闭。要共享当前目录的容量，请重新配对。"],
        "console_confirm": ["en": "Pair", "zh": "允许配对"],
        "console_busy": ["en": "Stop streaming or recording before pairing.", "zh": "请先停止推流或录制，再配对。"],
        "console_downgrade": ["en": "Sharing space only will unpair the console.", "zh": "改为仅共享容量会解除控制台配对。"],
        "disk_share": ["en": "Space only", "zh": "仅共享容量"],
        "disk_consent": ["en": "Check the address of your trusted LAN device. Access ends when the app enters the background.", "zh": "请核对可信局域网设备的地址。App 进入后台即撤销授权。"],
        "disk_allow": ["en": "Share space only", "zh": "仅共享容量"],
        "disk_revoke": ["en": "Revoke access", "zh": "撤销授权"],
        "disk_free": ["en": "Free", "zh": "可用"],
        "disk_unknown": ["en": "Space unknown", "zh": "容量未知"],
        "disk_unavailable": ["en": "Reconnect drive or choose another folder", "zh": "请重连硬盘或重选可写目录"],
        "disk_full": ["en": "Storage full", "zh": "存储空间已满"],
        "disk_output": ["en": "Output", "zh": "输出方式"],
        "disk_file": ["en": "Record MP4", "zh": "本地录制 MP4"],
        "disk_rtsp": ["en": "RTSP streaming", "zh": "RTSP 推流"],
        "disk_phone": ["en": "Record on my iPhone", "zh": "录制到本机"],
        "disk_pick": ["en": "Choose folder or USB drive…", "zh": "选择文件夹、U 盘或移动硬盘…"],
        "disk_error": ["en": "Recording failed. Check free space, folder access and drive connection.", "zh": "录制失败，请检查剩余空间、目录权限和硬盘连接"],
        "disk_slow": ["en": "Recording stopped. Drive too slow.", "zh": "存储写入过慢，录制已停止"],
        "disk_empty": ["en": "No video was saved", "zh": "没有保存视频"],
        "disk_starting": ["en": "Preparing MP4…", "zh": "准备录制 MP4…"],
        "disk_finishing": ["en": "Saving… Do not unplug", "zh": "正在保存，请勿拔盘"],
        "disk_saved": ["en": "Saved", "zh": "已保存"],
        "disk_start": ["en": "Start recording", "zh": "开始录制"],
        "disk_stop": ["en": "Stop recording", "zh": "停止录制"],
        "start_stream": ["en": "Start streaming", "zh": "开始推流"],
        "memory_pressure": ["en": "Low memory · queue cleared", "zh": "内存紧张，已清理队列"],
        "press_to_start":   ["en": "Press play to start streaming", "zh": "点击播放按钮开始推流"],
        "camera_address": ["en": "Camera IP", "zh": "相机 IP"],
        "network_settings": ["en": "Network Settings",              "zh": "网络设置"],
        "rtsp_port":        ["en": "RTSP Port",                     "zh": "RTSP 端口"],
        "main_path":        ["en": "Original", "zh": "原画"],
        "preview_path":     ["en": "Preview", "zh": "预览流"],
        "preview_idle":     ["en": "Preview ready · encoder idle", "zh": "等待预览连接，未启动预览编码器"],
        "preview_live":     ["en": "Preview connected", "zh": "预览流已连接"],
        "preview_paused":   ["en": "Preview paused to protect the original stream", "zh": "为保障原画稳定，已暂停预览流"],
        "preview_os":       ["en": "Hardware preview requires iOS 17.4 or later.", "zh": "硬件编码预览流需要 iOS 17.4 或更新版本。"],
        "preview_help":     ["en": "On demand · up to 640 px wide, 15 fps, 1 Mbps, no audio. One viewer per path.", "zh": "预览流按需编码，宽度最高 640 像素，15 帧/秒，目标 1 Mbps，无音频。每路限一个客户端。"],
        "invalid_paths":    ["en": "Use two different paths without spaces or track conflicts.", "zh": "请填写不同的后缀，避开空格和音视频轨道路径。"],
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
        "rtsp_failure":        ["en": "RTSP server error", "zh": "RTSP 服务异常"],
        "cam_auth_status":     ["en": "Camera authorization status", "zh": "相机授权状态"],
        "cam_background":      ["en": "Camera paused in the background", "zh": "应用已进入后台，相机暂停"],
        "cam_mic_busy":        ["en": "Another app is using the microphone", "zh": "其他应用正在使用麦克风"],
        "cam_busy":            ["en": "Another app is using the camera", "zh": "其他应用正在使用相机"],
        "cam_multitasking":    ["en": "Camera unavailable while multitasking", "zh": "多任务模式下相机不可用"],
        "cam_pressure":        ["en": "System pressure interrupted the camera", "zh": "系统压力过高，相机采集已中断"],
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
        "recommend":        ["en": "Auto setup",    "zh": "推荐参数"],
        "profile_manual":   ["en": "Manual", "zh": "手动"],
        "profile_endurance":["en": "Endurance", "zh": "长效"],
        "profile_balanced": ["en": "Balanced", "zh": "均衡"],
        "profile_sports":   ["en": "Sports", "zh": "高速运动"],
        "profile_keep":     ["en": "Keep current settings", "zh": "保留当前设置"],
        "profile_stop_h264":["en": "Stop H.264 streaming to use presets.", "zh": "请先停止 H.264 推流，再选择推荐模式。"],
        "d_recommend": ["en": "Endurance lowers bitrate. Balanced uses the standard targets. Sports uses GOP 5 and caps exposure at 1/500 s through 60 fps or 1/1000 s above 60 fps. All three use H.265, adaptive bitrate and thermal protection with stabilization off. Manual keeps the current values.", "zh": "长效降低码率，均衡使用标准码率。高速运动使用 GOP 5，60 帧及以下最长曝光 1/500 秒，更高帧率为 1/1000 秒。三档均使用 H.265、自适应码率和热保护，关闭防抖。切到手动或调整受管参数会保留当前设置。"],
        "bar_ev":           ["en": "EV",            "zh": "曝光补偿"],
        "bar_wb":           ["en": "WB",            "zh": "白平衡"],
        "bar_stabilize":    ["en": "STAB",          "zh": "防抖"],
        "bar_image":        ["en": "Image",         "zh": "画面"],
        "bar_rate":         ["en": "Rate mode",     "zh": "码率模式"],
        "rate_adaptive":    ["en": "Adaptive",      "zh": "自适应"],
        "rate_target":      ["en": "Target",        "zh": "目标码率"],
        "control_on":       ["en": "On",            "zh": "开"],
        "control_off":      ["en": "Off",           "zh": "关"],
        "control_auto":     ["en": "Auto",          "zh": "自动"],
        "control_manual":   ["en": "Manual",        "zh": "手动"],
        "h_gop":            ["en": "Keyframe Interval", "zh": "关键帧间隔"],
        "h_codec":          ["en": "Codec",          "zh": "编码格式"],
        "h_zoom":           ["en": "Zoom",           "zh": "变焦"],
        "h_exposure":       ["en": "Exposure",       "zh": "曝光"],
        "h_focus":          ["en": "Focus",          "zh": "对焦"],
        "h_wb":             ["en": "White Balance",  "zh": "白平衡"],
        "h_filter":         ["en": "Filter",         "zh": "滤镜"],
        "h_audio":          ["en": "Audio",          "zh": "音频"],
        "h_flip":           ["en": "Camera Flip",    "zh": "切换镜头"],
        "h_preview_off":    ["en": "Preview Off",    "zh": "关闭预览"],
        "rotate_180":       ["en": "Rotate video 180°", "zh": "画面旋转 180°"],
        "h_horizon":        ["en": "Horizon level", "zh": "水平仪"],
        "h_perf":           ["en": "Performance",    "zh": "性能监控"],
        "h_network":        ["en": "Network Settings", "zh": "网络设置"],

        "d_start_stop":     ["en": "Red button on right edge starts/stops RTSP streaming.", "zh": "右侧红色按钮开始/停止 RTSP 推流。"],
        "d_resolution":     ["en": "Tap RES to change (4K/1080p/720p).", "zh": "点击 RES 切换分辨率 (4K/1080p/720p)。"],
        "d_bitrate":        ["en": "RTSP and MP4 remember separate targets. Set MP4 before recording, up to 200 Mbps where supported.", "zh": "RTSP 和 MP4 分别记忆码率。录制前可设置 MP4 目标，设备支持时最高 200 Mbps。"],
        "d_fps":            ["en": "Tap FPS to set frame rate (24/30/60/120).", "zh": "点击 FPS 设置帧率 (24/30/60/120)。"],
        "d_gop":            ["en": "Tap GOP to set keyframe interval.", "zh": "点击 GOP 设置关键帧间隔。"],
        "d_codec":          ["en": "Tap CODEC to switch H.264/H.265 (only when not streaming).", "zh": "点击 CODEC 切换 H.264/H.265（仅未推流时）。"],
        "d_zoom":           ["en": "Tap Zoom and use the slider.", "zh": "点击变焦，拖动滑块调整倍率。"],
        "d_exposure":       ["en": "Tap EV and use the slider to adjust exposure compensation.", "zh": "点击曝光补偿，拖动滑块调整亮度。"],
        "d_focus":          ["en": "Tap Focus, switch from Auto to Manual and adjust the slider.", "zh": "点击对焦，切换自动/手动 + 滑块。"],
        "d_wb":             ["en": "Tap WB for presets.", "zh": "点击白平衡选择预设。"],
        "d_filter":         ["en": "Tap FILTER for effects.", "zh": "点击滤镜选择效果。"],
        "d_flip":           ["en": "Choose a physical lens or automatic switching. While streaming, only compatible lenses are available.", "zh": "点镜头图标选择物理镜头或自动多摄。推流中只允许同分辨率、同帧率切换。"],
        "d_preview_off":    ["en": "Hide preview to save battery.", "zh": "隐藏预览以省电。"],
        "d_network":        ["en": "Choose a local address, port and path before streaming. Tap an address to copy its URL.", "zh": "推流前选择监听地址、端口和路径。推流中可点网卡地址复制链接。"],

        // Performance HUD title
        "temp_normal":      ["en": "Thermal · Normal",   "zh": "温度 · 正常"],
        "temp_warm":        ["en": "Thermal · Warm",     "zh": "温度 · 偏热"],
        "temp_hot":         ["en": "Thermal · Hot",      "zh": "温度 · 高温"],
        "temp_critical":    ["en": "Thermal · Critical", "zh": "温度 · 临界"],
        "temp_unknown":     ["en": "Thermal · Unknown",  "zh": "温度 · 未知"],
        "temp_cool":        ["en": "Let cool",           "zh": "请先降温"],
        "temp_cap":         ["en": "Heat cap %d%%",      "zh": "温控上限 %d%%"],
        "temp_uncapped":    ["en": "No heat cap",        "zh": "温控未限码率"],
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
