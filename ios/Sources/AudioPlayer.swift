import Foundation
import AVFoundation
import QuartzCore

/// AVAudioEngine + AVAudioPlayerNode 的 PCM 播放器。
///
/// 所有引擎/节点操作都在内部串行队列 `queue` 上执行，外部可以从任意线程调用。
/// PCM 为交错 s16le，采样率/声道数来自 CONFIG（默认 48000 Hz / 2 ch）。
/// 调度使用宿主时钟绝对时间（与视频共享 PlaybackClock 的锚点）。
final class AudioPlayer {
    private let queue = DispatchQueue(label: "dev.yg.lancast.audio")
    private let engine = AVAudioEngine()
    private let playerNode = AVAudioPlayerNode()

    private var format: AVAudioFormat?
    private var sampleRate: Double = 48000
    private var channels: Int = 2
    private var enabled = true
    private var interrupted = false
    private var engineConfigured = false
    private var nodeAttached = false
    private var sessionActivated = false
    /// 上一块音频被调度到的结束时间（宿主秒），用于保证下一块不与该块重叠。
    private var lastScheduledEndHost: Double = 0
    /// 超过该延迟的块直接丢弃，避免网络抖动后音频队列越积越多（视频会立即显示迟到帧）。
    /// 独立音频通道 + 自适应时钟下，单块迟到 200 ms 以上才丢弃。
    private let maxLateSeconds: Double = 0.20
    private var observers: [NSObjectProtocol] = []

    /// 在音频线程上触发；本类会切到主线程再回调。
    var onError: ((String) -> Void)?

    init() {
        registerObservers()
    }

    deinit {
        for observer in observers {
            NotificationCenter.default.removeObserver(observer)
        }
    }

    // MARK: - Public API

    /// CONFIG 到达时调用（按 sampleRate/channels 处理）。重复的相同参数会被忽略。
    func configure(sampleRate: Int, channels: Int) {
        let targetRate = sampleRate > 0 ? Double(sampleRate) : 48000.0
        let targetChannels = min(max(channels > 0 ? channels : 2, 1), 8)

        queue.async { [weak self] in
            guard let self = self else { return }
            if abs(self.sampleRate - targetRate) < 0.5,
               self.channels == targetChannels,
               self.format != nil {
                return
            }
            self.sampleRate = targetRate
            self.channels = targetChannels
            guard let newFormat = self.makeFormat(sampleRate: targetRate, channels: targetChannels) else {
                self.report("无法创建音频格式：\(Int(targetRate)) Hz / \(targetChannels) ch")
                return
            }
            self.format = newFormat

            guard self.engineConfigured else { return }

            // 采样率/声道变化：停掉引擎，按新格式重连节点。
            self.playerNode.stop()
            self.engine.stop()
            self.engine.disconnectNodeOutput(self.playerNode)
            self.engine.connect(self.playerNode, to: self.engine.mainMixerNode, format: newFormat)
            self.engine.prepare()
            self.lastScheduledEndHost = 0
            do {
                try self.engine.start()
                if self.enabled && !self.interrupted {
                    self.playerNode.play()
                }
            } catch {
                self.report("音频引擎按新格式重启失败：\(error.localizedDescription)")
            }
        }
    }

