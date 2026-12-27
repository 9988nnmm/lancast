#!/usr/bin/env bash
# LanCast iOS 未签名 IPA 构建脚本（真机 arm64）。
# 必须运行在 macOS + Xcode（含 iphoneos SDK 与 swiftc）环境，例如 GitHub Actions 的 macos runner。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

APP_NAME="LanCast"
MIN_IOS="15.0"
BUILD_DIR="$SCRIPT_DIR/build"
APP_DIR="$BUILD_DIR/$APP_NAME.app"
IPA_STAGE="$BUILD_DIR/ipa"
IPA_PATH="$BUILD_DIR/LanCast-ios-unsigned.ipa"

if ! command -v xcrun >/dev/null 2>&1; then
  echo "error: 未找到 xcrun；请在 macOS + Xcode 环境中运行本脚本" >&2
  exit 1
fi

SDK_PATH="$(xcrun --sdk iphoneos --show-sdk-path)"

if [ ! -d "$SDK_PATH" ]; then
  echo "error: 未找到 iphoneos SDK，请安装 Xcode 并执行: sudo xcode-select -s /Applications/Xcode.app" >&2
  exit 1
fi

if ! xcrun --sdk iphoneos --find swiftc >/dev/null 2>&1; then
  echo "error: iphoneos SDK 中没有 swiftc，请检查 Xcode 安装是否完整" >&2
  exit 1
fi

SWIFTC=( xcrun --sdk iphoneos swiftc )

shopt -s nullglob
SOURCES=( "$SCRIPT_DIR"/Sources/*.swift )
if [ "${#SOURCES[@]}" -eq 0 ]; then
  echo "error: 未找到 Sources/*.swift" >&2
  exit 1
fi

echo "==> SDK: $SDK_PATH"
echo "==> 源文件: ${#SOURCES[@]} 个"

rm -rf "$APP_DIR" "$IPA_STAGE" "$IPA_PATH"
mkdir -p "$APP_DIR"

# 无第三方依赖、无 storyboard、无 asset catalog（图标可选）。-parse-as-library 让 @main 生效。
"${SWIFTC[@]}" \
  -swift-version 5 \
  -target "arm64-apple-ios${MIN_IOS}" \
  -sdk "$SDK_PATH" \
  -parse-as-library \
  -emit-executable \
  -O \
  -module-name "$APP_NAME" \
  -o "$APP_DIR/$APP_NAME" \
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

cp "$SCRIPT_DIR/Info.plist" "$APP_DIR/Info.plist"
plutil -lint "$APP_DIR/Info.plist" >/dev/null

# ad-hoc 自签（仅让 bundle 结构完整；真机安装需要用户自备 Apple ID 重新签名）。
codesign --force --sign - --timestamp=none "$APP_DIR"

mkdir -p "$IPA_STAGE/Payload"
cp -R "$APP_DIR" "$IPA_STAGE/Payload/"
( cd "$IPA_STAGE" && zip -qry "$IPA_PATH" Payload )

echo "==> 产物: $IPA_PATH"
file "$APP_DIR/$APP_NAME" || true
codesign -dv "$APP_DIR" 2>&1 || true
ls -lh "$IPA_PATH" || true
