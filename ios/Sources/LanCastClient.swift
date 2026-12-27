import Foundation
import Network
import CryptoKit
import Combine
import QuartzCore

/// 单帧负载上限：16 MiB（docs/PROTOCOL.md §2）。
private let maxFramePayloadLength = 16 * 1024 * 1024
/// 握手文本行长度上限（字节）。
private let handshakeLineLimit = 128
/// 握手总超时。
private let handshakeTimeout: TimeInterval = 10.0

/// LanCast 原生客户端：NWConnection raw TCP、挑战-响应鉴权、二进制帧解析、控制指令发送。
///
/// 线程模型：
/// - 所有网络 I/O、缓冲解析、重连/超时状态机都在串行队列 `netQueue` 上；
/// - `@Published` 状态一律通过 `publish` 切到主线程更新；
/// - 视频帧交给主线程上的 VideoRenderer；音频帧交给 AudioPlayer 的内部串行队列。
final class LanCastClient: ObservableObject {
    @Published private(set) var state: ConnectionState = .disconnected
    @Published private(set) var errorMessage: String?
    @Published private(set) var config: StreamConfig?
    @Published private(set) var stats = StreamStats()
    @Published private(set) var notice: String?

    private let netQueue = DispatchQueue(label: "dev.yg.lancast.network")
    private let clock = PlaybackClock()
    private let audio = AudioPlayer()
    /// 独立音频 TCP 通道（a2 能力）；避免音频被视频包堵在同一个 socket 后面。
    private let audioChannel = AudioChannel()

    /// 只在主线程访问。
    private var attachedRenderer: VideoRenderer?

    // 以下状态只在 netQueue 访问。
    private var connection: NWConnection?
    private var phase: Phase = .idle
    private var buffer = Data()
    private var pairCode = ""
    private var host = ""
    private var port: UInt16 = 0
    private var authSent = false
    private var handshakeTimeoutWork: DispatchWorkItem?
    private var statsWork: DispatchWorkItem?
    private var generation: UInt64 = 0

    private var windowStart: CFTimeInterval = 0
    private var windowBytes: Int = 0
    private var windowVideoFrames: Int = 0
    private var totalVideoFrames: Int = 0
    private var totalAudioChunks: Int = 0
    private var configWidth: Int = 0
    private var configHeight: Int = 0

    private enum Phase {
        case idle
        case handshake
        case frames
        case closed
    }

    init() {
        audio.onError = { [weak self] message in
            DispatchQueue.main.async {
                self?.notice = message
            }
        }
        audioChannel.onAudio = { [weak self] ptsUs, pcm in
            self?.netQueue.async { [weak self] in
                self?.handleAudioFrame(ptsUs: ptsUs, pcm: pcm)
            }
        }
    }

    deinit {
        handshakeTimeoutWork?.cancel()
        statsWork?.cancel()
        connection?.cancel()
        audioChannel.stop()
    }

    // MARK: - Public API

    /// 建立新连接。会先清理旧连接、重置播放时钟锚点（随后首个媒体帧重新锚定）。
    func connect(host: String, port: UInt16, code: String) {
        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedCode = code
            .replacingOccurrences(of: "-", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .uppercased()

        guard !trimmedHost.isEmpty else {
            reportLocalError("请输入主机地址")
            return
        }
        guard port > 0, let nwPort = NWEndpoint.Port(rawValue: port) else {
            reportLocalError("端口无效（1–65535）")
            return
        }
        guard !normalizedCode.isEmpty else {
            reportLocalError("请输入配对码")
            return
        }

        netQueue.async { [weak self] in
            guard let self = self else { return }

            self.cancelCurrent()
            self.generation &+= 1
            let currentGeneration = self.generation

            self.pairCode = normalizedCode
            self.host = trimmedHost
            self.port = port
            self.authSent = false
            self.phase = .handshake
            self.buffer.removeAll(keepingCapacity: true)
            self.windowBytes = 0
            self.windowVideoFrames = 0
            self.totalVideoFrames = 0
            self.totalAudioChunks = 0
            self.configWidth = 0
            self.configHeight = 0

            // 新连接重置时钟锚点；音频状态在音频队列里按顺序先重置，
            // 后续 CONFIG/STATUS 的 configure/setEnabled 会排在其后。
            self.clock.reset()
            self.audio.reset()

            self.publish {
                self.state = .connecting
                self.errorMessage = nil
                self.notice = nil
                self.config = nil
                self.stats = StreamStats()
                self.attachedRenderer?.reset()
            }

            let parameters = NWParameters.tcp
            if let tcpOptions = parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
                tcpOptions.noDelay = true
                tcpOptions.enableKeepalive = true
                tcpOptions.keepaliveIdle = 5
                tcpOptions.keepaliveInterval = 5
                tcpOptions.connectionTimeout = 10
            }

            let conn = NWConnection(host: NWEndpoint.Host(trimmedHost), port: nwPort, using: parameters)
            self.connection = conn
            conn.stateUpdateHandler = { [weak self] newState in
                self?.handleStateUpdate(newState, connection: conn, generation: currentGeneration)
            }
            conn.start(queue: self.netQueue)
            self.startHandshakeTimeout(connection: conn, generation: currentGeneration)
        }
    }

