# LanCast v1 协议（TCP 直连）

> 状态：已冻结，Android 服务端与 iOS 原生客户端共同遵守。所有整数为网络字节序（大端）。
> 传输：TCP，默认端口 **27183**。无自建服务器、无中继；局域网或 Tailscale 直连。
> 加密：协议本身不加密（仅挑战-响应鉴权）；跨公网请使用 Tailscale（WireGuard）或可信局域网。

## 1. 握手

连接建立后，**服务端**先发一行 UTF-8 文本（`\n` 结尾）：

```
LANCAST/1 <NONCE>\n
```

`NONCE` 是 32 个小写十六进制字符（16 字节随机数）。

客户端计算：

```
HMAC-SHA256(key = UTF-8(配对码，去掉显示用的连字符), msg = UTF-8(NONCE 字符串))
```

主连接然后发送一行：

```
AUTH <小写十六进制 HMAC> [caps]\n
```

caps 可选、以空格分隔。当前定义 `a2`：客户端声明支持**独立音频通道**，服务端不再在主连接发送 AUDIO 帧。

服务端校验成功回：

```
OK\n
```

失败回 `ERR AUTH\n` 并关闭连接。服务端只允许一个活动客户端；**鉴权成功的新连接会接管旧连接**（旧 Socket 被关闭）。握手有一个**绝对总截止时间 10 秒**（逐字节慢速发送也不会续命）；参考实现最多同时处理 8 个未鉴权连接，超出时直接关闭新连接。行长度上限 128 字节。

`OK\n` 之后立即切换为二进制帧。服务端在收到 `OK` 后尽快发送 `CONFIG`。

### 1.1 独立音频通道（a2）

不携带 `a2` 的客户端仍为兼容模式：AUDIO 帧与 VIDEO 帧共用主连接（服务端写队列会优先发 AUDIO）。

携带 `a2` 时，客户端在主连接 `OK` 之后另开第二条 TCP 到**同一端口**，读取服务端同样的 `LANCAST/1 <NONCE>` 问候，发送：

```
AUDIO <同一配对码计算的小写十六进制 HMAC>\n
```

服务端要求当前存在一个 `a2` 主会话且 HMAC 正确，回 `OK\n`，否则回 `ERR NO_SESSION\n` 或 `ERR AUTH\n` 并关闭。此后该连接**只传 TYPE_AUDIO(0x03) 帧**（仍是 5 字节帧头 + 相同负载），格式与主连接上的 AUDIO 帧完全一致。主连接关闭或被新客户端接管时，服务端同时关闭关联音频连接；客户端可在主连接保持期间自动重连音频通道。音频通道上不接受控制帧。

## 2. 二进制帧

```
+--------+------------------+---------------------+
| type   | length (uint32)  | payload (length B)  |
| 1 byte | 4 bytes, BE      |                     |
+--------+------------------+---------------------+
```

单帧负载上限 16 MiB（正常视频帧远小于此值）。客户端读取时必须按 length 精确读取，不能假设一次 recv 等于一帧。

| type | 名称 | 方向 | 说明 |
|---|---|---|---|
| 0x01 | VIDEO | S → C | H.264 AVCC 视频帧 |
| 0x02 | CONFIG | S → C | UTF-8 JSON，编码参数 / 分辨率 / SPS PPS / 音频参数 |
| 0x03 | AUDIO | S → C | PCM s16le 音频块 |
| 0x04 | CONTROL | C → S | UTF-8 JSON，触控 / 按键 / 文本 |
| 0x05 | STATUS | S → C | UTF-8 JSON，提示 / pong / 音频状态 |

未知 type：接收方丢弃该帧。文本均为 UTF-8。

## 3. VIDEO (0x01)

```
pts_us   int64  BE   捕获时间戳，微秒，与 AUDIO 共用同一单调时钟
flags    uint8       bit0 = 1 表示 IDR / 关键帧；其余位保留为 0
data     bytes       AVCC：连续 NAL 单元，每个 NAL 前有 4 字节 BE 长度
```

- 视频编码为 H.264 (AVC)。`data` 中不要有 Annex-B 起始码（`00 00 00 01` / `00 00 01`）。
- 首个视频帧前必须先有包含 SPS/PPS 的 CONFIG。
- 编码器分辨率变化（旋转屏幕）时：服务端重建编码器，先发新的 CONFIG，再发关键帧。
- 服务端每个关键帧间隔（默认 2 秒）产出一个 IDR；客户端可通过 CONTROL `{"t":"keyframe"}` 请求立即出关键帧。
- 客户端可按 AVCC 的 NAL 长度遍历；类型 7 = SPS，8 = PPS，5 = IDR slice，1 = 非 IDR slice。

