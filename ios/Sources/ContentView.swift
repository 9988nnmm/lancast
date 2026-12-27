import Foundation
import SwiftUI
import UIKit

struct ContentView: View {
    @StateObject private var client = LanCastClient()
    @State private var host: String = UserDefaults.standard.string(forKey: "lancast.host") ?? ""
    @State private var port: String = UserDefaults.standard.string(forKey: "lancast.port") ?? "27183"
    @State private var code: String = UserDefaults.standard.string(forKey: "lancast.code") ?? ""
    @State private var inputError: String?

    var body: some View {
        ZStack {
            Color(red: 0.05, green: 0.06, blue: 0.08).ignoresSafeArea()
            if case .streaming = client.state {
                StreamView(client: client)
            } else {
                connectView
            }
        }
        .preferredColorScheme(.dark)
    }

    // MARK: - Connect page

    private var connectView: some View {
        ScrollView {
            VStack(spacing: 22) {
                header
                form
                statusView
                connectButton
                tips
            }
            .padding(.horizontal, 22)
            .padding(.vertical, 28)
            .frame(maxWidth: 560)
            .frame(maxWidth: .infinity)
        }
    }

    private var header: some View {
        VStack(spacing: 8) {
            ZStack {
                RoundedRectangle(cornerRadius: 20, style: .continuous)
                    .fill(Color.cyan.opacity(0.15))
                    .frame(width: 78, height: 78)
                Image(systemName: "display")
                    .font(.system(size: 32, weight: .semibold))
                    .foregroundColor(.cyan)
            }
            Text("LanCast")
                .font(.system(size: 40, weight: .heavy, design: .rounded))
                .foregroundColor(.white)
            Text("iOS 直连 Android 屏幕与声音")
                .font(.subheadline)
                .foregroundColor(.secondary)
        }
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 14) {
            inputField(title: "主机地址") {
                TextField("100.x.x.x 或 192.168.x.x", text: $host)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled(true)
                    .keyboardType(.asciiCapable)
            }
            inputField(title: "端口") {
                TextField("27183", text: $port)
                    .keyboardType(.numberPad)
            }
            inputField(title: "配对码") {
                TextField("Android 主机显示的配对码（大写）", text: $code)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled(true)
            }
        }
        .padding(16)
        .background(Color.white.opacity(0.06))
        .cornerRadius(16)
    }

    private func inputField<Content: View>(title: String, @ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title)
                .font(.caption)
                .foregroundColor(.gray)
            content()
                .font(.system(size: 17))
                .foregroundColor(.white)
                .padding(.horizontal, 12)
                .padding(.vertical, 11)
                .background(Color.white.opacity(0.08))
                .cornerRadius(10)
        }
    }

    @ViewBuilder
    private var statusView: some View {
        if let inputError = inputError, !inputError.isEmpty {
            statusRow(text: inputError, color: .red, systemImage: "exclamationmark.triangle.fill")
        } else if client.state.isBusy {
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 8) {
                    ProgressView()
                        .progressViewStyle(CircularProgressViewStyle(tint: .cyan))
                    Text(client.state.label + "…")
                        .font(.footnote)
                        .foregroundColor(.cyan)
                }
                if let notice = client.notice, !notice.isEmpty {
                    Text(notice)
                        .font(.caption2)
                        .foregroundColor(.gray)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .padding(.vertical, 4)
        } else if case .error(let message) = client.state {
            statusRow(text: message, color: .red, systemImage: "exclamationmark.triangle.fill")
        }
    }

    private func statusRow(text: String, color: Color, systemImage: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: systemImage)
            Text(text)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .font(.footnote)
        .foregroundColor(color)
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(color.opacity(0.12))
        .cornerRadius(10)
    }

    private var connectButton: some View {
        Button(action: connectTapped) {
            HStack(spacing: 8) {
                if client.state.isBusy {
                    ProgressView()
                        .progressViewStyle(CircularProgressViewStyle(tint: .black))
                }
                Text(client.state.isBusy ? "连接中…" : "连接")
                    .font(.headline)
                    .fontWeight(.bold)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 15)
            .background(client.state.isBusy ? Color.cyan.opacity(0.5) : Color.cyan)
            .foregroundColor(.black)
            .cornerRadius(14)
        }
        .buttonStyle(.plain)
        .disabled(client.state.isBusy)
    }

    private var tips: some View {
        VStack(alignment: .leading, spacing: 9) {
            tipRow("wifi", "同一 Wi-Fi 局域网：填 Android 主机 IP（如 192.168.x.x）")
            tipRow("network", "Tailscale 跨网络：填 100.x.x.x 地址")
            tipRow("key", "先在 Android 端开启串流，再输入屏幕上的配对码（连字符可省略）")
            tipRow("lock.open", "协议传输未加密，跨公网请使用 Tailscale")
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.white.opacity(0.04))
        .cornerRadius(14)
    }

    private func tipRow(_ systemImage: String, _ text: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Image(systemName: systemImage)
                .foregroundColor(.gray)
                .frame(width: 18)
            Text(text)
                .font(.footnote)
                .foregroundColor(.gray)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
    }

    private func connectTapped() {
        inputError = nil
        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedPort = port.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedCode = code
            .replacingOccurrences(of: "-", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .uppercased()

        guard !trimmedHost.isEmpty else {
            inputError = "请输入主机地址"
            return
        }
        guard let portValue = UInt16(trimmedPort), portValue > 0 else {
            inputError = "端口无效（1–65535）"
            return
        }
        guard !normalizedCode.isEmpty else {
            inputError = "请输入配对码"
            return
        }

        host = trimmedHost
        port = trimmedPort
        code = normalizedCode
        UserDefaults.standard.set(trimmedHost, forKey: "lancast.host")
        UserDefaults.standard.set(trimmedPort, forKey: "lancast.port")
        UserDefaults.standard.set(normalizedCode, forKey: "lancast.code")
        _ = UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
        client.connect(host: trimmedHost, port: portValue, code: normalizedCode)
    }
}

