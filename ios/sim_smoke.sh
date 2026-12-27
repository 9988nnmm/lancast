#!/usr/bin/env bash
# 在 macOS 上编译一个 iOS 模拟器版 LanCast 并启动，验证 App 能完成启动、显示首屏。
# 仅用于 CI 冒烟；不上传 App Store，产物截图保存在 artifacts/ios-simulator.png。
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$HERE"

SDK_PATH="$(xcrun --sdk iphonesimulator --show-sdk-path)"
ARCH="$(uname -m)"
BUILD_DIR="$HERE/build-sim"
APP_DIR="$BUILD_DIR/LanCast.app"
ART_DIR="$HERE/artifacts"
mkdir -p "$APP_DIR" "$ART_DIR"

echo "==> simulator SDK: $SDK_PATH"
echo "==> target: ${ARCH}-apple-ios15.0-simulator"

shopt -s nullglob
SOURCES=( "$HERE"/Sources/*.swift )

xcrun --sdk iphonesimulator swiftc \
  -swift-version 5 \
  -target "${ARCH}-apple-ios15.0-simulator" \
  -sdk "$SDK_PATH" \
  -parse-as-library \
  -emit-executable \
  -O \
  -module-name LanCast \
  -o "$APP_DIR/LanCast" \
  "${SOURCES[@]}" \
  -framework UIKit \
  -framework SwiftUI \
  -framework Foundation \
  -framework AVFoundation \
  -framework VideoToolbox \
  -framework CoreMedia \
  -framework CoreVideo \
  -framework Network \
  -framework CryptoKit \
  -framework Combine \
  -framework QuartzCore

cp "$HERE/Info.plist" "$APP_DIR/Info.plist"

# 改为模拟器 bundle 平台标记；否则 simctl install 会拒绝安装。
plutil -replace CFBundleSupportedPlatforms -json '["iPhoneSimulator"]' "$APP_DIR/Info.plist"
plutil -replace DTPlatformName -string "iphonesimulator" "$APP_DIR/Info.plist"
SDK_VER="$(xcrun --sdk iphonesimulator --show-sdk-version)"
plutil -replace DTSDKName -string "iphonesimulator${SDK_VER}" "$APP_DIR/Info.plist"
plutil -lint "$APP_DIR/Info.plist"

codesign --force --sign - --timestamp=none "$APP_DIR"

# 选一个最新的可用 iPhone 模拟器
UDID="$(python3 - <<'PY'
import json, subprocess
data = json.loads(subprocess.check_output(["xcrun", "simctl", "list", "devices", "available", "-j"]))
cands = []
for runtime, devices in data.get("devices", {}).items():
    if "iOS" not in runtime:
        continue
    for d in devices:
        if d.get("isAvailable") and "iPhone" in d.get("name", ""):
            cands.append((runtime, d["name"], d["udid"]))
if not cands:
    raise SystemExit("no available iPhone simulator found")
cands.sort(key=lambda x: x[0])
runtime, name, udid = cands[-1]
print(udid)
PY
)"

if [ -z "$UDID" ]; then
  echo "error: could not determine an available iPhone simulator UDID" >&2
  xcrun simctl list devices available || true
  exit 1
fi

echo "==> boot simulator $UDID"
xcrun simctl boot "$UDID" 2>/dev/null || true
# 打开 Simulator.app，保证模拟器设备真正启动（headless bootstatus 在部分 runner 上较慢）。
open -a Simulator --args -CurrentDeviceUDID "$UDID" || true
xcrun simctl bootstatus "$UDID" -b

echo "==> install and launch"
xcrun simctl install "$UDID" "$APP_DIR"
LAUNCH_OUT="$(xcrun simctl launch "$UDID" dev.yg.lancast 2>&1)"
echo "$LAUNCH_OUT"
PID="$(echo "$LAUNCH_OUT" | sed -n 's/.*dev\.yg\.lancast: \([0-9][0-9]*\).*/\1/p')"
if [ -z "$PID" ]; then
  echo "error: launch did not return a pid" >&2
  exit 1
fi

SHOT="$ART_DIR/ios-simulator.png"
echo "==> waiting for app to draw a non-black first frame"
DRAWN=0
for attempt in 1 2 3 4 5 6 7 8; do
  sleep 2
  if ! kill -0 "$PID" 2>/dev/null; then
    echo "error: LanCast exited during startup (attempt $attempt)" >&2
    xcrun simctl spawn "$UDID" log show --last 2m --predicate 'process == "LanCast"' --style compact 2>/dev/null | tail -n 120 || true
    exit 1
  fi
  xcrun simctl io "$UDID" screenshot "$SHOT"
  SIZE="$(stat -f%z "$SHOT")"
  echo "attempt=$attempt screenshot bytes=$SIZE"
  if [ "$SIZE" -ge 5000 ] && python3 "$HERE/../scripts/check_screenshot.py" "$SHOT" --min-bright 0.02; then
    DRAWN=1
    break
  fi
done

if [ "$DRAWN" -ne 1 ]; then
  echo "error: app is alive but never drew a visible screen (black screen?)" >&2
  xcrun simctl spawn "$UDID" log show --last 2m --predicate 'process == "LanCast"' --style compact 2>/dev/null | tail -n 120 || true
  exit 1
fi

echo "==> iOS simulator smoke PASS"
