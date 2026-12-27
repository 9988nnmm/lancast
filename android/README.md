# LanCast Android 主机端

纯 Android framework Java（无 Gradle、无 AndroidX、无第三方库）实现的 LanCast 主机端。
手机作为主机，把屏幕（H.264）通过主 TCP 连接、系统播放音频（PCM）通过独立 TCP 音频连接推给 iOS 客户端，
并接收客户端的触控 / 按键 / 文本指令。

协议见 [`../docs/PROTOCOL.md`](../docs/PROTOCOL.md)，架构见 [`../docs/ARCHITECTURE.md`](../docs/ARCHITECTURE.md)。
包名 `dev.yg.lancast`，minSdk 29（Android 10），targetSdk 34。

## 产物与构建

```bash
cd /sdcard/dsh/lancast/android
bash build.sh          # 注意：/sdcard（FUSE）不保留可执行位，请用 bash 调用；Linux 上也可 chmod +x build.sh 后 ./build.sh
bash test/run.sh       # JVM 协议单测（不需要 Android SDK）
```

- 产物：`android/build/LanCast-android.apk`
- 构建流程：`aapt2 compile` → `aapt2 link`（生成 `R.java` + base APK）→ `javac -source 11 -target 11`
  → `d8 --min-api 29` → 把 `classes.dex` 写入 APK → `zipalign -f -p 4` → `apksigner sign` → 校验。
- **不依赖 Gradle、不访问网络**。工具自动定位（见 `build.sh` 顶部）：
  - `android.jar`：`/sdcard/dsh/apkwork/sdk/p/android-34/android.jar` → `$ANDROID_HOME/platforms/android-34` → `$ANDROID_HOME/platforms` 最高版本。
  - build-tools：`$ANDROID_HOME/build-tools` 最高版本 → `/usr/lib/android-sdk/build-tools/debian` → `PATH`。
  - `d8`：build-tools 的 `d8` → `/sdcard/dsh/apkwork/sdk/r8.jar`（`com.android.tools.r8.D8`）→ `PATH` → build-tools `lib/d8.jar`。
- 容器内实测环境：OpenJDK 21、`/usr/lib/android-sdk/build-tools/debian` 的 `aapt2/zipalign/apksigner`（2.19 / 0.9）、
  `/sdcard/dsh/apkwork/sdk/r8.jar`、Python 3.12（仅用标准库 `zipfile` 写入 `classes.dex`）。
- GitHub ubuntu runner（Java 17 + SDK 34 + build-tools）同样可用：`ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 指向 SDK 即可。

### 签名密钥（仅调试用）

`keystore/lancast.jks` 不存在时由 `build.sh` 自动生成：PKCS12、RSA 2048、alias `lancast`、
`storepass=keypass=lancast123`、`dname=CN=LanCast`、有效期 10000 天。
**这是本地自签调试密钥，仅用于侧载测试，不能用于生产分发。** 仓库现已把该调试密钥一并提交，以便 CI 每次
使用同一证书签名、APK 可以覆盖升级；如果删除它，下一次构建会生成新密钥，覆盖安装前需先卸载旧包。
该口令是公开的调试口令，任何能拿到仓库的人都可重签此包，因此不要把它当作安全签名，也不要用于任何敏感分发。

容器里 Debian 自带的 `apksigner 0.9` 在本工程参数下只产出 v3 签名块（验证输出 v2=false）；
`minSdk 29` 的 Android 10+ 设备可直接安装（Android 9 起支持 v3）。GitHub Actions 使用官方 build-tools 的
`apksigner`，可能同时带 v2/v3 签名块；两者对 minSdk 29 都可安装。
如遇只认 v2 的安装器，可改用官方 build-tools 的 apksigner 重新签名并确认 verify 输出：

```bash
apksigner sign --ks keystore/lancast.jks --ks-key-alias lancast \
  --ks-pass pass:lancast123 --key-pass pass:lancast123 \
  --v2-signing-enabled true --v3-signing-enabled true \
  --out build/LanCast-android.apk build/aligned.apk
