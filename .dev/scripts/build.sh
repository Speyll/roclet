#!/usr/bin/env bash
# Build the native libraries and an Android APK using only the isolated .dev toolchain.
# Usage: .dev/scripts/build.sh [debug|release|all] (default: release)
set -euo pipefail

ROCLET_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)"
# shellcheck source=env.sh
. "$ROCLET_ROOT/.dev/scripts/env.sh"

mode="${1:-release}"
case "$mode" in
    debug|release|all) ;;
    *) echo "Usage: $0 [debug|release|all]" >&2; exit 2 ;;
esac

cd "$ROCLET_ROOT"
mkdir -p "$ROCLET_DEV_DIR/logs"

# Rebuild/stage the pinned native sources when the packaged jniLibs are missing.
if [ ! -f scripts/native/out/jniLibs/arm64-v8a/libroc.so ]; then
    scripts/native/build-native.sh all
fi

if [ "$mode" = debug ] || [ "$mode" = all ]; then
    ./gradlew :app:assembleDebug --console=plain
fi
if [ "$mode" = release ] || [ "$mode" = all ]; then
    ./gradlew :app:assembleRelease --console=plain
fi
