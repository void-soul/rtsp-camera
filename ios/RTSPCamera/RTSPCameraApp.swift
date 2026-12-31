import SwiftUI

// Keep the role picker and console in landscape. Capture uses gravity directly,
// independent of whether UIKit can rotate the current window.
final class CameraInterface: NSObject, UIApplicationDelegate {
    private static var mask: UIInterfaceOrientationMask = {
        let camera = UserDefaults.standard.string(forKey: "cameraRole") == "camera"
        return camera && CaptureFraming().mode == .portrait ? .portrait : .landscape
    }()

    func application(_ application: UIApplication, supportedInterfaceOrientationsFor window: UIWindow?) -> UIInterfaceOrientationMask {
        Self.mask
    }

    static func update(_ framing: CaptureFraming? = nil) {
        var allowed: UIInterfaceOrientationMask = .landscape
        if let framing {
            if framing.direction.orientation == .portrait {
                allowed = .portrait
            } else if framing.mode == .auto {
                allowed = framing.automatic == .landscapeLeft ? .landscapeLeft : .landscapeRight
            }
        }
        guard allowed != mask else { return }
        mask = allowed
        if #available(iOS 16, *) {
            for case let scene as UIWindowScene in UIApplication.shared.connectedScenes {
                scene.windows.first(where: { $0.isKeyWindow })?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                scene.requestGeometryUpdate(.iOS(interfaceOrientations: allowed))
            }
        } else {
            UIViewController.attemptRotationToDeviceOrientation()
        }
    }
}

@main
struct RTSPCameraApp: App {
    @UIApplicationDelegateAdaptor(CameraInterface.self) private var interface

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