```

### 构建末尾的校验

`build.sh` 会自动执行并打印：

```bash
apksigner verify --verbose --print-certs build/LanCast-android.apk
aapt2 dump badging build/LanCast-android.apk
aapt2 dump xmltree build/LanCast-android.apk --file AndroidManifest.xml
# 检查 classes.dex 与 resources.arsc 的存储方式
```

期望结果：`package: name='dev.yg.lancast'`、`sdkVersion:'29'`、`targetSdkVersion:'34'`、
6 个 uses-permission（INTERNET / RECORD_AUDIO / FOREGROUND_SERVICE / FOREGROUND_SERVICE_MEDIA_PROJECTION /
POST_NOTIFICATIONS / WAKE_LOCK）、`launchable-activity: dev.yg.lancast.MainActivity`、
`CaptureService`（exported=false，foregroundServiceType=mediaProjection）、
`InputAccessibilityService`（exported=true，BIND_ACCESSIBILITY_SERVICE）、APK 内含 `classes.dex`。

## 安装与首次使用

```bash
adb install -r android/build/LanCast-android.apk
```

1. 打开 App，允许「录音」与「通知」（Android 13+）权限。
2. 打开「无障碍设置」→ 找到「LanCast 远程输入」→ 开启。
   Android 13+ 侧载应用若开关是灰色的：系统设置 → 应用 → LanCast → 右上角菜单 → **允许受限设置**，再回来开启。
3. 记下界面上的配对码（10 位 Base32，显示为 `XXXX-XXXX-XX`）与地址（局域网 IP / Tailscale 100.x，端口 27183）。
4. 点「开始串流」→ 在系统弹窗中允许「录制或投射屏幕」。通知栏出现常驻通知即表示前台服务在运行。
5. 客户端（iOS）填写地址、端口 27183、配对码（去掉连字符）连接。

## 源码结构

| 文件 | 作用 |
| --- | --- |
| `src/dev/yg/lancast/MainActivity.java` | 程序化 UI：地址、配对码、画质、串流控制、无障碍入口；权限与 MediaProjection 授权；500 ms 轮询静态快照 |
| `src/dev/yg/lancast/CaptureService.java` | `foregroundServiceType=mediaProjection` 前台服务：MediaProjection → 共享 VirtualDisplay → 可热切换的 MediaCodec(H.264) → AVCC 帧；旋转时只重建编码器；CONFIG 生成；音频/服务编排 |
| `src/dev/yg/lancast/StreamServer.java` | `0.0.0.0:27183` TCP 服务：挑战-响应握手（HMAC-SHA256）、单活动客户端接管、每会话读写线程、有界队列与丢帧策略 |
| `src/dev/yg/lancast/AudioCapture.java` | AudioPlaybackCapture + AudioRecord（48 kHz 立体声 PCM16，960 帧/20 ms），首块用 `nanoTime()` 定锚、之后按采样计数递推稳定 PTS（不再逐块取 getTimestamp） |
| `src/dev/yg/lancast/InputAccessibilityService.java` | 单指持续手势（stroke continuation）、导航键、音量、回车、删除、文本 append/set |
| `src/dev/yg/lancast/ProtocolFrames.java` | 纯 Java 协议打包/解析：Annex-B 扫描、AVCC 转换、SPS/PPS 提取、帧构造（JVM 可测） |
| `src/dev/yg/lancast/AuthCrypto.java` | 纯 Java：nonce、HMAC-SHA256、常量时间比较 |
| `src/dev/yg/lancast/LanCastPrefs.java` | SharedPreferences：配对码、fps、码率、音频开关 |
| `src/dev/yg/lancast/DisplayUtil.java` | 真实显示尺寸（跟随旋转），采集与输入共用 |
| `res/xml/accessibility_service_config.xml` | `canPerformGestures=true`、`canRetrieveWindowContent=true` |
| `test/ProtocolTest.java`, `test/ServerTest.java`, `test/run.sh` | 纯 JVM 协议单测（帧格式 / AVCC / SPS-PPS / HMAC / 握手 / 队列丢帧 / 单活动客户端接管） |

## 关键实现说明

### 1. 前台服务与 Android 14 顺序

`onStartCommand(ACTION_START)` 同步执行 `startForeground(id, notification, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`，
之后才在管理线程里 `getMediaProjection(resultCode, data)` 并 `registerCallback(...)`。清单声明
`FOREGROUND_SERVICE` 与 `FOREGROUND_SERVICE_MEDIA_PROJECTION`。停止/系统收回投影时回调 `onStop` → 清理并 `stopSelf()`。
串流期间持有 `PARTIAL_WAKE_LOCK`（CPU 不休眠）和 `SCREEN_DIM_WAKE_LOCK`（防止系统超时自动息屏，屏幕保持变暗常亮；不会主动点亮手动锁屏），停止时释放。

### 2. 编码管线

- `MediaCodec.createByCodecName(...)` 选第一个声明 `COLOR_FormatSurface` 的 AVC 编码器（找不到则回退默认编码器）。
- 首次配置尝试：`Baseline profile + AVCLevel51 + CBR + KEY_I_FRAME_INTERVAL=2 + KEY_REPEAT_PREVIOUS_FRAME_AFTER=100ms +
  KEY_PRIORITY=0(rt)`；失败后重试**不带 profile**；再失败用最小配置（仅颜色格式/码率/帧率/关键帧间隔）。
- 分辨率对齐到 8 的倍数（编码器兼容），VirtualDisplay 用 `AUTO_MIRROR|PUBLIC` 把显示内容缩放到该尺寸；
  CONFIG 报告的是对齐后的编码尺寸，输入坐标按归一化映射回真实显示尺寸。
- 输出线程循环 `dequeueOutputBuffer(10 ms)`：
  - `INFO_OUTPUT_FORMAT_CHANGED` → 从 `csd-0/csd-1` 提取 SPS(7)/PPS(8)；
  - `BUFFER_FLAG_CODEC_CONFIG` → 只提取 SPS/PPS，不作为视频帧发送；
  - 其它缓冲 → Annex-B NAL 扫描（兼容 3/4 字节起始码、剥离尾随 0）→ 4 字节长度前缀 AVCC，同时从关键帧里
    捕获 SPS/PPS（去重）；任何配置变化先让服务下发新 CONFIG（服务端会先清空队列里旧分辨率的视频帧），再发帧；
  - 在 CONFIG 就绪前到达的帧一律丢弃，保证“首帧前必有 CONFIG”。
- **时间戳**：每个编码器世代在第一帧输出时判定一次——若 `BufferInfo.presentationTimeUs` 与
  `System.nanoTime()/1000` 相差 ≤5 s，认为编码器 PTS 已在同一时钟域（offset=0）；否则以当前 `nanoTime` 为锚点
  （offset = now − pts），把它拉回 `System.nanoTime()` 时钟域。服务级 `AtomicLong lastVideoPtsUs` 保证跨旋转重建单调递增。
  音频 PTS 改用稳定采样时钟（见下节）。
- **旋转/尺寸变化**：`HandlerThread` 每 500 ms 用 `Display.getRealSize` 检查一次；尺寸连续 250 ms 不变后，
  新建编码器（prepare 成功）→ `VirtualDisplay.resize`（若宽高比变了）→ `VirtualDisplay.setSurface(新 Surface)`
  → 启动新输出线程 → 释放旧编码器（仅 `setSurface(null)` 解绑，**不释放共享 VirtualDisplay**）。
  新 CONFIG 发布后立即 `requestSyncFrame()`。MediaProjection 和 VirtualDisplay 在整个串流期间只创建一次，
  避免重建虚拟屏导致投放会话失效/断流。时间戳不重置；会话 id 不变。

### 3. 音频

- 需要 `RECORD_AUDIO` 运行时权限；`AudioPlaybackCaptureConfiguration` 放行 `USAGE_MEDIA/GAME/UNKNOWN`。
- `AudioRecord`：48 kHz、立体声、PCM16、内部缓冲 ≥ max(4×20 ms, 2×minBufferSize)，独立线程 `READ_BLOCKING`
  每次 3840 字节（20 ms），线程优先级 `URGENT_AUDIO`。
- PTS：不再逐块依赖 `AudioRecord.getTimestamp`（其 framePosition 可能落后/跳动，导致音频 PTS 前跳、iOS 批量丢块或越排越晚）。
  第一块读完后以 `System.nanoTime()/1000 − 块采样数×1e6/48000` 定一次基准，之后严格按已读采样帧数递推
  `baseUs + framesRead*1e6/48000`；完全单调、块间严格 20 ms，不受线程调度和 getTimestamp 行为影响。
- 发送路径只做“构造帧 + 入有界队列”，网络写在自己的线程；音频队列满时丢最旧的音频块。
- 未授权 / 初始化失败 / 运行中失败：`audio=false` 继续视频；CONFIG 中 `audio` 反映实际状态；
  运行中失败还会发 `STATUS {"t":"audio","enabled":false}`；UI 状态行显示原因。

### 4. TCP 服务与队列

- 握手：`LANCAST/1 <32 hex nonce>\n` → 读一行（≤128 字节，`soTimeout=10 s`）→ `AUTH <hex> [a2]` →
  `HMAC-SHA256(key=UTF-8(配对码), msg=UTF-8(nonce))` → `MessageDigest.isEqual` 比较（容忍大写十六进制）→
  `OK\n` 或 `ERR AUTH\n` 并关闭。握手线程失败不会触碰当前活动连接。
- **独立音频通道**：主连接带 `a2` 能力位后，客户端再连一条 TCP，同一握手改为 `AUDIO <hex>\n`；
  校验通过且当前主会话支持 `a2` 时回 `OK\n` 并绑定为当前会话的 AudioLink，之后只在该连接上写 TYPE_AUDIO 帧。
  AudioLink 有独立 24 块（约 480 ms）环形队列、64 KB 发送缓冲和 `LanCast-audio-tx` 线程（优先级 `URGENT_AUDIO`），
  主会话关闭/替换时自动关闭；断线后客户端可重连替换旧 AudioLink。未声明 `a2` 的旧客户端仍在主连接上收音频（兼容）。
- 单活动客户端：鉴权成功的新会话先入队 CONFIG 并启动自己的读写线程，然后原子替换 `active` 并关闭旧 Socket。
- 新连接建立后：立即下发按当前编码/音频状态实时生成的 CONFIG（不是写死缓存副本，避免音频状态过期），
  并由服务请求编码器立即出 IDR；新 CONFIG（旋转）同样先清空旧视频队列再入队 CONFIG，随后由编码器出 IDR。
- 帧写入：`TCP_NODELAY`；每会话一个写线程（`DataOutputStream(BufferedOutputStream 64 KB)`，每帧 flush）；
  读线程解析 CONTROL（长度上限 16 MiB，JSON 解析失败或长度非法则关闭该连接），其它类型丢弃。
- 队列（与会话一一对应，有界）：
  - 视频：最多 120 帧且 ≤8 MiB；满时**丢新非关键帧**；新关键帧到达时优先淘汰最旧的非关键帧（不够再淘汰最旧关键帧），
    尽量保留最新关键帧。视频队列计数/字节数在出队时扣减。
  - 音频（旧客户端主连接路径）：最多 100 块（约 2 s），满时丢最旧；`a2` 模式下改走独立 AudioLink，满时也丢最旧。
  - STATUS：最多 64 条，丢最旧；CONFIG 永不丢弃且与视频队列变更在同一把队列锁内完成，保证顺序。
- 写线程每轮优先取音频（仅旧客户端主连接路径）、再取 CONFIG/STATUS、最后取视频；`a2` 模式下音频完全走独立连接，
  视频的 TCP 背压不会再挡住音频。
- 丢帧计数在 `StreamServer.Stats` 中累加（`videoDropped` / `audioDropped` / `statusDropped`），UI 状态行显示前两项。
- 写失败/EOF/坏帧：关闭会话、清空队列，若它是活动会话则清空 `active` 等待重连；编码器与音频继续运行。

### 5. 无障碍输入

- `InputAccessibilityService` 静态实例；所有 CONTROL 处理 post 到主线程。
- 坐标：`nx,ny∈[0,1]` → `round(nx*(realW-1))`，真实尺寸与采集端同源（`DisplayUtil.getRealSize`），忽略 `id` 不匹配的 move。
- **持续拖动**：`down` 立即派发一个 `StrokeDescription(path, 0, 1 ms, willContinue=true)` 的 DOWN（系统会让手势保持
  “按下”状态直到收到 continuation）；`move` 以 ≤约 80 Hz 节流，用 `continueStroke(path(last→new), 0, 12 ms, true)`
  延续（路径起点严格等于上次已派发点）；`up`/`cancel` 用 `continueStroke(..., false)` 结束；4 s 无事件由
  idle runnable 自动结束（iOS 客户端按住不动时每 0.5 s 发一次同坐标 `move` 作心跳，同坐标 move 只刷新计时）。
  持续手势每一段都是独立 `GestureDescription`，其开始时间按 `MotionEventInjector`
  的空闲语义取当前 uptime，因此长按/点击时长接近真实时间。
- **兜底**：若 `dispatchGesture(DOWN)` 返回 false（或手势被系统取消），本轮触控不再派发中间事件，而是在 `up` 时
  整段重放：`<300 ms` 且位移小于 touch slop → 点击；否则按实际按住/移动时长（上限 60 s）重放为一次完整手势，
  保证 tap / 短滑 / 长按可用。continuation 被拒时在当前位置重新 DOWN 接管。
- 按键：`back/home/recents/notifications` → `performGlobalAction`；`volume_up/down/mute` →
  `AudioManager.adjustStreamVolume(STREAM_MUSIC, …)`（不弹系统音量 UI，避免进入串流画面）；
  `enter` → 焦点可编辑节点 `ACTION_IME_ENTER`（API 30+，旧系统回 notice）；
  `delete` → 焦点可编辑节点文本按 `offsetByCodePoints(len, -1)` 去掉最后一个 Unicode code point 后 `ACTION_SET_TEXT`；
  `text` → 焦点可编辑节点 `ACTION_SET_TEXT`（`append` 默认追加、`set` 替换，上限 4096 字符），随后 `ACTION_SET_SELECTION`
  把光标放到末尾。没有可编辑焦点时不动作并回 `STATUS notice`（`level=warn`）。
- 服务端处理：`ping → STATUS {"t":"pong"}`；`keyframe → MediaCodec.setParameters(KEY_REQUEST_SYNC_FRAME)`；
  未知 `t` 忽略；无障碍未开启时 key/text 回 notice，触控静默忽略。

### 6. 配对码

`LanCastPrefs`：10 位 RFC4648 Base32（`A-Z2-7`，`SecureRandom`），持久化在 SharedPreferences `lancast/pairing_code`，
显示加连字符；仅未串流时可重置，重置后旧配对码立即失效（新串流启动时读取）。
HMAC 的 key 就是这 10 个字符（去连字符、大写原样），客户端输入配对码后需按显示的大小写使用。

## 已知限制 / 未在真机验证的项

CI 目前只在 Android 模拟器里验证冷启动和首屏；以下项目仍需在实体手机上确认（主机横竖屏旋转与音频同步尤其需要真机）：

1. 真机是否允许 `Display.getRealSize` 与 `getResources().getDisplayMetrics().densityDpi` 组合出稳定的
   VirtualDisplay 捕获（部分厂商对非标准尺寸/密度会黑屏或拉伸；分辨率已做 8 倍数对齐）。
2. `MediaCodec` 各厂商编码器对 `KEY_PROFILE/KEY_LEVEL`、`KEY_BITRATE_MODE=CBR`、`KEY_REPEAT_PREVIOUS_FRAME_AFTER`、
   `KEY_PRIORITY` 的接受度（已做三级回退）；个别编码器 `csd-0` 不带起始码等情况会影响 SPS/PPS 提取。
3. 编码器 PTS 是否稳定落在 `CLOCK_MONOTONIC`（5 s 判定 + 首帧锚点兜底）；若编码器在流中重置内部 PTS 而不换编码器，
   单调钳制只能保证递增，不能保证与真实时间对齐。
4. 音频采样时钟以首块 read 返回时刻定锚；若设备在 read 前预缓冲较大，起播锚点可能有几十毫秒偏差（不累积）。整条
   AudioLink 断线会自动重连；重连空档内音频缺失属预期。
5. AudioPlaybackCapture 只对允许被捕获的 App 生效；部分 App 会静音（系统限制）；`USAGE_UNKNOWN` 在部分 ROM 上可能
   让初始化失败而被捕获为“音频不可用”。Android 10 的音频捕获行为未实测（目标设备以 Android 11+ 为主）。
6. 无障碍持续手势在真机桌面/各 App 上的流畅度、点击识别与长按识别；兜底路径下拖动是“松手时整段重放”，
   不满足实时拖动，正常路径依赖系统对 `willContinue` 手势的保持行为（AOSP MotionEventInjector 已核对源码，但未上真机）。
7. `ACTION_SET_TEXT` 对 WebView / 部分自定义输入框可能无效（返回 false 时已回 notice）。
8. Android 13+「受限设置」需用户手动允许无障碍；界面只提示，不会也不能自动开启。
9. 未验证项：多用户/分屏/画中画、折叠屏动态分辨率、USB 反向网络、IPv6 地址（仅列出 IPv4）、
   Tailscale 应用未启动时 100.x 地址不可用。
10. 握手的 `pairingCode` 大小写敏感：客户端需要按 App 显示的大写字母输入；若客户端做小写化会鉴权失败。

## 安全说明

协议本身只做挑战-响应鉴权（HMAC-SHA256），不加密音视频、控制与文本；跨公网请使用 Tailscale/WireGuard 或可信局域网。
配对码是唯一凭据，重置配对码会使旧客户端无法重连。服务监听 `0.0.0.0:27183`，没有 IP 白名单。
