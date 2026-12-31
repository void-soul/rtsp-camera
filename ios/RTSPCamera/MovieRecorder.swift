import AVFoundation
import CryptoKit
import Darwin
import Foundation

enum MovieSegment: String, CaseIterable {
    case off, seconds10 = "10s", minutes10 = "10min", minutes30 = "30min", minutes60 = "60min"
    case mb100 = "100MB", gb2 = "2GB", gb4 = "4GB"

    static var current: MovieSegment {
        MovieSegment(rawValue: UserDefaults.standard.string(forKey: "movieSegment") ?? "") ?? .gb2
    }

    var title: String {
        switch self {
        case .off: return L.tr("disk_single")
        case .seconds10: return "10 " + L.tr("disk_sec")
        case .minutes10, .minutes30, .minutes60: return String(rawValue.dropLast(3)) + " " + L.tr("disk_min")
        case .mb100: return "100 MB"
        case .gb2: return "2 GB"
        case .gb4: return "4 GB"
        }
    }

    // Called only for a sync sample. Use source time, never the disk queue's wall clock.
    func shouldSplit(elapsed: CMTime, bytes: Int64) -> Bool {
        switch self {
        case .off: return false
        case .seconds10: return elapsed.seconds >= 10
        case .minutes10: return elapsed.seconds >= 600
        case .minutes30: return elapsed.seconds >= 1800
        case .minutes60: return elapsed.seconds >= 3600
        case .mb100: return bytes >= 100_000_000
        case .gb2: return bytes >= 2_000_000_000
        case .gb4: return bytes >= 4_000_000_000
        }
    }
}

struct MovieSpace: Equatable {
    let free: Int
    let total: Int
    var label: String { String(format: "%.1f / %.1f GB", Double(free) / 1e9, Double(total) / 1e9) }
}

struct MovieStorage: Equatable {
    let available: Bool
    let space: MovieSpace?
    static let unavailable = MovieStorage(available: false, space: nil)
}

/// A bookmark keeps access to the folder the user picked, not to the whole drive.
struct MovieFolder {
    let bookmark: Data?
    let name: String
    var localDirectory: URL? = nil
    static var current: MovieFolder {
        let defaults = UserDefaults.standard
        return MovieFolder(bookmark: defaults.data(forKey: "movieFolder"),
                           name: defaults.string(forKey: "movieFolderName") ?? "RTSPCamera")
    }

    static func select(_ url: URL?) throws {
        let defaults = UserDefaults.standard
        var displayName = "RTSPCamera"
        if let url {
            guard url.startAccessingSecurityScopedResource() else { throw CocoaError(.fileWriteNoPermission) }
            defer { url.stopAccessingSecurityScopedResource() }
            let info = try? url.resourceValues(forKeys: [.localizedNameKey, .volumeNameKey])
            displayName = info?.localizedName ?? url.lastPathComponent
            if UUID(uuidString: displayName) != nil { displayName = info?.volumeName ?? displayName }
            let data = try url.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil)
            defaults.set(data, forKey: "movieFolder")
        } else {
            defaults.removeObject(forKey: "movieFolder")
        }
        defaults.set(displayName, forKey: "movieFolderName")
    }

    // A reachable folder need not expose its volume size (e.g. a Files provider).
    // Check the directory itself separately, without creating a probe file.
    func inspect() -> MovieStorage {
        guard let url = try? open() else { return .unavailable }
        defer { if bookmark != nil { url.stopAccessingSecurityScopedResource() } }
        guard (try? url.checkResourceIsReachable()) == true else { return .unavailable }
        let directory = try? url.resourceValues(forKeys: [.isDirectoryKey, .isWritableKey, .volumeIsReadOnlyKey])
        guard directory?.isDirectory != false, directory?.isWritable != false,
              directory?.volumeIsReadOnly != true else { return .unavailable }
        guard let info = try? url.resourceValues(forKeys: [.volumeAvailableCapacityKey, .volumeTotalCapacityKey]),
              let free = info.volumeAvailableCapacity, let total = info.volumeTotalCapacity,
              free >= 0, total > 0, free <= total else { return MovieStorage(available: true, space: nil) }
        return MovieStorage(available: free > 0, space: MovieSpace(free: free, total: total))
    }

    func open() throws -> URL {
        if let localDirectory { return localDirectory }
        guard let bookmark else {
            return try FileManager.default.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        }
        var stale = false
        let url = try URL(resolvingBookmarkData: bookmark, options: .withoutUI,
                          relativeTo: nil, bookmarkDataIsStale: &stale)
        guard url.startAccessingSecurityScopedResource() else { throw CocoaError(.fileWriteNoPermission) }
        return url
    }
}

