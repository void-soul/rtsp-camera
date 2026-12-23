/// Sustained-stream targets in Mbps. Call after validating the active lens's FPS.
struct StreamProfile {
    let bitrate: Int
    let gop: Int
    let codec = "h265"
    let adaptive = true

    init(width: Int, height: Int, fps: Int, hdr: Bool) {
        let rates: (normal: Int, fast: Int, highSpeed: Int)
        switch width * height {
        case ...(640 * 480):   rates = (1, 2, 4)
        case ...(1280 * 720):  rates = (3, 5, 10)
        case ...(1280 * 960):  rates = (4, 7, 14)
        case ...(1920 * 1080): rates = (6, 10, 20)
        case ...(2560 * 1440): rates = (10, 15, 30)
        case ...(2560 * 1920): rates = (12, 20, 40)
        default:             rates = (15, 25, 50)
        }
        let base = fps <= 30 ? rates.normal : (fps <= 60 ? rates.fast : rates.highSpeed)
        bitrate = hdr ? (base * 6 + 4) / 5 : base
        gop = min(fps, 30)
    }
}