    /// 主动断开：清理连接并停止音视频播放。
    func disconnect() {
        netQueue.async { [weak self] in
            guard let self = self else { return }
            self.generation &+= 1
            self.cancelCurrent()
            self.phase = .idle
            self.clock.reset()
            self.audio.stop()
            self.publish {
                self.state = .disconnected
                self.errorMessage = nil
                self.notice = nil
                self.config = nil
                self.stats = StreamStats()
                self.attachedRenderer?.reset()
            }
        }
    }

    /// 发送一条 CONTROL(0x04) JSON。任意线程可调用；未进入 streaming 时丢弃。
    func sendControl(_ object: [String: Any]) {
        guard JSONSerialization.isValidJSONObject(object),
              let payload = try? JSONSerialization.data(withJSONObject: object, options: []) else {
            return
        }
        let packet = LanCastClient.makeFrame(type: 0x04, payload: payload)
        netQueue.async { [weak self] in
            guard let self = self, self.phase == .frames, let conn = self.connection else { return }
            conn.send(content: packet, completion: .contentProcessed { [weak self] error in
                guard let self = self, let error = error, self.connection === conn else { return }
                self.fail("发送控制指令失败：\(error.localizedDescription)")
            })
        }
    }

    func sendTouch(_ type: String, id: Int = 0, x: Double, y: Double) {
        switch type {
        case "down", "move", "up":
            sendControl(["t": type, "id": id, "x": x, "y": y])
        case "cancel":
            sendControl(["t": "cancel", "id": id])
        default:
            break
        }
    }

    func sendKey(_ key: String) {
        sendControl(["t": "key", "key": key])
    }

    func sendText(_ text: String, mode: String = "append") {
        guard !text.isEmpty else { return }
        sendControl(["t": "text", "text": text, "mode": mode])
    }

    func sendKeyframeRequest() {
        sendControl(["t": "keyframe"])
    }

    func sendPing() {
        sendControl(["t": "ping"])
    }

    // MARK: - Video renderer attachment (main thread)

    /// 由 VideoSurfaceView 在主线程调用。
    func attachVideoRenderer(_ renderer: VideoRenderer) {
        if !Thread.isMainThread {
            DispatchQueue.main.async { [weak self] in self?.attachVideoRenderer(renderer) }
            return
        }
        attachedRenderer = renderer
        renderer.onKeyframeRequested = { [weak self] in
            self?.sendKeyframeRequest()
        }
        renderer.onError = { [weak self] message in
            self?.notice = message
        }
        // 串流已经开始、renderer 晚于 CONFIG 创建：补发当前 CONFIG 并请求关键帧。
        if let config = config, case .streaming = state {
            let sps = config.spsData
            let pps = config.ppsData
            renderer.reset()
            if !sps.isEmpty, !pps.isEmpty {
                renderer.configure(sps: sps, pps: pps, width: config.width, height: config.height, fps: config.fps ?? 60)
                sendKeyframeRequest()
            }
        }
    }

    /// 由 VideoSurfaceView.dismantleUIView 在主线程调用。
    func detachVideoRenderer(_ renderer: VideoRenderer?) {
        if !Thread.isMainThread {
            DispatchQueue.main.async { [weak self] in self?.detachVideoRenderer(renderer) }
            return
        }
        guard let current = attachedRenderer else { return }
        if let renderer = renderer, current !== renderer { return }
        current.onKeyframeRequested = nil
        current.onError = nil
        current.reset()
        attachedRenderer = nil
    }

    // MARK: - Connection state machine (netQueue)