// Only successfully closed, validated segments enter this catalog. Never
// enumerate a user's directory or accept a path supplied by a controller.
final class MovieLibrary {
    private struct Entry: Codable {
        let id: String
        let takeID: String
        let part: Int
        let name: String
        let bytes: Int64
        let durationMs: Int64
        let bookmark: Data?
        let inode: UInt64
        let seconds: Int64
        let nanos: Int64
        var sha256 = ""

        var json: [String: Any] {
            ["id": id, "takeID": takeID, "part": part, "name": name, "bytes": bytes,
             "durationMs": durationMs, "sha256": sha256]
        }

        func matches(_ info: stat) -> Bool {
            info.st_size == bytes && info.st_ino == inode &&
                info.st_mtimespec.tv_sec == seconds && info.st_mtimespec.tv_nsec == nanos
        }
    }

    typealias OpenFile = (FileHandle, Int64, () -> Void)
    static let shared = MovieLibrary(directory: FileManager.default.urls(for: .applicationSupportDirectory,
                                                                        in: .userDomainMask)[0])
    static func list() -> [[String: Any]] { shared.snapshot() }
    static func open(_ id: String) -> OpenFile? { shared.file(id) }

    private let index: URL
    private let localDirectory: URL?
    private let lock = NSLock()
    private let work = DispatchQueue(label: "camera.files.hash", qos: .utility)
    private let persistence = NSLock()
    private var entries: [Entry] = []
    private var hashing = false
    private var recording = false

    init(directory: URL, localDirectory: URL? = nil) {
        self.localDirectory = localDirectory
        index = directory.appendingPathComponent("recorded-segments.json")
        if let data = try? Data(contentsOf: index),
           let stored = try? JSONDecoder().decode([Entry].self, from: data) { entries = stored }
    }

    func setRecording(_ active: Bool) {
        lock.lock()
        recording = active
        lock.unlock()
    }

    // Writer and digest queues can update independently. Never hold the
    // recording-state lock during file I/O or JSON encoding.
    private func save() {
        persistence.lock(); defer { persistence.unlock() }
        lock.lock()
        let copy = entries
        lock.unlock()
        do {
            try FileManager.default.createDirectory(at: index.deletingLastPathComponent(),
                                                    withIntermediateDirectories: true)
            try JSONEncoder().encode(copy).write(to: index, options: .atomic)
        } catch {
            // A catalog error must never turn a valid video into a failed take.
            print("[MovieLibrary] Index unavailable: \(error.localizedDescription)")
        }
    }

    private static func descriptor(_ url: URL) -> (FileHandle, stat)? {
        let fd = Darwin.open(url.path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK)
        guard fd >= 0 else { return nil }
        var info = stat()
        guard fstat(fd, &info) == 0, (info.st_mode & mode_t(S_IFMT)) == mode_t(S_IFREG) else {
            Darwin.close(fd)
            return nil
        }
        return (FileHandle(fileDescriptor: fd, closeOnDealloc: true), info)
    }

    // Called on the movie writer queue, with the destination scope still open.
    func add(_ url: URL, folder: MovieFolder, takeID: String, part: Int, bytes: Int64, duration: Double) {
        guard url.pathExtension == "mp4", bytes > 0, duration.isFinite, duration > 0,
              let (handle, info) = Self.descriptor(url) else { return }
        defer { try? handle.close() }
        guard info.st_size == bytes else { return }
        let entry = Entry(id: UUID().uuidString, takeID: takeID, part: part, name: url.lastPathComponent,
                          bytes: bytes, durationMs: Int64((duration * 1000).rounded()), bookmark: folder.bookmark,
                          inode: info.st_ino, seconds: Int64(info.st_mtimespec.tv_sec),
                          nanos: Int64(info.st_mtimespec.tv_nsec))
        lock.lock()
        entries.insert(entry, at: 0)
        lock.unlock()
        save()
    }

