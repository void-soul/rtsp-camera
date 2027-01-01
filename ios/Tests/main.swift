import AVFoundation
import VideoToolbox
import CoreImage
import Network

// Fail on a stalled encoder teardown instead of leaving CI blocked forever.
DispatchQueue.global().asyncAfter(deadline: .now() + 45) { fatalError("Test timeout") }

func checkLensPreferences() {
    let suite = "RTSPCamera.tests." + UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    defer { defaults.removePersistentDomain(forName: suite) }
    let wide = LensSettings("wide", defaults: defaults)
    let tele = LensSettings("tele", defaults: defaults)
    let auto = LensSettings("auto", defaults: defaults)
    wide.zoom = 1.75
    wide.bias = -1.5
    wide.focus = 0
    wide.stabilization = false
    wide.whiteBalance = "CLOUDY"
    wide.exposure = .init(mode: .fixed(500), iso: 800)
    tele.zoom = 3.5
    tele.focus = 0.625
    tele.exposure = .init(mode: .motion(250))
    let reopened = LensSettings("wide", defaults: UserDefaults(suiteName: suite)!)
    precondition(reopened.zoom == 1.75 && reopened.bias == -1.5 && reopened.focus == 0)
    precondition(reopened.whiteBalance == "CLOUDY" && reopened.exposure == .init(mode: .fixed(500), iso: 800))
    precondition(auto.zoom == nil && auto.focus == nil && auto.whiteBalance == "AUTO" && auto.bias == 0)
    precondition(auto.exposure == .init() && auto.stabilization && !reopened.stabilization)
    reopened.focus = nil
    reopened.whiteBalance = "AUTO"
    reopened.exposure = .init(mode: .lowLight)
    precondition(wide.focus == nil && wide.whiteBalance == "AUTO" && wide.exposure == .init(mode: .lowLight))
    precondition(tele.zoom == 3.5 && tele.focus == 0.625 && tele.exposure == .init(mode: .motion(250)))
    defaults.set(Data([0xff]), forKey: "lens.tele.exposure")
    tele.zoom = .nan
    tele.focus = 1.5
    precondition(tele.exposure == .init() && tele.zoom == nil && tele.focus == 1)
}
checkLensPreferences()

func checkUploadMeter() {
    var meter = UploadMeter()
    precondition(meter.sample(["en0": UInt32.max - 2_000_000, "en8": 100], at: 1) == 0)
    // Both counters advance, but only Wi-Fi wraps. A new interface has no baseline.
    precondition(meter.sample(["en0": 2_999_999, "en8": 120, "en1": 500], at: 2) == 5_000_020)
    // Wi-Fi resets, Ethernet disappears, and en1 uploads 500 bytes in half a second.
    precondition(meter.sample(["en0": 0, "en1": 1000], at: 2.5) == 1000)
    precondition(meter.sample(["en8": 8000], at: 3) == 0)
    precondition(meter.sample(["en8": 20_000], at: 13) == 0)
    precondition(meter.sample(["en8": 20_025], at: 14) == 25)
    _ = UploadMeter.counters()
}
checkUploadMeter()

func checkRuntimeLanguage() {
    let previous = L.language
    defer { L.language = previous }
    L.language = "zh"
    let wide = LocalizedMessage("lens_wide")
    let unavailable = LocalizedMessage("no_interface", detail: "10.0.0.1")
    let keys = ["lens_wide", "lens_ultra", "lens_tele", "lens_front", "lens_auto",
                "lens_failed", "exposure_reset", "exposure_unavailable", "cam_err_interrupted",
                "cam_background", "cam_busy", "cam_pressure", "cam_mic_busy", "cam_multitasking",
                "cam_err_runtime", "cam_err_input", "rtsp_failure", "encode_config_error",
                "video_timeout", "critical", "temp_normal", "bar_stabilize"]
    let messages = keys.map { LocalizedMessage($0) }
    let chinese = messages.map(\.text)
    precondition(wide.text == "广角" && unavailable.text == "地址不可用 · 10.0.0.1")
    L.language = "en"
    precondition(wide.text == "Wide" && unavailable.text == "Address unavailable · 10.0.0.1")
    for (message, zh) in zip(messages, chinese) {
        precondition(zh != message.text && message.text != message.key, "Missing translation: \(message.key)")
    }
    L.language = "zh"
    precondition(messages.map(\.text) == chinese)
    Swift.print("Runtime language round-trip passed")
}
checkRuntimeLanguage()

func checkHorizon() {
    for side in [-1.0, 1.0] {
        var filter = HorizonFilter()
        precondition(filter.update(x: side, y: 0) == 0)
        precondition(filter.update(x: side * cos(.pi / 6), y: side * 0.5) == -30)
        precondition(filter.update(x: side * cos(.pi / 6), y: -side * 0.5) == 30)
        precondition(filter.update(x: 0.01, y: 0.02) == nil)
        precondition(filter.update(x: side, y: 0) == 0)
        precondition(filter.update(x: side, y: side * 0.01) == -0.2)
        precondition(filter.update(x: .nan, y: 0) == nil)
        precondition(filter.update(x: side * 0.01, y: 1) == -side * 89.4)
        precondition(filter.update(x: -side * 0.01, y: 1) == side * 89.4)
    }
}
checkHorizon()

func checkCaptureOrientation() {
    let suite = "RTSPCamera.orientation." + UUID().uuidString
    let defaults = UserDefaults(suiteName: suite)!
    defer { defaults.removePersistentDomain(forName: suite) }
    var framing = CaptureFraming(defaults: defaults)
    precondition(framing.mode == .landscape && framing.direction == .landscapeRight)
    defaults.set("unsupported", forKey: "captureOrientation")
    precondition(CaptureFraming(defaults: defaults).mode == .landscape)
    framing.select(.portrait, defaults: defaults)
    framing.follow(.landscapeLeft)
    precondition(framing.direction == .portrait && !framing.tracksGravity)
    precondition(CaptureFraming(defaults: defaults).mode == .portrait)
    framing.rotated180 = true
    precondition(framing.direction == .portraitUpsideDown)
    framing.rotated180 = false
    framing.select(.auto, defaults: defaults)
    precondition(framing.direction == .portrait)
    var filter = GravityFilter()
    for (x, y, direction) in [(-1.0, 0.0, CaptureDirection.landscapeRight), (0, -1, .portrait),
                              (1, 0, .landscapeLeft), (0, 1, .portraitUpsideDown)] {
        precondition(filter.update(x: x, y: y) == nil)
        precondition(filter.update(x: x, y: y) == nil)
        precondition(filter.update(x: 0.01, y: 0.01) == nil)
        precondition(filter.update(x: x, y: y) == nil)
        precondition(filter.update(x: x, y: y) == nil)
        precondition(filter.update(x: x, y: y) == direction)
        for _ in 0..<4 { precondition(filter.update(x: 0.68, y: 0.72) == nil) }
        framing.follow(direction)
        precondition(framing.direction == direction && direction.reversed.reversed == direction)
        let portrait = direction.orientation == .portrait
        let size = direction.dimensions(width: 3840, height: 2160)
        precondition(size == (portrait ? (2160, 3840) : (3840, 2160)))
        // Lock is attached to server/recording lifetime, independent of PLAY.
        framing.locked = true
        framing.follow(portrait ? .landscapeLeft : .portrait)
        framing.select(.landscape, defaults: defaults)
        precondition(framing.mode == .auto && framing.direction == direction && !framing.tracksGravity)
        framing.locked = false
        precondition(framing.tracksGravity)
    }
    for (w, h) in [(3840, 2160), (2560, 1920), (1280, 720), (640, 480)] {
        let a = PreviewStream.dimensions(width: w, height: h)
        let b = PreviewStream.dimensions(width: h, height: w)
        precondition(a.width == 640 && a.height % 2 == 0 && a.width * h == a.height * w)
        precondition(b == (a.height, a.width))
    }
    let frame = CIImage(color: .black).cropped(to: CGRect(x: 0, y: 0, width: 720, height: 1280))
    precondition(DirectorViewfinder.thumbnail(frame, longEdge: 640).extent.size == CGSize(width: 360, height: 640))
    precondition(DirectorViewfinder.thumbnail(frame, longEdge: 320).extent.size == CGSize(width: 180, height: 320))
}
checkCaptureOrientation()

func checkCapturePresets() {
    let sample = #"{"version":1,"name":"球场","resolution":"1920x1080","fps":60,"bitrate":25,"recordingBitrate":60,"gop":5,"adaptiveBitrate":true,"shutter":500,"stabilization":true,"codec":"h265","orientation":"auto"}"#
    let p = CapturePreset.parse(sample)!
    precondition(p.name == "球场" && p.shutter == 500 && p.orientation == "auto")
    for item in CapturePreset.builtins(chinese: true) + CapturePreset.builtins(chinese: false) + [p] {
        let encoded = try! JSONEncoder().encode(item)
        precondition(CapturePreset.parse(String(decoding: encoded, as: UTF8.self)) == item)
        let payload = try! JSONSerialization.data(withJSONObject: item.stream)
        precondition(StreamUpdate.parse(payload)?.streaming == nil && StreamUpdate.parse(payload)?.valid == true)
    }
    for (from,to) in [("500", "30"), ("\"version\":1", "\"version\":2"), ("true", "1"), ("auto", "tilted")] {
        precondition(CapturePreset.parse(sample.replacingOccurrences(of: from, with: to)) == nil)
    }
    var stream: ConsoleJSON = ["ready": true, "streaming": false, "recording": false, "starting": false,
                               "stopping": false, "recordingBitrate": 40, "codec": "h265", "orientation": "auto",
                               "formats": [["resolution": "1920x1080", "fps": [60,30]] as ConsoleJSON]]
    let meter: ConsoleJSON = ["shutterOptions": [0,500], "stabilizationSupported": true]
    precondition(p.issue(stream,meter) == nil)
    stream["orientation"] = "portrait"
    precondition(p.issue(stream,meter) == "orientation")
    stream["recording"] = true
    precondition(p.issue(stream,meter) == "busy")
}
checkCapturePresets()

