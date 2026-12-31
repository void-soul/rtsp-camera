import Foundation
import VideoToolbox
import CoreMedia
import QuartzCore
import os

/// Validate each VideoToolbox access unit before publishing it to the queue or
/// counting it as output. Data slices retain the one owned copy of the block.
struct EncodedVideo: FramePayload {
    let units: [Data]
    let hevc: Bool
    let count: Int

    init?(_ data: Data, hevc: Bool, lengthBytes: Int = 4, parameters: [Data] = []) {
        guard lengthBytes == 1 || lengthBytes == 2 || lengthBytes == 4, !data.isEmpty else { return nil }
        let headerBytes = hevc ? 2 : 1
        guard parameters.allSatisfy({ $0.count >= headerBytes }) else { return nil }
        var units = parameters
        var start = data.startIndex
        while start < data.endIndex {
            guard data.endIndex - start >= lengthBytes else { return nil }
            var length = 0
            for _ in 0..<lengthBytes {
                length = (length << 8) | Int(data[start])
                start += 1
            }
            guard length >= headerBytes, length <= data.endIndex - start else { return nil }
            units.append(data[start..<(start + length)])
            start += length
        }
        self.units = units
        self.hevc = hevc
        self.count = parameters.reduce(data.count) { $0 + $1.count }
    }
}

class H264Encoder {
    private var movieWriter: MovieRecorder?
    var movie: MovieRecorder? {
        get { lock.lock(); defer { lock.unlock() }; return movieWriter }
        set { lock.lock(); movieWriter = newValue; lock.unlock() }
    }
    private let requireHardware: Bool

    init(requireHardware: Bool = false) {
        self.requireHardware = requireHardware
    }

    private var session: VTCompressionSession?
    // Callbacks take only lock. Never hold it while VideoToolbox drains callbacks.
    private let lifecycle = NSLock()
    let lock = NSLock()
    private var frameDuration = CMTime(value: 1, timescale: 30)
    
    private var callback: ((EncodedVideo, Bool, Int64) -> Void)?
    private var onDrop: (() -> Void)?
    private var lastRecoveryRequest: TimeInterval?
    fileprivate var nalLengthBytes = 4
    
    fileprivate var _sps: Data?
    fileprivate var _pps: Data?
    fileprivate var _vps: Data?
    
    private var primeUntil = 0.0

    // The capture callback skips a contended frame. The control path keeps
    // capture enabled until it can confirm the parameter sets are ready.
    func shouldPrimeSDP(at now: TimeInterval = CACurrentMediaTime(), ifBusy: Bool = false) -> Bool {
        guard lock.try() else { return ifBusy }
        defer { lock.unlock() }
        return session != nil && now < primeUntil &&
            (_sps == nil || _pps == nil || (_currentCodec == "h265" && _vps == nil))
    }

    var sps: Data? {
        lock.lock()
        defer { lock.unlock() }
        return _sps
    }
    
    var pps: Data? {
        lock.lock()
        defer { lock.unlock() }
        return _pps
    }
    
    var vps: Data? {
        lock.lock()
        defer { lock.unlock() }
        return _vps
    }
    
    private var tenBit = false
    private var currentWidth: Int32 = 0
    private var currentHeight: Int32 = 0
    fileprivate var _currentCodec: String = ""
    
    var currentCodec: String {
        lock.lock()
        defer { lock.unlock() }
        return _currentCodec
    }

    // FPS counter
    var frameCount: Int = 0
    var lastFpsTimestamp: TimeInterval = 0
    fileprivate var _currentFps: Double = 0.0
    
    var currentFps: Double {
        lock.lock()
        defer { lock.unlock() }
        return CACurrentMediaTime() - lastFpsTimestamp > 2 ? 0 : _currentFps
    }

    // Keyframe request flag (set when client connects to ensure first frame is a keyframe)
    private var _forceKeyframe: Bool = false