    func snapshot() -> [[String: Any]] {
        lock.lock()
        let copy = entries
        let pending = !recording && !hashing ? copy.filter { $0.sha256.isEmpty } : []
        if !pending.isEmpty { hashing = true }
        lock.unlock()
        if !pending.isEmpty {
            work.async {
                for entry in pending {
                    if !self.canHash { break }
                    self.digest(entry.id)
                }
                self.lock.lock()
                self.hashing = false
                self.lock.unlock()
            }
        }
        return copy.map(\.json)
    }

    private var canHash: Bool {
        lock.lock(); defer { lock.unlock() }
        return !recording
    }

    private func digest(_ id: String) {
        guard let (handle, bytes, release) = file(id) else { return }
        defer { release() }
        var hash = SHA256(), remaining = bytes
        while remaining > 0 {
            guard canHash, let data = try? handle.read(upToCount: Int(min(remaining, 256 * 1024))),
                  !data.isEmpty else { return }
            hash.update(data: data)
            remaining -= Int64(data.count)
        }
        let hex = hash.finalize().map { String(format: "%02x", $0) }.joined()
        var info = stat()
        guard fstat(handle.fileDescriptor, &info) == 0 else { return }
        lock.lock()
        guard !recording, let position = entries.firstIndex(where: { $0.id == id }),
              entries[position].matches(info) else { lock.unlock(); return }
        entries[position].sha256 = hex
        lock.unlock()
        save()
    }

    func file(_ id: String) -> OpenFile? {
        guard UUID(uuidString: id) != nil else { return nil }
        lock.lock()
        let item = entries.first { $0.id.caseInsensitiveCompare(id) == .orderedSame }
        lock.unlock()
        guard let item, !item.name.contains("/"), item.name.hasSuffix(".mp4") else { return nil }
        let folder = MovieFolder(bookmark: item.bookmark, name: "", localDirectory: localDirectory)
        guard let directory = try? folder.open() else { return nil }
        let release = { if item.bookmark != nil { directory.stopAccessingSecurityScopedResource() } }
        guard let (handle, info) = Self.descriptor(directory.appendingPathComponent(item.name)) else {
            release()
            return nil
        }
        guard item.matches(info) else {
            try? handle.close()
            release()
            return nil
        }
        return (handle, item.bytes, {
            try? handle.close()
            release()
        })
    }
}

// The capture route delivers linear PCM. Cut at the first sample on or
// after the next IDR, retaining both sides even when callbacks arrive out of order.
enum MovieAudio {
    static func end(_ sample: CMSampleBuffer) -> CMTime {
        if sample.duration.isNumeric && sample.duration > .zero {
            return sample.presentationTimeStamp + sample.duration
        }
        guard let description = sample.formatDescription,
              let rate = CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointee.mSampleRate,
              rate > 0 else { return sample.presentationTimeStamp }
        return sample.presentationTimeStamp + CMTime(value: Int64(sample.numSamples), timescale: CMTimeScale(rate.rounded()))
    }

    static func split(_ sample: CMSampleBuffer, at cut: CMTime) throws -> (CMSampleBuffer?, CMSampleBuffer?) {
        guard let description = sample.formatDescription,
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(description),
              let format = AVAudioFormat(streamDescription: asbd), format.sampleRate > 0 else {
            throw CocoaError(.fileReadCorruptFile)
        }
        let rate = CMTimeScale(format.sampleRate.rounded())
        let offset = CMTimeConvertScale(cut - sample.presentationTimeStamp, timescale: rate,
                                        method: .roundTowardPositiveInfinity).value
        if offset <= 0 { return (nil, sample) }
        if offset >= sample.numSamples { return (sample, nil) }

        func slice(_ start: Int, _ count: Int) throws -> CMSampleBuffer {
            guard let pcm = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(count)) else {
                throw CocoaError(.fileReadCorruptFile)
            }
            pcm.frameLength = AVAudioFrameCount(count)
            let stamp = sample.presentationTimeStamp + CMTime(value: Int64(start), timescale: rate)
            var result: CMSampleBuffer?
            guard CMSampleBufferCopyPCMDataIntoAudioBufferList(sample, at: Int32(start), frameCount: Int32(count),
                                                               into: pcm.mutableAudioBufferList) == noErr,
                  CMAudioSampleBufferCreateWithPacketDescriptions(
                    allocator: nil, dataBuffer: nil, dataReady: false, makeDataReadyCallback: nil, refcon: nil,
                    formatDescription: description, sampleCount: count, presentationTimeStamp: stamp,
                    packetDescriptions: nil, sampleBufferOut: &result) == noErr,
                  let result, CMSampleBufferSetDataBufferFromAudioBufferList(
                    result, blockBufferAllocator: nil, blockBufferMemoryAllocator: nil,
                    flags: 0, bufferList: pcm.audioBufferList) == noErr else { throw CocoaError(.fileReadCorruptFile) }
            return result
        }
        let n = Int(offset)
        return try (slice(0, n), slice(n, sample.numSamples - n))
    }
}

