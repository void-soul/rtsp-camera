import Foundation
import VideoToolbox
import CoreMedia
import QuartzCore
import os

class H264Encoder {
    private var session: VTCompressionSession?
    // Callbacks take only lock. Never hold it while VideoToolbox drains callbacks.
    private let lifecycle = NSLock()
    let lock = NSLock()
    private var frameDuration = CMTime(value: 1, timescale: 30)
    
    fileprivate var callback: ((Data, Bool, Int64) -> Void)?
    
    fileprivate var _sps: Data?
    fileprivate var _pps: Data?
    fileprivate var _vps: Data?
    
    var needsParameterSets: Bool {
        lock.lock()
        defer { lock.unlock() }
        return session != nil && (_sps == nil || _pps == nil || (_currentCodec == "h265" && _vps == nil))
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

    func setCallback(_ callback: @escaping (Data, Bool, Int64) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        self.callback = callback
    }
    
    @discardableResult
    func configure(width: Int32, height: Int32, codec: String, fps: Int, bitrateMbps: Int, gop: Int, hdr: Bool = false) -> Bool {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        lock.lock()
        defer { lock.unlock() }
        
        if session != nil && currentWidth == width && currentHeight == height && _currentCodec == codec && tenBit == hdr {
            // Already configured for same dimensions/codec. We can adjust bitrate/FPS/GOP dynamically.
            adjustDynamicParameters(fps: fps, bitrateMbps: bitrateMbps, gop: gop)
            return true
        }
        
        stopLocked()
        
        guard !hdr || codec.lowercased() == "h265" else { return false }
        tenBit = hdr
        currentWidth = width
        currentHeight = height
        _currentCodec = codec
        
        let codecType: CMVideoCodecType = (codec.lowercased() == "h265") ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264

        // Define callback context
        let encoderSelf = Unmanaged.passUnretained(self).toOpaque()

        // Explicitly prefer the hardware-accelerated VideoToolbox encoder. This keeps
        // real-time encoding off the CPU and reduces per-frame latency, matching the
        // behavior of Android's hardware MediaCodec path.
        // kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder requires iOS 17.4+.
        var encoderSpec: CFDictionary? = nil
        if #available(iOS 17.4, *) {
            encoderSpec = [
                kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder as String: kCFBooleanTrue
            ] as CFDictionary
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
    guard status == noErr, let sampleBuffer = sampleBuffer else {
        print("Compression callback returned error: \(status)")
        return
    }
    
    let encoder = Unmanaged<H264Encoder>.fromOpaque(outputCallbackRefCon!).takeUnretainedValue()
    
    // Check if keyframe
    var isKeyFrame = false
    let attachmentsArray = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false)
    if let attachments = attachmentsArray as? [CFDictionary], !attachments.isEmpty {
        let dict = attachments[0]
        let notSync = CFDictionaryGetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque())
        isKeyFrame = (notSync == nil)
    }
    
    // Extract format description to get SPS/PPS/VPS
    let formatDescription = CMSampleBufferGetFormatDescription(sampleBuffer)

    // Refresh on every keyframe: with an automatic level, a live FPS or bitrate change can
    // produce new parameter sets, and a stale SPS in front of the IDR breaks the decoder.
    if isKeyFrame, let formatDescription = formatDescription {
        if encoder.currentCodec.lowercased() == "h265" {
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
                encoder.lock.unlock()
            }
        }
    }
    
    // Log if formatDescription is nil (unusual but not fatal for NAL extraction)
    if formatDescription == nil {
        print("[RTSPCamera] Encoder: formatDescription is nil for \(isKeyFrame ? "keyframe" : "delta frame"), NAL data will still be extracted")
    }

    // Read the NALUs from block buffer and convert AVCC to Annex-B (prepending 0x00000001)
    guard let encodedBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else {
        print("[RTSPCamera] Encoder: blockBuffer is nil, dropping frame")
        return
    }
    // The pointer below is only valid for the whole frame when the buffer is contiguous.
    var blockBuffer = encodedBuffer
    if !CMBlockBufferIsRangeContiguous(encodedBuffer, atOffset: 0, length: 0) {
        var flat: CMBlockBuffer?
        guard CMBlockBufferCreateContiguous(
            allocator: kCFAllocatorDefault, sourceBuffer: encodedBuffer,
            blockAllocator: kCFAllocatorDefault, customBlockSource: nil,
            offsetToData: 0, dataLength: 0, flags: 0, blockBufferOut: &flat
        ) == kCMBlockBufferNoErr, let flat else { return }
        blockBuffer = flat
    }

    var totalLength = 0
    var dataPointer: UnsafeMutablePointer<CChar>?
    let statusBlock = CMBlockBufferGetDataPointer(blockBuffer, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &totalLength, dataPointerOut: &dataPointer)
    
    guard statusBlock == kCMBlockBufferNoErr, let rawData = dataPointer else { return }
    
    var offset = 0
    var streamData = Data()
    
    let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
    let timeUs = Int64(CMTimeGetSeconds(pts) * 1_000_000)
    
    let startCode = Data([0x00, 0x00, 0x00, 0x01])
    
    if isKeyFrame {
        encoder.lock.lock()
        let localSps = encoder._sps
        let localPps = encoder._pps
        let localVps = encoder._vps
        let isH265 = (encoder._currentCodec.lowercased() == "h265")
        encoder.lock.unlock()
        
        if isH265 {
            if let vps = localVps, let sps = localSps, let pps = localPps {
                streamData.append(startCode)
                streamData.append(vps)
                streamData.append(startCode)
                streamData.append(sps)
                streamData.append(startCode)
                streamData.append(pps)
            }
        } else {
            if let sps = localSps, let pps = localPps {
                streamData.append(startCode)
                streamData.append(sps)
                streamData.append(startCode)
                streamData.append(pps)
            }
        }
    }
    
    while offset < totalLength - 4 {
        // Read 4-byte big-endian NALU length
        var naluLength: UInt32 = 0
        memcpy(&naluLength, rawData.advanced(by: offset), 4)
        naluLength = CFSwapInt32BigToHost(naluLength)
        
        guard naluLength > 0, Int(naluLength) <= totalLength - offset - 4 else { return }
        let startCode = Data([0x00, 0x00, 0x00, 0x01])
        streamData.append(startCode)
        
        let naluPtr = rawData.advanced(by: offset + 4)
        streamData.append(UnsafeBufferPointer(start: UnsafePointer<UInt8>(OpaquePointer(naluPtr)), count: Int(naluLength)))
        
        offset += 4 + Int(naluLength)
    }
    
    // Update FPS counter
    encoder.lock.lock()
    encoder.frameCount += 1
    let now = CACurrentMediaTime()
    if encoder.lastFpsTimestamp == 0 {
        encoder.lastFpsTimestamp = now
    }
    let elapsed = now - encoder.lastFpsTimestamp
    if elapsed >= 1.0 {
        encoder._currentFps = Double(encoder.frameCount) / elapsed
        encoder.frameCount = 0
        encoder.lastFpsTimestamp = now
    }
    let cb = encoder.callback
    encoder.lock.unlock()

    cb?(streamData, isKeyFrame, timeUs)
}