// MARK: - Streaming page

private struct StreamView: View {
    @ObservedObject var client: LanCastClient
    @State private var showTextInput = false
    @State private var textInput = ""
    @State private var textMode = "append"
    @FocusState private var textFieldFocused: Bool

    var body: some View {
        GeometryReader { geo in
            let barHeight: CGFloat = 56
            // 画幅按 CONFIG 的实际宽高比自动 aspect-fit；旋转/分辨率变化时
            // client.config 更新会驱动这里重新布局。输入面板出现时也避让。
            let bottomInset = barHeight + (showTextInput ? 64 : 0)
            let videoArea = CGSize(width: max(geo.size.width, 1),
                                   height: max(geo.size.height - bottomInset, 1))
            let sourceSize = CGSize(width: CGFloat(client.config?.width ?? 0), height: CGFloat(client.config?.height ?? 0))
            let contentRect = aspectFitRect(content: sourceSize, in: videoArea)

            ZStack(alignment: .topLeading) {
                Color.black

                VideoSurfaceView(client: client)
                    .frame(width: contentRect.width, height: contentRect.height)
                    .position(x: contentRect.midX, y: contentRect.midY)
                    .allowsHitTesting(false)

                TouchOverlayView { phase, point in
                    self.handleTouch(phase: phase, point: point)
                }
                .frame(width: contentRect.width, height: contentRect.height)
                .position(x: contentRect.midX, y: contentRect.midY)

                if sourceSize.width <= 0 || sourceSize.height <= 0 {
                    Text("等待视频参数…")
                        .font(.footnote)
                        .foregroundColor(.gray)
                        .frame(width: geo.size.width, height: videoArea.height, alignment: .center)
                        .allowsHitTesting(false)
                }

                statusOverlay
                    .padding(.horizontal, 10)
                    .padding(.top, 8)

                VStack(spacing: 0) {
                    Spacer(minLength: 0)
                    if showTextInput {
                        textInputPanel
                    }
                    controlBar
                }
                .frame(width: geo.size.width, height: geo.size.height, alignment: .bottom)
            }
        }
        .background(Color.black.ignoresSafeArea())
        .onAppear {
            UIApplication.shared.isIdleTimerDisabled = true
        }
        .onDisappear {
            UIApplication.shared.isIdleTimerDisabled = false
        }
    }

