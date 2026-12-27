import Foundation
import UIKit
import SwiftUI
import AVFoundation
import CoreMedia
import CoreVideo
import VideoToolbox
import QuartzCore

/// 以 AVSampleBufferDisplayLayer 作为 backing layer 的 UIView。
final class VideoView: UIView {
    override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }

    var displayLayer: AVSampleBufferDisplayLayer {
        guard let displayLayer = layer as? AVSampleBufferDisplayLayer else {
            fatalError("VideoView.layer is not AVSampleBufferDisplayLayer")
        }
        return displayLayer
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        configureLayer()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        configureLayer()
    }

    private func configureLayer() {
        backgroundColor = .black
        isOpaque = true
        let displayLayer = self.displayLayer
        displayLayer.videoGravity = .resizeAspect
        displayLayer.backgroundColor = UIColor.black.cgColor
        displayLayer.isOpaque = true
    }
}

/// H.264 压缩样本直解渲染器（VideoToolbox 硬件解码）。
///
/// 线程约定：`configure` / `enqueue` / `reset` 只能在主线程调用（LanCastClient 通过
/// DispatchQueue.main 转发网络队列来的帧，因此天然有序）。内部使用
/// `AVSampleBufferDisplayLayer.controlTimebase`（host clock，rate = 1.0）做音视频同步：
/// 样本 PTS 直接设为 PlaybackClock 给出的绝对宿主时间（秒），由 layer 自己等待到点显示。
final class VideoRenderer: NSObject {
    private let layer: AVSampleBufferDisplayLayer
    private var timebase: CMTimebase?
    private var formatDescription: CMVideoFormatDescription?
    private var awaitingKeyframe = true
    private var fps: Int32 = 60
    private var lastKeyframeRequest: CFTimeInterval = 0
    private var lastErrorReport: CFTimeInterval = 0
    private(set) var videoSize: CGSize = .zero

    /// layer 解码失败/需要刷新时，请求客户端发送 {"t":"keyframe"}（主线程回调）。
    var onKeyframeRequested: (() -> Void)?
    /// 非致命错误提示（主线程回调）。
    var onError: ((String) -> Void)?