## 4. CONFIG (0x02)

UTF-8 JSON。服务端每建立/重建编码器时发送；客户端连接后也会收到缓存的最新 CONFIG。

```json
{
  "v": 1,
  "session": "c0ffee42",
  "codec": "h264",
  "width": 1080,
  "height": 2400,
  "fps": 60,
  "bitrate": 16000000,
  "sps": ["<base64>", "..."],
  "pps": ["<base64>", "..."],
  "audio": true,
  "sampleRate": 48000,
  "channels": 2,
  "audioFormat": "s16le"
}
```

- `sps` / `pps` 为**不含起始码**的原始 NAL 字节，标准 Base64。数组顺序即应传给解码器的顺序（SPS 在前，PPS 在后）。至少要各有一个。
- `width` / `height` 是当前编码帧尺寸；旋转后会变化，客户端必须按新 CONFIG 重建解码器并更新显示宽高比。
- `audio=false` 时不会再有 AUDIO 帧；`sampleRate`/`channels` 仍给出建议值。
- CONFIG 可以重复发送（旋转、重连）。客户端收到 CONFIG：flush 视频解码器、重建 format description、等待关键帧；**不要**重置时钟锚点（pts 连续）。

## 5. AUDIO (0x03)

```
pts_us   int64  BE   该块第一个采样的时间戳，微秒，与 VIDEO 同一单调时钟
pcm      bytes       交错 PCM，小端有符号 16-bit；声道数 / 采样率来自 CONFIG
```

- 默认 48000 Hz，立体声，约 20 ms 一块（960 帧，3840 字节）。
- `pts_us` 对应块内**第一个采样**的捕获时刻（服务端用 AudioRecord 时间戳推算，缺省时用读取完成时间减块时长）。
- 音频源为 Android 系统播放音频捕获（AudioPlaybackCapture）；某些 App 声明禁止被捕获时会静音，这是系统限制。

## 6. CONTROL (0x04，客户端 → 服务端)

UTF-8 JSON 对象。字段 `t` 表示命令类型。

### 6.1 触控（单指）

```json
{"t":"down","id":0,"x":0.5,"y":0.5}
{"t":"move","id":0,"x":0.52,"y":0.51}
{"t":"up","id":0,"x":0.52,"y":0.51}
{"t":"cancel","id":0}
```

- `x`,`y` 为相对**视频内容区域**的归一化坐标，`0.0` 左上，`1.0` 右下；客户端负责把屏幕坐标映射到视频显示矩形（aspect-fit 后）。
- 服务端负责映射到 Android 物理屏幕像素，向 `AccessibilityService.dispatchGesture` 注入。
- 客户端发送 `down` 后尽快发送 `move`；移动事件建议不超过 60–90 Hz；松手发 `up`。`cancel` 表示取消本次触控。
- **按住心跳**：手指按住不动时客户端每 0.5 秒重发一次当前坐标的 `move`，服务端收到同坐标 `move` 也要刷新手势存活计时。服务端空闲超时取 4 秒（必须明显大于心跳间隔），约 4 秒无任何 `move` 才自动结束；短按（<300ms 且位移小）按点击处理。客户端不另发 `tap`。
- v1 仅支持单指；双指缩放/双指滚动属于后续版本。

### 6.2 按键

```json
{"t":"key","key":"back"}
```

支持的 `key`：`back`、`home`、`recents`、`notifications`、`volume_up`、`volume_down`、`volume_mute`、`enter`、`delete`。

- `back` / `home` / `recents` / `notifications` 使用 AccessibilityService 的 global action。
- `enter` / `delete` 作用于当前获得输入焦点的可编辑控件；没有焦点时忽略。
- `volume_*` 调整 Android 媒体音量。

### 6.3 文本

```json
{"t":"text","text":"你好","mode":"append"}
```

`mode` 可省略，默认 `append`；`set` 表示替换当前可编辑控件的全部文本。服务端将文本写入当前聚焦输入框（替换或追加，光标置于末尾）。没有可编辑焦点时忽略，并可回一条 STATUS notice。

### 6.4 关键帧请求 / 心跳

