#!/usr/bin/env bash
set -euo pipefail

# Verify 16 KB page-size compatibility for an arm64-v8a APK:
#   1. zipalign -c -P 16 -v 4
#   2. Every lib/arm64-v8a/*.so is stored uncompressed (STORED)
#   3. Every PT_LOAD segment in every lib/arm64-v8a/*.so has p_align >= 0x4000 (16384)
#
# Usage:
#   bash tools/verify_16kb.sh <path-to-apk> [--summary-out <markdown-file>]

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <path-to-apk> [--summary-out <markdown-file>]" >&2
  exit 2
fi

APK_PATH="$1"
shift
if command -v cygpath >/dev/null 2>&1; then
  APK_PATH=$(cygpath -u "$APK_PATH")
fi

SUMMARY_OUT=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --summary-out)
      SUMMARY_OUT="${2:-}"
      shift 2
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
done

if [[ ! -f "$APK_PATH" ]]; then
  echo "ERROR: APK not found: $APK_PATH" >&2
  exit 1
fi

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -n "$SDK_ROOT" ]] && command -v cygpath >/dev/null 2>&1; then
  SDK_ROOT=$(cygpath -u "$SDK_ROOT")
fi

find_zipalign() {
  if command -v zipalign >/dev/null 2>&1; then
    command -v zipalign
    return 0
  fi
  if [[ -n "$SDK_ROOT" && -d "$SDK_ROOT/build-tools" ]]; then
    local candidate
    candidate=$(find "$SDK_ROOT/build-tools" -maxdepth 3 \( -name zipalign -o -name zipalign.exe \) 2>/dev/null | sort -V | tail -n 1 || true)
    if [[ -n "$candidate" ]]; then
      echo "$candidate"
      return 0
    fi
  fi
  return 1
}

find_readelf() {
  if [[ -n "$SDK_ROOT" && -d "$SDK_ROOT/ndk" ]]; then
    local candidate
    candidate=$(find "$SDK_ROOT/ndk" -maxdepth 8 \( -name llvm-readelf -o -name llvm-readelf.exe \) 2>/dev/null | sort -V | tail -n 1 || true)
    if [[ -n "$candidate" ]]; then
      echo "$candidate"
      return 0
    fi
  fi
  if command -v llvm-readelf >/dev/null 2>&1; then
    command -v llvm-readelf
    return 0
  fi
  if command -v readelf >/dev/null 2>&1; then
    command -v readelf
    return 0
  fi
  return 1
}

ZIPALIGN_BIN=$(find_zipalign || true)
READELF_BIN=$(find_readelf || true)

if [[ -z "$ZIPALIGN_BIN" ]]; then
  echo "ERROR: zipalign not found in PATH or ANDROID_HOME/build-tools" >&2
  exit 1
fi
if [[ -z "$READELF_BIN" ]]; then
  echo "ERROR: llvm-readelf / readelf not found in ANDROID_HOME/ndk or PATH" >&2
  exit 1
fi

echo "==> APK: $APK_PATH"
echo "==> zipalign: $ZIPALIGN_BIN"
echo "==> readelf:  $READELF_BIN"

echo "==> [1/3] Checking 16 KB ZIP alignment (zipalign -c -P 16 -v 4)..."
if ! "$ZIPALIGN_BIN" -c -P 16 -v 4 "$APK_PATH" >/dev/null; then
  echo "ERROR: zipalign -c -P 16 check FAILED for $APK_PATH" >&2
  "$ZIPALIGN_BIN" -c -P 16 -v 4 "$APK_PATH" | tail -n 30 >&2 || true
  exit 1
fi
echo "OK: zipalign -P 16 passed."

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT

echo "==> [2/3] Checking native library compression (STORED)..."
UNZIP_LIST=$(unzip -v "$APK_PATH" 'lib/arm64-v8a/*.so' 2>/dev/null || true)
if [[ -z "$UNZIP_LIST" ]] || ! echo "$UNZIP_LIST" | grep -q 'lib/arm64-v8a/.*\.so'; then
  echo "ERROR: No lib/arm64-v8a/*.so entries found in $APK_PATH" >&2
  exit 1
fi

COMPRESSED_LIBS=$(echo "$UNZIP_LIST" | awk '$NF ~ /^lib\/arm64-v8a\/.*\.so$/ && $2 != "Stored" { print $NF " (" $2 ")" }')
if [[ -n "$COMPRESSED_LIBS" ]]; then
  echo "ERROR: Found compressed arm64-v8a native libraries (must be Stored for 16 KB mmap & LSPosed):" >&2
  echo "$COMPRESSED_LIBS" >&2
  exit 1