/// Serial disk I/O with a bounded backlog. Capture and VT callbacks never wait for storage.
final class MovieRecorder {
    private let queue = DispatchQueue(label: "camera.movie", qos: .userInitiated)
    private let lock = NSLock()
    private var accepting = true
    private var frameCount: Int64 = 0
    private var videoBytes: Int64 = 0
    var progress: (frames: Int64, bytes: Int64) {
        lock.lock()
        defer { lock.unlock() }
        return (frameCount, videoBytes)
    }
    private let maxBytes = 12 * 1024 * 1024
    private let maxBuffers = 180
    private var pending = 0
    private var buffers = 0
    var underPressure: Bool {
        lock.lock(); defer { lock.unlock() }
        return pending >= maxBytes / 2 || buffers >= maxBuffers / 2
    }
    private var failure: String?
    private struct Packet {
        var sample: CMSampleBuffer
        let key: Bool
        let size: Int
    }
    // Owned by the disk queue. Both lists count toward the existing backlog cap.
    private var pendingVideo = [Packet]()
    private var pendingAudio = [Packet]()
    private var receivedAudio = false
    private var wroteAudio = false
    private let library: MovieLibrary?
    private let audio: Bool
    private let folder: MovieFolder
    private var directory: URL?
    private var writer: AVAssetWriter?
    private var videoInput: AVAssetWriterInput?
    private var audioInput: AVAssetWriterInput?
    private var origin = CMTime.invalid
    private var bytes: Int64 = 0
    private var part = 0
    private var lastName = ""
    private var savedBytes: Int64 = 0
    private var savedDuration = 0.0
    private let prefix: String
    private let segment: MovieSegment
    private let stats: TakeStats
    private var scheduledClock: CMClock?
    private func hostTime(_ pts: CMTime, from clock: CMClock?) -> Double {
        guard let clock else { return pts.seconds * 1000 }
        let mapped = CMSyncConvertTime(pts, from: clock, to: CMClockGetHostTimeClock())
        return (mapped.isNumeric ? mapped.seconds : pts.seconds) * 1000
    }
    private var firstRequest = true
    private var eligibleUs: Int64 = .max

    // Capture queue. Warm up capture and encoder configuration before the common start.
    func admit(_ pts: CMTime, clock: CMClock? = nil, sync: () -> Void) -> Bool {
        guard firstRequest, let plan = stats.plan else { return true }
        let untilStart = plan.deadline - hostTime(pts, from: clock)
        // Pay first-use hardware costs before the requested frame, not on it.
        if untilStart > 0 { return untilStart <= 500 }
        lock.lock()
        // The recorder owns a fixed audio/video graph. Freeze its source
        // clock before the first accepted video packet enters the disk queue.
        scheduledClock = clock
        eligibleUs = Int64(pts.seconds * 1e6)
        lock.unlock()
        firstRequest = false
        sync()
        return true
    }
    private let onStart: (String) -> Void
    private let onFailure: (String) -> Void

    init(folder: MovieFolder, audio: Bool, segment: MovieSegment,
         stats: TakeStats = TakeStats(), library: MovieLibrary? = nil,
         onStart: @escaping (String) -> Void, onFailure: @escaping (String) -> Void) {
        self.folder = folder
        self.audio = audio
        self.segment = segment
        self.stats = stats
        self.library = library
        self.onStart = onStart
        self.onFailure = onFailure
        let date = DateFormatter()
        date.locale = Locale(identifier: "en_US_POSIX")
        date.dateFormat = "yyyyMMdd_HHmmss"
        prefix = "RTSP_\(date.string(from: Date()))_\(UUID().uuidString.prefix(6))"
    }

