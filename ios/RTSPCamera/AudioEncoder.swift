import AVFoundation

// Sample the PCM already delivered to the recorder or AAC encoder. Reading
// the level never starts capture, retains a buffer, or requests permission.
final class AudioPeakMeter {
    private let lock = NSLock()
    private var peak: Double?

    func consume() -> Double? {
        lock.lock(); defer { lock.unlock() }
        defer { peak = nil }
        return peak
    }

    func measure(_ sample: CMSampleBuffer) {
        guard let description = sample.formatDescription,
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointee,
              asbd.mFormatID == kAudioFormatLinearPCM, let data = CMSampleBufferGetDataBuffer(sample) else { return }
        var length = 0
        var start: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(data, atOffset: 0, lengthAtOffsetOut: &length,
                                          totalLengthOut: nil, dataPointerOut: &start) == noErr,
              let start, length > 0 else { return }
        let bytes = UnsafeRawBufferPointer(start: start, count: length)
        var maximum = 0.0
        if asbd.mBitsPerChannel == 16 && asbd.mFormatFlags & kAudioFormatFlagIsSignedInteger != 0 {
            for x in bytes.bindMemory(to: Int16.self) { maximum = max(maximum, abs(Double(x))) }
            maximum /= 32768
        } else if asbd.mBitsPerChannel == 32 && asbd.mFormatFlags & kAudioFormatFlagIsFloat != 0 {
            for x in bytes.bindMemory(to: Float.self) where x.isFinite { maximum = max(maximum, abs(Double(x))) }
        } else if asbd.mBitsPerChannel == 32 && asbd.mFormatFlags & kAudioFormatFlagIsSignedInteger != 0 {
            for x in bytes.bindMemory(to: Int32.self) { maximum = max(maximum, abs(Double(x))) }
            maximum /= 2147483648
        } else { return }
        let db = min(0, max(-96, 20 * log10(max(maximum, 1e-6))))
        lock.lock()
        peak = max(peak ?? -96, db)
        lock.unlock()
    }
}

/// Convert the capture route's actual PCM format to the AAC-LC format advertised in SDP.
final class AudioEncoder {
    private let lock = NSLock()
    private var converter: AVAudioConverter?
    private var input: AVAudioPCMBuffer?
    private var output: AVAudioCompressedBuffer?
    private var target: AVAudioFormat?
    private var originUs: Int64 = 0
    private var samplesSent: Int64 = 0
    private var callback: ((Data, Int64) -> Void)?

    func setCallback(_ callback: @escaping (Data, Int64) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        self.callback = callback
    }

    func configure(sampleRate: Double, channels: UInt32) {
        lock.lock()
        defer { lock.unlock() }
        reset()
        target = AVAudioFormat(settings: [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: sampleRate,
            AVNumberOfChannelsKey: channels,
            AVEncoderBitRateKey: 64000
        ])
    }

    func encode(sampleBuffer: CMSampleBuffer, presentationTime: CMTime? = nil) {
        lock.lock()
        defer { lock.unlock() }
        guard let target, let description = sampleBuffer.formatDescription,
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(description),
              asbd.pointee.mFormatID == kAudioFormatLinearPCM,
              let format = AVAudioFormat(streamDescription: asbd) else { return }
        let pts = (presentationTime ?? sampleBuffer.presentationTimeStamp).seconds
        guard pts.isFinite else { return }
        let frames = AVAudioFrameCount(sampleBuffer.numSamples)
        guard frames > 0 else { return }
        if converter?.inputFormat != format {
            reset()
            guard let encoder = AVAudioConverter(from: format, to: target) else {
                print("Cannot convert microphone format: \(format)")
                return
            }
            encoder.bitRate = 64000
            converter = encoder
            output = AVAudioCompressedBuffer(format: target, packetCapacity: 1,
                                             maximumPacketSize: max(encoder.maximumOutputPacketSize, 4096))
            originUs = Int64(pts * 1_000_000)
            print("Microphone \(format.sampleRate) Hz, \(format.channelCount) ch → AAC \(target.sampleRate) Hz")
        }
        if input == nil || (input?.frameCapacity ?? 0) < frames {
            input = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames)
        }
        guard let input, let output, let converter else { return }
        let captureUs = Int64(pts * 1_000_000)
        let expectedUs = originUs + samplesSent * 1_000_000 / Int64(target.sampleRate)
        if abs(captureUs - expectedUs) > 250_000 {
            converter.reset()
            originUs = captureUs
            samplesSent = 0
        }
        input.frameLength = frames
        guard CMSampleBufferCopyPCMDataIntoAudioBufferList(sampleBuffer, at: 0, frameCount: Int32(frames),
                                                           into: input.mutableAudioBufferList) == noErr else { return }

        // A single low-rate microphone buffer may yield several AAC packets.
        var supplied = false
        while true {
            var error: NSError?
            let result = converter.convert(to: output, error: &error) { _, status in
                if supplied { status.pointee = .noDataNow; return nil }
                supplied = true
                status.pointee = .haveData
                return input
            }
            if result == .error {
                print("AAC conversion failed: \(String(describing: error))")
                reset()
                return
            }
            guard output.packetCount > 0, output.byteLength > 0 else { break }
            let pts = originUs + samplesSent * 1_000_000 / Int64(target.sampleRate)
            callback?(Data(bytes: output.data, count: Int(output.byteLength)), pts)
            samplesSent += 1024
            if result != .haveData { break }
        }
    }

    func stop() {
        lock.lock()
        defer { lock.unlock() }
        reset()
        target = nil
    }

    private func reset() {
        converter = nil
        input = nil
        output = nil
        samplesSent = 0
    }
}
