import SwiftUI
import UIKit
import QuartzCore

enum TouchPhase {
    case down
    case move
    case up
    case cancel
}

/// 透明触摸层：view 的尺寸就是视频 aspect-fit 后的显示矩形，
/// 因此归一化坐标直接等于 触摸点 / 视图宽高（clamp 到 0...1）。
/// move 事件按约 60Hz 节流（节流窗口内只保留最新点，窗口结束时补发一次）。
final class TouchOverlayUIView: UIView {
    var onTouch: ((TouchPhase, CGPoint) -> Void)?

    private var active = false
    private var lastMoveSentAt: CFTimeInterval = 0
    private var pendingMovePoint: CGPoint?
    private var pendingWork: DispatchWorkItem?
    private var moveToken: Int = 0
    private var lastPoint: CGPoint = .zero
    private var heartbeatTimer: Timer?

    override init(frame: CGRect) {
        super.init(frame: frame)
        commonInit()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        commonInit()
    }

    private func commonInit() {
        backgroundColor = .clear
        isOpaque = false
        isMultipleTouchEnabled = false
        contentMode = .redraw
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard let touch = touches.first else { return }
        cancelPendingMove()
        active = true
        pendingMovePoint = nil
        let point = normalizedPoint(from: touch.location(in: self))
        lastPoint = point
        lastMoveSentAt = CACurrentMediaTime()
        onTouch?(.down, point)
        startHeartbeat()
    }

    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard active, let touch = touches.first else { return }
        let point = normalizedPoint(from: touch.location(in: self))
        lastPoint = point
        let now = CACurrentMediaTime()
        let minInterval = 1.0 / 60.0
        let elapsed = now - lastMoveSentAt

        if elapsed >= minInterval {
            cancelPendingMove()
            pendingMovePoint = nil
            lastMoveSentAt = now
            onTouch?(.move, point)
        } else {
            pendingMovePoint = point
            if pendingWork == nil {
                let delay = max(0, minInterval - elapsed)
                moveToken &+= 1
                let token = moveToken
                let work = DispatchWorkItem { [weak self] in
                    guard let self = self, self.moveToken == token else { return }
                    self.pendingWork = nil
                    guard self.active, let pending = self.pendingMovePoint else { return }
                    self.pendingMovePoint = nil
                    self.lastMoveSentAt = CACurrentMediaTime()
                    self.onTouch?(.move, pending)
                }
                pendingWork = work
                DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
            }
        }
    }

    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard active else { return }
        active = false
        stopHeartbeat()
        cancelPendingMove()
        pendingMovePoint = nil
        let point: CGPoint
        if let touch = touches.first {
            point = normalizedPoint(from: touch.location(in: self))
        } else {
            point = .zero
        }
        onTouch?(.up, point)
    }

    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {
        guard active else { return }
        active = false
        stopHeartbeat()
        cancelPendingMove()
        pendingMovePoint = nil
        onTouch?(.cancel, .zero)
    }

    override func willMove(toWindow newWindow: UIWindow?) {
        super.willMove(toWindow: newWindow)
        if newWindow == nil && active {
            active = false
            stopHeartbeat()
            cancelPendingMove()
            pendingMovePoint = nil
            onTouch?(.cancel, .zero)
        }
    }

    private func cancelPendingMove() {
        moveToken &+= 1
        pendingWork?.cancel()
        pendingWork = nil
    }

    /// 手指按住不动时系统不会产生 touchesMoved；每 0.5s 重发当前点，
    /// 让 Android 端刷新手势存活时间（否则持续手势会在空闲超时后被自动抬手）。
    private func startHeartbeat() {
        stopHeartbeat()
        let timer = Timer(timeInterval: 0.5, repeats: true) { [weak self] _ in
            guard let self = self, self.active else { return }
            self.onTouch?(.move, self.lastPoint)
        }
        RunLoop.main.add(timer, forMode: .common)
        heartbeatTimer = timer
    }

    private func stopHeartbeat() {
        heartbeatTimer?.invalidate()
        heartbeatTimer = nil
    }

    deinit {
        heartbeatTimer?.invalidate()
    }

    private func normalizedPoint(from point: CGPoint) -> CGPoint {
        let width = max(bounds.width, 1)
        let height = max(bounds.height, 1)
        let x = min(max(point.x / width, 0), 1)
        let y = min(max(point.y / height, 0), 1)
        return CGPoint(x: x, y: y)
    }
}

struct TouchOverlayView: UIViewRepresentable {
    let onTouch: (TouchPhase, CGPoint) -> Void

    func makeUIView(context: Context) -> TouchOverlayUIView {
        let view = TouchOverlayUIView()
        view.onTouch = onTouch
        return view
    }

    func updateUIView(_ uiView: TouchOverlayUIView, context: Context) {
        uiView.onTouch = onTouch
    }
}
