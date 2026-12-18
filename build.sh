#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"

if [ -z "$SDK_ROOT" ] || [ ! -d "$SDK_ROOT" ]; then
    echo "ERROR: ANDROID_HOME or ANDROID_SDK_ROOT must point to a valid Android SDK." >&2
    exit 1
fi

ANDROID_JAR="${ANDROID_JAR:-$(ls -1 "$SDK_ROOT"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1 || true)}"
D8_JAR="${D8_JAR:-$(ls -1 "$SDK_ROOT"/build-tools/*/lib/d8.jar 2>/dev/null | sort -V | tail -n 1 || true)}"
D8_BIN="${D8_BIN:-$(ls -1 "$SDK_ROOT"/build-tools/*/d8 2>/dev/null | sort -V | tail -n 1 || true)}"

if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "ERROR: android.jar not found under $SDK_ROOT/platforms/" >&2
    exit 1
fi
if [ -z "$D8_JAR" ] && [ -z "$D8_BIN" ]; then
    echo "ERROR: d8 not found under $SDK_ROOT/build-tools/" >&2
    exit 1
fi

BUILD_DIR="$(mktemp -d "${TMPDIR:-/tmp}/lsp_updater_build.XXXXXX")"
trap 'rm -rf "$BUILD_DIR"' EXIT

CLASSES_OUT="$BUILD_DIR/classes"
DEX_OUT="$BUILD_DIR/dex"
mkdir -p "$CLASSES_OUT" "$DEX_OUT"

mapfile -t JAVA_FILES < <(find "$ROOT_DIR/src" -type f -name '*.java' | sort)
echo "Compiling ${#JAVA_FILES[@]} Java files with android.jar: $ANDROID_JAR"
javac --release 11 -encoding UTF-8 -cp "$ANDROID_JAR" -d "$CLASSES_OUT" "${JAVA_FILES[@]}"

mapfile -t CLASS_FILES < <(find "$CLASSES_OUT" -type f -name '*.class' | sort)
echo "Dexing ${#CLASS_FILES[@]} class files..."
if [ -n "$D8_JAR" ] && [ -f "$D8_JAR" ]; then
    java -cp "$D8_JAR" com.android.tools.r8.D8 --release --min-api 29 --lib "$ANDROID_JAR" --output "$DEX_OUT" "${CLASS_FILES[@]}"
else
    "$D8_BIN" --release --min-api 29 --lib "$ANDROID_JAR" --output "$DEX_OUT" "${CLASS_FILES[@]}"
fi

if [ ! -f "$DEX_OUT/classes.dex" ]; then
    echo "ERROR: classes.dex was not produced" >&2
    exit 1
fi

mkdir -p "$ROOT_DIR/module/bin"
cp -f "$DEX_OUT/classes.dex" "$ROOT_DIR/module/bin/lspupdater.dex"

# Enforce LF line endings and executable permissions on module scripts
for rel in module.prop customize.sh service.sh action.sh uninstall.sh bin/lsp-updater bin/lsp-updaterd; do
    fp="$ROOT_DIR/module/$rel"
    if [ -f "$fp" ]; then
        sed -i 's/\r$//' "$fp"
    fi
done
chmod 0755 \
    "$ROOT_DIR/module/customize.sh" \
    "$ROOT_DIR/module/service.sh" \
    "$ROOT_DIR/module/action.sh" \
    "$ROOT_DIR/module/uninstall.sh" \
    "$ROOT_DIR/module/bin/lsp-updater" \
    "$ROOT_DIR/module/bin/lsp-updaterd"
chmod 0644 "$ROOT_DIR/module/bin/lspupdater.dex" "$ROOT_DIR/module/module.prop"

echo "Built DEX: $ROOT_DIR/module/bin/lspupdater.dex ($(wc -c < "$ROOT_DIR/module/bin/lspupdater.dex") bytes)"

if [ "${1:-}" = "--zip" ]; then
    MOD_ID="$(grep '^id=' "$ROOT_DIR/module/module.prop" | head -n 1 | cut -d= -f2- | tr -d '\r')"
    MOD_VC="$(grep '^versionCode=' "$ROOT_DIR/module/module.prop" | head -n 1 | cut -d= -f2- | tr -d '\r')"
    MOD_VER="$(grep '^version=' "$ROOT_DIR/module/module.prop" | head -n 1 | cut -d= -f2- | tr -d '\r')"
    OUT_ZIP="$ROOT_DIR/${MOD_ID}-${MOD_VC}-${MOD_VER}.zip"
    rm -f "$OUT_ZIP"
    (cd "$ROOT_DIR/module" && zip -r9 "$OUT_ZIP" .)
    echo "Built ZIP: $OUT_ZIP ($(wc -c < "$OUT_ZIP") bytes)"
fi