    func fail(_ message: String) {
        lock.lock()
        let first = failure == nil
        if first { failure = message }
        lock.unlock()
        if first { onFailure(message) }
    }

    func offer(_ sample: CMSampleBuffer, video: Bool, key: Bool = false) {
        let size = sample.totalSampleSize
        lock.lock()
        guard accepting, failure == nil else { lock.unlock(); return }
        if video && stats.plan != nil && (eligibleUs == .max || Int64((sample.presentationTimeStamp.seconds * 1e6).rounded()) < eligibleUs) {
            lock.unlock()
            return
        }
        if !video { receivedAudio = true }
        guard buffers < maxBuffers, size <= maxBytes - pending else {
            let noMic = audio && !receivedAudio
            lock.unlock()
            fail(noMic ? "audio_failed" : "disk_slow")
            return
        }
        pending += size
        buffers += 1
        queue.async {
            self.lock.lock()
            let ok = self.failure == nil
            self.lock.unlock()
            guard ok else { return }
            let packet = Packet(sample: sample, key: key, size: size)
            if video {
                self.pendingVideo.append(packet)
            } else {
                self.pendingAudio.append(packet)
            }
            do { try self.drain(final: false) } catch { self.fail("disk_error") }
        }
        lock.unlock()
    }

    private func release(_ packet: Packet) {
        lock.lock()
        pending -= packet.size
        buffers -= 1
        lock.unlock()
    }

    private func drain(final: Bool) throws {
        // A scheduled take can spend seconds waiting for its first IDR.
        // Retain only a short PCM lead during that pre-roll.
        if writer == nil && pendingVideo.isEmpty, let newest = pendingAudio.last {
            let floor = newest.sample.presentationTimeStamp - CMTime(value: 1, timescale: 4)
            while let first = pendingAudio.first, MovieAudio.end(first.sample) < floor {
                release(pendingAudio.removeFirst())
            }
        }
        while let packet = pendingVideo.first {
            let stamp = packet.sample.presentationTimeStamp
            if audio && !final {
                guard let last = pendingAudio.last, MovieAudio.end(last.sample) >= stamp else { return }
            }
            let boundary = packet.key && (writer == nil || segment.shouldSplit(elapsed: stamp - origin, bytes: bytes))
            try flushAudio(before: stamp, split: boundary)
            try append(packet.sample, video: true, key: packet.key)
            release(pendingVideo.removeFirst())
        }
        if final { try flushAudio(before: nil, split: false) }
    }

    private func flushAudio(before stamp: CMTime?, split: Bool) throws {
        while let packet = pendingAudio.first {
            if let stamp, MovieAudio.end(packet.sample) > stamp {
                guard split, packet.sample.presentationTimeStamp < stamp else { break }
                let (head, tail) = try MovieAudio.split(packet.sample, at: stamp)
                if let head { try append(head, video: false, key: false) }
                if let tail { pendingAudio[0].sample = tail; break }
            } else {
                try append(packet.sample, video: false, key: false)
            }
            release(pendingAudio.removeFirst())
        }
    }

