#!/usr/bin/env bash
# Source this file to enter the isolated Roclet development environment.
# Everything is contained under the repository's .dev/ directory.
ROCLET_DEV_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
export ROCLET_DEV_DIR
export JAVA_HOME="$ROCLET_DEV_DIR/jdk"
export ANDROID_HOME="$ROCLET_DEV_DIR/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
# The host shell may export the deprecated ANDROID_SDK_HOME; AGP rejects
# conflicting preference locations, so clear it in favour of ANDROID_USER_HOME.
unset ANDROID_SDK_HOME
export ANDROID_USER_HOME="$ROCLET_DEV_DIR/android-user"
export GRADLE_USER_HOME="$ROCLET_DEV_DIR/gradle"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/21.1.6352462"
export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
export NDK_DIR="$ANDROID_NDK_HOME"
export ANDROID_VENDOR_KEYS="$ROCLET_DEV_DIR/android-user/vendor-keys"
export TMPDIR="$ROCLET_DEV_DIR/tmp"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/36.0.0:$ANDROID_HOME/cmake/3.22.1/bin:$ROCLET_DEV_DIR/tools/bin:$ROCLET_DEV_DIR/tools/ragel/bin:$ROCLET_DEV_DIR/venv/bin:$PATH"