// Exercise the real request state machine without starting a listener or using a device.
func checkRTSPPause() {
    let preview = RTSPMount(path: "/preview", videoCodec: "h264", audioEnabled: false, udpBasePort: 50004)
    let server = SimpleRTSPServer(port: 9527, path: "/live", videoCodec: "h264", audioEnabled: true, preview: preview)
    func session(_ owner: SimpleRTSPServer) -> RTSPSession {
        owner.register(NWConnection(host: "127.0.0.1", port: 9527, using: .tcp))
    }
    @discardableResult
    func send(_ client: RTSPSession, _ method: String, _ path: String, _ status: Int = 200, _ transport: String = "") -> Bool {
        let header = transport.isEmpty ? "" : "Transport: " + transport + "\r\n"
        let (response, start) = client.processRequest("\(method) rtsp://127.0.0.1:9527\(path) RTSP/1.0\r\nCSeq: 1\r\n\(header)\r\n")
        precondition(response.hasPrefix("RTSP/1.0 \(status) "), response)
        if method == "OPTIONS" { precondition(response.contains("PAUSE")) }
        return start
    }
    let tcp = "RTP/AVP/TCP;interleaved=4-5"
    let main = session(server), small = session(server)
    var starts = 0, stops = 0, udp = 0
    var sender = 0
    server.main.onSessionPlay = { _, _, _, tcp, _, v, a, _, generation in
        sender = generation
        precondition(tcp && v == 4 && a == 6)
        starts += 1
    }
    server.main.onSessionStop = { stops += 1 }
    preview.onSessionPlay = { _, video, _, tcp, _, _, _, _, _ in
        precondition(!tcp && video == 6000)
        udp += 1
    }
    send(main, "OPTIONS", "/live")
    send(main, "PAUSE", "/live", 455)
    send(main, "SETUP", "/live/track0", 200, tcp)
    send(main, "SETUP", "/live/track1", 200, "RTP/AVP/TCP;interleaved=6-7")
    send(small, "SETUP", "/preview/track0", 200, "RTP/AVP;client_port=6000-6001")
    precondition(send(small, "PLAY", "/preview"))
    small.triggerSessionPlay(small.playGeneration)
    precondition(send(main, "PLAY", "/live"))
    let delayed = main.playGeneration
    send(main, "PAUSE", "/live")
    precondition(send(main, "PLAY", "/live"))
    main.triggerSessionPlay(delayed)
    precondition(starts == 0 && stops == 0)
    main.triggerSessionPlay(main.playGeneration)
    precondition(!send(main, "PLAY", "/live"))
    precondition(starts == 1 && server.main.transport == "TCP")
    let oldSender = sender
    precondition(main.acceptsSender(oldSender))
    send(main, "PAUSE", "/live")
    precondition(!main.acceptsSender(oldSender))
    send(main, "PAUSE", "/live", 455)
    precondition(stops == 1 && server.main.sessionState == "paused" && preview.sessionState == "playing")
    send(main, "PLAY", "/live")
    main.triggerSessionPlay(main.playGeneration)
    precondition(starts == 2 && !server.main.clientIP.isEmpty)
    precondition(main.acceptsSender(sender) && !main.acceptsSender(oldSender))
    send(small, "PAUSE", "/preview")
    send(small, "PLAY", "/preview")
    small.triggerSessionPlay(small.playGeneration)
    precondition(udp == 2 && preview.transport == "UDP")
    send(session(server), "SETUP", "/live/track0", 453, tcp)
    send(main, "PAUSE", "/live")
    let replacement = session(server)
    send(replacement, "SETUP", "/live/track0", 200, tcp)
    precondition(stops == 2 && server.main.sessionState == "connected" && preview.sessionState == "playing")
    let low = RTSPMount(path: "/preview", videoCodec: "h264", audioEnabled: false, udpBasePort: 50004)
    let movie = SimpleRTSPServer(port: 9527, path: "/live", videoCodec: "h264", audioEnabled: false,
                                 preview: low, mainEnabled: false)
    send(session(movie), "DESCRIBE", "/live", 503)
    let monitor = session(movie)
    send(monitor, "SETUP", "/preview/track0", 200, tcp)
    send(monitor, "PLAY", "/preview")
    monitor.triggerSessionPlay(monitor.playGeneration)
    precondition(movie.main.sessionState == "idle" && low.sessionState == "playing")
}
checkRTSPPause()

func checkPreviewPaths() {
    precondition(RTSPMount.normalize("live") == "/live")
    precondition(RTSPMount.normalize(" /cam/main/ ") == "/cam/main")
    for bad in ["/", "a b", "../x", "a//b", "a?b", "x#y", "a%2Fb"] {
        precondition(RTSPMount.normalize(bad) == nil, bad)
    }
    precondition(!RTSPMount.distinct("/live", "/live"))
    precondition(!RTSPMount.distinct("/live", "/live/track0"))
    let preview = RTSPMount(path: "/cam/low", videoCodec: "h264", audioEnabled: false, udpBasePort: 50004)
    let server = SimpleRTSPServer(port: 9527, path: "/cam/main", videoCodec: "h265", audioEnabled: true, preview: preview)
    precondition(server.resolve("rtsp://camera:9527/cam/main/", setup: false) === server.main)
    precondition(server.resolve("/cam/main/track1", setup: true) === server.main)
    precondition(server.resolve("rtsp://camera:9527/cam/low/track0?key=1", setup: true) === preview)
    precondition(server.resolve("/cam/low/track0", setup: false) == nil)
    precondition(server.resolve("/cam/low2", setup: false) == nil)
    let single = SimpleRTSPServer(port: 9527, path: "/live", videoCodec: "h265", audioEnabled: true)
    precondition(single.resolve("/preview", setup: false) == nil)
    for fps in [24, 25, 30, 50, 60, 120] {
        var cadence = PreviewCadence()
        let count = (0..<(fps * 10)).filter { cadence.accept(Int64($0) * 1_000_000 / Int64(fps)) }.count
        precondition(count == 150)
        precondition(cadence.accept(80_000_000))
        precondition(!cadence.accept(80_001_000))
        precondition(cadence.accept(0))
    }
    let stream = PreviewStream()
    stream.protect(true, server: server, now: 10)
    precondition(stream.paused && !stream.playing)
    stream.protect(false, server: server, now: 24)
    precondition(stream.paused)
    stream.protect(false, server: server, now: 25)
    precondition(!stream.paused && !stream.playing)
}
checkPreviewPaths()

func checkSlowReader() {
    let queue = FrameProvider<Data>(capacity: 2, byteLimit: 8)
    let blocked = DispatchSemaphore(value: 0)
    let resume = DispatchSemaphore(value: 0)
    let recovered = DispatchSemaphore(value: 0)
    var requests = 0
    queue.keyframeRequester = { requests += 1 }
    queue.setConsumer { frame in
        if frame.timestampUs == 0 {
            blocked.signal()
            resume.wait()
        } else {
            precondition(frame.isKeyFrame && frame.timestampUs == 5)
            recovered.signal()
        }
    }
    let data = Data(repeating: 1, count: 4)
    queue.add(data, timestampUs: 0, isKeyFrame: true)
    precondition(blocked.wait(timeout: .now() + 2) == .success)
    for t in 1...4 { queue.add(data, timestampUs: Int64(t)) }
    precondition(requests == 1 && queue.totalDroppedFrames == 4)
    queue.add(data, timestampUs: 5, isKeyFrame: true)
    resume.signal()
    precondition(recovered.wait(timeout: .now() + 2) == .success)
    queue.setConsumer(nil)
    precondition(!queue.hasConsumer)
    print("Slow reader and keyframe recovery passed")
}

func checkDropAccounting() {
    let q = FrameProvider<Data>(capacity: 10, byteLimit: 128)
    q.setExpectedFPS(60)
    q.setConsumer { _ in }
    q.add(Data([1]), timestampUs: 0)
    q.recordCaptureDrop(reason: "FrameWasLate")
    q.recordEncoderDrop()
    precondition(q.totalDroppedFrames == 2)
    q.add(Data([2]), timestampUs: 50_000)
    let stats = q.dropStats
    precondition(stats.camera == 1 && stats.lastCameraReason == "FrameWasLate")
    precondition(stats.encoder == 1 && stats.gaps == 2 && stats.total == 2)
    q.setConsumer(nil)
    q.recordEncoderDrop()
    q.recordCaptureDrop()
    precondition(q.dropStats.total == 0 && q.dropStats.lastCameraReason == nil)
}
checkDropAccounting()

func checkTimestampGaps() {
    let provider = FrameProvider<Data>(capacity: 10, byteLimit: 128)
    provider.setExpectedFPS(60)
    provider.setConsumer { _ in }
    let data = Data([1])
    provider.add(data, timestampUs: 0)
    provider.recordCaptureDrop()
    provider.add(data, timestampUs: 116_678)
    precondition(provider.totalDroppedFrames == 6)
    // Capture callbacks can arrive after the encoder has already shown the gap.
    provider.recordCaptureDrop()
    provider.add(data, timestampUs: 133_345)
    precondition(provider.totalDroppedFrames == 6)
    provider.setExpectedFPS(30)
    provider.add(data, timestampUs: 300_000)
    provider.add(data, timestampUs: 333_333)
    precondition(provider.totalDroppedFrames == 6)
    provider.setConsumer(nil)
    precondition(provider.totalDroppedFrames == 0)
}

func checkCaptureDemand() {
    let idle = CaptureDemand(audio: true)
    precondition(!idle.video && !idle.microphone)
    precondition(!idle.needsVideo(viewfinder: false, switchingLens: false))
    precondition(idle.needsVideo(viewfinder: true, switchingLens: false))
    precondition(idle.needsVideo(viewfinder: false, switchingLens: true))
    let preview = CaptureDemand(preview: true, audio: true)
    precondition(preview.video && !preview.microphone)
    precondition(CaptureDemand(priming: true) == preview)
    precondition(CaptureDemand(main: true) == preview)
    let both = CaptureDemand(main: true, preview: true, audio: true)
    precondition(both.video && both.microphone)
    precondition(CaptureDemand(recording: true, audio: true) == both)
    precondition(CaptureDemand(recording: true) == preview)

    let finder = DirectorViewfinder()
    var transitions = [Bool]()
    finder.onActivityChanged = { transitions.append($0) }
    finder.clear()
    precondition(transitions.isEmpty)
    _ = finder.read(small: true)
    finder.invalidateFrame()
    _ = finder.read(small: false)
    precondition(transitions == [true])
    finder.clear()
    precondition(transitions == [true, false])
    _ = finder.read(small: false)
    RunLoop.main.run(until: Date(timeIntervalSinceNow: 1.4))
    precondition(transitions == [true, false, true, false])
}