    private func begin(_ sample: CMSampleBuffer, stamp: Double) throws {
        if directory == nil { directory = try folder.open() }
        guard let directory, let format = sample.formatDescription else { throw CocoaError(.fileWriteUnknown) }
        part += 1
        let take = stats.plan.map {
            "\($0.sessionID)_\(SyncService.shared.cameraID)_\(Int64(((stamp + $0.offsetMs) * 1000).rounded()))_"
        } ?? ""
        let url = directory.appendingPathComponent("\(take)\(prefix)_\(part).mp4")
        let file = try AVAssetWriter(outputURL: url, fileType: .mp4)
        file.movieFragmentInterval = CMTime(seconds: 2, preferredTimescale: 600)
        let video = AVAssetWriterInput(mediaType: .video, outputSettings: nil, sourceFormatHint: format)
        video.expectsMediaDataInRealTime = true
        video.mediaTimeScale = 1_000_000
        guard file.canAdd(video) else { throw CocoaError(.fileWriteUnknown) }
        file.add(video)
        videoInput = video
        if audio {
            let mic = AVAssetWriterInput(mediaType: .audio, outputSettings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC, AVNumberOfChannelsKey: 1,
                AVSampleRateKey: 44100, AVEncoderBitRateKey: 64000
            ])
            mic.expectsMediaDataInRealTime = true
            guard file.canAdd(mic) else { throw CocoaError(.fileWriteUnknown) }
            file.add(mic)
            audioInput = mic
        }
        guard file.startWriting() else { throw CocoaError(.fileWriteUnknown) }
        origin = sample.presentationTimeStamp
        file.startSession(atSourceTime: origin)
        writer = file
        lastName = url.lastPathComponent
        bytes = 0
    }

    private func append(_ sample: CMSampleBuffer, video: Bool, key: Bool) throws {
        let stamp = video ? hostTime(sample.presentationTimeStamp, from: scheduledClock) : 0
        if video && key && writer != nil && segment.shouldSplit(elapsed: sample.presentationTimeStamp - origin, bytes: bytes) {
            try closePart(at: sample.presentationTimeStamp)
        }
        if writer == nil {
            guard video && key else { return }
            try begin(sample, stamp: stamp)
        }
        guard sample.presentationTimeStamp >= origin, let input = video ? videoInput : audioInput else { return }
        for _ in 0..<200 {
            if input.isReadyForMoreMediaData || writer?.status != .writing { break }
            Thread.sleep(forTimeInterval: 0.005)
        }
        guard input.isReadyForMoreMediaData, input.append(sample) else { throw CocoaError(.fileWriteUnknown) }
        if video { stats.append(stamp, newPart: bytes == 0) }
        else { wroteAudio = true }
        if bytes == 0 { onStart(lastName) }
        if video {
            // Audio here is uncompressed PCM. Count only encoded video toward the size target.
            bytes += Int64(sample.totalSampleSize)
            lock.lock()
            frameCount += 1
            videoBytes += Int64(sample.totalSampleSize)
            lock.unlock()
        }
    }

    private func closePart(at cut: CMTime? = nil) throws {
        guard let file = writer else { return }
        writer = nil
        defer { videoInput = nil; audioInput = nil }
        guard file.status == .writing && bytes > 0 else {
            if file.status == .writing { file.cancelWriting() }
            throw CocoaError(.fileWriteUnknown)
        }
        // An audio callback can lead the IDR. Do not extend playback of the previous frame.
        if let cut { file.endSession(atSourceTime: cut) }
        videoInput?.markAsFinished()
        audioInput?.markAsFinished()
        let finished = DispatchSemaphore(value: 0)
        file.finishWriting { finished.signal() }
        guard finished.wait(timeout: .now() + 20) == .success, file.status == .completed,
              let size = try file.outputURL.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              size > 0 else { throw CocoaError(.fileWriteUnknown) }
        let asset = AVURLAsset(url: file.outputURL)
        let seconds = asset.duration.seconds
        guard seconds.isFinite && seconds > 0, !asset.tracks(withMediaType: .video).isEmpty else {
            throw CocoaError(.fileReadCorruptFile)
        }
        library?.add(file.outputURL, folder: folder, takeID: stats.takeID, part: part,
                     bytes: Int64(size), duration: seconds)
        savedBytes += Int64(size)
        savedDuration += seconds
    }

    func finish(_ done: @escaping (String?, String, Int64, Double) -> Void) {
        lock.lock()
        accepting = false
        let drain = failure == nil
        lock.unlock()
        queue.async {
            if drain {
                do { try self.drain(final: true) } catch { self.fail("disk_error") }
            }
            if self.audio && !self.wroteAudio && !self.lastName.isEmpty { self.fail("audio_failed") }
            do { try self.closePart() } catch { self.fail("disk_error") }
            if self.lastName.isEmpty { self.fail("disk_empty") }
            if self.folder.bookmark != nil { self.directory?.stopAccessingSecurityScopedResource() }
            self.lock.lock()
            let error = self.failure
            self.lock.unlock()
            done(error, self.lastName, self.savedBytes, self.savedDuration)
        }
    }
}