    func requestKeyframe() {
        lock.lock()
        defer { lock.unlock() }
        _forceKeyframe = true
    }
    
    func updateDynamicBitrate(bps: Int) {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        lock.lock()
        let activeSession = session
        lock.unlock()
        guard let session = activeSession else { return }
        setBitrate(session, bps: bps)
    }
    
    private func setBitrate(_ session: VTCompressionSession, bps: Int) {
        // Keep the one-second burst limit in sync when raising or lowering the target.
        let limits: [NSNumber] = [NSNumber(value: bps / 4), 1]
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_DataRateLimits, value: limits as CFArray)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate, value: bps as CFNumber)
    }

    func setCallback(onDrop: (() -> Void)? = nil, _ callback: @escaping (EncodedVideo, Bool, Int64) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        self.callback = callback
        self.onDrop = onDrop
    }

    /// An input skipped by VideoToolbox is not a missing encoded reference.
    /// Record the loss without discarding subsequent decodable frames.
    func recordSkippedInput() {
        lock.lock()
        let dropped = onDrop
        lock.unlock()
        dropped?()
    }

    /// A bad reference frame also invalidates following inter frames. Keep them
    /// out of the FPS counter so persistent errors trigger the normal watchdog.
    func publish(_ video: EncodedVideo?, isKeyFrame: Bool, timestampUs: Int64, now: TimeInterval = CACurrentMediaTime()) {
        lock.lock()
        guard let video, lastRecoveryRequest == nil || isKeyFrame else {
            if now - (lastRecoveryRequest ?? -.infinity) >= 1 {
                _forceKeyframe = true
                lastRecoveryRequest = now
            }
            let dropped = onDrop
            lock.unlock()
            dropped?()
            return
        }
        lastRecoveryRequest = nil
        frameCount += 1
        if lastFpsTimestamp == 0 { lastFpsTimestamp = now }
        let elapsed = now - lastFpsTimestamp
        if elapsed >= 1 {
            _currentFps = Double(frameCount) / elapsed
            frameCount = 0
            lastFpsTimestamp = now
        }
        let deliver = callback
        lock.unlock()
        deliver?(video, isKeyFrame, timestampUs)
    }
    
    @discardableResult
    func configure(width: Int32, height: Int32, codec: String, fps: Int, bitrateMbps: Int, gop: Int, hdr: Bool = false) -> Bool {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        lock.lock()
        defer { lock.unlock() }
        let codec = codec.lowercased()
        
        if session != nil && currentWidth == width && currentHeight == height && _currentCodec == codec && tenBit == hdr {
            // Already configured for same dimensions/codec. We can adjust bitrate/FPS/GOP dynamically.
            adjustDynamicParameters(fps: fps, bitrateMbps: bitrateMbps, gop: gop)
            return true
        }
        
        stopLocked()
        
        guard !hdr || codec == "h265" else { return false }
        tenBit = hdr
        currentWidth = width
        currentHeight = height
        _currentCodec = codec
        
        let codecType: CMVideoCodecType = (codec == "h265") ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264

        // Define callback context
        let encoderSelf = Unmanaged.passUnretained(self).toOpaque()

        // Explicitly prefer the hardware-accelerated VideoToolbox encoder. This keeps
        // real-time encoding off the CPU and reduces per-frame latency, matching the
        // behavior of Android's hardware MediaCodec path.
        // kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder requires iOS 17.4+.
        var encoderSpec: CFDictionary? = nil
        if #available(iOS 17.4, *) {
            let key = requireHardware ? kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder
                                      : kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder
            encoderSpec = [key as String: kCFBooleanTrue] as CFDictionary
        } else if requireHardware {
            return false
        }

        var status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: width,
            height: height,
            codecType: codecType,
            encoderSpecification: encoderSpec,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: compressionCallback,
            refcon: encoderSelf,
            compressionSessionOut: &session
        )
        
        guard status == noErr, let session = session else {
            print("VTCompressionSessionCreate failed: \(status)")
            return false
        }
        
        // Configure Session Properties
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse) // Low latency (No B-frames)
        // Prefer the hardware encoder’s energy-efficient path for sustained capture.
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaximizePowerEfficiency, value: kCFBooleanTrue)

        let profile = (codecType == kCMVideoCodecType_HEVC) ? (hdr ? kVTProfileLevel_HEVC_Main10_AutoLevel : kVTProfileLevel_HEVC_Main_AutoLevel) : kVTProfileLevel_H264_Main_AutoLevel
        status = VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ProfileLevel, value: profile)

        if hdr {
            // RTSP carries the HLG base layer. Avoid private dynamic metadata
            // (HEVC NAL 62) that common RTP receivers cannot depacketize.
            VTSessionSetProperty(session, key: kVTCompressionPropertyKey_HDRMetadataInsertionMode, value: kVTHDRMetadataInsertionMode_None)
            guard status == noErr,
                  VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ColorPrimaries, value: kCVImageBufferColorPrimaries_ITU_R_2020) == noErr,
                  VTSessionSetProperty(session, key: kVTCompressionPropertyKey_TransferFunction, value: kCVImageBufferTransferFunction_ITU_R_2100_HLG) == noErr,
                  VTSessionSetProperty(session, key: kVTCompressionPropertyKey_YCbCrMatrix, value: kCVImageBufferYCbCrMatrix_ITU_R_2020) == noErr else {
                stopLocked()
                return false
            }
        }
        adjustDynamicParameters(fps: fps, bitrateMbps: bitrateMbps, gop: gop)

        status = VTCompressionSessionPrepareToEncodeFrames(session)
        if status != noErr {
            print("VTCompressionSessionPrepareToEncodeFrames failed: \(status)")
            stopLocked()
            return false
        }
        // A missing parameter set must not keep a silent listener encoding
        // indefinitely. PLAY starts a fresh session and sends sets in-band.
        primeUntil = CACurrentMediaTime() + 3
        return true
    }
    
    private func adjustDynamicParameters(fps: Int, bitrateMbps: Int, gop: Int) {
        frameDuration = CMTime(value: 1, timescale: CMTimeScale(fps))
        guard let session = session else { return }
        
        let bitrateBps = bitrateMbps * 1000 * 1000
        setBitrate(session, bps: bitrateBps)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: fps as CFNumber)
        // GOP is expressed in frames. A simultaneous wall-clock cap can
        // trigger one frame early when actual capture runs just below 60 Hz.
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: gop as CFNumber)
    }
    
    func encode(pixelBuffer: CVPixelBuffer, timestampUs: Int64) {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        lock.lock()
        guard let session = session else {
            lock.unlock()
            return
        }
        
        let pixelType = CVPixelBufferGetPixelFormatType(pixelBuffer)
        let isTenBit = pixelType == kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange ||
            pixelType == kCVPixelFormatType_Lossless_420YpCbCr10PackedBiPlanarVideoRange
        guard isTenBit == tenBit,
              CVPixelBufferGetWidth(pixelBuffer) == currentWidth,
              CVPixelBufferGetHeight(pixelBuffer) == currentHeight else {
            lock.unlock()
            return
        }
        let presentationTimeStamp = CMTime(value: timestampUs, timescale: 1000000)
        let duration = frameDuration
        
        // If a keyframe was requested (e.g. client just connected), force the next frame to be a keyframe
        var frameProperties: CFDictionary? = nil
        if _forceKeyframe {
            _forceKeyframe = false
            let props: [CFString: Any] = [kVTEncodeFrameOptionKey_ForceKeyFrame: true]
            frameProperties = props as CFDictionary
        }
        lock.unlock()
        
        let status = VTCompressionSessionEncodeFrame(
            session,
            imageBuffer: pixelBuffer,
            presentationTimeStamp: presentationTimeStamp,
            duration: duration,
            frameProperties: frameProperties,
            sourceFrameRefcon: nil,
            infoFlagsOut: nil
        )
        
        if status != noErr {
            recordSkippedInput()
            print("VTCompressionSessionEncodeFrame failed: \(status)")
        }
    }
    
    func stop() {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        lock.lock()
        defer { lock.unlock() }
        stopLocked()
    }
    
    private func stopLocked() {
        if let session = session {
            self.session = nil
            lock.unlock()
            VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(session)
            lock.lock()
        }
        _sps = nil
        _pps = nil
        _vps = nil
        nalLengthBytes = 4
        lastRecoveryRequest = nil
        _forceKeyframe = false
        frameCount = 0
        lastFpsTimestamp = 0
        _currentFps = 0.0
    }
    
    deinit {
        stop()
    }
}

