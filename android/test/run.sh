#!/usr/bin/env bash
# JVM tests for the pure-Java LanCast helpers and the TCP StreamServer (no Android SDK, no network).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="$HERE/../build/test"

if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
    JAVAC="$JAVA_HOME/bin/javac"
    JAVA="$JAVA_HOME/bin/java"
else
    JAVAC="$(command -v javac)"
    JAVA="$(command -v java)"
fi

rm -rf "$OUT"
mkdir -p "$OUT"

COMMON=(
    "$HERE/../src/dev/yg/lancast/ProtocolFrames.java"
    "$HERE/../src/dev/yg/lancast/AuthCrypto.java"
)

# --- pure protocol tests ---
"$JAVAC" -encoding UTF-8 -d "$OUT/protocol" \
    "${COMMON[@]}" \
    "$HERE/ProtocolTest.java"
"$JAVA" -cp "$OUT/protocol" dev.yg.lancast.ProtocolTest

# --- StreamServer integration test (compiled against minimal android/org.json stubs) ---
"$JAVAC" -encoding UTF-8 -d "$OUT/server" \
    "${COMMON[@]}" \
    "$HERE/../src/dev/yg/lancast/StreamServer.java" \
    "$HERE/stubs/android/util/Log.java" \
    "$HERE/stubs/android/os/Process.java" \
    "$HERE/stubs/org/json/JSONObject.java" \
    "$HERE/stubs/org/json/JSONException.java" \
    "$HERE/ServerTest.java"
"$JAVA" -cp "$OUT/server" dev.yg.lancast.ServerTest
