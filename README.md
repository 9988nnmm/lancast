# LanCast — 用 iPhone 直接看、直接控你的 Android 手机

LanCast 是一套**完全点对点、无需自建服务器**的本地串流工具：

- **Android 主机端 APK**：采集屏幕（H.264 硬编码）和系统播放声音（AudioPlaybackCapture，48 kHz 立体声 PCM），开启一个 TCP 端口等客户端来连。
- **iOS 客户端 IPA**：原生 Swift App（UIKit + SwiftUI + VideoToolbox + AVAudioEngine），**不是网页**；用硬件解码 H.264、按同一宿主时钟播放 PCM，并把单指触摸、导航键、音量、文本输入发回 Android。
- 两端直连：**同一个 Wi-Fi 局域网**，或者双方都加入**同一个 Tailscale tailnet**（用 `100.x.x.x` 地址）。不需要公网服务器、中继、Frp、WebRTC 信令或安装证书。
- 画质：默认 **H.264 CBR、60 fps、16 Mbps**，可在 Android 端切 30/60 fps 与 8/16/24 Mbps。音频走**独立 TCP 通道**（同一端口 `27183` 的第二条连接，`AUTH ... a2` 协商），视频/控制走主连接：音频不会被视频积压和 TCP 头阻塞拖慢；发送端音频队列随时丢弃最旧块，iOS 端使用 90 ms 自适应播放时钟与迟到重基准。
- 旋转与画幅：Android 端**始终复用同一个 MediaProjection 虚拟屏**（`VirtualDisplay.setSurface` 热切换编码器输入），分辨率变化时只重建编码器并在新 CONFIG 后立刻强制 IDR，避免重建虚拟屏引起断流；iOS 画面按最新 CONFIG 分辨率**等比自适应**，旋转后自动重新计算触摸坐标，不断音频通道。

> 当前仓库的 Release 提供：`LanCast-android.apk`（可直接安装）与 `LanCast-ios-unsigned.ipa`（ad-hoc 签名的 IPA，真机安装需用你自己的 Apple ID 重签，见下文）。

## 下载

- 最新构建：<https://github.com/9988nnmm/lancast/releases/tag/lancast-latest>
- Actions 构建记录：<https://github.com/9988nnmm/lancast/actions>
- 源码：<https://github.com/9988nnmm/lancast>

## 架构（一眼看懂）

```
┌────────────────────── Android 手机（主机） ──────────────────────┐
│ MediaProjection → VirtualDisplay → MediaCodec H.264 (Surface)     │
│                                                         │ AVCC 帧  │
│ AudioPlaybackCapture → AudioRecord (48k stereo PCM16)  ─┼─────────┤
│ AccessibilityService ← CONTROL JSON ← StreamServer :27183         │
│   ├─ 主连接：CONFIG / VIDEO / STATUS / CONTROL                   │
│   └─ 音频连接：AUDIO（AUTH … a2 协商后独立 TCP）                 │
└──────────────────────────────────────────────────────────┬────────┘
                                          主 TCP + 音频 TCP（局域网 / Tailscale）
┌──────────────────────────────────────────────────────────┴────────┐
│ iOS App（Swift，无第三方依赖）                                    │
│ 主/音频两条 NWConnection → 握手/HMAC → 帧解析                     │
│   VIDEO → AVSampleBufferDisplayLayer（VideoToolbox 硬解）         │
│   AUDIO → AudioChannel → AVAudioEngine（自适应时钟 + 90ms 缓冲）   │
│ 触摸层 UIView / 按键 / 文本 → CONTROL JSON → Android              │
└───────────────────────────────────────────────────────────────────┘
```

- 协议：见 [docs/PROTOCOL.md](docs/PROTOCOL.md)（握手、帧格式、CONTROL 指令、边界和错误处理）。
- 设计取舍：见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。
- 详细安装/使用/排障：见 [docs/USAGE.md](docs/USAGE.md)。

## 快速开始

### 1. 安装 Android 主机端

下载 `LanCast-android.apk` 传到 Android 手机安装（需允许“安装未知来源应用”）。要求 **Android 10+（API 29+）**。

首次使用依次完成：

1. 授予 **通知**（Android 13+）与 **录音** 权限（录音权限仅用于捕获系统播放的声音，不会上传）。
2. 打开 **无障碍服务**：系统设置 → 无障碍 → 已安装的服务 → **LanCast 远程输入** → 开启。
   - Android 13+ 侧载应用开关可能是灰色：系统设置 → 应用 → LanCast → 右上角菜单 → **允许受限设置**，再回来开启。
   - 不开无障碍也能看画面，但触摸/按键/输入不可用。