func checkVideo() {
    let encoder = H264Encoder()
    var pixelBuffer: CVPixelBuffer?
    let attributes = [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary
    precondition(CVPixelBufferCreate(nil, 1280, 720, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                     attributes, &pixelBuffer) == kCVReturnSuccess)
    var frames = 0
    encoder.setCallback { video, _, _ in
        var frame = RTPFrame(sequence: 0, timestamp: 0, ssrc: 1, tcpChannel: 0, stamp: nil)
        frame.video(video) { _, _ in fatalError() }
        precondition(frame.packets > 0)
        frames += 1
    }
    for i in 0..<40 {
        let before = frames
        let codec = i.isMultiple(of: 2) ? "h265" : "h264"
        encoder.configure(width: 1280, height: 720, codec: codec, fps: 60, bitrateMbps: 5, gop: 10)
        precondition(encoder.shouldPrimeSDP())
        precondition(!encoder.shouldPrimeSDP(at: .infinity))
        for j in 0..<6 {
            encoder.encode(pixelBuffer: pixelBuffer!, timestampUs: Int64(j * 16_667))
        }
        encoder.stop()
        precondition(frames > before && !encoder.shouldPrimeSDP())
    }
    print("40 H.264/HEVC start-stop cycles, \(frames) frames")
}

func checkHDRTransition() {
    guard VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC) else { return }
    let encoder = H264Encoder()
    var frames = 0
    encoder.setCallback { video, _, _ in
        precondition(!video.units.isEmpty && video.hevc)
        frames += 1
    }
    for hdr in [false, true, false] {
        let type = hdr ? kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        var buffer: CVPixelBuffer?
        let attrs = [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary
        precondition(CVPixelBufferCreate(nil, 1280, 720, type, attrs, &buffer) == kCVReturnSuccess)
        encoder.configure(width: 1280, height: 720, codec: "h265", fps: 60, bitrateMbps: 5, gop: 10, hdr: hdr)
        for i in 0..<12 {
            encoder.encode(pixelBuffer: buffer!, timestampUs: Int64(i * 16_667))
        }
        let deadline = Date().addingTimeInterval(3)
        while encoder.shouldPrimeSDP(ifBusy: true) && Date() < deadline { Thread.sleep(forTimeInterval: 0.01) }
        precondition(!encoder.shouldPrimeSDP() && encoder.vps != nil && encoder.sps != nil && encoder.pps != nil)
    }
    encoder.stop()
    precondition(frames == 36)
    print("HEVC SDR → HLG → SDR, \(frames) frames")
}

func checkAudio(rate: Int32) {
    let encoder = AudioEncoder()
    var timestamps: [Int64] = []
    encoder.setCallback { data, pts in
        precondition(!data.isEmpty)
        timestamps.append(pts)
    }
    encoder.configure(sampleRate: 44_100, channels: 1)
    let format = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: Double(rate),
                               channels: 1, interleaved: true)!
    let pcm = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 1024)!
    pcm.frameLength = 1024
    memset(pcm.int16ChannelData![0], 0, 2048)
    for i in 0..<160 {
        var sample: CMSampleBuffer?
        let pts = CMTime(value: Int64(i * 1024), timescale: rate)
        precondition(CMAudioSampleBufferCreateWithPacketDescriptions(
            allocator: nil, dataBuffer: nil, dataReady: false, makeDataReadyCallback: nil, refcon: nil,
            formatDescription: format.formatDescription, sampleCount: 1024,
            presentationTimeStamp: pts, packetDescriptions: nil, sampleBufferOut: &sample) == noErr)
        precondition(CMSampleBufferSetDataBufferFromAudioBufferList(
            sample!, blockBufferAllocator: nil, blockBufferMemoryAllocator: nil,
            flags: 0, bufferList: pcm.audioBufferList) == noErr)
        let mapped = CMTimeAdd(pts, CMTime(value: 10, timescale: 1))
        encoder.encode(sampleBuffer: sample!, presentationTime: rate == 48_000 ? mapped : nil)
    }
    encoder.stop()
    // Allow for converter priming and one unflushed packet.
    precondition(abs(Double(timestamps.count) - 160 * 44_100 / Double(rate)) <= 2)
    precondition(timestamps.first == (rate == 48_000 ? 10_000_000 : 0))
    for (a, b) in zip(timestamps, timestamps.dropFirst()) {
        precondition((23_219...23_220).contains(b - a))
    }
    print("\(rate) Hz → 44100 Hz, \(timestamps.count) AAC packets")
}

checkSlowReader()
checkTimestampGaps()
checkCaptureDemand()
checkVideo()
checkHDRTransition()
for rate: Int32 in [8000, 16000, 44100, 48000] { checkAudio(rate: rate) }

func checkThermalPolicy() {
    var policy = ThermalPolicy()
    func sample(_ state: ProcessInfo.ThermalState, _ stress: Bool, _ now: Double, _ expected: Double, limit: Int? = nil) {
        policy.update(state, stressed: stress, now: now)
        precondition(policy.factor == expected, "Unexpected thermal limit at \(now)")
        precondition(policy.bitrateLimitPercent == limit, "Wrong HUD thermal limit at \(now)")
    }
    sample(.nominal, true, 0, 1)
    sample(.fair, true, 100, 1)
    sample(.serious, false, 200, 1)
    sample(.serious, true, 201, 1)
    sample(.serious, false, 210, 1)
    sample(.serious, true, 211, 1)
    sample(.serious, true, 221, 0.75, limit: 75)
    sample(.serious, true, 256, 0.5, limit: 50)
    sample(.serious, false, 257, 0.5, limit: 50)
    sample(.serious, false, 286, 0.5, limit: 50)
    sample(.serious, false, 287, 0.75, limit: 75)
    sample(.serious, false, 317, 1)
    sample(.serious, true, 318, 1)
    sample(.serious, true, 328, 0.75, limit: 75)
    sample(.fair, true, 329, 1)
    sample(.critical, false, 330, 0)
    print("Thermal policy passed")
}
checkThermalPolicy()

func checkWatchdog() {
    var watchdog = VideoWatchdog()
    for _ in 1...14 { precondition(watchdog.tick(silent: true, canRestart: false) == .wait) }
    precondition(watchdog.tick(silent: true, canRestart: false) == .stop)
    var recovered = VideoWatchdog()
    for _ in 1...14 { precondition(recovered.tick(silent: true, canRestart: false) == .wait) }
    precondition(recovered.tick(silent: true, canRestart: true) == .restart)
    for _ in 1...14 { precondition(recovered.tick(silent: true, canRestart: true) == .wait) }
    precondition(recovered.tick(silent: true, canRestart: true) == .stop)
    precondition(watchdog.tick(silent: false, canRestart: false) == .wait)
    for _ in 1...3 { precondition(watchdog.tick(silent: true, canRestart: true) == .wait) }
    precondition(watchdog.tick(silent: true, canRestart: true) == .restart)
    for _ in 1...14 { precondition(watchdog.tick(silent: true, canRestart: true) == .wait) }
    precondition(watchdog.tick(silent: true, canRestart: true) == .stop)
}
checkWatchdog()

func checkRTSPFraming() {
    let body = Data([0x24, 0x01, 0, 2, 0xff, 7, 13, 10, 13, 10])
    let header = "SET_PARAMETER rtsp://camera/live RTSP/1.0\r\nCSeq: 7\r\ncontent-Length: 10\r\n\r\n"
    let next = "GET_PARAMETER rtsp://camera/live RTSP/1.0\r\nCSeq: 8\r\n\r\n"
    let request = Data(header.utf8) + body
    for i in 0..<request.count {
        precondition(RTSPRequest.parse(request.prefix(i)) == .incomplete)
    }
    let both = request + Data(next.utf8)
    precondition(RTSPRequest.parse(both) == .complete(header: header, bytes: request.count))
    precondition(RTSPRequest.parse(both.dropFirst(request.count)) == .complete(header: next, bytes: next.utf8.count))
    for length in ["-1", "65537", "x", "0\r\nContent-Length: 1"] {
        let bad = header.replacingOccurrences(of: "Length: 10", with: "Length: " + length)
        precondition(RTSPRequest.parse(Data(bad.utf8)) == .invalid)
    }
}
checkRTSPFraming()

func checkChannelSetup() {
    let tcp = "Transport: RTP/AVP/TCP;unicast"
    var channels = InterleavedChannels()
    precondition(channels.setup(isAudio: false, transport: tcp + ";interleaved=2-3"))
    precondition(channels.setup(isAudio: true, transport: tcp + ";interleaved=4-5"))
    precondition(channels.setup(isAudio: true, transport: tcp))
    precondition(channels.video == 2 && channels.audio == 4)
    for pair in ["1-2", "2-3", "3-4", "8-10", "255-256", "-1", ""] {
        precondition(!channels.setup(isAudio: true, transport: tcp + ";interleaved=" + pair))
        precondition(channels.video == 2 && channels.audio == 4)
    }
    precondition(channels.setup(isAudio: true, transport: tcp + ";Interleaved=254-255;mode=play"))
    precondition(channels.audio == 254)
    var odd = InterleavedChannels()
    precondition(odd.setup(isAudio: true, transport: tcp + ";interleaved=1-2"))
    precondition(odd.setup(isAudio: false, transport: tcp))
    precondition(odd.video == 4 && odd.audio == 1)
}
checkChannelSetup()

func checkInvalidVideoRecovery() {
    let encoder = H264Encoder()
    let bad = EncodedVideo(Data([0, 0, 0, 8, 0x65, 0x80]), hevc: false)
    precondition(bad == nil)
    precondition(EncodedVideo(Data([0, 0, 0, 1, 0x26]), hevc: true) == nil)
    precondition(EncodedVideo(Data([0, 0, 0, 0]), hevc: false) == nil)
    let idr = EncodedVideo(Data([2, 0x65, 0x80]), hevc: false, lengthBytes: 1,
                           parameters: [Data([0x67, 9]), Data([0x68, 1])])!
    let delta = EncodedVideo(Data([0, 2, 0x41, 0x80]), hevc: false, lengthBytes: 2)!
    precondition(idr.units == [Data([0x67, 9]), Data([0x68, 1]), Data([0x65, 0x80])])
    precondition(delta.units == [Data([0x41, 0x80])])
    var delivered: [Int64] = []
    var dropped = 0
    encoder.setCallback(onDrop: { dropped += 1 }) { _, _, timestamp in delivered.append(timestamp) }
    var watchdog = VideoWatchdog()
    for i in 1...4 {
        encoder.publish(bad, isKeyFrame: true, timestampUs: Int64(i), now: Double(i))
        encoder.publish(delta, isKeyFrame: false, timestampUs: Int64(i), now: Double(i) + 0.1)
        precondition(delivered.isEmpty && encoder.frameCount == 0)
        let action = watchdog.tick(silent: encoder.currentFps == 0, canRestart: true)
        precondition(action == (i == 4 ? .restart : .wait))
    }
    precondition(dropped == 8)
    encoder.publish(idr, isKeyFrame: true, timestampUs: 5, now: 5)
    encoder.publish(delta, isKeyFrame: false, timestampUs: 6, now: 5.1)
    precondition(delivered == [5, 6] && encoder.frameCount == 2)
    encoder.recordSkippedInput()
    encoder.publish(delta, isKeyFrame: false, timestampUs: 8, now: 5.2)
    precondition(dropped == 9 && delivered == [5, 6, 8] && encoder.frameCount == 3)
}
checkInvalidVideoRecovery()

