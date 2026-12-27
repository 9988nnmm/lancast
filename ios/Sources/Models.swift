import Foundation

/// 连接状态，客户端在主线程发布。
enum ConnectionState: Equatable {
    case disconnected
    case connecting
    case authenticating
    case streaming
    case error(String)

    var isBusy: Bool {
        switch self {
        case .connecting, .authenticating:
            return true
        default:
            return false
        }
    }

    var label: String {
        switch self {
        case .disconnected:
            return "未连接"
        case .connecting:
            return "正在连接"
        case .authenticating:
            return "正在验证"
        case .streaming:
            return "已连接"
        case .error(let message):
            return message
        }
    }
}

/// CONFIG(0x02) JSON 的解析结果。
struct StreamConfig: Decodable, Equatable {
    let v: Int?
    let session: String?
    let codec: String?
    let width: Int
    let height: Int
    let fps: Int?
    let bitrate: Int?
    let sps: [String]
    let pps: [String]
    let audio: Bool?
    let sampleRate: Int?
    let channels: Int?
    let audioFormat: String?

    var spsData: [Data] {
        sps.compactMap { Data(base64Encoded: $0) }
    }

    var ppsData: [Data] {
        pps.compactMap { Data(base64Encoded: $0) }
    }
}

/// 界面上显示的简单统计信息（每 0.5 秒刷新）。
struct StreamStats: Equatable {
    var bytesPerSecond: Double = 0
    var videoFPS: Double = 0
    var videoFrames: Int = 0
    var audioChunks: Int = 0
    var width: Int = 0
    var height: Int = 0
}

extension Data {
    /// 从 offset 开始读取 8 字节大端有符号 64 位整数。
    func readInt64BE(at offset: Int = 0) -> Int64? {
        guard offset >= 0, count >= offset + 8 else { return nil }
        var value: UInt64 = 0
        for index in 0..<8 {
            value = (value << 8) | UInt64(self[startIndex + offset + index])
        }
        return Int64(bitPattern: value)
    }
}