3. 在 App 里选择帧率/码率（默认 60 fps / 16 Mbps），点 **开始串流**，在系统弹窗允许“录制或投射屏幕”。
4. 记下屏幕上显示的 **地址**（Wi-Fi IP 或 Tailscale `100.x`）与 **配对码**（`XXXX-XXXX-XX`）。

串流期间前台服务持有 CPU 唤醒锁和防自动息屏的屏幕唤醒锁（屏幕保持变暗常亮，耗电明显；不会主动点亮手动锁屏的手机）；在通知栏点 **停止串流** 或 App 内点 **停止串流** 即可结束。

### 2. 选择网络

- **局域网**：两台设备连接同一个 Wi-Fi，Android 端使用 `192.168.x.x` 地址；部分路由器开启“AP 隔离”会阻断互访，需关闭。
- **Tailscale**：两台设备安装 Tailscale 并登录同一 tailnet；Android 端显示 `100.x.x.x` 地址，iOS 端填这个地址。
  - Tailscale 两端若处在不同网络，会自动走加密隧道，不需要公网端口映射；此时无需任何服务器搭建。
  - 建议在 Android 上把 LanCast 加入电池优化白名单，在 iOS 上保持 App 在前台（iOS 会暂停后台网络与解码）。

### 3. 安装 iOS 客户端

Release 里的 `LanCast-ios-unsigned.ipa` 是 **ad-hoc 签名** 的构建产物：它包含完整原生 App，但没有你的 Apple 开发者签名，**不能直接通过 iOS 安装**。选择一种方式重签后安装：

- **Sideloadly**（Windows/macOS）：把 IPA 拖进去 → 登录自己的 Apple ID → 选择设备 → Start。免费 Apple ID 签出的 App 每 7 天需重新签名安装。
- **AltStore / SideStore**：把 IPA 交给 AltStore 安装，可自动续签（需电脑端 AltServer 或 SideStore 配置）。
- **TrollStore**（仅支持的系统版本）：可直接导入安装。
- **自己的 Apple 开发者证书**：用 Xcode / `codesign` 重签后通过 Apple Configurator / `ios-deploy` 安装。

> 需要 iOS **15.0+**，arm64（所有支持 iOS 15 的 iPhone 均为 arm64）。不提供网页版，也不需要装描述文件或自签 HTTPS 证书。

