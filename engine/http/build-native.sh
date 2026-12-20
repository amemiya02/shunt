#!/usr/bin/env bash
# Builds the Rust engine (engine/http/rust) as release shared libraries for Android and places them in
# src/main/jniLibs/<abi>/libshunt_http.so. Invoked by Gradle (task :engine:http:buildRustNative) before
# preBuild, and usable by hand.
#
# Environment:
#   ANDROID_NDK_HOME  NDK to link with (default: the r29 NDK of the Homebrew command-line tools)
#   SHUNT_ABIS        space-separated ABIs (default: "arm64-v8a armeabi-v7a x86_64")
#   CARGO             cargo binary (default: cargo on PATH, then ~/.cargo/bin/cargo)
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CRATE="$HERE/rust"
OUT="$HERE/src/main/jniLibs"
MIN_SDK=26

export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-/opt/homebrew/share/android-commandlinetools/ndk/29.0.14206865}"
export PATH="$HOME/.cargo/bin:$PATH"
CARGO="${CARGO:-cargo}"
read -r -a ABIS <<< "${SHUNT_ABIS:-arm64-v8a armeabi-v7a x86_64}"

die() { echo "build-native.sh: $*" >&2; exit 1; }

command -v "$CARGO" >/dev/null 2>&1 || die "cargo not found; install Rust from https://rustup.rs"
"$CARGO" ndk --version >/dev/null 2>&1 || die "cargo-ndk not found; run: cargo install cargo-ndk"
[ -d "$ANDROID_NDK_HOME" ] || die "Android NDK not found at $ANDROID_NDK_HOME (set ANDROID_NDK_HOME)"

targets=()
for abi in "${ABIS[@]}"; do
  case "$abi" in
    arm64-v8a) triple=aarch64-linux-android ;;
    armeabi-v7a) triple=armv7-linux-androideabi ;;
    x86_64) triple=x86_64-linux-android ;;
    x86) triple=i686-linux-android ;;
    *) die "unknown ABI $abi" ;;
  esac
  if command -v rustup >/dev/null 2>&1 && ! rustup target list --installed | grep -qx "$triple"; then
    die "Rust target $triple missing; run: rustup target add $triple"
  fi
  targets+=(-t "$abi")
done

# .cargo/config.toml (16 KB page alignment flags) is discovered from the working directory.
cd "$CRATE"
"$CARGO" ndk "${targets[@]}" --platform "$MIN_SDK" -o "$OUT" build --release --locked -p shunt_http

# Verify every LOAD segment is aligned for 16 KB page devices.
READELF="$(ls "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-readelf 2>/dev/null | head -n1 || true)"
if [ -n "$READELF" ]; then
  for abi in "${ABIS[@]}"; do
    so="$OUT/$abi/libshunt_http.so"
    [ -f "$so" ] || die "missing $so"
    if "$READELF" -lW "$so" | awk '$1 == "LOAD" { print $NF }' | grep -qvE '^0x(4000|8000|10000)$'; then
      die "$so has LOAD segments aligned below 16 KB"
    fi
  done
fi
echo "build-native.sh: built ${ABIS[*]} into $OUT"
