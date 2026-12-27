# LanCast 使用指南

## 1. 准备

| 角色 | 要求 |
| --- | --- |
| Android 主机 | Android 10（API 29）及以上；建议 Android 12+；已安装 `LanCast-android.apk` |
| iOS 客户端 | iOS 15.0 及以上；已安装自签后的 `LanCast` App（IPA 见下文） |
| 网络 | 同一局域网，或两台设备加入同一 Tailscale tailnet |

不需要：公网服务器、域名、WebRTC 信令、HTTPS 证书、描述文件、路由器端口映射。

## 2. Android 主机端

### 2.1 安装

```bash
adb install -r LanCast-android.apk
```

或在手机文件管理器里点开 APK 安装，允许“安装未知来源应用”。

### 2.2 首次授权

1. **通知权限**（Android 13+）：用于显示前台服务常驻通知和“停止串流”按钮。拒绝不影响串流启动，只是看不到常驻通知（建议允许）。
2. **录音权限**：仅用于 AudioPlaybackCapture 捕获系统播放的声音。拒绝后仍可串流画面，只是没有声音。
3. **无障碍服务**：系统设置 → 无障碍 → 已下载的应用 / 已安装的服务 → **LanCast 远程输入** → 打开。
   - 如果没有这个开关或开关灰色：设置 → 应用 → LanCast → 右上角三点 → **允许受限设置**，然后返回无障碍重新打开。
   - 无障碍权限让 LanCast 能注入触摸和按键，相当于把手机的控制权交给已配对客户端；不用时请关闭串流或撤销权限，并可在 App 内重置配对码。

### 2.3 开始串流

1. 打开 LanCast，确认地址区显示了可用地址：
   - `Wi-Fi`：局域网 IPv4（如 `192.168.1.50`）
   - `Tailscale`：`100.x.x.x`（需手机上 Tailscale 已连接）
   - 端口固定 `27183`
2. 选择 **帧率**（30 / 60 fps）和 **码率**（8 / 16 / 24 Mbps），决定是否勾选 **转发系统音频**。默认 60 fps / 16 Mbps / 音频开启。
3. 点 **开始串流**，在系统“录制或投射屏幕”弹窗中允许。投影弹窗的选项请选择“整个屏幕”，不要只选单个应用（否则只录该应用且部分系统 UI 不可见）。
4. 通知栏出现 LanCast 常驻通知说明前台服务在运行。App 界面显示当前分辨率、编码帧率、码率与丢帧。
5. 需要停止时点 App 内 **停止串流** 或通知栏停止按钮。停止后不会继续采集；重新开始需再次授权 MediaProjection（系统行为）。

配对码是 10 位 Base32，显示为 `XXXX-XXXX-XX`；iOS 端输入时可带或不带连字符，App 会自动转大写。**配对码区分大小写，LanCast 显示的是大写**。可在未串流状态下点“重置配对码”。

### 2.4 保持稳定运行

- 串流期间服务持有 `PARTIAL_WAKE_LOCK`（CPU 不休眠）和 `SCREEN_DIM_WAKE_LOCK`（防止系统因超时自动息屏，屏幕会保持变暗常亮，耗电明显）。它不会强行点亮已手动锁屏的手机，请不要手动锁屏；一旦锁屏/息屏，MediaProjection 可能只能录到黑屏，无障碍注入也无法在锁屏上操作。
- 在系统电池优化中把 LanCast 设为“不优化/允许后台活动”，避免息屏或切换应用后服务被限。
- 如果通过 Tailscale 连接，确保 Tailscale 在后台没有被省电策略杀掉；关闭“始终开启 VPN”可能导致地址变化。
- 默认是单活动客户端：第二台已配对设备连上后会**接管**第一台的连接；不会同时推给两台。

## 3. 网络选择

### 3.1 局域网直连

两台设备连同一个 Wi-Fi。Android 端显示 `192.168.x.x` / `10.x.x.x` / `172.16-31.x.x` 地址，iOS 端直接填写该地址。

排查：

- 路由器/AP 开启了客户端隔离（AP Isolation）时设备互访会被阻断，请在路由器关闭该选项，或改用 Tailscale。
- 访客 Wi-Fi 常禁止设备互访；改用主网络或 Tailscale。
- 部分手机在 Wi-Fi 信号弱时会自动切 5G，连接会断开；iOS 端会显示断线，重新连接即可。

### 3.2 Tailscale 直连（无服务器搭建）

