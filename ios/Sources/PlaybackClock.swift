import Foundation
import QuartzCore

/// 音频与视频共享的宿主时钟映射。
///
/// 协议约定（docs/PROTOCOL.md §8）：
///   targetHostTime = anchorHost + (pts_us - anchorPtsUs) / 1e6
/// 其中 anchorHost = 首个媒体帧到达时的 CACurrentMediaTime() + playoutDelay。
/// 本类把 playoutDelay 直接并入 anchorHost，对外返回绝对宿主秒。
///
/// 线程安全：网络队列与音频通道队列都可能调用；内部加锁。
/// 自适应：媒体持续晚于计划时间到达（网络路径延迟突增/切换）时重新锚定，
/// 避免旧锚点导致音频被全部丢弃或队列越积越大。
final class PlaybackClock {
    enum StreamKind {
        case video
        case audio
    }

    /// 抖动缓冲 / 播放延迟（秒）。独立音频通道上线后可以压到 90 ms。
    let playoutDelay: Double = 0.09
    /// 连续多少帧晚于阈值后重新锚定。
    private let lateRebaseStreakNeeded = 6
    /// 晚于计划时间超过该值才算“迟到”。
    private let lateThreshold: Double = 0.05
    /// 计划时间离谱地跑到未来（时间戳跳变）时立即重新锚定。
    private let farFutureThreshold: Double = 1.5

    private let lock = NSLock()
    private var anchorPtsUs: Int64?
    private var anchorHostSeconds: Double = 0
    private var videoLateStreak = 0
    private var audioLateStreak = 0

    /// 新 TCP 连接时调用；CONFIG 更新（旋转）时不要调用。
    func reset() {
        lock.lock()
        anchorPtsUs = nil
        anchorHostSeconds = 0
        videoLateStreak = 0
        audioLateStreak = 0
        lock.unlock()
    }

    /// 传入服务端 pts（微秒，音视频共用同一单调时钟），返回应播放的宿主时间（秒，CACurrentMediaTime 时基）。
    /// 若还没有锚点，用当前帧建立锚点（当前时间 + playoutDelay）。
    func targetHostSeconds(forPtsUs ptsUs: Int64, stream: StreamKind = .video) -> Double {
        lock.lock()
        defer { lock.unlock() }

        let now = CACurrentMediaTime()
        guard let anchorPts = anchorPtsUs else {
            let host = now + playoutDelay
            anchorPtsUs = ptsUs
            anchorHostSeconds = host
            videoLateStreak = 0
            audioLateStreak = 0
            return host
        }

        let delta = Double(ptsUs - anchorPts) / 1_000_000.0
        var target = anchorHostSeconds + delta

        // 时间戳或到达时间突变超过 1.5 秒：立即重新锚定，防止排程出几秒延迟
        // 或长期返回过去时间导致音频全部被丢弃。
        if target > now + farFutureThreshold || target < now - farFutureThreshold {
            anchorPtsUs = ptsUs
            anchorHostSeconds = now + playoutDelay
            videoLateStreak = 0
            audioLateStreak = 0
            return anchorHostSeconds
        }

        // 迟到：按音频/视频分别累计连续迟到帧数。两个流各自独立判断，
        // 否则音频通道晚接/重连 200ms 以上时，按时到达的视频帧会不断把
        // 计数清零，音频将永远被丢弃而无法恢复。
        let isLate = target < now - lateThreshold
        let streak: Int
        if stream == .audio {
            audioLateStreak = isLate ? (audioLateStreak + 1) : 0
            streak = audioLateStreak
        } else {
            videoLateStreak = isLate ? (videoLateStreak + 1) : 0
            streak = videoLateStreak
        }
        if streak >= lateRebaseStreakNeeded {
            anchorPtsUs = ptsUs
            anchorHostSeconds = now + playoutDelay
            videoLateStreak = 0
            audioLateStreak = 0
            return anchorHostSeconds
        }

        return target
    }
}
