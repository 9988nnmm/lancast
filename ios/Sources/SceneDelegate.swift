import UIKit
import SwiftUI

/// iOS 13+ 的 UIScene 生命周期入口。
///
/// 注意：用 Xcode 26/27（iOS 26/27 SDK）编译的 UIKit App 必须采用 UIScene 生命周期；
/// 只靠 AppDelegate.window 的旧写法会被系统忽略，表现为进程存活但一直黑屏。
/// 因此窗口必须在 scene(_:willConnectTo:options:) 中创建。
@objc(SceneDelegate)
final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        let hostingController = UIHostingController(rootView: ContentView())
        hostingController.view.backgroundColor = .black
        window.rootViewController = hostingController
        window.makeKeyAndVisible()
        self.window = window
    }
}
