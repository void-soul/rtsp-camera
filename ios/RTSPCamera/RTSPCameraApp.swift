import SwiftUI

@main
struct RTSPCameraApp: App {
    init() {
        L.language = SettingsManager.shared.resolvedLanguage
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