自签工具的界面与细节会随版本变化，命令示例和更完整的说明见 [docs/USAGE.md](docs/USAGE.md#ios-ipa-签名与安装)。

### 4. 连接

1. iOS 打开 LanCast，填写主机地址（如 `192.168.1.50` 或 `100.64.0.7`）、端口 `27183`、配对码；
2. 点 **连接**，首次会弹出“本地网络”权限提示，需允许；
3. 连接成功后进入串流页：
   - 视频区：单指**点击/滑动/按住拖动**直接操控 Android；坐标按画面等比映射；
   - 底部工具栏：**返回 / 主页 / 最近任务 / 通知栏 / 音量− / 音量+ / 键盘 / 断开**；
   - **键盘**：弹出文字输入面板，输入中文后点发送，会写入 Android 当前获得焦点的输入框（默认追加，可切换为替换）；“删除”删一个字符，“回车”触发 IME 动作。
4. 如果连接后黑屏：确认 Android 端串流已开始、解锁了锁屏；等待关键帧（iOS 会自动请求关键帧）。断流/重连时 iOS 会清空解码器并重新请求关键帧。

## 功能与限制

**已实现**

- 无服务器直连 TCP；LAN 与 Tailscale 均可用；不依赖云、无流量中转。
- H.264 Surface 硬编码 + VideoToolbox 硬解，默认 60 fps / 16 Mbps，可选 8/16/24 Mbps；CBR 优先并自动回退到设备支持的配置。
- 系统音频捕获（48 kHz 立体声 PCM，Android 端按采样计数生成稳定 PTS）。音频走独立 TCP 连接，不与视频共用发送队列；iOS 用 90 ms 自适应宿主时钟播放缓冲，连续迟到时整体重基准，避免音频越拖越远或被持续丢弃。
- 旋转/分辨率变化时只重建编码器并热切换 `VirtualDisplay` 的 Surface（不重建虚拟屏）；新 CONFIG 之后立即强制 IDR，iOS 重建解码器并按新宽高比自适应画幅，触摸坐标同步按视频矩形归一化。
- 单指触控（点击、长按、滑动、实时拖动），导航键、通知栏、媒体音量、文本写入/删除/回车。
- 单活动客户端：新的鉴权成功连接会接管旧连接；配对码持久化并按需重置；握手表单超时与常量时间比较。
- Android 端码率/帧率/音频开关在开始串流前可调；通知与 UI 显示连接状态、分辨率、Mbps、fps、丢帧。

**明确不做 / 后续可加**

- 当前是 **单指**触控；双指缩放/多指游戏手势不在 v1 范围内。
- 文本输入是“整段写入焦点输入框”，不是逐键硬件键盘；WebView/部分自定义输入框可能不接受 `ACTION_SET_TEXT`。
- 系统音频只捕获**允许被捕获的 App**（AudioPlaybackCapture 的系统限制）；部分 App（如受保护音频、通话）不会被采集。
- 传输未加密，仅适合可信局域网或已加密的 Tailscale 网络；配对码只证明客户端知道口令，不提供端到端加密。跨公网请走 Tailscale，不要把 27183 端口直接暴露到互联网。
- iOS 免费账号自签 7 天过期；后台运行、锁屏连续播放、Picture-in-Picture 不在 v1 范围。
- 未做 iOS 端的 mDNS 自动发现/二维码扫码；手动输入地址与配对码即可。
- Android 侧只列出 IPv4 地址（Tailscale/局域网地址）。
- 本仓库的 CI 会运行协议单测/冒烟、编译 APK/IPA，并在 Android 模拟器和 iOS 模拟器里各做一次冷启动检查；真机音视频同步、触摸注入效果仍需要在目标手机上实测，见 [docs/USAGE.md](docs/USAGE.md#排障与已知限制)。

## 本地构建与测试

环境：Linux 上构建 Android 需要 JDK 17+ 与 Android SDK（platform 34、build-tools）；macOS 上构建 iOS 需要 Xcode（含 iPhoneOS SDK）。

```bash
# Android APK（无需 Gradle；脚本会自动定位 SDK）
bash android/build.sh
# Android 纯 JVM 协议单测
bash android/test/run.sh
# Python 协议冒烟（握手/HMAC/帧/分片/边界；无需设备）
python3 scripts/smoke_test.py
# iOS unsigned IPA（仅 macOS + Xcode）
bash ios/build.sh
```

GitHub Actions（`.github/workflows/build.yml`）会在 `main` 分支推送或手动触发时：

1. Ubuntu 上跑 Android 纯 JVM 协议测试 + Python 协议冒烟，再用 SDK 34 + build-tools 生成并签名 `LanCast-android.apk`；
2. macOS（`macos-15-intel`，避开 arm64 队列）上用 `swiftc` 编译 Swift 源码、ad-hoc 签名并打包 `LanCast-ios-unsigned.ipa`，随后在 iOS 模拟器里冷启动 App，轮询截图直到出现非黑屏首屏（`scripts/check_screenshot.py`）并上传；
3. 在 Android 模拟器里冷启动 APK，检查首屏截图不是黑屏，并上传截图与 logcat；
4. 以上三个任务都成功后，才更新 `lancast-latest` Release 的上述两个文件。

## 目录结构

```
lancast/
  android/                 Android 主机端（纯 Java framework，无 Gradle/无第三方库）
    src/dev/yg/lancast/    采集、编码、音频、TCP 服务、无障碍输入
    test/                  纯 JVM 协议测试
    build.sh               本地/CI 构建脚本
  ios/                     iOS 客户端（原生 Swift，无第三方依赖）
    Sources/               AppDelegate/SceneDelegate、ContentView、网络/解码/音频/触摸
    build.sh               swiftc 直接编译 + ad-hoc 签名 + IPA 打包
  scripts/smoke_test.py    协议冒烟测试（Python 标准库）
  docs/                    协议、架构、使用与排障
  .github/workflows/       CI
```

## 参考的开源项目

本项目为独立实现，协议与小技巧参考了开源社区公开资料（不是直接依赖，也没有复制第三方代码）：

- [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy)：Android 屏幕/音频采集、H.264 直传、低延迟思路；
- [yume-chan/ya-webadb (Tango)](https://github.com/yume-chan/ya-webadb)：WebCodecs 播放 H.264 与输入映射思路；
- [devicefarmer/stf](https://github.com/DeviceFarmer/stf) 等远程控制工具：输入注入与设备代理设计；
- Android AOSP `AccessibilityService.dispatchGesture` / `StrokeDescription`、`AudioPlaybackCapture`、`MediaCodec`、`MediaProjection` 官方文档；iOS `VideoToolbox`、`AVSampleBufferDisplayLayer`、`AVAudioEngine` 官方文档。

## 安全与隐私

- 音视频只在两台设备之间直接传输；没有中继、没有账号、没有云存储。
- 配对码相当于连接口令，先到先得；在公共 Wi-Fi 上请改用 Tailscale，并在不使用时停止串流或重置配对码。
- 传输层不加密（LAN 内明文 TCP）。Tailscale 会为 tailnet 内流量提供 WireGuard 加密。
- 通知文本不会回显到 iOS 端；系统音频捕获只针对媒体/游戏/未知用途的播放。

## License

MIT License（见 [LICENSE](LICENSE)）。协议与代码由本项目独立实现。