fi
echo "OK: All arm64-v8a native libraries are Stored (uncompressed)."

echo "==> [3/3] Checking ELF PT_LOAD alignment (>= 0x4000)..."
unzip -q -o "$APK_PATH" 'lib/arm64-v8a/*.so' -d "$TMP_DIR"

FAIL_COUNT=0
LIB_COUNT=0
TABLE_ROWS=""

while IFS= read -r so_file; do
  [[ -z "$so_file" ]] && continue
  LIB_COUNT=$((LIB_COUNT + 1))
  SO_NAME=$(basename "$so_file")

  LOAD_ALIGNS=$("$READELF_BIN" -lW "$so_file" | awk '$1 == "LOAD" { print $NF }')
  if [[ -z "$LOAD_ALIGNS" ]]; then
    echo "ERROR: No PT_LOAD segments found in $SO_NAME" >&2
    FAIL_COUNT=$((FAIL_COUNT + 1))
    continue
  fi

  MIN_ALIGN_DEC=0
  MIN_ALIGN_HEX=""
  SO_OK=1
  while IFS= read -r align_token; do
    [[ -z "$align_token" ]] && continue
    align_dec=$((align_token))
    if [[ $MIN_ALIGN_DEC -eq 0 || $align_dec -lt $MIN_ALIGN_DEC ]]; then
      MIN_ALIGN_DEC=$align_dec
      MIN_ALIGN_HEX=$(printf '0x%x' "$align_dec")
    fi
    if (( align_dec < 16384 )); then
      SO_OK=0
    fi
  done <<< "$LOAD_ALIGNS"

  if [[ $SO_OK -eq 1 ]]; then
    printf "  [PASS] %-34s min p_align = %s\n" "$SO_NAME" "$MIN_ALIGN_HEX"
    TABLE_ROWS="${TABLE_ROWS}| \`${SO_NAME}\` | \`${MIN_ALIGN_HEX}\` | PASS |\n"
  else
    printf "  [FAIL] %-34s min p_align = %s (< 0x4000)\n" "$SO_NAME" "$MIN_ALIGN_HEX" >&2
    TABLE_ROWS="${TABLE_ROWS}| \`${SO_NAME}\` | \`${MIN_ALIGN_HEX}\` | FAIL |\n"
    FAIL_COUNT=$((FAIL_COUNT + 1))
  fi
done < <(find "$TMP_DIR/lib/arm64-v8a" -maxdepth 1 -name '*.so' | sort)

if [[ $LIB_COUNT -eq 0 ]]; then
  echo "ERROR: No arm64-v8a .so files extracted." >&2
  exit 1
fi

APK_NAME=$(basename "$APK_PATH")
APK_SIZE=$(wc -c < "$APK_PATH" | tr -d '[:space:]')
if command -v sha256sum >/dev/null 2>&1; then
  APK_SHA256=$(sha256sum "$APK_PATH" | awk '{gsub(/^\\/, "", $1); print toupper($1)}')
else
  APK_SHA256=$(shasum -a 256 "$APK_PATH" | awk '{print toupper($1)}')
fi

echo "==> Verified $LIB_COUNT arm64-v8a libraries."
echo "==> File:   $APK_NAME"
echo "==> Size:   $APK_SIZE bytes"
echo "==> SHA256: $APK_SHA256"

if [[ -n "$SUMMARY_OUT" ]]; then
  {
    echo "### 16 KB 对齐与产物校验"
    echo ""
    echo "- 文件名：\`${APK_NAME}\`"
    echo "- 大小：${APK_SIZE} 字节"
    echo "- SHA-256：\`${APK_SHA256}\`"
    echo "- ZIP 16 KB 对齐：\`zipalign -c -P 16 -v 4\` 通过"
    echo "- 原生库存储方式：全部 \`Stored\`（未压缩）"
    echo ""
    echo "| arm64-v8a 原生库 | 最小 \`PT_LOAD p_align\` | 结果 |"
    echo "| --- | --- | --- |"
    printf "%b" "$TABLE_ROWS"
  } > "$SUMMARY_OUT"
fi

if [[ $FAIL_COUNT -gt 0 ]]; then
  echo "ERROR: $FAIL_COUNT native library(ies) failed 16 KB alignment verification." >&2
  exit 1
fi

echo "SUCCESS: APK passed all 16 KB alignment checks."
