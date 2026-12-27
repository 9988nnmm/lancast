import UIKit
import SwiftUI

/// 无 storyboard 的 UIKit 入口：创建 UIWindow，根控制器为 UIHostingController(ContentView)。
@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    var window: UIWindow?

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        let window = UIWindow(frame: UIScreen.main.bounds)
        let hostingController = UIHostingController(rootView: ContentView())
        hostingController.view.backgroundColor = .black
        window.rootViewController = hostingController
        window.makeKeyAndVisible()
        self.window = window
        return true
    }
}