    /// 按宿主绝对时间调度一块 PCM。`targetHostSeconds` 来自共享 PlaybackClock。
    func enqueue(pcm: Data, targetHostSeconds: Double) {
        queue.async { [weak self] in
            guard let self = self else { return }
            guard self.enabled, !self.interrupted, !pcm.isEmpty else { return }

            self.configureEngineIfNeeded()
            guard self.engineConfigured, let format = self.format else { return }

            let channelCount = self.channels
            let sampleRate = self.sampleRate
            let bytesPerFrame = channelCount * 2
            let frameCount = pcm.count / bytesPerFrame
            guard frameCount > 0,
                  let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(frameCount)),
                  let channelData = buffer.floatChannelData else {
                return
            }
            buffer.frameLength = AVAudioFrameCount(frameCount)

            // Int16LE 交错 → Float32 非交错分声道。
            let ch = channelCount
            pcm.withUnsafeBytes { rawBuffer in
                let bytes = rawBuffer.bindMemory(to: UInt8.self)
                for frame in 0..<frameCount {
                    for c in 0..<ch {
                        let byteIndex = (frame * ch + c) * 2
                        let lo = UInt16(bytes[byteIndex])
                        let hi = UInt16(bytes[byteIndex + 1])
                        let sample = Int16(bitPattern: lo | (hi << 8))
                        channelData[c][frame] = Float(sample) / 32768.0
                    }
                }
            }

            if !self.engine.isRunning {
                do {
                    try self.engine.start()
                } catch {
                    self.report("音频引擎启动失败：\(error.localizedDescription)")
                    return
                }
            }

            if !self.playerNode.isPlaying {
                self.playerNode.play()
            }

            // 迟到超过 maxLateSeconds 的块丢弃，等待后续块回到正常时间线。
            // 不能每块无条件加固定间隙：20 ms 的块加 2 ms 会让音频持续慢 10%。
            let now = CACurrentMediaTime()
            guard targetHostSeconds >= now - self.maxLateSeconds else {
                return
            }
            // 目标不能与上一块重叠，也不能调度到过去；仅以实际结束时间作为下界。
            let earliest = max(self.lastScheduledEndHost, now + 0.001)
            let hostSeconds = max(targetHostSeconds, earliest)
            let hostTime = AVAudioTime.hostTime(forSeconds: hostSeconds)
            let avTime = AVAudioTime(hostTime: hostTime)
            self.playerNode.scheduleBuffer(buffer, at: avTime, options: [], completionHandler: nil)
            self.lastScheduledEndHost = hostSeconds + Double(frameCount) / sampleRate
        }
    }

    /// STATUS {"t":"audio","enabled":...} 或 CONFIG.audio 控制。
    func setEnabled(_ on: Bool) {
        queue.async { [weak self] in
            guard let self = self else { return }
            guard self.enabled != on else { return }
            self.enabled = on
            if on {
                self.configureEngineIfNeeded()
                guard self.engineConfigured else { return }
                self.lastScheduledEndHost = 0
                if !self.interrupted {
                    if !self.engine.isRunning {
                        do {
                            try self.engine.start()
                        } catch {
                            self.report("音频引擎启动失败：\(error.localizedDescription)")
                            return
                        }
                    }
                    self.playerNode.play()
                }
            } else {
                // stop() 同时清空已排队的 buffer，恢复时不会把旧音频一次性放出来。
                self.playerNode.stop()
                self.lastScheduledEndHost = 0
            }
        }
    }

    /// 新 TCP 连接：清空上一块/排队状态，恢复 enabled（具体由随后 CONFIG/STATUS 决定）。
    /// 注意：播放时钟锚点由 PlaybackClock 管理，这里不重置锚点。
    func reset() {
        queue.async { [weak self] in
            guard let self = self else { return }
            self.enabled = true
            self.interrupted = false
            self.lastScheduledEndHost = 0
            if self.engineConfigured {
                self.playerNode.stop()
                if self.engine.isRunning && !self.interrupted {
                    self.playerNode.play()
                }
            }
        }
    }

    /// 断开/出错：停止音频并暂停引擎，避免继续占用音频会话。
    func stop() {
        queue.async { [weak self] in
            guard let self = self else { return }
            self.lastScheduledEndHost = 0
            if self.engineConfigured {
                self.playerNode.stop()
                if self.engine.isRunning {
                    self.engine.pause()
                }
            }
        }
    }

    // MARK: - Engine setup

    private func makeFormat(sampleRate: Double, channels: Int) -> AVAudioFormat? {
        AVAudioFormat(commonFormat: .pcmFormatFloat32,
                      sampleRate: sampleRate,
                      channels: AVAudioChannelCount(channels),
                      interleaved: false)
    }

    private func configureEngineIfNeeded() {
        guard !engineConfigured else { return }
        activateSessionIfNeeded()

        let fmt: AVAudioFormat
        if let existing = format {
            fmt = existing
        } else if let created = makeFormat(sampleRate: sampleRate, channels: channels) {
            format = created
            fmt = created
        } else {
            report("无法创建音频格式")
            return
        }

        if !nodeAttached {
            engine.attach(playerNode)
            nodeAttached = true
        }
        engine.connect(playerNode, to: engine.mainMixerNode, format: fmt)
        engine.prepare()
        do {
            try engine.start()
        } catch {
            report("音频引擎启动失败：\(error.localizedDescription)")
            return
        }
        engineConfigured = true
        if enabled && !interrupted {
            playerNode.play()
        }
    }

    private func activateSessionIfNeeded() {
        guard !sessionActivated else { return }
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playback, mode: .default, options: [])
            try session.setPreferredSampleRate(48000)
            // 缩短输出 IO 缓冲，减少音频链路固定延迟（设备可能按硬件粒度取值）。
            try session.setPreferredIOBufferDuration(0.005)
            try session.setActive(true)
            sessionActivated = true
        } catch {
            report("音频会话初始化失败：\(error.localizedDescription)")
        }
    }

    // MARK: - Interruption / route changes

    private func registerObservers() {
        let center = NotificationCenter.default
        observers.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: nil) { [weak self] notification in
            self?.handleInterruption(notification)
        })
        observers.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: nil) { [weak self] notification in
            self?.handleRouteChange(notification)
        })
    }

    private func handleInterruption(_ notification: Notification) {
        guard let info = notification.userInfo,
              let rawType = info[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: rawType) else {
            return
        }
        let rawOptions = info[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0

        queue.async { [weak self] in
            guard let self = self else { return }
            switch type {
            case .began:
                self.interrupted = true
                self.playerNode.pause()
            case .ended:
                self.interrupted = false
                let options = AVAudioSession.InterruptionOptions(rawValue: rawOptions)
                if options.contains(.shouldResume), self.enabled, self.engineConfigured {
                    do {
                        try AVAudioSession.sharedInstance().setActive(true)
                        if !self.engine.isRunning {
                            try self.engine.start()
                        }
                        self.playerNode.play()
                    } catch {
                        self.report("音频中断恢复失败：\(error.localizedDescription)")
                    }
                }
            @unknown default:
                break
            }
        }
    }

    private func handleRouteChange(_ notification: Notification) {
        guard let info = notification.userInfo,
              let rawReason = info[AVAudioSessionRouteChangeReasonKey] as? UInt,
              let reason = AVAudioSession.RouteChangeReason(rawValue: rawReason) else {
            return
        }
        switch reason {
        case .newDeviceAvailable, .oldDeviceUnavailable, .routeConfigurationChange, .override:
            queue.async { [weak self] in
                guard let self = self, self.engineConfigured, self.enabled, !self.interrupted else { return }
                if !self.engine.isRunning {
                    do {
                        try self.engine.start()
                    } catch {
                        self.report("音频路由变更后重启失败：\(error.localizedDescription)")
                        return
                    }
                }
                if !self.playerNode.isPlaying {
                    self.playerNode.play()
                }
            }
        default:
            break
        }
    }

    private func report(_ message: String) {
        guard let onError = onError else { return }
        if Thread.isMainThread {
            onError(message)
        } else {
            DispatchQueue.main.async {
                onError(message)
            }
        }
    }
}