    private func startHandshakeTimeout(connection conn: NWConnection, generation: UInt64) {
        handshakeTimeoutWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.connection === conn, self.generation == generation else { return }
            if self.phase == .handshake {
                self.fail("连接或握手超时（10 秒），请检查主机地址、端口与配对码")
            }
        }
        handshakeTimeoutWork = work
        netQueue.asyncAfter(deadline: .now() + handshakeTimeout, execute: work)
    }

    private func handleStateUpdate(_ newState: NWConnection.State, connection conn: NWConnection, generation: UInt64) {
        guard self.connection === conn, self.generation == generation else { return }

        switch newState {
        case .ready:
            guard phase == .handshake else { return }
            publish {
                self.notice = nil
                self.state = .authenticating
            }
            // 连接建立后重新计时：握手（banner → AUTH → OK）总超时 10 秒。
            startHandshakeTimeout(connection: conn, generation: generation)
            receiveLoop(connection: conn, generation: generation)
        case .waiting(let error):
            if phase == .handshake {
                // 首次连接时 iOS 会弹「本地网络」权限框，期间 NWConnection 可能处于 waiting。
                // 不立刻判死，交给超时控制；权限允许后会继续进入 ready。
                publish { self.notice = "等待网络：\(error.localizedDescription)" }
            } else {
                fail("网络不可用：\(error.localizedDescription)")
            }
        case .failed(let error):
            fail("连接失败：\(error.localizedDescription)")
        case .cancelled:
            if phase != .closed && phase != .idle {
                fail("连接已断开")
            }
        case .setup, .preparing:
            break
        @unknown default:
            break
        }
    }

    /// 取消当前连接与定时器，并把 phase 置为 closed。只在 netQueue 上调用。
    private func cancelCurrent() {
        handshakeTimeoutWork?.cancel()
        handshakeTimeoutWork = nil
        statsWork?.cancel()
        statsWork = nil
        audioChannel.stop()
        if let connection = connection {
            connection.stateUpdateHandler = nil
            connection.cancel()
            self.connection = nil
        }
        phase = .closed
        authSent = false
        buffer.removeAll(keepingCapacity: true)
    }

    /// 失败：清理连接、停止音视频，并在主线程发布 error 状态。
    private func fail(_ message: String) {
        if phase == .closed || phase == .idle { return }
        cancelCurrent()
        phase = .closed
        clock.reset()
        audio.stop()
        publish {
            self.state = .error(message)
            self.errorMessage = message
            self.notice = nil
            self.config = nil
            self.stats = StreamStats()
            self.attachedRenderer?.reset()
        }
    }

    private func reportLocalError(_ message: String) {
        publish {
            self.errorMessage = message
            self.state = .error(message)
        }
    }

    // MARK: - Receive loop (netQueue)

    private func receiveLoop(connection conn: NWConnection, generation: UInt64) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
            guard let self = self else { return }
            guard self.connection === conn, self.generation == generation,
                  self.phase != .closed, self.phase != .idle else { return }

            if let data = data, !data.isEmpty {
                self.buffer.append(data)
                self.windowBytes += data.count
                self.processBuffer(connection: conn, generation: generation)
            }

            guard self.connection === conn, self.generation == generation,
                  self.phase != .closed, self.phase != .idle else { return }

            if let error = error {
                self.fail("连接错误：\(error.localizedDescription)")
                return
            }
            if isComplete {
                self.fail("服务器已关闭连接")
                return
            }
            self.receiveLoop(connection: conn, generation: generation)
        }
    }

    private func processBuffer(connection conn: NWConnection, generation: UInt64) {
        while true {
            guard self.connection === conn, self.generation == generation else { return }

            switch phase {
            case .idle, .closed:
                return

            case .handshake:
                // 文本行：等待 \n；TCP 分片时继续等下一次 receive。
                guard let newlineIndex = buffer.firstIndex(of: 0x0A) else {
                    if buffer.count > handshakeLineLimit {
                        fail("握手失败：服务端响应过长")
                    }
                    return
                }
                let lineLength = buffer.distance(from: buffer.startIndex, to: newlineIndex)
                guard lineLength <= handshakeLineLimit else {
                    fail("握手失败：服务端响应过长")
                    return
                }
                let lineData = buffer.subdata(in: buffer.startIndex..<newlineIndex)
                buffer.removeSubrange(buffer.startIndex...newlineIndex)
                guard let rawLine = String(data: lineData, encoding: .utf8) else {
                    fail("握手失败：响应不是合法 UTF-8")
                    return
                }
                var line = rawLine
                if line.hasSuffix("\r") {
                    line.removeLast()
                }
                handleLine(line, connection: conn, generation: generation)
                // 如果已切换到 .frames，循环会继续解析紧随 OK 之后粘包到达的帧。

            case .frames:
                // 帧头：[type:u8][len:u32 BE]
                guard buffer.count >= 5 else { return }
                let start = buffer.startIndex
                let type = buffer[start]
                let length = (UInt32(buffer[start + 1]) << 24)
                    | (UInt32(buffer[start + 2]) << 16)
                    | (UInt32(buffer[start + 3]) << 8)
                    | UInt32(buffer[start + 4])
                let payloadLength = Int(length)
                guard payloadLength <= maxFramePayloadLength else {
                    fail("帧长度超限（\(payloadLength) 字节），连接已关闭")
                    return
                }
                guard buffer.count >= 5 + payloadLength else { return }
                let payloadStart = start + 5
                let payload = buffer.subdata(in: payloadStart..<(payloadStart + payloadLength))
                buffer.removeSubrange(start..<(payloadStart + payloadLength))
                handleFrame(type: type, payload: payload)
            }
        }
    }

    private func handleLine(_ line: String, connection conn: NWConnection, generation: UInt64) {
        guard self.connection === conn, self.generation == generation else { return }

        if !authSent {
            let prefix = "LANCAST/1 "
            guard line.hasPrefix(prefix) else {
                fail("握手失败：服务端应答格式不正确")
                return
            }
            let nonce = String(line.dropFirst(prefix.count))
            guard nonce.count == 32, nonce.allSatisfy({ $0.isHexDigit }) else {
                fail("握手失败：nonce 格式无效")
                return
            }
            sendAuth(nonce: nonce, connection: conn)
            return
        }

        // AUTH 已发送，等待 OK / ERR。
        if line == "OK" {
            authSent = false
            phase = .frames
            handshakeTimeoutWork?.cancel()
            handshakeTimeoutWork = nil
            audioChannel.start(host: host, port: port, code: pairCode)
            let now = CACurrentMediaTime()
            windowStart = now
            windowBytes = 0
            windowVideoFrames = 0
            publish { self.state = .streaming }
            startStatsTimer(connection: conn, generation: generation)
        } else if line.hasPrefix("ERR") {
            fail("鉴权失败：\(line)")
        } else {
            fail("握手失败：收到意外响应")
        }
    }

    private func sendAuth(nonce: String, connection conn: NWConnection) {
        // HMAC-SHA256(key = UTF-8(配对码去连字符), msg = UTF-8(nonce 字符串))
        let key = SymmetricKey(data: Data(pairCode.utf8))
        let mac = HMAC<SHA256>.authenticationCode(for: Data(nonce.utf8), using: key)
        let hex = mac.map { String(format: "%02x", $0) }.joined()
        // a2：声明支持独立音频通道，服务端将把 AUDIO 帧改走第二条 TCP。
        let line = "AUTH \(hex) a2\n"
        authSent = true
        conn.send(content: Data(line.utf8), completion: .contentProcessed { [weak self] error in
            guard let self = self, let error = error, self.connection === conn else { return }
            self.fail("发送鉴权信息失败：\(error.localizedDescription)")
        })
    }

    // MARK: - Frame handling (netQueue)

    private func handleFrame(type: UInt8, payload: Data) {
        switch type {
        case 0x01:
            // VIDEO: pts_us i64 BE + flags u8 + AVCC data
            guard payload.count >= 9, let ptsUs = payload.readInt64BE(at: 0) else { return }
            let flags = payload[payload.startIndex + 8]
            let avcc = payload.subdata(in: (payload.startIndex + 9)..<payload.endIndex)
            let targetHost = clock.targetHostSeconds(forPtsUs: ptsUs)
            totalVideoFrames += 1
            windowVideoFrames += 1
            publish {
                self.attachedRenderer?.enqueue(ptsUs: ptsUs, flags: flags, avcc: avcc, targetHost: targetHost)
            }

        case 0x02:
            handleConfig(payload)

        case 0x03:
            // AUDIO: pts_us i64 BE + PCM s16le
            guard payload.count > 8, let ptsUs = payload.readInt64BE(at: 0) else { return }
            let pcm = payload.subdata(in: (payload.startIndex + 8)..<payload.endIndex)
            handleAudioFrame(ptsUs: ptsUs, pcm: pcm)

        case 0x05:
            handleStatus(payload)

        default:
            // 未知 type：按协议丢弃该帧。
            break
        }
    }

    /// 主连接残留 AUDIO（旧服务端）与独立音频通道都走这里；只在 netQueue 上执行。
    private func handleAudioFrame(ptsUs: Int64, pcm: Data) {
        guard phase == .frames, !pcm.isEmpty else { return }
        let targetHost = clock.targetHostSeconds(forPtsUs: ptsUs, stream: .audio)
        totalAudioChunks += 1
        audio.enqueue(pcm: pcm, targetHostSeconds: targetHost)
    }

    private func handleConfig(_ payload: Data) {
        let parsed: StreamConfig
        do {
            parsed = try JSONDecoder().decode(StreamConfig.self, from: payload)
        } catch {
            fail("CONFIG 解析失败：\(error.localizedDescription)")
            return
        }

        if let version = parsed.v, version != 1 {
            fail("不支持的协议版本：\(version)")
            return
        }
        guard parsed.width > 0, parsed.height > 0 else {
            fail("CONFIG 无效：分辨率缺失")
            return
        }
        let sps = parsed.spsData
        let pps = parsed.ppsData
        guard !sps.isEmpty, !pps.isEmpty, sps.count == parsed.sps.count, pps.count == parsed.pps.count else {
            fail("CONFIG 无效：SPS/PPS 缺失或不是合法 Base64")
            return
        }

        let sampleRate = parsed.sampleRate ?? 48000
        let channels = parsed.channels ?? 2
        let audioEnabled = parsed.audio ?? true

        // 音频参数/开关在音频队列里按顺序生效（CONFIG 不重置时钟锚点）。
        audio.configure(sampleRate: sampleRate, channels: channels)
        audio.setEnabled(audioEnabled)

        configWidth = parsed.width
        configHeight = parsed.height

        publish {
            self.config = parsed
            self.stats.width = parsed.width
            self.stats.height = parsed.height
            // 旋转/重建：flush 并重建 format description（不重锚）。
            self.attachedRenderer?.configure(
                sps: sps,
                pps: pps,
                width: parsed.width,
                height: parsed.height,
                fps: parsed.fps ?? 60
            )
        }
    }

    private func handleStatus(_ payload: Data) {
        guard let raw = try? JSONSerialization.jsonObject(with: payload, options: []),
              let object = raw as? [String: Any],
              let type = object["t"] as? String else { return }

        switch type {
        case "audio":
            let enabled = (object["enabled"] as? Bool) ?? true
            audio.setEnabled(enabled)
            publish { self.notice = enabled ? "声音已开启" : "声音已关闭（服务端静音）" }
        case "notice":
            if let message = object["msg"] as? String, !message.isEmpty {
                publish { self.notice = message }
            }
        case "pong":
            break
        default:
            break
        }
    }

    // MARK: - Stats

    private func startStatsTimer(connection conn: NWConnection, generation: UInt64) {
        statsWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.connection === conn, self.generation == generation, self.phase == .frames else {
                return
            }
            let now = CACurrentMediaTime()
            let elapsed = max(now - self.windowStart, 0.001)
            let stats = StreamStats(
                bytesPerSecond: Double(self.windowBytes) / elapsed,
                videoFPS: Double(self.windowVideoFrames) / elapsed,
                videoFrames: self.totalVideoFrames,
                audioChunks: self.totalAudioChunks,
                width: self.configWidth,
                height: self.configHeight
            )
            self.windowStart = now
            self.windowBytes = 0
            self.windowVideoFrames = 0
            self.publish { self.stats = stats }
            if self.connection === conn, self.generation == generation, self.phase == .frames {
                self.startStatsTimer(connection: conn, generation: generation)
            }
        }
        statsWork = work
        netQueue.asyncAfter(deadline: .now() + 0.5, execute: work)
    }

    // MARK: - Helpers

    private func publish(_ block: @escaping () -> Void) {
        if Thread.isMainThread {
            block()
        } else {
            DispatchQueue.main.async(execute: block)
        }
    }

    private static func makeFrame(type: UInt8, payload: Data) -> Data {
        var packet = Data(capacity: 5 + payload.count)
        packet.append(type)
        let length = UInt32(payload.count)
        packet.append(UInt8((length >> 24) & 0xFF))
        packet.append(UInt8((length >> 16) & 0xFF))
        packet.append(UInt8((length >> 8) & 0xFF))
        packet.append(UInt8(length & 0xFF))
        packet.append(payload)
        return packet
    }
}