1. 在 Android 与 iPhone 上安装 Tailscale（App Store / 官网 APK），登录同一个账号（同一 tailnet）。
2. Android 上打开 Tailscale 开关，确认已获得 `100.x.x.x` 地址；LanCast 页会自动显示 Tailscale 地址（**只列 IPv4**）。
3. iPhone 上也打开 Tailscale，然后在 LanCast 填 Android 的 `100.x.x.x`、端口 `27183`、配对码。
4. 如两端处在不同 NAT 后面，Tailscale 会自动尝试打洞或走其 DERP 中继，无需在路由器开放任何端口。

Tailscale 只是网络层（WireGuard 点对点/中继）；LanCast 本身不依赖 Tailscale 账号或 API，不发送任何数据到云端。

### 3.3 不要做什么

- 不要把 `27183` 直接映射到公网：协议本身不加密，只有 HMAC 握手用于验码；公网暴露会带来被扫描和中间人的风险。
- 不要把配对码发到公共群聊或截图里；知道配对码的人可以直接控制你的手机。

## 4. iOS IPA 签名与安装

Release 的 `LanCast-ios-unsigned.ipa` 是用 Xcode iPhoneOS SDK 编译、仅做 **ad-hoc** 签名的 App 包。iOS 不会接受没有 Apple 签名/描述文件的 IPA，所以需要用自己的 Apple ID 或开发者证书重签：

### 方案 A：Sideloadly（最简单，免费账号 7 天有效）

1. 在电脑安装 Sideloadly（Windows / macOS）。
2. 将 IPA 拖入 Sideloadly；输入 Apple ID（免费账号即可，不需要付费开发者账号）。
3. 选择目标 iPhone，按提示输入 Apple ID 密码/双重认证验证码。
4. 开始签名并安装；首次安装后到 iPhone「设置 → 通用 → VPN 与设备管理」信任对应开发者证书。
5. iOS 16 及以上首次使用免费账号自签，可能需要到「设置 → 隐私与安全性 → 开发者模式」打开开发者模式并按提示重启手机。
6. 如果 Sideloadly/AltStore 提示 Bundle ID（`dev.yg.lancast`）已被其他 Team 占用，把 Bundle ID 改成一个唯一的反向域名重签即可（App 内显示的连接功能不受影响）。
7. 免费账号签名 7 天后失效；重新用 Sideloadly 装一次即可。已付费的 Apple Developer 计划证书有效期更长。
8. 如要保留 App 数据，重新签名安装时保持相同 Bundle ID（`dev.yg.lancast`），通常可覆盖安装。

### 方案 B：AltStore / SideStore

- 电脑安装 AltServer，为手机安装 AltStore 并登录 Apple ID；把 IPA 交给 AltStore 安装。AltStore 可自动续签（手机与 AltServer 在同一网络时）。
- SideStore 可在无电脑的情况下续签（首次配置需要电脑）。

### 方案 C：TrollStore

仅支持部分 iOS 版本（具体版本以 TrollStore 官方列表为准）。把 IPA 通过 AirDrop/文件 App 传到手机后用 TrollStore 打开安装，可绕过签名与 7 天限制。

### 方案 D：自有开发者证书 + 命令行

1. 准备 `distribution.p12` 与对应 App ID 为 `dev.yg.lancast` 的 `embedded.mobileprovision`（或改成你自己的 Bundle ID 重签）。
2. 解包 IPA 得到 `Payload/LanCast.app`。
3. 用 `security cms -D -i embedded.mobileprovision > profile.plist`，`plutil -extract Entitlements xml1 -o entitlements.plist profile.plist`。
4. 重签：

   ```bash
   codesign --force --sign "Apple Distribution: 你的名字 (TEAMID)" \
     --entitlements entitlements.plist --timestamp LanCast.app
   codesign --force --sign "Apple Distribution: 你的名字 (TEAMID)" \
     --entitlements entitlements.plist Payload/LanCast.app/Frameworks/*.dylib 2>/dev/null || true
   ```

5. 将 `Payload/` 压缩成 zip 并把后缀改成 `.ipa`，用 Apple Configurator / Xcode 安装；或在 Mac 上用 Xcode 打开、选择自己的 Team 后直接 Run。

> **说明**：未提供签名后的 IPA，是因为 Apple 的签名必须使用你自己的证书/账号；CI 没有也不应保存陌生人的 Apple ID 凭据。若希望 CI 自动出可直接安装的 IPA，可在仓库 Secrets 里提供自己的证书与描述文件，并加一步重签；详见 `ios/README.md` 的编译命令。自己本机用 Sideloadly 重签后得到的 IPA 同样可以再次分发给自己其他设备。
>
> 若你只有免费 Apple ID，可以选择 Sideloadly 或 AltStore；如果你的设备支持 TrollStore，则可直接安装。