// Global Callback function for VideoToolbox compression
private let compressionCallback: VTCompressionOutputCallback = { (
    outputCallbackRefCon,
    sourceFrameRefCon,
    status,
    infoFlags,
    sampleBuffer
) in
    guard let outputCallbackRefCon else { return }
    let encoder = Unmanaged<H264Encoder>.fromOpaque(outputCallbackRefCon).takeUnretainedValue()
    guard status == noErr else {
        encoder.publish(nil, isKeyFrame: false, timestampUs: 0)
        return
    }
    guard let sampleBuffer else {
        encoder.recordSkippedInput()
        return
    }
    
    // Check if keyframe
    var isKeyFrame = false
    let attachmentsArray = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false)
    if let attachments = attachmentsArray as? [CFDictionary], !attachments.isEmpty {
        let dict = attachments[0]
        let notSync = CFDictionaryGetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque())
        isKeyFrame = (notSync == nil)
    }
    
    // MP4 accepts the original length-prefixed access unit and its format description.
    if let movie = encoder.movie {
        movie.offer(sampleBuffer, video: true, key: isKeyFrame)
        return
    }

    // Extract format description to get SPS/PPS/VPS
    let formatDescription = CMSampleBufferGetFormatDescription(sampleBuffer)

    // Refresh on every keyframe: with an automatic level, a live FPS or bitrate change can
    // produce new parameter sets, and a stale SPS in front of the IDR breaks the decoder.
    if isKeyFrame, let formatDescription = formatDescription {
        if encoder.currentCodec == "h265" {
            var vpsSize = 0, spsSize = 0, ppsSize = 0
            var vpsCount = 0, spsCount = 0, ppsCount = 0
            var vpsPointer: UnsafePointer<UInt8>?, spsPointer: UnsafePointer<UInt8>?, ppsPointer: UnsafePointer<UInt8>?
            
            // In iOS, HEVC parameters are extracted via CMVideoFormatDescriptionGetHEVCParameterSetAtIndex
            // Since we need it to be dynamic, let's call the standard OS entry points
            if #available(iOS 11.0, *) {
                // H.265 parameter extraction
                var nalHeaderLength: Int32 = 0
                
                let vpsStatus = CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(
                    formatDescription, parameterSetIndex: 0,
                    parameterSetPointerOut: &vpsPointer, parameterSetSizeOut: &vpsSize, parameterSetCountOut: &vpsCount,
                    nalUnitHeaderLengthOut: &nalHeaderLength
                )
                let spsStatus = CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(
                    formatDescription, parameterSetIndex: 1,
                    parameterSetPointerOut: &spsPointer, parameterSetSizeOut: &spsSize, parameterSetCountOut: &spsCount,
                    nalUnitHeaderLengthOut: &nalHeaderLength
                )
                let ppsStatus = CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(
                    formatDescription, parameterSetIndex: 2,
                    parameterSetPointerOut: &ppsPointer, parameterSetSizeOut: &ppsSize, parameterSetCountOut: &ppsCount,
                    nalUnitHeaderLengthOut: &nalHeaderLength
                )
                
                if vpsStatus == noErr, spsStatus == noErr, ppsStatus == noErr,
                   let vpsPtr = vpsPointer, let spsPtr = spsPointer, let ppsPtr = ppsPointer {
                    encoder.lock.lock()
                    encoder._vps = Data(bytes: vpsPtr, count: vpsSize)
                    encoder._sps = Data(bytes: spsPtr, count: spsSize)
                    encoder._pps = Data(bytes: ppsPtr, count: ppsSize)
                    encoder.nalLengthBytes = Int(nalHeaderLength)
                    encoder.lock.unlock()
                }
            }
        } else {
            // H.264 parameter extraction
            var spsSize = 0, ppsSize = 0
            var spsCount = 0, ppsCount = 0
            var spsPointer: UnsafePointer<UInt8>?, ppsPointer: UnsafePointer<UInt8>?
            var nalHeaderLength: Int32 = 0
            
            let spsStatus = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                formatDescription, parameterSetIndex: 0,
                parameterSetPointerOut: &spsPointer, parameterSetSizeOut: &spsSize, parameterSetCountOut: &spsCount,
                nalUnitHeaderLengthOut: &nalHeaderLength
            )
            let ppsStatus = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                formatDescription, parameterSetIndex: 1,
                parameterSetPointerOut: &ppsPointer, parameterSetSizeOut: &ppsSize, parameterSetCountOut: &ppsCount,
                nalUnitHeaderLengthOut: &nalHeaderLength
            )
            
            if spsStatus == noErr, ppsStatus == noErr,
               let spsPtr = spsPointer, let ppsPtr = ppsPointer {
                encoder.lock.lock()
                encoder._sps = Data(bytes: spsPtr, count: spsSize)
                encoder._pps = Data(bytes: ppsPtr, count: ppsSize)
                encoder.nalLengthBytes = Int(nalHeaderLength)
                encoder.lock.unlock()
            }
        }
    }
    
    // Log if formatDescription is nil (unusual but not fatal for NAL extraction)
    if formatDescription == nil {
        print("[RTSPCamera] Encoder: formatDescription is nil for \(isKeyFrame ? "keyframe" : "delta frame"), NAL data will still be extracted")
    }

    // Copy the block once, even when it is not contiguous. Parameter sets
    // are separate immutable NALs, so they do not need new length prefixes.
    guard let encodedBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else {
        encoder.publish(nil, isKeyFrame: false, timestampUs: 0)
        return
    }
    let totalLength = CMBlockBufferGetDataLength(encodedBuffer)
    let pts = CMTimeGetSeconds(CMSampleBufferGetPresentationTimeStamp(sampleBuffer))
    guard totalLength > 0, pts.isFinite else {
        encoder.publish(nil, isKeyFrame: false, timestampUs: 0)
        return
    }
    let timeUs = Int64(pts * 1_000_000)
    var streamData = Data(count: totalLength)
    let copyStatus = streamData.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) in
        CMBlockBufferCopyDataBytes(encodedBuffer, atOffset: 0, dataLength: totalLength,
                                   destination: buffer.baseAddress!)
    }
    guard copyStatus == kCMBlockBufferNoErr else {
        encoder.publish(nil, isKeyFrame: false, timestampUs: timeUs)
        return
    }
    encoder.lock.lock()
    let hevc = encoder._currentCodec == "h265"
    let lengthBytes = encoder.nalLengthBytes
    var parameters: [Data] = []
    if isKeyFrame, let sps = encoder._sps, let pps = encoder._pps {
        if hevc, let vps = encoder._vps { parameters.append(vps) }
        parameters.append(sps)
        parameters.append(pps)
    }
    encoder.lock.unlock()
    let video = EncodedVideo(streamData, hevc: hevc, lengthBytes: lengthBytes, parameters: parameters)
    encoder.publish(video, isKeyFrame: isKeyFrame, timestampUs: timeUs)
}
