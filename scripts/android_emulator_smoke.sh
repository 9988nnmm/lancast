#!/usr/bin/env bash
# Android 模拟器冒烟（由 CI 的 android-emulator-runner 调用）：
# 安装 APK，授予基础权限并启动 MainActivity，确认前台运行、无崩溃，保存截图与 crash 日志。
set -euo pipefail

APK="${1:-${APK:-emulator/apk/LanCast-android.apk}}"
OUT_DIR="${2:-screenshots}"
mkdir -p "$OUT_DIR"

echo "APK=$APK"
ls -lh "$APK"
adb wait-for-device
adb shell getprop sys.boot_completed | tr -d '\r'
adb shell getprop ro.build.version.release | tr -d '\r'

adb install -r "$APK"
# 危险权限可以先授予；App 真正开始录屏仍需用户点击并同意系统弹窗（此处不启动采集）。
adb shell pm grant dev.yg.lancast android.permission.POST_NOTIFICATIONS 2>/dev/null || true
adb shell pm grant dev.yg.lancast android.permission.RECORD_AUDIO 2>/dev/null || true

adb logcat -c || true
adb shell am start -W -n dev.yg.lancast/.MainActivity | tee "$OUT_DIR/am-start.txt"
sleep 4

PID="$(adb shell pidof dev.yg.lancast | tr -d '\r' | tr -d '\n')"
echo "pid=$PID"
if [ -z "$PID" ]; then
  echo "error: dev.yg.lancast is not running after launch" >&2
  adb logcat -d -t 300 | tail -n 120 || true
  exit 1
fi

adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" | head -n 6 || true
adb exec-out screencap -p > "$OUT_DIR/android-main.png"
SIZE="$(wc -c < "$OUT_DIR/android-main.png")"
echo "screenshot bytes=$SIZE"
if [ "$SIZE" -lt 5000 ]; then
  echo "error: Android screenshot suspiciously small" >&2
  exit 1
fi

# 过滤掉旧日志（logcat -c 已清），若包含本包的 FATAL EXCEPTION 则失败
adb logcat -d -v brief -t 1000 > "$OUT_DIR/android-logcat.txt" || true
if grep -n -E "FATAL EXCEPTION|Process: dev\.yg\.lancast|AndroidRuntime: .*dev\.yg\.lancast" "$OUT_DIR/android-logcat.txt"; then
  echo "error: crash found in logcat" >&2
  exit 1
fi

echo "==> Android emulator smoke PASS pid=$PID"
