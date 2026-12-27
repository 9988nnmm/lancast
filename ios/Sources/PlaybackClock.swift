import Foundation
import QuartzCore

/// 音视频共享的宿主时钟映射。
///
/// 协议约定（docs/PROTOCOL.md §8）：
///   targetHostTime = anchorHost + (pts_us - anchorPtsUs) / 1e6 + playoutDelay
/// 其中 anchorHost = 首个媒体帧到达时的 CACurrentMediaTime()。
/// 本类把 playoutDelay 直接并入 anchorHost，对外返回绝对宿主秒。
///
/// 线程安全：视频帧在串行网络队列上调用，音频块也在同一队列上调用；
/// 内部仍加锁，避免 UI 主线程 reset 与媒体线程竞争。
final class PlaybackClock {
    /// 抖动缓冲/播放延迟（秒）。
    let playoutDelay: Double = 0.12

    private let lock = NSLock()
    private var anchorPtsUs: Int64?
    private var anchorHostSeconds: Double = 0

    /// 新 TCP 连接时调用；CONFIG 更新（旋转）时不要调用。
    func reset() {
        lock.lock()
        anchorPtsUs = nil
        anchorHostSeconds = 0
        lock.unlock()
    }

    /// 传入服务端 pts（微秒，音视频共用同一单调时钟），返回应播放的宿主时间（秒，CACurrentMediaTime 时基）。
    /// 若还没有锚点，用当前帧建立锚点（当前时间 + playoutDelay）。
    func targetHostSeconds(forPtsUs ptsUs: Int64) -> Double {
        lock.lock()
        defer { lock.unlock() }

        if let anchorPts = anchorPtsUs {
            let delta = Double(ptsUs - anchorPts) / 1_000_000.0
            return anchorHostSeconds + delta
        }

        let host = CACurrentMediaTime() + playoutDelay
        anchorPtsUs = ptsUs
        anchorHostSeconds = host
        return host
    }
}
