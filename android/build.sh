#!/usr/bin/env bash
# LanCast Android host APK — dependency-free build (no Gradle, no network).
#
# Pipeline:
#   aapt2 compile -> aapt2 link (R.java + base APK) -> javac -> d8 -> add classes.dex
#   -> zipalign -> apksigner sign -> verify
#
# Requirements: bash, JDK (javac/keytool/java), Android SDK build-tools + android.jar.
# Works in the Tdsh Android container and on GitHub ubuntu runners.
#
# The keystore under keystore/lancast.jks is a LOCAL SELF-SIGNED DEBUG KEY
# (storepass/keypass: lancast123, alias: lancast). Do not use it for production.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD="$HERE/build"
LOCAL_SDK="/sdcard/dsh/apkwork/sdk"
APK_NAME="LanCast-android.apk"
KEYSTORE="$HERE/keystore/lancast.jks"
KS_ALIAS="lancast"
KS_PASS="lancast123"

log() { printf '\n==> %s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------------------
# Locate JDK tools
# ---------------------------------------------------------------------------
find_jdk_tool() {
    local name="$1"
    if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/$name" ]]; then
        printf '%s\n' "$JAVA_HOME/bin/$name"
        return 0
    fi
    if command -v "$name" >/dev/null 2>&1; then
        command -v "$name"
        return 0
    fi
    return 1
}

JAVAC="$(find_jdk_tool javac || true)"
JAVA="$(find_jdk_tool java || true)"
KEYTOOL="$(find_jdk_tool keytool || true)"
[[ -n "$JAVAC" ]] || die "javac not found (install a JDK and/or set JAVA_HOME)"
[[ -n "$JAVA" ]] || die "java not found (install a JDK and/or set JAVA_HOME)"
if [[ -z "$KEYTOOL" ]]; then
    die "keytool not found (install a JDK and/or set JAVA_HOME)"
fi

# ---------------------------------------------------------------------------
# Locate android.jar: local -> $ANDROID_HOME/platforms/android-34 -> highest platform
# ---------------------------------------------------------------------------
ANDROID_JAR=""
for candidate in \
    "$LOCAL_SDK/p/android-34/android.jar" \
    "${ANDROID_HOME:-}/platforms/android-34/android.jar" \
    "${ANDROID_SDK_ROOT:-}/platforms/android-34/android.jar"; do
    if [[ -n "$candidate" && -f "$candidate" ]]; then
        ANDROID_JAR="$candidate"
        break
    fi
done
if [[ -z "$ANDROID_JAR" ]]; then
    for root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/usr/lib/android-sdk"; do
        [[ -n "$root" && -d "$root/platforms" ]] || continue
        highest="$(ls -1 "$root/platforms" 2>/dev/null | grep -E '^android-[0-9]+(\.[0-9]+)?$' | sort -V | tail -n 1 || true)"
        if [[ -n "$highest" && -f "$root/platforms/$highest/android.jar" ]]; then
            ANDROID_JAR="$root/platforms/$highest/android.jar"
            break
        fi
    done
fi
[[ -n "$ANDROID_JAR" && -f "$ANDROID_JAR" ]] || die "android.jar not found (set ANDROID_HOME to an SDK with platforms/android-34)"
log "android.jar: $ANDROID_JAR"

# ---------------------------------------------------------------------------
# Locate build-tools: highest version under $ANDROID_HOME/build-tools, then Debian dir
# ---------------------------------------------------------------------------
BT_DIR=""
for root in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    [[ -n "$root" && -d "$root/build-tools" ]] || continue
    highest="$(ls -1 "$root/build-tools" 2>/dev/null | sort -V | tail -n 1 || true)"
    if [[ -n "$highest" && -d "$root/build-tools/$highest" ]]; then
        BT_DIR="$root/build-tools/$highest"
        break
    fi
done
if [[ -z "$BT_DIR" ]]; then
    for candidate in /usr/lib/android-sdk/build-tools/debian /usr/lib/android-sdk/build-tools/*; do
        if [[ -d "$candidate" ]]; then
            BT_DIR="$candidate"
            break
        fi
    done
fi
log "build-tools: ${BT_DIR:-<PATH only>}"

# aapt2
AAPT2=""
for candidate in "${BT_DIR:+$BT_DIR/aapt2}" "$(command -v aapt2 2>/dev/null || true)" "/usr/bin/aapt2"; do
    if [[ -n "$candidate" && -x "$candidate" ]]; then
        AAPT2="$candidate"
        break
    fi
done
[[ -n "$AAPT2" ]] || die "aapt2 not found"
log "aapt2: $AAPT2"

# zipalign
ZIPALIGN=""
for candidate in "${BT_DIR:+$BT_DIR/zipalign}" "$(command -v zipalign 2>/dev/null || true)" "/usr/bin/zipalign"; do
    if [[ -n "$candidate" && -x "$candidate" ]]; then
        ZIPALIGN="$candidate"
        break
    fi
done
[[ -n "$ZIPALIGN" ]] || die "zipalign not found"
log "zipalign: $ZIPALIGN"

# apksigner (binary wrapper or jar)
APKSIGNER=()
for candidate in "${BT_DIR:+$BT_DIR/apksigner}" "$(command -v apksigner 2>/dev/null || true)" "/usr/bin/apksigner"; do
    if [[ -n "$candidate" && -x "$candidate" ]]; then
        APKSIGNER=("$candidate")
        break
    fi
done
if [[ ${#APKSIGNER[@]} -eq 0 && -n "$BT_DIR" && -f "$BT_DIR/apksigner.jar" ]]; then
    APKSIGNER=("$JAVA" -jar "$BT_DIR/apksigner.jar")
fi
[[ ${#APKSIGNER[@]} -gt 0 ]] || die "apksigner not found"
log "apksigner: ${APKSIGNER[*]}"

# d8: build-tools d8 -> local r8.jar -> d8 on PATH -> build-tools lib/d8.jar
D8=()
if [[ -n "$BT_DIR" && -x "$BT_DIR/d8" ]]; then
    D8=("$BT_DIR/d8")
elif [[ -f "$LOCAL_SDK/r8.jar" ]]; then
    D8=("$JAVA" -cp "$LOCAL_SDK/r8.jar" com.android.tools.r8.D8)
elif command -v d8 >/dev/null 2>&1; then
    D8=("$(command -v d8)")
elif [[ -n "$BT_DIR" && -f "$BT_DIR/lib/d8.jar" ]]; then
    D8=("$JAVA" -cp "$BT_DIR/lib/d8.jar" com.android.tools.r8.D8)
else
    die "d8 not found (need build-tools d8 or $LOCAL_SDK/r8.jar)"
fi
log "d8: ${D8[*]}"

# ---------------------------------------------------------------------------
# Clean build dir
# ---------------------------------------------------------------------------
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

# ---------------------------------------------------------------------------
# 1. Resources -> compiled resource archive
# ---------------------------------------------------------------------------
log "aapt2 compile"
"$AAPT2" compile --dir "$HERE/res" -o "$BUILD/res.zip"

# ---------------------------------------------------------------------------
# 2. Link resources: base APK + R.java
# ---------------------------------------------------------------------------
log "aapt2 link"
"$AAPT2" link \
    -o "$BUILD/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$HERE/AndroidManifest.xml" \
    --java "$BUILD/gen" \
    --min-sdk-version 29 \
    --target-sdk-version 34 \
    --version-code 1 \
    --version-name 1.0 \
    --auto-add-overlay \
    "$BUILD/res.zip"

# ---------------------------------------------------------------------------
# 3. javac (Java 11 source/target, framework classes from android.jar)
# ---------------------------------------------------------------------------
log "javac"
mapfile -t JAVA_SOURCES < <(find "$HERE/src" "$BUILD/gen" -name '*.java' -print | sort)
"$JAVAC" -source 11 -target 11 -encoding UTF-8 -Xlint:-options \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD/classes" \
    "${JAVA_SOURCES[@]}"

# ---------------------------------------------------------------------------
# 4. d8 -> classes.dex
# ---------------------------------------------------------------------------
log "d8"
mapfile -t CLASS_FILES < <(find "$BUILD/classes" -name '*.class' -print | sort)
[[ ${#CLASS_FILES[@]} -gt 0 ]] || die "no class files produced"
"${D8[@]}" --min-api 29 --lib "$ANDROID_JAR" --output "$BUILD/dex" "${CLASS_FILES[@]}"
[[ -f "$BUILD/dex/classes.dex" ]] || die "d8 did not produce classes.dex"

# ---------------------------------------------------------------------------
# 5. Add classes.dex to the APK (aapt2 link only emits resources/manifest)
# ---------------------------------------------------------------------------
log "add classes.dex"
python3 - "$BUILD/base.apk" "$BUILD/dex/classes.dex" "$BUILD/unsigned.apk" <<'PY'
import shutil
import sys
import zipfile

base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
shutil.copyfile(base, out)
with zipfile.ZipFile(out, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(dex, "classes.dex")
with zipfile.ZipFile(out) as z:
    names = z.namelist()
    if "classes.dex" not in names:
        raise SystemExit("classes.dex missing after injection")
    if "resources.arsc" not in names:
        raise SystemExit("resources.arsc missing in base APK")
    info = z.getinfo("resources.arsc")
    if info.compress_type != zipfile.ZIP_STORED:
        print("note: resources.arsc is compressed by aapt2; it will be stored uncompressed")
print("classes.dex bytes:", __import__("os").path.getsize(dex))
PY

# ---------------------------------------------------------------------------
# 6. zipalign (4-byte, page-align stored entries; resources.arsc must be STORED)
# ---------------------------------------------------------------------------
log "zipalign"
# If aapt2 compressed resources.arsc, rewrite it as STORED so targetSdk 30+ can load it.
python3 - "$BUILD/unsigned.apk" "$BUILD/unsigned-stored.apk" <<'PY'
import shutil
import sys
import zipfile

src, dst = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as zin:
    arsc = zin.getinfo("resources.arsc")
    if arsc.compress_type == zipfile.ZIP_STORED:
        shutil.copyfile(src, dst)
    else:
        with zipfile.ZipFile(dst, "w") as zout:
            for info in zin.infolist():
                data = zin.read(info.filename)
                zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
                zi.external_attr = info.external_attr
                zi.internal_attr = info.internal_attr
                zi.create_system = info.create_system
                if info.filename == "resources.arsc" or info.filename.endswith(".so") or info.filename.startswith("META-INF/"):
                    zi.compress_type = zipfile.ZIP_STORED
                else:
                    zi.compress_type = zipfile.ZIP_DEFLATED
                zout.writestr(zi, data)
PY
"$ZIPALIGN" -f -p 4 "$BUILD/unsigned-stored.apk" "$BUILD/aligned.apk"

# ---------------------------------------------------------------------------
# 7. Keystore (local self-signed debug key) + apksigner
# ---------------------------------------------------------------------------
if [[ ! -f "$KEYSTORE" ]]; then
    log "generate local debug keystore: $KEYSTORE"
    mkdir -p "$(dirname "$KEYSTORE")"
    "$KEYTOOL" -genkeypair -noprompt \
        -keystore "$KEYSTORE" \
        -storetype PKCS12 \
        -alias "$KS_ALIAS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$KS_PASS" -keypass "$KS_PASS" \
        -dname "CN=LanCast" >/dev/null
    echo "    NOTE: this is a self-signed debug key for local sideloading only (password: $KS_PASS)."
fi

log "apksigner sign"
"${APKSIGNER[@]}" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KS_ALIAS" \
    --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KS_PASS" \
    --min-sdk-version 29 \
    --v1-signing-enabled false \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --out "$BUILD/$APK_NAME" \
    "$BUILD/aligned.apk"

# ---------------------------------------------------------------------------
# 8. Verify
# ---------------------------------------------------------------------------
log "verify: apksigner"
"${APKSIGNER[@]}" verify --verbose --print-certs "$BUILD/$APK_NAME"

log "verify: badging"
if ! "$AAPT2" dump badging "$BUILD/$APK_NAME" > "$BUILD/badging.txt" 2>/dev/null; then
    if command -v aapt >/dev/null 2>&1; then
        aapt dump badging "$BUILD/$APK_NAME" > "$BUILD/badging.txt"
    else
        die "cannot dump badging (no working aapt2/aapt dump)"
    fi
fi
grep -E "^(package:|sdkVersion:|targetSdkVersion:|uses-permission:|launchable-activity:|application-label:)" "$BUILD/badging.txt" || true
echo "--- services / activities in manifest ---"
"$AAPT2" dump xmltree "$BUILD/$APK_NAME" --file AndroidManifest.xml 2>/dev/null \
    | grep -E "E: (activity|service|uses-permission)|A: android:name\(0x01010003\)=\"(dev\.yg\.lancast\.|android\.permission\.)|foregroundServiceType|android:exported" || true

log "verify: APK contents"
python3 - "$BUILD/$APK_NAME" <<'PY'
import sys
import zipfile

apk = sys.argv[1]
with zipfile.ZipFile(apk) as z:
    names = z.namelist()
    dex = [n for n in names if n == "classes.dex" or (n.startswith("classes") and n.endswith(".dex"))]
    arsc = z.getinfo("resources.arsc")
    print("entries:", len(names), "| dex:", dex, "| resources.arsc stored:", arsc.compress_type == zipfile.ZIP_STORED)
    if "classes.dex" not in names:
        raise SystemExit("classes.dex missing")
    if arsc.compress_type != zipfile.ZIP_STORED:
        raise SystemExit("resources.arsc must be STORED")
PY

printf '\nBUILD OK: %s\n' "$BUILD/$APK_NAME"
ls -l "$BUILD/$APK_NAME"