```json
{"t":"keyframe"}
{"t":"ping"}
```

服务端收到 `keyframe` 后请求编码器立即出 IDR；收到 `ping` 回 STATUS `{"t":"pong"}`。

## 7. STATUS (0x05，服务端 → 客户端)

UTF-8 JSON。示例：

```json
{"t":"notice","level":"info","msg":"已开始串流"}
{"t":"pong"}
{"t":"audio","enabled":false}
```

客户端可忽略不认识的字段/类型。`audio` 状态变化用于停止/恢复本地音频播放。

## 8. 时间戳与播放同步（约定）

- 服务端 `VIDEO.pts_us` 与 `AUDIO.pts_us` 必须来自同一单调时钟（`System.nanoTime()/1000` 或 CLOCK_MONOTONIC，统一换算到微秒）。时间戳可以是任意起点，但必须连续、单调、跨分辨率重建保持同一时钟。
  - 参考实现中，AUDIO 时间戳**不再逐块使用 `AudioRecord.getTimestamp()`**：部分设备的 playback-capture 路径上它的 `framePosition` 与 `read()` 返回的帧不同步，会让 PTS 每秒大幅跳跃，表现为电音/延迟越滚越大。现在只在首块以“read 返回时刻 − 块时长”锚定一次，之后严格按累计采样帧数 `frames/48000` 推进；PTS 增量恒等于音频块实际时长。
- 客户端在收到首个媒体帧时建立映射：
  `targetHostTime = anchorHost + (pts_us - anchorPtsUs) / 1e6`
  其中 `anchorHost = CACurrentMediaTime() + playoutDelay`（该帧到达时加缓冲），`playoutDelay` 默认 0.09 s。
- 视频使用 `AVSampleBufferDisplayLayer.controlTimebase`（host clock），样本 PTS 设为绝对 `targetHostTime`（秒）；音频使用 `AVAudioPlayerNode.scheduleBuffer(at: AVAudioTime(hostTime: ...))` 对齐到同一 `targetHostTime`。两者共享同一锚点与 `playoutDelay`。
- 迟到帧（target 已过期）视频立即显示；音频块的实际调度时间取 `max(targetHostTime, 上一块实际结束时间, now + 1ms)`，**不得每块额外加固定间隙**（否则会累积漂移）。音频目标时间比 `now` 晚超过 200 ms 的过期块直接丢弃，等后续块回到时间线；不能把过期音频全部排队顺延。
- 自适应重锚：若计划时间与当前宿主时间偏差超过 1.5 s（时间戳跳变），立即重锚；音频与视频**分别**统计迟到连续帧，同一流连续 6 帧都晚于计划时间 50 ms 以上（网络路径切换/持续拥塞/音频通道重连）时，把共享时钟重锚到 `now + playoutDelay`。分流体计数避免按时到达的视频帧不断清零计数，导致音频重连后永远被判迟到而丢弃。
- 新 TCP 连接：清空锚点；收到首个媒体帧时重新锚定。CONFIG 更新（旋转）不重锚。

## 9. 错误处理

- 握手阶段收到非法行 / HMAC 错：`ERR AUTH\n`，关闭。
- 活动连接已有客户端时新连接鉴权成功后接管旧连接；握手失败不影响已连接客户端。
- 客户端断开：服务端检测到写/读异常后释放连接，继续等待下一次连接；编码器和音频继续运行（或按服务端实现暂停，不影响新连接）。
- 解析失败：关闭该连接并记录日志；绝不能让恶意长度导致 OOM（length 上限 16 MiB）。
- 服务端不向客户端发送原始 Android 错误堆栈。

## 10. 兼容性与版本

- `v=1` 为当前版本；握手行 `LANCAST/1` 与服务端 `CONFIG.v` 必须匹配。未来不兼容变更提升版本号。`a2` 是协商能力：新 iOS 客户端发送 `AUTH <hmac> a2` 并依赖独立音频通道；不支持 `a2` 的旧服务端会忽略/拒绝附加字段，因此两端请成对升级。Android 服务端继续兼容不带 `a2` 的旧客户端。
- 默认端口 27183/TCP。服务端监听所有接口（`0.0.0.0`），供局域网和 Tailscale 地址访问。
- 参考实现：`/sdcard/dsh/lancast/android`（Java，纯 Android framework）、`/sdcard/dsh/lancast/ios`（Swift / UIKit / SwiftUI，无第三方依赖）。