    private var statusOverlay: some View {
        VStack(alignment: .leading, spacing: 2) {
            HStack(spacing: 6) {
                Circle()
                    .fill(Color.green)
                    .frame(width: 7, height: 7)
                Text(statusLine)
                    .font(.system(size: 11, weight: .medium, design: .monospaced))
                    .foregroundColor(.white)
                    .lineLimit(1)
            }
            if let notice = client.notice, !notice.isEmpty {
                Text(notice)
                    .font(.system(size: 11))
                    .foregroundColor(.yellow)
                    .lineLimit(2)
            }
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 5)
        .background(Color.black.opacity(0.55))
        .cornerRadius(8)
        .allowsHitTesting(false)
    }

    private var statusLine: String {
        let width = client.config?.width ?? 0
        let height = client.config?.height ?? 0
        let mbps = client.stats.bytesPerSecond * 8.0 / 1_000_000.0
        let fps = client.stats.videoFPS
        return "已连接 \(width)×\(height) · " + String(format: "%.1f Mbps · %.0f fps", mbps, fps)
    }

    private var textInputPanel: some View {
        HStack(spacing: 8) {
            TextField("输入文字（支持中文）", text: $textInput)
                .focused($textFieldFocused)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled(true)
                .submitLabel(.send)
                .onSubmit { sendText() }
                .font(.system(size: 15))
                .foregroundColor(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 8)
                .background(Color.white.opacity(0.12))
                .cornerRadius(8)

            Button(textMode == "append" ? "追加" : "替换") {
                textMode = (textMode == "append") ? "set" : "append"
            }
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(textMode == "append" ? .white : .orange)
            Button("发送") { sendText() }
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(.cyan)
            Button("删除") { client.sendKey("delete") }
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(.white)
            Button("回车") { client.sendKey("enter") }
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(.white)
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 6)
        .background(Color.black.opacity(0.82))
    }

    private var controlBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                barButton("返回") { client.sendKey("back") }
                barButton("主页") { client.sendKey("home") }
                barButton("最近") { client.sendKey("recents") }
                barButton("通知") { client.sendKey("notifications") }
                barButton("音量−") { client.sendKey("volume_down") }
                barButton("音量＋") { client.sendKey("volume_up") }
                barButton("键盘", tint: showTextInput ? Color.cyan : Color.white) { toggleKeyboard() }
                barButton("断开", tint: .red) { client.disconnect() }
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 8)
        }
        .frame(height: 56)
        .background(Color.black.opacity(0.65))
    }

    private func barButton(_ title: String, tint: Color = .white, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(tint)
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(Color.white.opacity(0.12))
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }

    private func handleTouch(phase: TouchPhase, point: CGPoint) {
        switch phase {
        case .down:
            client.sendTouch("down", x: Double(point.x), y: Double(point.y))
        case .move:
            client.sendTouch("move", x: Double(point.x), y: Double(point.y))
        case .up:
            client.sendTouch("up", x: Double(point.x), y: Double(point.y))
        case .cancel:
            client.sendTouch("cancel", x: 0, y: 0)
        }
    }

    private func sendText() {
        let text = textInput
        guard !text.isEmpty else { return }
        client.sendText(text, mode: textMode)
        textInput = ""
    }

    private func toggleKeyboard() {
        showTextInput.toggle()
        if showTextInput {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) {
                textFieldFocused = true
            }
        } else {
            textFieldFocused = false
            _ = UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
        }
    }
}

// MARK: - Geometry helper

/// 在 container 中按 aspect-fit 计算内容矩形（居中）。
private func aspectFitRect(content: CGSize, in container: CGSize) -> CGRect {
    let containerWidth = max(container.width, 1)
    let containerHeight = max(container.height, 1)
    guard content.width > 0, content.height > 0 else {
        return CGRect(x: containerWidth / 2, y: containerHeight / 2, width: 0, height: 0)
    }
    let scale = min(containerWidth / content.width, containerHeight / content.height)
    let width = content.width * scale
    let height = content.height * scale
    return CGRect(
        x: (containerWidth - width) / 2,
        y: (containerHeight - height) / 2,
        width: width,
        height: height
    )
}