func checkPacketizer(hevc: Bool) {
    let stamp: UInt64 = 0x0102030405060708
    let config = hevc ? Data([0x40, 1, 9]) : Data([0x67, 9])
    let header = hevc ? Data([0x26, 1]) : Data([0x65])
    let payload = Data(repeating: 0x53, count: 3000)
    let nalu = header + payload
    var encoded = NetworkTime.bytes(UInt32(config.count)) + config
    encoded.append(NetworkTime.bytes(UInt32(nalu.count)))
    encoded.append(nalu)
    var udp = RTPFrame(sequence: .max, timestamp: 125, ssrc: 7, tcpChannel: nil, stamp: stamp)
    var packets: [Data] = []
    let video = EncodedVideo(encoded, hevc: hevc)!
    udp.video(video) { packet, _ in packets.append(packet) }
    precondition(packets.count == 4 && udp.sequence == 3)
    precondition(packets[0][0] == 0x90 && packets[0][1] == 96)
    precondition(NetworkTime.read(packets[0], at: 17) == stamp)
    precondition(packets[0].dropFirst(28) == config)
    var restored = Data()
    let overhead = hevc ? 3 : 2
    for i in 1..<packets.count {
        let p = packets[i]
        precondition(p.count <= 1412 && p[0] == 0x80 && p[1] == (i == 3 ? 0xe0 : 96))
        precondition(p[2] == 0 && Int(p[3]) == i - 1 && p[7] == 125 && p[11] == 7)
        precondition(p[12] == (hevc ? 0x62 : 0x7c))
        if hevc { precondition(p[13] == 1) }
        let flags: UInt8 = i == 1 ? 0x80 : (i == 3 ? 0x40 : 0)
        precondition(p[11 + overhead] == (flags | (hevc ? 19 : 5)))
        restored.append(p.dropFirst(12 + overhead))
    }
    precondition(restored == payload)
    precondition(udp.payloadBytes == config.count + payload.count + 3 * overhead)
    precondition(udp.bytes == udp.payloadBytes + 4 * 12 + 16)
    var tcp = RTPFrame(sequence: .max, timestamp: 125, ssrc: 7, tcpChannel: 4, stamp: stamp)
    tcp.video(video) { _, _ in fatalError() }
    var wire = Data()
    for packet in packets {
        wire.append(contentsOf: [0x24, 4])
        wire.append(NetworkTime.bytes(UInt16(packet.count)))
        wire.append(packet)
    }
    precondition(tcp.data == wire && tcp.bytes == udp.bytes)
    let report = Data([0x80, 0xc8, 0, 6])
    tcp.appendReport(report)
    wire.append(contentsOf: [0x24, 5, 0, 4])
    wire.append(report)
    precondition(tcp.data == wire && tcp.bytes == udp.bytes && tcp.packets == udp.packets)
    precondition(EncodedVideo(encoded.dropLast(), hevc: hevc) == nil)
}
checkPacketizer(hevc: false)
checkPacketizer(hevc: true)

func checkAudioPacket() {
    var frame = RTPFrame(sequence: 1, timestamp: 2, ssrc: 3, tcpChannel: 2, stamp: nil)
    frame.audio(Data([7, 8])) { _, _ in fatalError() }
    precondition(frame.data == Data([0x24, 2, 0, 18, 0x80, 0xe1, 0, 1, 0, 0, 0, 2, 0, 0, 0, 3,
                                      0, 16, 0, 16, 7, 8]))
}
checkAudioPacket()

func checkUDPFailures() {
    let batch = UDPFrame()
    batch.record(success: false, size: 128, payload: 116)
    batch.record(success: true, size: 1400, payload: 1388)
    precondition(batch.errors == 1 && batch.sent == 1 && batch.bytes == 1400 && batch.payloadBytes == 1388)
    var failures = UDPFailurePolicy()
    precondition(!failures.shouldDisconnect(failed: true, now: 0))
    precondition(!failures.shouldDisconnect(failed: false, now: 1))
    precondition(!failures.shouldDisconnect(failed: true, now: 2))
    precondition(!failures.shouldDisconnect(failed: true, now: 3))
    precondition(failures.shouldDisconnect(failed: true, now: 4))
}
checkUDPFailures()
print("RTSP framing, H.264/HEVC/AAC RTP packetization, transport failures and video watchdog passed")

func checkStreamProfiles() {
    for (width, height, fps, hdr, expected) in [
        (640, 480, 24, false, 1), (1280, 720, 30, false, 3),
        (1280, 960, 60, false, 7), (1920, 1080, 30, false, 6),
        (1920, 1080, 60, false, 10), (1920, 1080, 120, false, 20),
        (2560, 1440, 60, false, 15), (2560, 1920, 60, false, 20),
        (3840, 2160, 30, false, 15), (3840, 2160, 60, false, 25),
        (3840, 2160, 60, true, 30), (3840, 2160, 120, true, 60)
    ] {
        let profile = StreamProfile(mode: .balanced, width: width, height: height, fps: fps, hdr: hdr)!
        precondition(profile.bitrate == expected && profile.gop == min(30, fps))
        precondition(profile.codec == "h265" && profile.adaptive)
    }
    func fourK(_ mode: StreamMode, fps: Int = 60, hdr: Bool = false) -> StreamProfile? {
        StreamProfile(mode: mode, width: 3840, height: 2160, fps: fps, hdr: hdr)
    }
    precondition(StreamMode.saved(nil, legacyRecommended: false) == .manual)
    precondition(StreamMode.saved(nil, legacyRecommended: true) == .balanced)
    precondition(StreamMode.saved("sports", legacyRecommended: false) == .sports)
    precondition(StreamMode.saved("unknown", legacyRecommended: true) == .manual)
    precondition(fourK(.manual) == nil && StreamMode.manual.exposure(fps: 60) == nil)
    for (mode, sdr, hdr, gop) in [(StreamMode.endurance, 20, 24, 60),
                                   (.balanced, 25, 30, 30), (.sports, 40, 45, 5)] {
        for hlg in [false, true] {
            let preset = fourK(mode, hdr: hlg)!
            precondition(preset.bitrate == (hlg ? hdr : sdr) && preset.gop == gop)
            precondition(preset.codec == "h265" && preset.adaptive)
        }
        for rate in [24, 30, 60, 120] {
            let preset = fourK(mode, fps: rate, hdr: true)!
            precondition((1...60).contains(preset.bitrate))
            if mode == .sports {
                precondition(preset.gop == 5)
                precondition(mode.exposure(fps: rate) == .sports)
            } else { precondition(mode.exposure(fps: rate) == .auto) }
        }
    }
    precondition(StreamProfile(mode: .sports, width: 1920, height: 1080, fps: 60, hdr: false)?.bitrate == 16)
    precondition(fourK(.sports, fps: 0) == nil)
    Swift.print("Stream profiles passed")
}
checkStreamProfiles()

func checkVideoBurst(fps: Int, byteLimit: Int, count: Int, previousFPS: Int? = nil) {
    let q = FrameProvider<Data>(capacity: 10, byteLimit: byteLimit)
    if let previousFPS { q.setExpectedFPS(previousFPS, recover: true) }
    q.setExpectedFPS(fps, recover: previousFPS != nil)
    let entered = DispatchSemaphore(value: 0)
    let resume = DispatchSemaphore(value: 0)
    let done = DispatchSemaphore(value: 0)
    var requests = 0
    q.keyframeRequester = { requests += 1 }
    q.setConsumer { frame in
        if frame.timestampUs == 0 {
            entered.signal()
            resume.wait()
        } else {
            precondition(frame.isKeyFrame)
            done.signal()
        }
    }
    let data = Data([1, 2])
    func push(_ i: Int, key: Bool = false) {
        q.add(data, timestampUs: Int64(i * 1_000_000 / fps), isKeyFrame: key)
    }
    push(0, key: true)
    precondition(entered.wait(timeout: .now() + 2) == .success)
    for i in 1...count { push(i) }
    precondition(requests == 0 && q.totalDroppedFrames == 0)
    push(count + 1)
    push(count + 2)
    precondition(requests == 1 && q.totalDroppedFrames == count + 2)
    push(count + 3, key: true)
    resume.signal()
    precondition(done.wait(timeout: .now() + 2) == .success)
    q.setConsumer(nil)
}
checkVideoBurst(fps: 30, byteLimit: 100, count: 5)
checkVideoBurst(fps: 60, byteLimit: 100, count: 10)
checkVideoBurst(fps: 120, byteLimit: 100, count: 10)
checkVideoBurst(fps: 60, byteLimit: 6, count: 3)
checkVideoBurst(fps: 60, byteLimit: 512, count: 120, previousFPS: 30)
checkVideoBurst(fps: 30, byteLimit: 512, count: 60, previousFPS: 60)
print("Burst limits and recovery passed")

func checkSync() {
    for unix in [1_800_000_000.125, 2_200_000_000.875] {
        let stamp = NetworkTime.pack(unix)
        precondition(NetworkTime.unpack(stamp, near: unix) == unix)
        let ext = NetworkTime.extensionHeader(stamp)
        precondition(ext.count == 16 && NetworkTime.read(ext, at: 5) == stamp)
        var reply = Data([36,1]) + Data(repeating: 0, count: 22)
        reply.append(NetworkTime.bytes(stamp))
        for _ in 0..<2 { reply.append(NetworkTime.bytes(NetworkTime.pack(unix + 0.012))) }
        let sample = ClockSample.parse(reply, sent: 0, received: 0.004, cookie: stamp, base: unix)
        precondition(abs(sample!.offset - 0.010) < 0.000001)
        precondition(ClockSample.parse(reply, sent: 0, received: 0.004, cookie: 0, base: unix) == nil)
    }
    var fit = ClockFit()
    for i in 0...20 {
        let t = Double(i * 10)
        let sample = ClockSample(time: t, offset: 0.02 + t * 0.00002, delay: 0.002)
        fit.update(Array(repeating: sample, count: 5), now: t, live: i > 0)
    }
    precondition(abs(fit.offset(at: 260) - 0.0252) < 1e-8)
    let old = fit.offset(at: 260)
    let jump = ClockSample(time: 260, offset: -0.1, delay: 0.002)
    fit.update(Array(repeating: jump, count: 5), now: 260, live: true)
    precondition(fit.offset(at: 260) == old && fit.offset(at: 261) > old - 0.002)
    // The host clock stands still while the phone sleeps: a step, not oscillator drift.
    let drift = fit.drift
    for i in 1...6 {
        let t = 260 + Double(i * 10)
        let woke = ClockSample(time: t, offset: 3600, delay: 0.002)
        fit.update(Array(repeating: woke, count: 5), now: t, live: false)
        precondition(abs(fit.offset(at: t) - 3600) < 1e-6 && abs(fit.drift) <= abs(drift) + 1e-9)
    }
    // Set by the PC without a time server: at once when idle, gradually during PLAY.
    fit.set(5, now: 400, live: false)
    precondition(fit.offset(at: 400) == 5 && fit.offset(at: 500) == 5 && fit.points.isEmpty)
    fit.set(4, now: 500, live: true)
    precondition(fit.offset(at: 500) == 5 && abs(fit.offset(at: 501) - 4.999) < 1e-9)
    precondition(abs(fit.remainingCorrection(at: 501) - 0.999) < 1e-9)
    fit.settle()
    precondition(fit.offset(at: 502) == 4 && fit.remainingCorrection(at: 502) == 0)
    fit.set(4.25, now: 503, live: true)
    precondition(abs(fit.remainingCorrection(at: 504) - 0.249) < 1e-9)
    fit.changeSource(at: 504)
    precondition(abs(fit.offset(at: 600) - 4.001) < 1e-9 && fit.remainingCorrection(at: 600) == 0)
    for rate: UInt32 in [90000,44100] {
        var reports = SenderReports()
        let report = reports.record(count: 2, payload: 50, ssrc: 7, timestamp: .max, rate: rate,
                                    pts: SyncClock.now - 1, clock: CMClockGetHostTimeClock(), cname: "test")!
        precondition(report[1] == 200 && report[29] == 202)
        precondition(NetworkTime.read(report, at: 20) == (2 << 32) + 50)
        precondition(abs(Int(NetworkTime.read(report, at: 16) >> 32) - Int(rate)) < 500)
    }
}
checkSync()
print("Clock fitting, NTP era, holdover, slew, RTP extension and compound SR passed")

