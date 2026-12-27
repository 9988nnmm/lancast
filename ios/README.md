# LanCast iOS 客户端

零第三方依赖的原生 Swift iOS App：直连 Android 主机（LAN / Tailscale）的 TCP 串流端口，
主连接收视频/控制，另开一条 TCP 音频连接收 PCM；用 VideoToolbox 硬解 H.264、AVAudioEngine 低延迟播放，
并通过单指触摸/按键/文本反向操控 Android。画面在竖屏/横屏下始终按最新 CONFIG 等比适配窗口，旋转后触摸坐标自动重算。
协议与架构见 `../docs/PROTOCOL.md` 与 `../docs/ARCHITECTURE.md`。

## 文件

```
ios/
  Sources/
    AppDelegate.swift      @main UIKit 入口（返回 SceneDelegate 的场景配置）
    SceneDelegate.swift    UIScene 生命周期入口（UIWindow + UIHostingController）
    ContentView.swift      连接页 + 串流页（SwiftUI）
    LanCastClient.swift    主 NWConnection 握手（AUTH … a2）/帧解析/控制发送/统计 + 状态机
    AudioChannel.swift     第二条 NWConnection（AUDIO 角色）、独立帧解析与断线自动重连
    PlaybackClock.swift    音视频共享的宿主时钟锚点（90ms playoutDelay，连续迟到自动重基准）
    VideoRenderer.swift    AVSampleBufferDisplayLayer + VideoToolbox H.264 + timebase
    AudioPlayer.swift      AVAudioEngine/AVAudioPlayerNode，PCM s16le → Float32 调度（低 IO 缓冲、迟到丢弃阈值 200ms）
    TouchOverlay.swift     透明 UIView 触摸层（60Hz 节流，归一化坐标）
    Models.swift           CONFIG/统计模型、Data 大端读取
  Info.plist               模板（bundle id dev.yg.lancast，最低 iOS 15.0，iPhone+iPad）
  build.sh                 macOS runner 上直接 swiftc 编译并打未签名 IPA
```

## 构建（macOS + Xcode）

```bash
cd ios
chmod +x build.sh
./build.sh
```

脚本会：

1. `xcrun --sdk iphoneos` 定位 SDK 与 swiftc；
2. 用
   `swiftc -swift-version 5 -target arm64-apple-ios15.0 -parse-as-library -emit-executable -O -module-name LanCast ...`
   编译全部 `Sources/*.swift`，链接 UIKit/SwiftUI/AVFoundation/VideoToolbox/CoreMedia/CoreVideo/Network/CryptoKit/Combine/QuartzCore；
3. 拷贝 `Info.plist`，`codesign --force --sign - --timestamp=none` ad-hoc 自签；
4. 打包 `build/ipa/Payload/LanCast.app` → `build/LanCast-ios-unsigned.ipa`。

产物：`ios/build/LanCast-ios-unsigned.ipa`。

直接手工编译命令（与脚本等价）：

```bash
SDK="$(xcrun --sdk iphoneos --show-sdk-path)"
mkdir -p build/LanCast.app
xcrun --sdk iphoneos swiftc -swift-version 5 -target arm64-apple-ios15.0 -sdk "$SDK" \
  -parse-as-library -emit-executable -O -module-name LanCast -o build/LanCast.app/LanCast \
  Sources/*.swift \
  -framework UIKit -framework SwiftUI -framework Foundation -framework AVFoundation \
  -framework VideoToolbox -framework CoreMedia -framework CoreVideo -framework Network \
  -framework CryptoKit -framework Combine -framework QuartzCore
cp Info.plist build/LanCast.app/Info.plist
codesign --force --sign - --timestamp=none build/LanCast.app
mkdir -p build/ipa/Payload && cp -R build/LanCast.app build/ipa/Payload/
(cd build/ipa && zip -qry ../LanCast-ios-unsigned.ipa Payload)
```

## 真机安装（需要自备 Apple ID）

生成的 IPA 只做了 ad-hoc 签名，**不能直接点开安装**。需要用自己的 Apple ID / 证书重新签名：

- **Sideloadly / AltStore**：把 IPA 拖入工具，登录 Apple ID，选择设备安装（免费账号 7 天需重签；AltStore 可自动续签）。
- **TrollStore**（仅支持的系统版本）：可直接导入未签名 IPA。
- **Xcode / 开发者证书**：用 `codesign --force --sign "Apple Development: 你的证书" --embed entitlements.plist LanCast.app` 重签后再用 `ios-deploy` / Apple Configurator 安装；免费个人账号建议直接按 IPA 用 Sideloadly 自签。
- 已越狱设备：可用 `ldid -S` 或 `fakesign` 流程。

首次连接时 iOS 会弹出「本地网络」权限提示，需选择允许（Info.plist 已提供 `NSLocalNetworkUsageDescription`）。

## 使用

1. Android 端开启串流（默认 TCP 27183），记下屏幕显示的 host IP 和配对码；
2. iOS 连接页填主机（局域网 `192.168.x.x`，或 Tailscale `100.x.x.x`）、端口、配对码（可省连字符，自动转大写），点「连接」；
3. 连接成功后进入串流页：点击/滑动视频区即单指触控；底部工具栏为 返回/主页/最近/通知/音量−/音量+/键盘/断开；「键盘」展开文字输入框（支持中文输入法），发送、删除、回车。
4. 旋转：服务端发送新 CONFIG，客户端刷新解码器并更新宽高比（按 `videoSize` 等比适配整个视频区），AudioChannel 与 PlaybackClock 不中断；触摸层始终覆盖新的视频矩形，坐标按新矩形归一化。解码失败会自动 flush 并请求关键帧。

## 说明与边界

- 协议传输不加密，跨公网请使用 Tailscale；配对码即 HMAC 密钥（比较码去连字符后按 UTF-8 参与计算）。
- 触摸为单指；文本为整段“追加”或“替换”，不是逐键注入。
- 需要 iOS 15.0+，arm64。无图标（系统使用默认占位图标）。
- 断线/出错会清理连接并停止音视频，界面回到连接页显示错误原因。
- 本工程只使用 iOS 15.0 及以下可用的 API（`@FocusState` 等 SwiftUI API 为 iOS 15 引入），未使用 iOS 16+ API。
- **必须使用 UIScene 生命周期**：从 iOS 26/27 SDK 起，仍用 `AppDelegate.window` 的旧式入口会被系统忽略（进程存活但黑屏）。本工程由 `AppDelegate.application(_:configurationForConnecting:options:)` 返回 `SceneDelegate`，并在 `scene(_:willConnectTo:options:)` 中创建窗口。