### 首次打开

- iPhone 会询问“允许 LanCast 查找并连接本地网络上的设备” → 允许。
- iOS 15+ 不需要 ATS/HTTPS 配置；LanCast 使用原始 TCP 连接。

## 5. 连接与操控

连接页输入：

- 主机：Android 的局域网或 Tailscale IPv4
- 端口：`27183`
- 配对码：Android 屏幕上的 10 位码（连字符可省略，大小写自动转大写）

点击连接后，状态从“正在连接”变为“已连接”；视频出现后显示分辨率/码率/fps。

### 触控

- **点按**：轻点即点击 Android；
- **滑动/拖动**：按住并移动，Android 上内容跟随手指；松手结束；
- **长按**：按住不移动超过系统长按时间；
- 仅单指触控；双指缩放/多指游戏不在 v1 支持范围内。
- 触控层只覆盖视频画面区域，按画面宽高比映射到 Android 全屏；Android 端有刘海/挖孔时可能包含黑边，属于正常现象。

### 底部工具栏

| 按钮 | 操作 |
| --- | --- |
| 返回 | Android 全局返回（Back） |
| 主页 | 回桌面（Home） |
| 最近 | 最近任务（Recents） |
| 通知 | 下拉通知栏 |
| 音量− / 音量+ | 调节 Android 媒体音量 |
| 键盘 | 展开文本输入框 |
| 断开 | 断开本轮连接（Android 端继续采集，除非停止串流） |

### 文本输入

1. 在 Android 画面上先点击一个输入框（让它获得焦点）。
2. 点 iOS 底部“键盘”，输入文字（支持中文输入法；输入法组合期间不会提前发送）。
3. 选择 **追加** 或 **替换**（默认追加），点发送；LanCast 把整段文本写入 Android 焦点输入框，并按标准 Accessibility 动作把光标放到末尾。
4. “删除”会删除 Android 焦点输入框的最后一个 Unicode 字符；“回车”触发该输入框的 IME 动作。
5. WebView、部分密码框、游戏自绘输入框可能拒绝 `ACTION_SET_TEXT`，此时 iOS 会收到 `notice` 提示。

### 旋转与分辨率变化

Android 旋转屏幕后约 500 ms 内，服务端复用同一个 MediaProjection 虚拟屏，只重建 H.264 编码器并把它热绑定到 `VirtualDisplay`；下发新 CONFIG 后立即强制 IDR。iOS 端重建格式描述/解码器、按新宽高更新画面比例（等比适配），触摸层随视频矩形实时重排，坐标按新矩形归一化；音频通道独立，期间不断音。重建瞬间可能有几十毫秒黑帧/卡顿，iOS 也会自动请求关键帧恢复。

## 6. 排障与已知限制

| 现象 | 排查 |
| --- | --- |
| iOS 连不上，一直转圈/超时 | 确认 Android 串流已开始；同一 Wi-Fi 且未开 AP 隔离；Tailscale 两端均在线；地址填的是 Android 当前显示的地址；端口 27183 未被其他应用占用；配对码大小写正确（LanCast 生成大写）。 |
| iOS 提示“认证错误/ERR AUTH” | 配对码不匹配（注意去连字符后为 10 位大写 Base32）；在 Android 未串流时重置配对码再同步。 |
| 有画面没声音 | Android 未授予录音权限；未勾选“转发系统音频”；正在播放的 App 禁止被捕获（AudioPlaybackCapture 限制，如 DRM/受保护音频、通话）；静音/媒体音量为 0。 |
| 声音和画面不同步 / 延迟大 / 电音 | 确认 Android 与 iOS 都是 **1.1** 版（音频走独立 TCP 通道，`AUTH … a2`）；1.0 版音视频共用一条队列，高码率下音频会被视频背压拖出秒级延迟。新版本若仍异常，先切 8 Mbps 或 30 fps 再试；断开重连会重置 90 ms 时钟锚点和音频调度。音频设备切换（耳机/扬声器）后 iOS AVAudioEngine 会重新配置，稍等几秒。 |
| 旋转后断流 | 1.1 版已改为共享 VirtualDisplay 热切换 Surface；确认两端都升级。仍异常时查看 Android 端 notice 提示，重新开始串流可恢复。 |
| 画面卡顿/糊 | 降低码率到 8 Mbps 或帧率到 30 fps（需停止再开始串流）；检查 Wi-Fi 干扰/Tailscale 中继延迟；iOS 端上方会显示 Mbps/fps，若持续丢帧，根因通常是链路。 |
| 黑屏但已连接 | 等待关键帧（iOS 会自动请求）；Android 是否处于锁屏/息屏；某些相机/DRM 画面在 MediaProjection 中被系统置黑；重新开始串流。 |
| 触控/按键无反应 | Android 无障碍服务未开或被杀；开启后重新连接；Android 13+ 检查“允许受限设置”；部分安全键盘/系统界面禁止注入。 |
| 文字没进去 | Android 当前没有可编辑焦点；输入框属于 WebView/自绘控件；尝试先点输入框，或改用系统自带输入框。 |
| 点“开始串流”没弹出投影授权 | 先检查是否已在系统弹窗中授予“录制或投射屏幕”；确认无省电策略阻止前台服务和 MediaProjection；Android 13+ 侧载应用若找不到无障碍开关，先“允许受限设置”；重启 App 重试。通知权限被拒绝不会导致服务无法启动，但会看不到常驻通知。 |
| 更新 APK 后装不上 | CI 每次使用仓库里的自签调试密钥，同一仓库产物签名一致；如果手动删除了 `android/keystore/lancast.jks`，新构建签名会变化，需要先卸载旧版（会清数据）。 |

