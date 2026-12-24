#!/usr/bin/env bash
# Builds native/iroh into libteluma_iroh.so for the APK's ABIs, in app/build/iroh-jniLibs/<abi>/ (what Gradle
# packages when teluma.iroh is on: the app's preBuild runs this script, see app/build.gradle.kts).
#
#   scripts/build-iroh.sh [abi...]      default: arm64-v8a armeabi-v7a x86_64 x86
#
# Needs rustup (native/iroh/rust-toolchain.toml picks the toolchain and installs the Android targets), cargo-ndk
# (`cargo install cargo-ndk --version 4.1.2 --locked`) and the NDK (ANDROID_NDK_HOME, or the newest
# $ANDROID_HOME/ndk/*). Release profile: LTO, opt-level z, stripped, panic=unwind (native/iroh/Cargo.toml).
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
CRATE="$ROOT/native/iroh"
OUT="$ROOT/app/build/iroh-jniLibs"
ABIS=("$@")
[ ${#ABIS[@]} -gt 0 ] || ABIS=(arm64-v8a armeabi-v7a x86_64 x86)

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    if [ -z "$SDK" ] && [ -f "$ROOT/local.properties" ]; then
        SDK=$(sed -n 's/^sdk\.dir=//p' "$ROOT/local.properties")
    fi
    NDK=$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -1 || true)
    [ -n "$NDK" ] || { echo "build-iroh: no NDK (set ANDROID_NDK_HOME or install one under \$ANDROID_HOME/ndk)" >&2; exit 1; }
    export ANDROID_NDK_HOME=${NDK%/}
fi

ARGS=()
for a in "${ABIS[@]}"; do ARGS+=(-t "$a"); done
cd "$CRATE"
# minSdk 26, as the app; --locked: Cargo.lock decides every version. cargo-ndk also copies the stub .so files some
# dependencies build (crate-type cdylib): only ours goes to the APK.
STAGE="$CRATE/target/jniLibs"
rm -rf "$STAGE"
cargo ndk "${ARGS[@]}" -P 26 -o "$STAGE" build --release --locked --lib
for a in "${ABIS[@]}"; do
    mkdir -p "$OUT/$a"
    rm -f "$OUT/$a"/*.so
    cp "$STAGE/$a/libteluma_iroh.so" "$OUT/$a/"
    ls -l "$OUT/$a/libteluma_iroh.so" | awk -v a="$a" '{ printf "build-iroh: %-12s %6.2f MB\n", a, $5 / 1048576 }'
done
