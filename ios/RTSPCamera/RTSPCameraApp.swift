import SwiftUI

@main
struct RTSPCameraApp: App {
    init() {
        L.language = SettingsManager.shared.resolvedLanguage
    }

    @AppStorage("cameraRole") private var role = ""

    var body: some Scene {
        WindowGroup {
            switch role {
            case "console": ConsoleView()
            case "camera": ContentView()
            default: CameraRolePicker()
            }
        }
    }
}
