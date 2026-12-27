import UIKit

/// App 进程入口。UI 窗口由 SceneDelegate 按 UIScene 生命周期创建。
@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        return true
    }

    // Info.plist 的 UIApplicationSceneManifest 只声明支持单窗口，不写死 delegate 类名；
    // 由这里动态指定 SceneDelegate，避免手工编译时 $(PRODUCT_MODULE_NAME) 未展开的问题。
    func application(_ application: UIApplication,
                     configurationForConnecting connectingSceneSession: UISceneSession,
                     options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(name: "Default Configuration",
                                                 sessionRole: connectingSceneSession.role)
        configuration.delegateClass = SceneDelegate.self
        return configuration
    }
}
