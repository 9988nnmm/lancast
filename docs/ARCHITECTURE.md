# LanCast 架构说明

## 目标

- **无需自建服务器**：Android 手机是主机，iOS 设备直连 Android 的 TCP 端口；局域网或 Tailscale 均可。
- **高码率、稳定画面**：MediaProjection → MediaCodec H.264（Surface 输入、CBR、16–24 Mbps、30/60 fps、每 2 秒 IDR）→ 长度前缀 TCP 帧 → iOS `AVSampleBufferDisplayLayer` 硬解。
- **声音同步**：Android 11+ `AudioPlaybackCapture` 捕获系统播放音频，48 kHz 立体声 16-bit PCM，20 ms 一块，与视频共用微秒时间戳；iOS 用同一 host-clock 锚点和 120 ms 抖动缓冲调度音频与视频。
- **iOS 原生可安装 App**：Swift/UIKit/SwiftUI + Network.framework + AVFoundation + VideoToolbox（经 AVSampleBufferDisplayLayer），**不是网页**；CI 在 macOS 上编出 IPA。
- **iOS 操控 Android**：iOS 通过同一 TCP 连接发送 JSON 触控/按键/文本；Android 端用 AccessibilityService 的 `dispatchGesture`、全局动作、输入框 `ACTION_SET_TEXT` 注入。

## 为什么不用浏览器 / WebRTC / 云服务器

| 方案 | 问题 |
|---|---|
| 浏览器页面（WebCodecs） | iOS Safari 支持受限、体验像网页、还要 HTTPS/WSS 证书；用户明确要求原生 IPA |
| WebRTC | 需要信令服务器 + STUN/TURN 和更复杂的 NAT 穿透；本地/Tailscale 上直接投资 TCP 更简单稳定 |
| scrcpy + adb | 需要电脑或 adb 守护；iOS 无法直接跑 adb server（ya-webadb 需浏览器/USB），不满足“无需服务器 + iOS 原生” |
| 自建中转服务器 | 用户明确不要 |

参考了 scrcpy 的低延迟采集/编码/音频/控制分离思路（实际合并到一条有序 TCP 连接，简化部署），以及 ya-webadb/Tango 的浏览器 WebCodecs 客户端思路；iOS 端改用原生 VT/AVSampleBufferDisplayLayer 保稳定与低延迟。

## 组件

```
Android 主机 (dev.yg.lancast)
┌────────────────────────────────────────────────────┐
│ MainActivity  ── 权限、屏幕捕获授权、码率/fps、配对码、地址 │
├────────────────────────────────────────────────────┤
│ CaptureService (FGS, mediaProjection)               │
│  ├─ MediaProjection → VirtualDisplay → MediaCodec   │
│  │     H.264 Surface 编码 → Annex-B→AVCC → 队列      │
│  ├─ AudioPlaybackCapture → AudioRecord 48k stereo   │
│  │     PCM 20ms 块 + 时间戳 → 队列                    │
│  ├─ TcpServer (27183)：握手/HMAC/单客户端→新连接接管     │
│  ├─ StreamSession：CONFIG、VIDEO、AUDIO、STATUS       │
│  └─ InputAccessibilityService：手势/按键/文本           │
└────────────────────────────────────────────────────┘
                      │  TCP 27183（LAN 或 Tailscale）
                      ▼
iOS 客户端 (dev.yg.lancast, IPA)
┌────────────────────────────────────────────────────┐
│ LanCastClient：NWConnection + 握手 + 帧解析 + 控制发送   │
│ VideoView：AVSampleBufferDisplayLayer + host timebase │
│ AudioPlayer：AVAudioEngine + AVAudioPlayerNode 定时调度 │
│ ContentView：连接页（主机/端口/配对码）+ 串流页 + 控件栏    │
└────────────────────────────────────────────────────┘
```

## 关键设计决定

1. **单条 TCP 连接承载音视频与控制**：本地/Tailscale 网络丢包极低，单连接避免多端口防火墙问题，并天然保证音视频与解码顺序。TCP 队头阻塞由 16–24 Mbps 码率 + 120 ms 缓冲 + 关键帧恢复吸收；不做 FEC/重传协议。
2. **不引入 WebSocket/HTTP**：握手只需一行挑战文本，之后是 9 字节头的二进制帧。iOS 用 `NWConnection` raw TCP，Android 用 `ServerSocket`，两边实现简单、开销低。
3. **鉴权但不加密**：HMAC-SHA256 挑战-响应，不在网络上发送配对码；传输明文，跨公网走 Tailscale 的 WireGuard。README 明确提示。
4. **Android 端纯 framework Java，无第三方依赖**：直接 `aapt2 + javac + d8 + apksigner` 手工构建，容器里可以完成，产物可复现；也不用 Gradle 依赖下载。
5. **iOS 端零第三方依赖，原生 Swift**：`swiftc` 交叉编译（CI macOS runner）生成未签名真机 arm64 App，打包成 `.ipa`；用户用 Sideloadly/AltStore 自签或 TrollStore 安装。因为没有 Apple 开发者证书，不能产出可直接点开安装的已签名 IPA；这是证书/账号边界，不是代码问题。
6. **旋转处理**：服务端 500 ms 周期检查当前显示尺寸，发现变化时释放并重建 `MediaCodec` + `VirtualDisplay`，发送新 CONFIG（SPS/PPS/宽高）+ 关键帧；iOS 收到 CONFIG 后 flush 并重建解码器。时间戳锚点不重置。
7. **Android 14+ 合规**：`startForeground(mediaProjection)` 必须在 `getMediaProjection()` 之前调用；声明 `FOREGROUND_SERVICE_MEDIA_PROJECTION`；注册 `MediaProjection.Callback`。
8. **低延迟输入**：iOS 触摸层用 `UIView` 原生触摸事件，发送归一化坐标；Android `InputAccessibilityService` 用持续手势（`StrokeDescription` + `continueStroke`）实现拖动，短按在服务端判定为点击；导航键用 `performGlobalAction`；文本通过当前焦点可编辑节点 `ACTION_SET_TEXT` 写入（append 默认）。

## 已知边界（v1）

- iOS 端 IPA **未签名**：需要用户自备 Apple ID 自签（Sideloadly/AltStore）或使用 TrollStore；无证书不能直接 OTA 安装。
- 触控为单指；暂不支持双指缩放/多指手势、键盘原始按键注入。
- 文本输入为**整段设置/追加**，不是逐键注入；适合在 iOS 端输入后发送一段文字。Android 13+ 侧载 App 在部分系统上需在「应用信息 → 受限设置」允许无障碍权限。
- AudioPlaybackCapture 只捕获允许被捕获的媒体播放；部分 App 声明 `allowAudioPlaybackCapture=false` 时无声。Android 10 不支持该 API（minSdk 29 = Android 10，但系统音频捕获要求 Android 10+；实际推荐 Android 11+）。
- iOS 真机运行测试需要用户设备/证书；CI 目前验证编译、打包与 iOS 模拟器冷启动（另在 Android 模拟器冷启动 APK）。Android 真机运行还需要用户授予录屏、录音、通知、无障碍权限。
- 不提供音频回传（iOS→Android 麦克风）与剪贴板双向同步。

## 目录

```
lancast/
  docs/ARCHITECTURE.md, docs/PROTOCOL.md
  android/  Java 源码、AndroidManifest、res、build.sh、keystore
  ios/      Swift 源码、build.sh、Info.plist 模板
  .github/workflows/build.yml   （Ubuntu 构建 APK + macOS 构建 IPA）
  scripts/  本地协议模拟测试脚本
  README.md
```