### 性能定位

- **Android 侧**：查看 App 状态行中的帧率/码率/丢帧；丢帧计数增长表示客户端链路或解码跟不上。降低码率/帧率，或用 5 GHz Wi-Fi / 有线的电脑热点。
- **iOS 侧**：串流页顶部显示连接状态、输入分辨率、实测 Mbps、fps；接收端在 `StreamStats` 里统计每秒收到帧数与字节数。
- **网络**：局域网下 iperf3/路由器看丢包；Tailscale 下用 `tailscale ping 100.x.x.x` 看是否直连（direct）还是 DERP 中继，DERP 会增加延迟和抖动。

### 安全模型

- 发起连接的一方先收到随机 nonce，再用配对码做 HMAC-SHA256 证明知道配对码；配对码不在网络上明文传输。
- 传输内容（H.264 视频、PCM 音频、控制 JSON）**没有加密**。局域网内同网段可嗅探者、Tailscale 以外的路径均有窃听风险。
- 推荐：只用可信 Wi-Fi；跨网络时用 Tailscale（WireGuard）；不使用时停止串流；定期在 Android 端重置配对码。
- 没有远程唤醒/自动重连；iOS 切后台会停止网络和解码，回到前台需重新点击连接。

### 真机验证建议清单

CI 会在每次推送时运行 Android 纯 JVM 测试、Python 协议冒烟、APK/IPA 构建、Android 模拟器冷启动冒烟和 iOS 模拟器冷启动冒烟（含首屏非黑屏截图检查，使用 UIScene 生命周期）；全部通过后才发布 Release。以下项目仍需要在实体设备上确认：

1. Android 录屏授权后出现画面，锁屏/息屏后状态符合预期；
2. 60 fps / 16 Mbps 在 5 GHz Wi-Fi 下的延迟与音画同步；
3. 系统音频（音乐/视频 App）与画面同步，静音/切歌时无爆音；
4. 单指点击、长按、拖动、停止后 touch-up 不粘住；
5. 文本追加/替换/删除/回车在常见 App（设置搜索框、浏览器地址栏、聊天输入框）；
6. 连续横竖屏旋转（含游戏强制横屏）后不断流，iOS 画面自动适配新宽高，触摸位置仍准确；
7. Tailscale 异网直连与 DERP 中继下的码率/延迟；
8. 断开重连、切换 Wi-Fi、第二台 iOS 设备接管；音频独立通道断线自动重连；
9. 连续播放 10 分钟以上，音频无累积漂移、无周期性丢块或“电音”。

## 7. 开发与调试

- 协议：`docs/PROTOCOL.md`；架构：`docs/ARCHITECTURE.md`
- 纯 JVM Android 协议单测：`cd android && bash test/run.sh`
- Python 冒烟：`python3 scripts/smoke_test.py`
- CI：`.github/workflows/build.yml`；手动触发在 Actions → LanCast Build → Run workflow。
- 串流日志：Android 端 `adb logcat -s LanCast:V LanCastCapture:V`（标签以源码为准）；iOS 端的错误信息显示在连接页/串流页 notice 中。
