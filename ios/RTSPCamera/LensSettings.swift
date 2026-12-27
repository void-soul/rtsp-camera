import Foundation

/// Persist user intent by capture device. A virtual multi-camera has its own
/// identity regardless of which constituent is currently delivering frames.
struct LensSettings {
    private let defaults: UserDefaults
    private let prefix: String

    init(_ id: String, defaults: UserDefaults = .standard) {
        self.defaults = defaults
        prefix = "lens.\(id)."
    }

    // Independent keys let the session queue save exposure without overwriting
    // a concurrent slider change. Shutter and ISO are one atomic preference.
    private func number(_ key: String) -> Double? {
        guard let value = defaults.object(forKey: prefix + key) as? NSNumber,
              value.doubleValue.isFinite else { return nil }
        return value.doubleValue
    }

    var zoom: CGFloat? {
        get {
            guard let value = number("zoom"), value > 0 else { return nil }
            return CGFloat(value)
        }
        nonmutating set { defaults.set(newValue.map { Double($0) }, forKey: prefix + "zoom") }
    }

    var bias: Float {
        get { Float(number("ev") ?? 0) }
        nonmutating set { defaults.set(newValue, forKey: prefix + "ev") }
    }

    /// nil means continuous AF. Zero is a valid locked position.
    var focus: Float? {
        get { number("focus").map { Float(min(1, max(0, $0))) } }
        nonmutating set { defaults.set(newValue, forKey: prefix + "focus") }
    }

    var whiteBalance: String {
        get { defaults.string(forKey: prefix + "wb") ?? "AUTO" }
        nonmutating set { defaults.set(newValue, forKey: prefix + "wb") }
    }

    var stabilization: Bool {
        get { defaults.object(forKey: prefix + "stabilization") as? Bool ?? true }
        nonmutating set { defaults.set(newValue, forKey: prefix + "stabilization") }
    }

    struct Exposure: Codable, Equatable {
        var mode: CameraExposure = .auto
        var iso: Float?
    }

    var exposure: Exposure {
        get {
            guard let data = defaults.data(forKey: prefix + "exposure"),
                  let saved = try? JSONDecoder().decode(Exposure.self, from: data) else { return Exposure() }
            return saved
        }
        nonmutating set {
            if let data = try? JSONEncoder().encode(newValue) { defaults.set(data, forKey: prefix + "exposure") }
        }
    }
}