// A day of virtual uptime with opposite oscillator errors, jitter, a congested
// path, and one minute of lost clock traffic every hour.
func checkLongRun() {
    var clocks = [ClockFit(), ClockFit()]
    var worst = 0.0
    for step in 0...8640 {
        let t = Double(step * 10)
        var estimates = [Double]()
        for index in clocks.indices {
            let sign = index == 0 ? 1.0 : -1.0
            let error = sign * (0.1 + t * 35e-6)
            let host = t + error
            if step % 360 < 354 {
                let jitter = sign * sin(t) * 0.0003
                let batch = (0..<5).map { i in
                    ClockSample(time: host, offset: -error + jitter + (i > 2 ? 0.03 : 0),
                                delay: i > 2 ? 0.09 : 0.002)
                }
                clocks[index].update(batch, now: host, live: step > 0)
            }
            precondition(clocks[index].points.count <= 32)
            estimates.append(host + clocks[index].offset(at: host))
        }
        worst = max(worst, abs(estimates[0] - estimates[1]))
    }
    precondition(worst < 0.003)
    print("Simulated 24 hours, maximum clock difference (ms)", worst * 1000)
}
checkLongRun()

// Simulate the frame reader blocked for 1.62 s, independently of the TCP
// socket buffer size. The old ten-frame queue loses reference frames here.
func checkTransportStall(recover: Bool) {
    let q = FrameProvider<Data>(capacity: 10, byteLimit: 8 * 1024 * 1024)
    q.setExpectedFPS(60)
    if recover { q.setRecoveryWindow(frames: 120) }
    let blocked = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    let done = DispatchSemaphore(value: 0)
    q.keyframeRequester = {}
    var previous = -1
    q.setConsumer { frame in
        let index = Int(frame.timestampUs * 60 + 500_000) / 1_000_000
        if index == 0 {
            blocked.signal()
            release.wait()
        }
        if recover { precondition(index == previous + 1) }
        previous = index
        if index == 99 { done.signal() }
    }
    func push(_ n: Int) {
        q.add(Data(repeating: UInt8(n), count: 62500), timestampUs: Int64(n * 1_000_000 / 60),
              isKeyFrame: n % 30 == 0 || n == 99)
    }
    push(0)
    precondition(blocked.wait(timeout: .now()+2) == .success)
    for n in 1...99 { push(n) }
    precondition(recover ? q.totalDroppedFrames == 0 : q.totalDroppedFrames > 0)
    precondition(q.takePeakDepth() == (recover ? 99 : 10))
    release.signal()
    precondition(done.wait(timeout: .now()+2) == .success)
    q.setConsumer(nil)
}
checkTransportStall(recover: false)
checkTransportStall(recover: true)
print("Bounded TCP recovery and legacy overflow reproduced at 30 Mbps")

// Block a 30 Mbps, GOP 15 source for 6.5 s. The final queue must begin
// at the earliest independently decodable frame within both budgets.
func checkLongTCPStall(byteLimit: Int, first: Int) {
    let q = FrameProvider<Data>(capacity: 10, byteLimit: byteLimit)
    q.setExpectedFPS(60, recover: true)
    let blocked = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    let done = DispatchSemaphore(value: 0)
    var expected = first
    q.keyframeRequester = { fatalError("An IDR was already buffered") }
    q.setConsumer { frame in
        let n = Int((frame.timestampUs * 60 + 500_000) / 1_000_000)
        if n == 0 {
            blocked.signal()
            release.wait()
        } else {
            precondition(n == expected && (n != first || frame.isKeyFrame))
            expected += 1
            if n == 390 { done.signal() }
        }
    }
    let payload = Data(repeating: 1, count: 62_500)
    for n in 0...390 {
        q.add(payload, timestampUs: Int64(n * 1_000_000 / 60), isKeyFrame: n % 15 == 0)
        if n == 0 { precondition(blocked.wait(timeout: .now() + 2) == .success) }
    }
    precondition(q.totalDroppedFrames == first - 1)
    precondition(q.takePeakDepth() == min(120, byteLimit / payload.count))
    release.signal()
    precondition(done.wait(timeout: .now() + 2) == .success)
    q.setConsumer(nil)
}

checkLongTCPStall(byteLimit: 8 * 1024 * 1024, first: 285)
checkLongTCPStall(byteLimit: 60 * 62_500, first: 345)

func checkExposureLimits() {
    var limits = ExposureLimits(shortest: 1.0 / 2000, longest: 1.0 / 60, auto: true, custom: true)
    precondition(CameraExposure.auto.shutterDenominator == 0 && CameraExposure.lowLight.shutterDenominator == 0)
    precondition(CameraExposure.motion(500).shutterDenominator == 500 && !CameraExposure.motion(500).supportsISO)
    precondition(CameraExposure.fixed(500).shutterDenominator == 500 && CameraExposure.fixed(500).supportsISO)
    precondition(limits.shutterOptions.prefix(2) == [0, 60] && limits.shutterOptions.last == 2000)
    precondition(limits.shutterOptions.dropFirst().allSatisfy { limits.allows(.fixed($0)) })
    precondition(CameraExposure.motion(500).supportsBias)
    precondition(CameraExposure.sports.shutterDenominator == 500 && !CameraExposure.sports.supportsISO)
    precondition(ExposureLimits(shortest: 0.001, longest: 0.01, custom: true).allows(.sports))
    precondition(!ExposureLimits(shortest: 0.003, longest: 0.01, custom: true).allows(.sports))
    precondition(!ExposureLimits(shortest: 0.001, longest: 0.01, auto: true).allows(.sports))
    precondition(SportsMeter.next(iso: 400, offset: -3, minISO: 50, maxISO: 1600) == 800)
    precondition(SportsMeter.next(iso: 400, offset: 3, minISO: 50, maxISO: 1600) == 200)
    precondition(SportsMeter.next(iso: 400, offset: 0.1, minISO: 50, maxISO: 1600) == nil)
    precondition(SportsMeter.next(iso: 1600, offset: -3, minISO: 50, maxISO: 1600) == nil)
    precondition(SportsMeter.next(iso: 100, offset: .nan, minISO: 50, maxISO: 1600) == nil)
    precondition(!CameraExposure.fixed(500).supportsBias)
    precondition(!CameraExposure.lowLight.supportsBias)
    precondition(limits.allows(.fixed(60)) && !limits.allows(.fixed(50)))
    precondition(ExposureLimits.sports.allSatisfy { limits.allows(.motion($0)) })
    precondition(!limits.allows(.fixed(0)) && !limits.allows(.motion(4000)))
    precondition(limits.fineRange == 60...2000)
    precondition(ExposureLimits.mains(50) == .fixed(100))
    precondition(ExposureLimits.mains(60) == .fixed(120))
    limits.longest = 1.0 / 120
    precondition(!limits.allows(ExposureLimits.mains(50)))
    precondition(limits.allows(ExposureLimits.mains(60)))
    precondition(limits.allows(.fixed(479)) && limits.allows(.fixed(480)))
    limits.longest = 1.0 / 240
    precondition(!limits.allows(ExposureLimits.mains(60)))
    precondition(limits.allows(.motion(500)) && limits.allows(.fixed(500)))
    limits.custom = false
    precondition(limits.shutterOptions == [0])
    precondition(limits.fineRange == nil && !limits.allows(.fixed(500)))
    precondition(limits.allows(.motion(500)) && limits.allows(.auto))
    limits.auto = false
    precondition(limits.shutterOptions.isEmpty)
    precondition(!limits.allows(.motion(250)) && !limits.allows(.lowLight))
    precondition(!ExposureLimits().allows(.fixed(500)))
}
checkExposureLimits()

func checkCongestedClock() {
    var fit = ClockFit()
    func batch(_ time: Double, _ offset: Double, _ delay: Double) -> [ClockSample] {
        (0..<5).map { i in
            ClockSample(time: time, offset: offset, delay: delay + Double(i) * 0.0002)
        }
    }
    precondition(fit.update(batch(0, 0.25, 0.007), now: 0, live: false))
    // Same bias on every packet in a congested burst must not reset clock age.
    precondition(!fit.update(batch(10, 0.230, 0.065), now: 10, live: true))
    precondition(!fit.update(batch(14, 0.230, 0.009), now: 14, live: true))
    precondition(fit.points.last?.time == 0 && fit.offset(at: 15) == 0.25)
    var replies = batch(18, 0.25, 0.007)
    replies[0] = ClockSample(time: 18, offset: 0.27, delay: 0.006)
    precondition(fit.update(replies, now: 18, live: true))
    precondition(fit.rejectedBatches == 2 && fit.points.count == 2)
    // A genuine PC clock change needs independent low-delay confirmation.
    for n in 1...3 {
        let t = 18 + Double(n) * 4
        precondition(fit.update(batch(t, 0.2, 0.008), now: t, live: true) == (n == 3))
    }
    precondition(fit.offset(at: 30) == 0.25 && abs(fit.offset(at: 31) - 0.249) < 1e-8)
    precondition(fit.points.count == 1 && fit.drift == 0)
    precondition(fit.update(batch(40, 0.2, 0.008), now: 40, live: true))
    precondition(abs(fit.offset(at: 81) - 0.2) < 1e-8)
}
checkCongestedClock()

func checkBackpressure() {
    var policy = TCPBackpressure(wifiStart: true)
    func tick(_ now: Double, _ queue: Double, _ latency: Double = 50, grow: Bool = true) -> Bool {
        let rate = min(policy.ceiling, 40_000_000)
        return policy.sample(now: now, pendingMS: queue, deliveryMS: latency, target: rate,
                             user: 40_000_000, canGrow: grow)
    }
    precondition(policy.ceiling == 13_000_000 && !tick(0, 0))
    precondition(!tick(6, 0, grow: false) && !tick(7, 0))
    precondition(tick(13, 0) && policy.ceiling == 16_250_000)
    precondition(!tick(14, 150) && !tick(14.25, 0)) // transient
    precondition(!tick(15, 0, 200) && tick(15.25, 0, 210))
    precondition(policy.ceiling == 12_187_500)
    precondition(!tick(15.5, 450) && tick(16, 450))
    precondition(policy.ceiling == 8_000_000 && !tick(17, 800))
    precondition(!tick(18, 0) && !tick(37, 0) && tick(38, 0))
    precondition(policy.ceiling == 8_800_000)
    precondition(tick(39, 400) && policy.ceiling == 8_000_000)
    precondition(!tick(40, 900) && !tick(40.75, 600))
    precondition(!tick(41, 0, 1200) && !tick(41.75, 900))
    precondition(tick(42, 950) && policy.ceiling == 4_000_000)
    precondition(!tick(43, 1500) && !tick(44, 1500))
    precondition(!tick(45, 40) && tick(65, 40) && policy.ceiling == 4_400_000)
    precondition(TCPBackpressure().ceiling == Int.max)
}
checkBackpressure()
Swift.print("NTP burst rejection, confirmation, slew and synchronized TCP rate control passed")

