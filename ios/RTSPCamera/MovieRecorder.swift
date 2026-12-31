import AVFoundation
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
    private var pending = 0
    private var buffers = 0
    private var failure: String?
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
    private let hostTime: (CMTime) -> Double
    private var firstRequest = true
    private var eligibleUs: Int64 = .max

    // Capture queue. Warm up capture and encoder configuration before the common start.
    func admit(_ pts: CMTime, sync: () -> Void) -> Bool {
        guard firstRequest, let plan = stats.plan else { return true }
        let untilStart = plan.deadline - hostTime(pts)
        // Pay first-use hardware costs before the requested frame, not on it.
        if untilStart > 0 { return untilStart <= 500 }
        lock.lock()
        eligibleUs = Int64(pts.seconds * 1e6)
        lock.unlock()
        firstRequest = false
        sync()
        return true
    }
    private let onStart: (String) -> Void
    private let onFailure: (String) -> Void

    init(folder: MovieFolder, audio: Bool, segment: MovieSegment,
         stats: TakeStats = TakeStats(), hostTime: @escaping (CMTime) -> Double = { $0.seconds * 1000 },
         onStart: @escaping (String) -> Void, onFailure: @escaping (String) -> Void) {
        self.folder = folder
        self.audio = audio
        self.segment = segment
        self.stats = stats
        self.hostTime = hostTime
        self.onStart = onStart
        self.onFailure = onFailure
        let date = DateFormatter()
        date.locale = Locale(identifier: "en_US_POSIX")
        date.dateFormat = "yyyyMMdd_HHmmss"
        prefix = "RTSP_\(date.string(from: Date()))_\(UUID().uuidString.prefix(6))"
    }

    private func fail(_ message: String) {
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
        guard buffers < 180, size <= 12 * 1024 * 1024 - pending else {
            lock.unlock()
            fail("disk_slow")
            return
        }
        pending += size
        buffers += 1
        queue.async {
            self.lock.lock()
            let ok = self.failure == nil
            self.lock.unlock()
            if ok {
                do { try self.append(sample, video: video, key: key) }
                catch { self.fail("disk_error") }
            }
            self.lock.lock()
            self.pending -= size
            self.buffers -= 1
            self.lock.unlock()
        }
        lock.unlock()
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
        let stamp = video ? hostTime(sample.presentationTimeStamp) : 0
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
        savedBytes += Int64(size)
        savedDuration += seconds
    }

    func finish(_ done: @escaping (String?, String, Int64, Double) -> Void) {
        lock.lock()
        accepting = false
        lock.unlock()
        queue.async {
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
