import Foundation
import Network
import CryptoKit
import QuartzCore

/// 独立音频 TCP 通道（LanCast 协议 v1 的 a2 能力）。
///
/// 主连接只跑 CONFIG/VIDEO/STATUS 与控制；音频另开一条 TCP 到同一端口：
///   服务端: LANCAST/1 <nonce>\n
///   客户端: AUDIO <hmac>\n
///   服务端: OK\n 之后只发送 TYPE_AUDIO 帧（与主协议相同的 5 字节帧头）
/// 这样音频不再被视频包堵在同一个 socket 发送缓冲后面，延迟与抖动大幅降低。
/// 音频通道断开时自动重连；主连接断开时由 LanCastClient 调用 stop()。
final class AudioChannel {
    private let queue = DispatchQueue(label: "dev.yg.lancast.audio-link")
    private var connection: NWConnection?
    private var buffer = Data()
    private var phase: Phase = .idle
    private var generation: UInt64 = 0
    private var running = false
    private var host = ""
    private var port: UInt16 = 0
    private var pairCode = ""
    private var authSent = false
    private var retryWork: DispatchWorkItem?
    private var handshakeTimeoutWork: DispatchWorkItem?

    private let maxLineBytes = 128
    private let maxAudioFramePayload = 1 * 1024 * 1024
    private let handshakeTimeout: TimeInterval = 6.0
    private let retryDelay: TimeInterval = 0.8

    /// 在内部串行队列上回调（微秒 pts + PCM s16le）。LanCastClient 再转投自己的网络队列。
    var onAudio: ((Int64, Data) -> Void)?

    private enum Phase {
        case idle
        case handshake
        case frames
        case closed
    }

    deinit {
        retryWork?.cancel()
        handshakeTimeoutWork?.cancel()
        if let connection = connection {
            connection.stateUpdateHandler = nil
            connection.cancel()
        }
    }

    // MARK: - Public API (thread safe)

    func start(host: String, port: UInt16, code: String) {
        queue.async { [weak self] in
            guard let self = self else { return }
            self.resetLocked()
            self.generation &+= 1
            self.host = host
            self.port = port
            self.pairCode = code
            self.running = true
            self.connectLocked(generation: self.generation)
        }
    }

    func stop() {
        queue.async { [weak self] in
            guard let self = self else { return }
            self.running = false
            self.resetLocked()
            self.generation &+= 1
            self.phase = .idle
        }
    }

    // MARK: - Internal (on queue)

    private func resetLocked() {
        retryWork?.cancel()
        retryWork = nil
        handshakeTimeoutWork?.cancel()
        handshakeTimeoutWork = nil
        if let connection = connection {
            connection.stateUpdateHandler = nil
            connection.cancel()
            self.connection = nil
        }
        buffer.removeAll(keepingCapacity: true)
        authSent = false
    }

    private func connectLocked(generation gen: UInt64) {
        guard running, gen == generation else { return }
        phase = .handshake
        buffer.removeAll(keepingCapacity: true)
        authSent = false

        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            scheduleRetryLocked(generation: gen)
            return
        }