@available(macOS 13, *)
func checkLiveRotation() {
    let rotation = LiveRotation()
    func check(width: Int, height: Int) {
        var source: CVPixelBuffer?
        let attributes = [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary
        precondition(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                         attributes, &source) == kCVReturnSuccess)
        let input = source!
        CVPixelBufferLockBaseAddress(input, [])
        let bytes = CVPixelBufferGetBaseAddressOfPlane(input, 0)!.assumingMemoryBound(to: UInt8.self)
        let stride = CVPixelBufferGetBytesPerRowOfPlane(input, 0)
        bytes[0] = 32
        bytes[width - 1] = 70
        bytes[stride * (height - 1)] = 120
        bytes[stride * (height - 1) + width - 1] = 210
        CVPixelBufferUnlockBaseAddress(input, [])
        CVBufferSetAttachment(input, kCVImageBufferColorPrimariesKey, kCVImageBufferColorPrimaries_ITU_R_709_2,
                              .shouldPropagate)
        guard let result = rotation.rotate(input) else { fatalError("Failed to rotate NV12") }
        precondition(CVPixelBufferGetWidth(result) == width && CVPixelBufferGetHeight(result) == height)
        precondition(CVBufferCopyAttachment(result, kCVImageBufferColorPrimariesKey, nil) != nil)
        CVPixelBufferLockBaseAddress(result, .readOnly)
        let out = CVPixelBufferGetBaseAddressOfPlane(result, 0)!.assumingMemoryBound(to: UInt8.self)
        let last = CVPixelBufferGetBytesPerRowOfPlane(result, 0) * (height - 1)
        precondition(out[0] == 210 && out[width - 1] == 120 && out[last] == 70 && out[last + width - 1] == 32)
        CVPixelBufferUnlockBaseAddress(result, .readOnly)
    }
    check(width: 360, height: 640)
    check(width: 640, height: 360)
    check(width: 1280, height: 720)
}
if #available(macOS 13, *) { checkLiveRotation() }
Swift.print("180-degree live rotation and color attachment propagation passed")

// A capture callback during session setup must return immediately. Holding
// the encoder lock here would deadlock a blocking priming check.
func checkPrimingDuringSetup() {
    let encoder = H264Encoder()
    encoder.lock.lock()
    let done = DispatchSemaphore(value: 0)
    DispatchQueue.global().async {
        precondition(!encoder.shouldPrimeSDP())
        precondition(encoder.shouldPrimeSDP(ifBusy: true))
        done.signal()
    }
    let status = done.wait(timeout: .now() + 2)
    encoder.lock.unlock()
    precondition(status == .success)
}
checkPrimingDuringSetup()
Swift.print("Nonblocking SDP priming during PLAY setup passed")

func checkTimingPressure() {
    var pressure = TCPBackpressure()
    func report(_ t: Double, _ target: Int) -> Bool {
        pressure.sample(now: t, pendingMS: 0, deliveryMS: 45, target: target, user: 40_000_000,
                        canGrow: false, timingCongested: true)
    }
    precondition(report(18, 30_000_000) && pressure.ceiling == 24_000_000)
    precondition(!report(20, 24_000_000))
    precondition(report(26, 24_000_000) && pressure.ceiling == 19_200_000)
    precondition(report(34, 15_000_000) && pressure.ceiling == 13_000_000)
    precondition(!report(42, 13_000_000))
    // Replay the measured 22 ms common reference change, with one route
    // missing every valid sample until the other camera has already recovered.
    var fit = ClockFit()
    func group(_ t: Double, _ offset: Double, _ rtt: Double) -> [ClockSample] {
        (0..<8).map { i in
            ClockSample(time: t + Double(i) * 0.13, offset: offset, delay: rtt + Double(i) * 0.0001)
        }
    }
    precondition(fit.update(group(600, 0, 0.008), now: 601, live: false))
    for s in stride(from: 605, through: 695, by: 5) {
        precondition(!fit.update(group(Double(s), 0.022, 0.08), now: Double(s)+1, live: true))
    }
    for i in 0..<3 {
        let t = 703.0 + Double(i) * 1.6
        let accepted = fit.update(group(t, 0.022, 0.008), now: t + 1, live: true)
        precondition(accepted == (i == 2))
        precondition((fit.candidate != nil) == (i < 2))
    }
    precondition(abs(fit.offset(at: 730) - 0.022) < 1e-8)
}
checkTimingPressure()
Swift.print("Congested NTP path and common time source correction passed")

func checkSavedTimeSource() {
    let suite = "RTSPCamera.sync.tests." + UUID().uuidString
    let d = UserDefaults(suiteName: suite)!
    defer { d.removePersistentDomain(forName: suite) }
    precondition(SavedTimeSource.load(d) == ("", 123))
    d.set(true, forKey: "syncEnabled")
    d.set("10.0.0.2", forKey: "syncSource")
    d.set(10001, forKey: "syncPort")
    precondition(SavedTimeSource.load(d) == ("10.0.0.2", 10001))
    SavedTimeSource.save(d, host: "10.0.0.3", port: 53244)
    d.set(10001, forKey: "syncPort") // simulate an interrupted legacy write
    precondition(SavedTimeSource.load(d) == ("10.0.0.3", 53244))
    SavedTimeSource.save(d, host: "", port: 53244)
    precondition(SavedTimeSource.load(d) == ("", 53244))
}
checkSavedTimeSource()
Swift.print("NTP source migration and consistent host/port restore passed")