    init(layer: AVSampleBufferDisplayLayer) {
        self.layer = layer
        super.init()
        setupTimebase()
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleFailedToDecode(_:)),
            name: .AVSampleBufferDisplayLayerFailedToDecode,
            object: layer
        )
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
    }

    // MARK: - Setup

    private func setupTimebase() {
        var timebase: CMTimebase?
        let hostClock = CMClockGetHostTimeClock()
        let status = CMTimebaseCreateWithMasterClock(
            allocator: kCFAllocatorDefault,
            masterClock: hostClock,
            timebaseOut: &timebase
        )
        guard status == noErr, let timebase = timebase else { return }
        CMTimebaseSetTime(timebase, time: CMClockGetTime(hostClock))
        CMTimebaseSetRate(timebase, rate: 1.0)
        layer.controlTimebase = timebase
        self.timebase = timebase
    }

    // MARK: - Main-thread API

    /// 收到 CONFIG：flush 旧的解码状态，用新的 SPS/PPS 重建 format description，等待关键帧。
    func configure(sps: [Data], pps: [Data], width: Int, height: Int, fps: Int) {
        self.fps = Int32(max(1, min(120, fps)))
        videoSize = CGSize(width: max(width, 0), height: max(height, 0))

        let validSPS = sps.filter { !$0.isEmpty }
        let validPPS = pps.filter { !$0.isEmpty }
        guard !validSPS.isEmpty, !validPPS.isEmpty,
              let desc = VideoRenderer.makeFormatDescription(parameterSets: validSPS + validPPS) else {
            formatDescription = nil
            awaitingKeyframe = true
            layer.flush()
            report("CONFIG 中的 SPS/PPS 无效，等待新的 CONFIG")
            return
        }

        formatDescription = desc
        awaitingKeyframe = true
        // 旋转/重建编码器后必须 flush 并换新的 format description；时间轴锚点不重置。
        layer.flush()
        if layer.status == .failed || layer.requiresFlushToResumeDecoding {
            layer.flush()
        }
    }

    /// 收到 VIDEO：pts 为服务端捕获时间（微秒），targetHost 为共享时钟算出的绝对宿主秒。
    func enqueue(ptsUs: Int64, flags: UInt8, avcc: Data, targetHost: Double) {
        guard !avcc.isEmpty else { return }

        let isKeyframe = (flags & 0x01) != 0

        // layer 解码失败 / 需要 flush 才能继续：flush 并请求关键帧。
        if layer.status == .failed || layer.requiresFlushToResumeDecoding {
            layer.flush()
            awaitingKeyframe = true
            requestKeyframe()
            if !isKeyframe { return }
        }

        if awaitingKeyframe {
            guard isKeyframe else { return }
            awaitingKeyframe = false
        }

        guard let sampleBuffer = makeSampleBuffer(avcc: avcc, ptsHostSeconds: targetHost, isKeyframe: isKeyframe) else {
            // 例如 CONFIG 还没到：保持等待关键帧并请求一次。
            awaitingKeyframe = true
            requestKeyframe()
            return
        }

        layer.enqueue(sampleBuffer)
    }

    /// 断开连接/出错时清空解码状态。
    func reset() {
        formatDescription = nil
        awaitingKeyframe = true
        videoSize = .zero
        layer.flush()
    }

    // MARK: - Keyframe request

    private func requestKeyframe() {
        awaitingKeyframe = true
        let now = CACurrentMediaTime()
        guard now - lastKeyframeRequest >= 0.5 else { return }
        lastKeyframeRequest = now
        onKeyframeRequested?()
    }

    @objc private func handleFailedToDecode(_ notification: Notification) {
        // 通知可能来自任意线程；渲染器所有状态都在主线程。
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.layer.flush()
            self.requestKeyframe()
            self.report("视频解码出错，已刷新解码器并请求关键帧")
        }
    }

    private func report(_ message: String) {
        let now = CACurrentMediaTime()
        guard now - lastErrorReport >= 1.0 else { return }
        lastErrorReport = now
        onError?(message)
    }

    // MARK: - Sample buffer creation

    private static func makeFormatDescription(parameterSets: [Data]) -> CMVideoFormatDescription? {
        guard !parameterSets.isEmpty else { return nil }

        // 转成 NSData 并保持存活，保证 parameterSetPointers 在调用期间有效。
        let nsSets = parameterSets.map { $0 as NSData }
        var pointers: [UnsafePointer<UInt8>] = []
        var sizes: [Int] = []
        pointers.reserveCapacity(nsSets.count)
        sizes.reserveCapacity(nsSets.count)
        for data in nsSets {
            guard data.length > 0 else { return nil }
            pointers.append(data.bytes.assumingMemoryBound(to: UInt8.self))
            sizes.append(data.length)
        }

        var description: CMVideoFormatDescription?
        let status = pointers.withUnsafeBufferPointer { pointerBuffer -> OSStatus in
            sizes.withUnsafeBufferPointer { sizeBuffer -> OSStatus in
                guard let pointerBase = pointerBuffer.baseAddress,
                      let sizeBase = sizeBuffer.baseAddress else {
                    return OSStatus(-1)
                }
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault,
                    parameterSetCount: nsSets.count,
                    parameterSetPointers: pointerBase,
                    parameterSetSizes: sizeBase,
                    nalUnitHeaderLength: 4,
                    formatDescriptionOut: &description
                )
            }
        }
        guard status == noErr else { return nil }
        return description
    }

    private func makeSampleBuffer(avcc: Data, ptsHostSeconds: Double, isKeyframe: Bool) -> CMSampleBuffer? {
        guard let formatDescription = formatDescription else { return nil }

        // 1) AVCC 数据 → CMBlockBuffer
        var blockBuffer: CMBlockBuffer?
        let blockStatus = CMBlockBufferCreateWithMemoryBlock(
            allocator: kCFAllocatorDefault,
            memoryBlock: nil,
            blockLength: avcc.count,
            blockAllocator: kCFAllocatorDefault,
            customBlockSource: nil,
            offsetToData: 0,
            dataLength: avcc.count,
            flags: kCMBlockBufferAssureMemoryNowFlag,
            blockBufferOut: &blockBuffer
        )
        guard blockStatus == kCMBlockBufferNoErr, let blockBuffer = blockBuffer else {
            return nil
        }

        let copyStatus = avcc.withUnsafeBytes { rawBuffer -> OSStatus in
            guard let baseAddress = rawBuffer.baseAddress else { return OSStatus(-1) }
            return CMBlockBufferReplaceDataBytes(
                with: baseAddress,
                blockBuffer: blockBuffer,
                offsetIntoDestination: 0,
                dataLength: avcc.count
            )
        }
        guard copyStatus == kCMBlockBufferNoErr else { return nil }

        // 2) PTS = 绝对宿主时间；controlTimebase 会等到该时刻再显示。
        let frameDuration = CMTime(value: 1, timescale: CMTimeScale(max(1, fps)))
        var timing = CMSampleTimingInfo(
            duration: frameDuration,
            presentationTimeStamp: CMTime(seconds: ptsHostSeconds, preferredTimescale: 1_000_000),
            decodeTimeStamp: .invalid
        )

        // 3) 用已有的 format description 创建可立即入队的样本。
        var sampleBuffer: CMSampleBuffer?
        let sampleStatus = CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: blockBuffer,
            formatDescription: formatDescription,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 0,
            sampleSizeArray: nil,
            sampleBufferOut: &sampleBuffer
        )
        guard sampleStatus == noErr, let sampleBuffer = sampleBuffer else { return nil }

        // 4) 非关键帧标记 NotSync，防止显示层把中间帧当作可独立解码帧。
        if !isKeyframe {
            markNotSync(sampleBuffer)
        }
        return sampleBuffer
    }

    private func markNotSync(_ sampleBuffer: CMSampleBuffer) {
        guard let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: true),
              CFArrayGetCount(attachments) > 0 else {
            return
        }
        // 直接 bitcast（不要对 CFArrayGetValueAtIndex 的返回值做可选绑定，
        // 不同 SDK 中它的 Swift 导入类型可能是 UnsafeRawPointer 或 UnsafeRawPointer?）。
        let dictionary = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
        CFDictionarySetValue(
            dictionary,
            Unmanaged.passUnretained(kCMSampleAttachmentKey_NotSync).toOpaque(),
            Unmanaged.passUnretained(kCFBooleanTrue).toOpaque()
        )
    }
}

/// SwiftUI 包装：创建 VideoView + VideoRenderer，并把 renderer 挂到客户端。
struct VideoSurfaceView: UIViewRepresentable {
    let client: LanCastClient

    func makeCoordinator() -> Coordinator {
        Coordinator(client: client)
    }

    func makeUIView(context: Context) -> VideoView {
        let view = VideoView()
        let renderer = VideoRenderer(layer: view.displayLayer)
        context.coordinator.renderer = renderer
        client.attachVideoRenderer(renderer)
        return view
    }

    func updateUIView(_ uiView: VideoView, context: Context) {}

    static func dismantleUIView(_ uiView: VideoView, coordinator: Coordinator) {
        coordinator.client.detachVideoRenderer(coordinator.renderer)
    }

    final class Coordinator {
        let client: LanCastClient
        var renderer: VideoRenderer?

        init(client: LanCastClient) {
            self.client = client
        }
    }
}