        let parameters = NWParameters.tcp
        if let tcp = parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
            tcp.noDelay = true
            tcp.enableKeepalive = true
            tcp.keepaliveIdle = 5
            tcp.keepaliveInterval = 5
            tcp.connectionTimeout = 6
        }
        let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: parameters)
        connection = conn
        conn.stateUpdateHandler = { [weak self] state in
            self?.handleStateLocked(state, connection: conn, generation: gen)
        }
        conn.start(queue: queue)

        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.running, self.generation == gen,
                  self.connection === conn, self.phase == .handshake else { return }
            self.failLocked(connection: conn, generation: gen, reason: "音频通道握手超时")
        }
        handshakeTimeoutWork = work
        queue.asyncAfter(deadline: .now() + handshakeTimeout, execute: work)
    }

    private func scheduleRetryLocked(generation gen: UInt64) {
        guard running, generation == gen else { return }
        retryWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self = self, self.running, self.generation == gen else { return }
            self.retryWork = nil
            self.connectLocked(generation: gen)
        }
        retryWork = work
        queue.asyncAfter(deadline: .now() + retryDelay, execute: work)
    }

    private func handleStateLocked(_ state: NWConnection.State, connection conn: NWConnection, generation gen: UInt64) {
        guard running, generation == gen, self.connection === conn else { return }
        switch state {
        case .ready:
            if phase == .handshake {
                receiveLocked(connection: conn, generation: gen)
            }
        case .failed:
            failLocked(connection: conn, generation: gen, reason: "音频通道连接失败")
        case .cancelled:
            if phase != .idle {
                failLocked(connection: conn, generation: gen, reason: "音频通道已断开")
            }
        case .waiting, .setup, .preparing:
            break
        @unknown default:
            break
        }
    }

    private func receiveLocked(connection conn: NWConnection, generation gen: UInt64) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { [weak self] data, _, isComplete, error in
            guard let self = self, self.running, self.generation == gen,
                  self.connection === conn else { return }

            if let data = data, !data.isEmpty {
                self.buffer.append(data)
                self.processBufferLocked(connection: conn, generation: gen)
            }

            guard self.running, self.generation == gen, self.connection === conn else { return }

            if let error = error {
                self.failLocked(connection: conn, generation: gen, reason: error.localizedDescription)
                return
            }
            if isComplete {
                self.failLocked(connection: conn, generation: gen, reason: "音频通道被服务端关闭")
                return
            }
            self.receiveLocked(connection: conn, generation: gen)
        }
    }

    private func processBufferLocked(connection conn: NWConnection, generation gen: UInt64) {
        while running, generation == gen, self.connection === conn {
            switch phase {
            case .idle, .closed:
                return

            case .handshake:
                guard let newlineIndex = buffer.firstIndex(of: 0x0A) else {
                    if buffer.count > maxLineBytes {
                        failLocked(connection: conn, generation: gen, reason: "音频通道握手行过长")
                    }
                    return
                }
                let lineLength = buffer.distance(from: buffer.startIndex, to: newlineIndex)
                guard lineLength <= maxLineBytes else {
                    failLocked(connection: conn, generation: gen, reason: "音频通道握手行过长")
                    return
                }
                let lineData = buffer.subdata(in: buffer.startIndex..<newlineIndex)
                buffer.removeSubrange(buffer.startIndex...newlineIndex)
                guard var line = String(data: lineData, encoding: .utf8) else {
                    failLocked(connection: conn, generation: gen, reason: "音频通道握手不是 UTF-8")
                    return
                }
                if line.hasSuffix("\r") { line.removeLast() }

                if !authSent {
                    let prefix = "LANCAST/1 "
                    guard line.hasPrefix(prefix) else {
                        failLocked(connection: conn, generation: gen, reason: "音频通道问候格式错误")
                        return
                    }
                    let nonce = String(line.dropFirst(prefix.count))
                    guard nonce.count == 32, nonce.allSatisfy({ $0.isHexDigit }) else {
                        failLocked(connection: conn, generation: gen, reason: "音频通道 nonce 无效")
                        return
                    }
                    let key = SymmetricKey(data: Data(pairCode.utf8))
                    let mac = HMAC<SHA256>.authenticationCode(for: Data(nonce.utf8), using: key)
                    let hex = mac.map { String(format: "%02x", $0) }.joined()
                    let request = Data("AUDIO \(hex)\n".utf8)
                    authSent = true
                    conn.send(content: request, completion: .contentProcessed { [weak self] error in
                        guard let self = self, let error = error,
                              self.connection === conn, self.generation == gen else { return }
                        self.failLocked(connection: conn, generation: gen, reason: error.localizedDescription)
                    })
                    return
                }

                if line == "OK" {
                    phase = .frames
                    handshakeTimeoutWork?.cancel()
                    handshakeTimeoutWork = nil
                    continue
                }
                failLocked(connection: conn, generation: gen, reason: "音频通道鉴权失败：\(line)")
                return

            case .frames:
                let start = buffer.startIndex
                guard buffer.count >= 5 else { return }
                let type = buffer[start]
                let length = (UInt32(buffer[start + 1]) << 24)
                    | (UInt32(buffer[start + 2]) << 16)
                    | (UInt32(buffer[start + 3]) << 8)
                    | UInt32(buffer[start + 4])
                let payloadLength = Int(length)
                guard payloadLength <= maxAudioFramePayload else {
                    failLocked(connection: conn, generation: gen, reason: "音频帧长度异常（\(payloadLength)）")
                    return
                }
                guard buffer.count >= 5 + payloadLength else { return }
                let payloadStart = start + 5
                let payload = buffer.subdata(in: payloadStart..<(payloadStart + payloadLength))
                buffer.removeSubrange(start..<(payloadStart + payloadLength))
                guard type == 0x03, payload.count > 8, let ptsUs = payload.readInt64BE(at: 0) else {
                    continue
                }
                let pcm = payload.subdata(in: (payload.startIndex + 8)..<payload.endIndex)
                guard !pcm.isEmpty else { continue }
                onAudio?(ptsUs, pcm)
            }
        }
    }

    private func failLocked(connection conn: NWConnection, generation gen: UInt64, reason: String) {
        guard running, generation == gen, self.connection === conn else { return }
        conn.stateUpdateHandler = nil
        conn.cancel()
        connection = nil
        handshakeTimeoutWork?.cancel()
        handshakeTimeoutWork = nil
        buffer.removeAll(keepingCapacity: true)
        authSent = false
        phase = .closed
        _ = reason
        scheduleRetryLocked(generation: gen)
    }
}