func checkCameraCommands() {
    func parse(_ body: String) -> CameraCommand? { CameraCommand.parse(Data(body.utf8)) }
    precondition(parse(#"{"lens":"0/2"}"#) == .lens("0/2"))
    precondition(parse(#"{"zoom":2.5}"#) == .zoom(2.5))
    precondition(parse(#"{"focus":0}"#) == .focus(0))
    precondition(parse(#"{"focus":1}"#) == .focus(1))
    precondition(parse(#"{"focus":"auto"}"#) == .focus(nil))
    precondition(parse(#"{"whiteBalance":"AUTO"}"#) == .whiteBalance("AUTO"))
    precondition(parse(#"{"rotated180":false}"#) == .rotated180(false))
    for mode in CaptureOrientation.allCases {
        let command = parse(#"{"orientation":"\#(mode.rawValue)"}"#)
        precondition(command == .orientation(mode) && command?.requiresForeground == true)
    }
    for body in [#"{"orientation":"Portrait"}"#, #"{"orientation":1}"#, #"{"orientation":false}"#,
                 #"{"orientation":"portrait","orientation":"landscape"}"#, #"{"effectiveOrientation":"portrait"}"#] {
        precondition(parse(body) == nil)
    }
    precondition(CameraCommand.zoom(0.5).inRange(minZoom: 0.5, maxZoom: 5))
    precondition(!CameraCommand.zoom(5.01).inRange(minZoom: 0.5, maxZoom: 5))
    precondition(!CameraCommand.focus(-0.01).inRange(minZoom: 0.5, maxZoom: 5))
    precondition(!CameraCommand.focus(1.01).inRange(minZoom: 0.5, maxZoom: 5))
    for body in [#"{"zoom":1,"zoom":2}"#, #"{zoom:2}"#, #"{"zoom":2,}"#,
                 "{}", "[]", #"{"lens":1}"#, #"{"lens":""}"#,
                 #"{"zoom":"2"}"#, #"{"zoom":true}"#, #"{"focus":false}"#,
                 #"{"focus":null}"#, #"{"focus":"manual"}"#, #"{"rotated180":1}"#,
                 #"{"lens":"0","zoom":2}"#, #"{"zoom":1,"other":2}"#,
                 #"{"zoom":2} garbage"#, #"{"other":true}"#] {
        precondition(parse(body) == nil, body)
    }
}
checkCameraCommands()
Swift.print("Remote camera controls and command validation passed")

func checkStreamUpdates() {
    func parse(_ text: String) -> StreamUpdate? { StreamUpdate.parse(Data(text.utf8)) }
    for mode in StreamMode.allCases {
        let update = parse(#" { "mode" : "\#(mode.rawValue)" } "#)
        precondition(update == StreamUpdate(mode: mode) && update?.valid == true)
    }
    for bad in [#"{"mode":"auto"}"#, #"{"mode":"SPORTS"}"#, #"{"mode":true}"#,
                #"{"mode":1}"#, #"{"mode":null}"#, #"{"mode":"1920x1080"}"#, #"{"resolution":"sports"}"#,
                #"{"mode":"sports","mode":"manual"}"#, #"{"mode":"manual","fps":30}"#,
                #"{"streaming":false,"mode":"sports"}"#, #"{"mode":"balanced","previewEnabled":true}"#,
                #"{"modeWritable":true}"#] {
        precondition(parse(bad) == nil, bad)
    }
    precondition(parse(#"{"streaming":true}"#) == StreamUpdate(streaming: true))
    precondition(parse(#"{"streaming":false}"#) == StreamUpdate(streaming: false))
    let batch = parse(#" { "gop" : 3, "fps":60, "resolution":"1920x1080", "adaptiveBitrate":false,"bitrate":25 } "#)
    precondition(batch == StreamUpdate(resolution: "1920x1080", fps: 60, bitrate: 25, gop: 3, adaptiveBitrate: false))
    precondition(parse(#"{"fps":30}"#)?.manual == false)
    let file = parse(#"{"resolution":"3840x2160","fps":60,"recordingBitrate":100}"#)
    precondition(file?.recordingBitrate == 100 && file?.bitrate == nil && file?.manual == false)
    for value in [1, 80, 100, 120, 150, 200] {
        precondition(parse(#"{"recordingBitrate":\#(value)}"#)?.valid == true)
    }
    for value in [0, -1, 201] { precondition(parse(#"{"recordingBitrate":\#(value)}"#)?.valid == false) }
    for invalid in [#"{"recordingBitrate":true}"#, #"{"recordingBitrate":"100"}"#,
                    #"{"recordingBitrate":100,"recordingBitrate":50}"#, #"{"recordingBitrate":100,"streaming":true}"#] {
        precondition(parse(invalid) == nil)
    }
    precondition(RecordingRate.ceiling(width: 3840, height: 2160, fps: 60, codec: "h265", hardware: 250) == 200)
    precondition(RecordingRate.ceiling(width: 3840, height: 2160, fps: 60, codec: "h264", hardware: 200) == 150)
    precondition(RecordingRate.ceiling(width: 1920, height: 1080, fps: 60, codec: "h265", hardware: 92) == 92)
    precondition(RecordingRate.ceiling(width: 1920, height: 1080, fps: 30, codec: "h265", hardware: 200) == 100)
    precondition(RecordingRate.ceiling(width: 1280, height: 720, fps: 60, codec: "h265", hardware: 200) == 60)
    precondition(parse(#"{"adaptiveBitrate":true}"#)?.manual == true)
    for text in ["{}", "[]", #"{"fps":30,}"#, #"{"fps":"30"}"#, #"{"fps":1e2}"#,
                 #"{"fps":30,"fps":60}"#, #"{"streaming":true,"gop":1}"#, #"{"unknown":1}"#,
                 #"{"streaming":1}"#, #"{"bitrate":01}"#, #"{"resolution":"4K"}"#,
                 #"{"fps":true}"#, #"{"gop":null}"#, #"{"gop":2147483648}"#] {
        precondition(parse(text) == nil, text)
    }
    for text in [#"{"bitrate":1,"gop":120}"#, #"{"bitrate":60,"gop":1}"#] {
        precondition(parse(text)?.valid == true, text)
    }
    for text in [#"{"bitrate":0}"#, #"{"bitrate":61}"#, #"{"gop":0}"#, #"{"fps":-1}"#, #"{"bitrate":26,"gop":121}"#] {
        precondition(parse(text)?.valid == false, text)
    }
}
checkStreamUpdates()
Swift.print("Stream configuration, lifecycle commands and validation passed")

func checkCapabilityRates() {
    let rates = CapabilityRates(resolution: "3840x2160", capture: [120, 60, 30, 24],
                                avc: [30, 24], hevc: [60, 30], hlg: [30]) { fps, codec, hdr in
        if hdr { return 110 }
        if codec == "h264" { return 92 }
        return fps == 60 ? 200 : 160
    }
    let hdr = rates.json("h265", hdr: true)
    precondition(hdr["captureFps"] as? [Int] == [120, 60, 30, 24])
    precondition(hdr["fps"] as? [Int] == [60, 30, 24])
    precondition(hdr["availableFps"] as? [Int] == [30])
    precondition(rates.available("h264", hdr: true).isEmpty)
    precondition(rates.available("h264", hdr: false) == [30, 24])
    precondition(rates.available("h265", hdr: false) == [60, 30])
    let limits = hdr["recordingBitrateLimits"] as? [String: [String: Int]]
    precondition(limits?["h264"] == ["30": 92, "24": 92])
    precondition(limits?["h265"] == ["30": 160, "60": 200])
    precondition(limits?["hlg10"] == ["30": 110])
    let fields = RecordingRate.fields(92)
    precondition(fields["maxBitrate"] as? Int == 60 && fields["maxRecordingBitrate"] as? Int == 92)
    precondition(fields["bitrateOptions"] as? [Int] == RecordingRate.options(60))
    precondition(fields["recordingBitrateOptions"] as? [Int] == RecordingRate.options(92))
    precondition(RecordingRate.fields(37)["maxBitrate"] as? Int == 37)
    precondition(RecordingRate.options(92, current: 150, presets: [[40,80,92], [40,50,80,100,200]]) == [40,80,92])
    precondition(RecordingRate.options(92, current: 73, presets: [[40,80]]) == [40,73,80,92])
    precondition(RecordingRate.options(0, current: 50).isEmpty)
    precondition(JSONSerialization.isValidJSONObject(hdr))
    precondition(CameraCommand.parse(Data(#"{"capabilities":true}"#.utf8)) == nil)
}
checkCapabilityRates()
Swift.print("Per-lens capability and codec filtering passed")

do {
    let response = CapabilityResponse(Data("主摄".utf8), streaming: false)
    let validators = ["if-none-match: \"old\", W/\(response.tag)"]
    let hit = String(decoding: response.packet(validators), as: UTF8.self)
    precondition(hit.hasPrefix("HTTP/1.1 304 ") && hit.hasSuffix("\r\n\r\n"))
    let full = response.packet([])
    precondition(String(decoding: full, as: UTF8.self).contains("Content-Length: 6\r\n"))
    precondition(response.packet(["If-None-Match: \"old\""]) == full)
    let changed = CapabilityResponse(Data("长焦".utf8), streaming: true)
    precondition(String(decoding: changed.packet(validators), as: UTF8.self).hasPrefix("HTTP/1.1 200 "))

    let live = CapabilityResponse(Data("{}".utf8), streaming: true)
    for _ in 0..<12 { precondition(response.packet([], now: 0) == full) }
    let ok = live.packet([], now: 0)
    for _ in 0..<2 { precondition(live.packet([], now: 0) == ok) }
    precondition(String(decoding: live.packet([], now: 99_999_999), as: UTF8.self).hasPrefix("HTTP/1.1 429 "))
    precondition(String(decoding: live.packet(["If-None-Match: *"], now: 99_999_999), as: UTF8.self).hasPrefix("HTTP/1.1 304 "))
    precondition(live.packet([], now: 100_000_000) == ok)
}

func checkMovieRecording() throws {
    for flag in [true, false] {
        precondition(CameraCommand.parseRecording(Data("{ \"recording\" : \(flag) }".utf8)) == .recording(flag))
    }
    for option in MovieSegment.allCases {
        let payload = Data("{\"segment\":\"\(option.rawValue)\"}".utf8)
        precondition(CameraCommand.parseRecording(payload) == .segment(option))
    }
    for (option, threshold) in [(MovieSegment.seconds10, 10), (.minutes10, 600), (.minutes30, 1800), (.minutes60, 3600)] {
        let time = CMTime(value: Int64(threshold * 1000), timescale: 1000)
        precondition(!option.shouldSplit(elapsed: time - CMTime(value: 1, timescale: 1000), bytes: .max))
        precondition(option.shouldSplit(elapsed: time, bytes: 0))
    }
    for (option, bytes) in [(MovieSegment.mb100, Int64(100_000_000)), (.gb2, 2_000_000_000), (.gb4, 4_000_000_000)] {
        precondition(!option.shouldSplit(elapsed: .positiveInfinity, bytes: bytes - 1))
        precondition(option.shouldSplit(elapsed: .zero, bytes: bytes))
    }
    precondition(!MovieSegment.off.shouldSplit(elapsed: .positiveInfinity, bytes: .max))
    for text in ["{}", #"{"segment":"10min","recording":true}"#, #"{"segment":"5GB"}"#,
                 #"{"segment":"off","segment":"2GB"}"#, #"{"segment":0}"#, #"{"recording":"false"}"#, #"{"recording":1}"#,
                 #"{"recording":true,"recording":true}"#, #"{"recording":true,"path":"/"}"#] {
        precondition(CameraCommand.parseRecording(Data(text.utf8)) == nil)
    }
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let folder = MovieFolder(bookmark: nil, name: "test", localDirectory: dir)
    precondition(!folder.inspect().available)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: dir) }
    precondition(folder.inspect().available)
    let contents = try FileManager.default.contentsOfDirectory(atPath: dir.path)
    precondition(contents.isEmpty)
    for (codec, mode) in [("h264", MovieSegment.seconds10), ("h265", .seconds10), ("h265", .off)] {
        let encoder = H264Encoder()
        var names = [String]()
        // Sparse source timestamps reach each boundary without waiting for wall time.
        let match = codec == "h264" ? "决赛" : nil
        let recorder = MovieRecorder(folder: folder, audio: false, segment: mode,
                                     cameraName: "左侧球门", matchName: match, onStart: { names.append($0) },
                                     onFailure: { fatalError($0) })
        encoder.movie = recorder
        var buffer: CVPixelBuffer?
        let options = [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary
        let direction: CaptureDirection = codec == "h264" || mode == .off ? .portrait : .landscapeRight
        let (width, height) = direction.dimensions(width: 1280, height: 720)
        precondition(CVPixelBufferCreate(nil, width, height, kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                         options, &buffer) == kCVReturnSuccess)
        precondition(encoder.configure(width: Int32(width), height: Int32(height), codec: codec, fps: 30, bitrateMbps: 5, gop: 5))
        for i in 0..<15 {
            encoder.encode(pixelBuffer: buffer!, timestampUs: 5_000_000 + Int64(i * 2_000_000))
        }
        encoder.stop()
        let done = DispatchSemaphore(value: 0)
        recorder.finish { error, last, bytes, seconds in
            precondition(error == nil && last == names.last && bytes > 0 && seconds > 0)
            done.signal()
        }
        precondition(done.wait(timeout: .now() + 8) == .success)
        precondition(names.count == (mode == .off ? 1 : 3))
        let parent = match.map { dir.appendingPathComponent($0) } ?? dir
        if match != nil { precondition(names == ["左侧球门.mp4", "左侧球门_2.mp4", "左侧球门_3.mp4"]) }
        var frames = 0
        for name in names {
            let asset = AVURLAsset(url: parent.appendingPathComponent(name))
            let reader = try AVAssetReader(asset: asset)
            let track = asset.tracks(withMediaType: .video)[0]
            precondition(track.naturalSize == CGSize(width: CGFloat(width), height: CGFloat(height)))
            precondition(track.preferredTransform.isIdentity)
            let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
            reader.add(output)
            precondition(reader.startReading())
            while let sample = output.copyNextSampleBuffer() { frames += sample.numSamples }
            precondition(reader.status == .completed)
        }
        precondition(frames == 15, "Read \(frames) frames in \(names.count) files")
        Swift.print("MP4 \(codec) · \(names.count) segments · \(frames) frames")
    }
}
try checkMovieRecording()

func checkDirector() {
    let request = #"{"sessionID":"Match_12","startAt":1800000000000,"offsetMs":1799999996400,"uncertaintyMs":2}"#
    let good = Data(request.utf8)
    let plan = TakePlan.parse(good, now: 100)!
    let named = String(request.dropLast()) + #","matchName":" 决赛 "}"#
    precondition(TakePlan.parse(Data(named.utf8), now: 100)?.matchName == "决赛")
    precondition(TakePlan.parse(Data(named.replacingOccurrences(of: "决赛", with: "../").utf8), now: 100) == nil)
    precondition(plan.deadline == 3600 && TakePlan.parse(good, now: 3650) == nil)
    precondition(TakePlan.parse(Data(request.replacingOccurrences(of: "Match_12", with: "../").utf8), now: 100) == nil)
    let stats = TakeStats(plan)
    let recorder = MovieRecorder(folder: .current, audio: false, segment: .gb2, stats: stats,
                                 onStart: { _ in }, onFailure: { _ in })
    var keys = 0
    for ms in [3000,3100,3599,3600,3617] {
        let accept = recorder.admit(CMTime(value: Int64(ms), timescale: 1000)) { keys += 1 }
        precondition(accept == (ms >= 3100))
        if ms < 3600 { precondition(keys == 0) }
    }
    precondition(keys == 1)
    stats.append(3600,newPart: true)
    stats.append(3617,newPart: false)
    stats.append(3650,newPart: true)
    precondition(stats.snapshot["gaps"] as? Int == 1)
    precondition(stats.snapshot["partAt"] as? Double == 1800000000050)
    Swift.print("Director schedule, IDR gate and gap accounting passed")
}
checkDirector()

func checkLANControl() throws {
    let cameras = ["10.0.0.10", "10.0.0.11", "172.16.1.2", "172.31.1.2", "192.168.1.33", "169.254.2.3"]
    for ip in cameras {
        precondition(SyncService.local(ip))
        let client = ConsoleClient(ip)!
        for route in ["camera", "director", "probe", "preview", "recording", "stream"] {
            let request = try client.makeRequest(route, low: route == "preview")
            precondition(request.url?.host == ip && request.url?.port == 9124)
            precondition(request.url?.path == "/v1/" + route && request.httpMethod == "GET")
            precondition(request.httpBody == nil)
            if route == "preview" { precondition(request.value(forHTTPHeaderField: "X-Preview") == "low") }
            precondition((request.allHTTPHeaderFields ?? [:]).count == (route == "preview" ? 1 : 0))
        }
        let start = try client.makeRequest("recording", ["recording": true])
        precondition(start.httpMethod == "PUT" && CameraCommand.parseRecording(start.httpBody!) == .recording(true))
        let plan = try client.makeRequest("director", [
            "sessionID": "A1", "startAt": 1800000000000, "offsetMs": 1799999996400, "uncertaintyMs": 2
        ])
        precondition(plan.httpMethod == "PUT" && TakePlan.parse(plan.httpBody!, now: 100)?.deadline == 3600)
    }
    for ip in ["8.8.8.8", "172.15.1.2", "172.32.1.2", "192.169.1.2", "127.0.0.1", "::1", "10.0.0.1@evil"] {
        precondition(!SyncService.local(ip) && ConsoleClient(ip) == nil)
    }
    let commands: [CameraCommand] = [.director(nil), .director(Data()), .viewfinder(false), .recording(true),
                                      .recording(false), .segment(.gb2), .zoom(2), .stream(StreamUpdate())]
    precondition(commands.allSatisfy { $0.requiresForeground })
    precondition(!CameraCommand.recording(nil).requiresForeground)
    let disk = MovieStorage(available: true, space: MovieSpace(free: 5_000_000_000, total: 10_000_000_000))
    let state = CameraCommand.recordingAccess(foreground: true, storage: disk)
    precondition(state["consolePaired"] as? Bool == true && state["controlAccess"] as? String == "lan")
    precondition(state["freeBytes"] as? Int == 5_000_000_000 && state["totalBytes"] as? Int == 10_000_000_000)
    let background = CameraCommand.recordingAccess(foreground: false, storage: disk)
    precondition(background["consolePaired"] as? Bool == false && background["freeBytes"] == nil && background["totalBytes"] == nil)
    let unknown = CameraCommand.recordingAccess(foreground: true, storage: MovieStorage(available: true, space: nil))
    precondition(unknown["folderAvailable"] as? Bool == true && unknown["freeBytes"] == nil && unknown["totalBytes"] == nil)
    let full = CameraCommand.recordingAccess(foreground: true, storage: MovieStorage(available: false, space: MovieSpace(free: 0, total: 42)))
    precondition(full["folderAvailable"] as? Bool == false && full["freeBytes"] as? Int == 0)
    Swift.print("Multiple LAN cameras, foreground control and recording capacity passed")
}
try checkLANControl()

func checkConsoleClock() throws {
    let good = ConsoleClock.Probe(before: 200, camera: 103, after: 206)
    let slow = ConsoleClock.Probe(before: 200, camera: 880, after: 320)
    let bad = ConsoleClock.Probe(before: 201, camera: 1500, after: 204)
    let measured = try ConsoleClock([good, bad, slow, good, good])
    precondition(measured.offset == 100 && measured.uncertainty == 3)
    precondition((try? ConsoleClock([good, good, slow])) == nil)
    let json = try JSONSerialization.data(withJSONObject: measured.payload(utc: 1800000000000, anchor: 200))
    precondition(TakePlan.parse(json, now: 100)?.deadline == 3600)
    Swift.print("Console peer and clock tests passed")
}
try checkConsoleClock()

func checkConsoleStop() {
    var state: ConsoleJSON = ["cameraID": "A", "starting": false, "recording": true, "stopping": false,
                              "error": "", "file": "take.mp4", "savedBytes": 200, "durationMs": 20]
    func receipt() -> StopReceipt { StopReceipt.check(state, identity: "A", needsFile: true) }
    precondition(receipt() == .pending)
    state["recording"] = false
    state["stopping"] = true
    precondition(receipt() == .pending)
    state["stopping"] = false
    precondition(receipt() == .saved)
    precondition(StopReceipt.check(state, identity: "B", needsFile: true) == .failed)
    state["savedBytes"] = 0
    precondition(receipt() == .failed)
    precondition(StopReceipt.check(state, identity: "A", needsFile: false) == .stopped)
    state["error"] = "disk full"
    precondition(StopReceipt.check(state, identity: "A", needsFile: false) == .failed)
    state["error"] = ""
    state["starting"] = true
    precondition(receipt() == .pending)
    state.removeValue(forKey: "starting")
    precondition(receipt() == .failed)
    Swift.print("Console stop receipt tests passed")
}
checkConsoleStop()

func checkRecordingControlAndRates() {
    func parse(_ payload: String) -> CameraCommand? { CameraCommand.parseRecording(Data(payload.utf8)) }
    precondition(parse(#"{"matchName":" 联赛, A ","recording":true}"#) == .startTake("联赛, A"))
    precondition(parse(#"{"recording":true,"matchName":"\u51b3赛"}"#) == .startTake("决赛"))
    precondition(parse(#"{"recording":false,"matchName":"A"}"#) == nil)
    precondition(parse(#"{"recording":true,"matchName":"A","matchName":"B"}"#) == nil)
    precondition(parse(#"{"recording":true,"matchName":null}"#) == nil)
    for bad in ["", " ", "..", ".hidden", "a.", "../b", "a\\b", "a:b", "a\nb", "NUL.mp4", String(repeating: "x", count: 41)] {
        precondition(RecordingNames.parse(bad) == nil)
    }
    precondition(parse(#"{"takeID":"M43","recording":false}"#) == .stopTake("M43"))
    precondition(parse(#"{"recording":false,"takeID":"a-b_C"}"#) == .stopTake("a-b_C"))
    for bad in [#"{"recording":true,"takeID":"A"}"#, #"{"takeID":"A","recording":0}"#,
                #"{"recording":false,"takeID":""}"#, #"{"recording":false,"takeID":"../A"}"#,
                #"{"takeID":"A","recording":false,"takeID":"B"}"#] {
        precondition(parse(bad) == nil)
    }
    precondition(CameraCommand.preflight.requiresForeground && CameraCommand.stopTake("A").requiresForeground)
    let plan = TakePlan(sessionID: "M43", startAt: 1700000000000, offsetMs: 0, uncertaintyMs: 1)
    precondition(TakeStats(plan, takeID: "unused").takeID == "M43")
    precondition(TakeStats(takeID: "A").snapshot["takeID"] as? String == "A")
    precondition(StreamUpdate.parse(Data(#"{"previewEnabled":false}"#.utf8))?.previewEnabled == false)
    precondition(StreamUpdate.parse(Data(#"{"previewEnabled":true,"fps":30}"#.utf8)) == nil)
    precondition(StreamUpdate.parse(Data(#"{"previewEnabled":1}"#.utf8)) == nil)
    var rate = DeliveryRate()
    rate.update(frames: 0, bytes: 0, at: 0)
    rate.update(frames: 30, bytes: 250_000, at: 2)
    precondition(rate.fps == 15 && rate.mbps == 1)
    rate.update(frames: 0, bytes: 0, at: 3)
    precondition(rate.fps == 0 && rate.mbps == 0)
}
checkRecordingControlAndRates()

func checkMovieAudioBoundary() throws {
    let format = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000,
                               channels: 1, interleaved: true)!
    let pcm = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 1024)!
    pcm.frameLength = 1024
    let data = pcm.int16ChannelData![0]
    for i in 0..<1024 { data[i] = i < 480 ? Int16(0) : -16384 }
    let origin = CMTime(value: 480_000, timescale: 48_000)
    var source: CMSampleBuffer?
    precondition(CMAudioSampleBufferCreateWithPacketDescriptions(
        allocator: nil, dataBuffer: nil, dataReady: false, makeDataReadyCallback: nil, refcon: nil,
        formatDescription: format.formatDescription, sampleCount: 1024,
        presentationTimeStamp: origin, packetDescriptions: nil, sampleBufferOut: &source) == noErr)
    precondition(CMSampleBufferSetDataBufferFromAudioBufferList(
        source!, blockBufferAllocator: nil, blockBufferMemoryAllocator: nil,
        flags: 0, bufferList: pcm.audioBufferList) == noErr)
    let cut = CMTime(value: 10_010, timescale: 1000)
    let (left, right) = try MovieAudio.split(source!, at: cut)
    guard let left, let right else { fatalError("Lost PCM at a segment boundary") }
    precondition(left.numSamples == 480 && right.numSamples == 544)
    precondition(MovieAudio.end(left) == cut && right.presentationTimeStamp == cut)
    precondition(MovieAudio.end(right) == MovieAudio.end(source!))
    let level = AudioPeakMeter()
    level.measure(left)
    precondition(level.consume() == -96)
    level.measure(right)
    precondition(abs((level.consume() ?? 0) + 6.0206) < 0.001)
    precondition(level.consume() == nil)
}
try checkMovieAudioBoundary()

func checkMatchRecording() throws {
    let manager = FileManager.default
    let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try manager.createDirectory(at: root, withIntermediateDirectories: false)
    defer { try? manager.removeItem(at: root) }
    let directory = try RecordingNames.directory(in: root, match: "决赛")
    let url = try RecordingNames.nextFile(in: directory, camera: "左侧球门", part: 1)
    precondition(directory.lastPathComponent == "决赛" && url.lastPathComponent == "左侧球门.mp4")
    let data = Data("abc".utf8)
    try data.write(to: url)
    let second = try RecordingNames.nextFile(in: directory, camera: "左侧球门", part: 2)
    try data.write(to: second)
    let repeatFile = try RecordingNames.nextFile(in: directory, camera: "左侧球门", part: 1)
    precondition(second.lastPathComponent == "左侧球门_2.mp4" && repeatFile.lastPathComponent == "左侧球门_3.mp4")
    let original = try Data(contentsOf: url)
    precondition(original == data)
    let moved = root.appendingPathComponent("moved")
    try manager.moveItem(at: directory, to: moved)
    try manager.createSymbolicLink(at: directory, withDestinationURL: moved)
    precondition((try? RecordingNames.directory(in: root, match: "决赛")) == nil)
}
try checkMatchRecording()
Swift.print("Take IDs, preview control, RTP rates, split PCM, metering and match recording passed")
