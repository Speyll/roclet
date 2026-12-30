#!/usr/bin/env bash
# Bootstrap the isolated Roclet toolchain under .dev/.
# Re-running is safe: existing installations are skipped.
set -euo pipefail

ROCLET_DEV_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)"
DL="$ROCLET_DEV_DIR/downloads"
TMP="$ROCLET_DEV_DIR/tmp"
SDK="$ROCLET_DEV_DIR/android-sdk"
mkdir -p "$DL" "$TMP" "$SDK/platforms" "$SDK/build-tools" "$SDK/ndk"

download() {
    local url="$1" out="$2"
    if [ -s "$out" ]; then
        return
    fi
    echo "Downloading $url"
    curl -fL --retry 4 --retry-delay 2 -o "$out.part" "$url"
    mv "$out.part" "$out"
}

verify_sha256() {
    local expected="$1" file="$2"
    echo "$expected  $file" | sha256sum -c -
}

verify_sha1() {
    local expected="$1" file="$2"
    echo "$expected  $file" | sha1sum -c -
}

# --- JDK 17 (Zulu) -----------------------------------------------------------
if [ ! -x "$ROCLET_DEV_DIR/jdk/bin/java" ]; then
    jdk_zip="$DL/zulu17.tar.gz"
    download "https://cdn.azul.com/zulu/bin/zulu17.56.15-ca-jdk17.0.14-linux_x64.tar.gz" "$jdk_zip"
    verify_sha256 "37ab75b2f5da0ff0db973b31e9d9f14f729137a0a110abd6472ac8c6f2feabb6" "$jdk_zip"
    mkdir -p "$ROCLET_DEV_DIR/jdk"
    tar xzf "$jdk_zip" -C "$ROCLET_DEV_DIR/jdk" --strip-components=1
fi

# --- Android SDK packages ----------------------------------------------------
if [ ! -f "$SDK/platforms/android-36/source.properties" ]; then
    zip="$DL/platform-36_r02.zip"
    download "https://dl.google.com/android/repository/platform-36_r02.zip" "$zip"
    verify_sha256 "37607369a28c5b640b3a7998868d45898ebcb777565a0e85f9acf36f29631d2e" "$zip"
    unzip -q "$zip" -d "$SDK/platforms"
fi

if [ ! -x "$SDK/build-tools/36.0.0/aapt2" ]; then
    zip="$DL/build-tools_r36_linux.zip"
    download "https://dl.google.com/android/repository/build-tools_r36_linux.zip" "$zip"
    verify_sha256 "5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b" "$zip"
    rm -rf "$TMP/build-tools-extract"
    mkdir -p "$TMP/build-tools-extract"
    unzip -q "$zip" -d "$TMP/build-tools-extract"
    mv "$TMP/build-tools-extract/android-16" "$SDK/build-tools/36.0.0"
    rm -rf "$TMP/build-tools-extract"
fi

if [ ! -x "$SDK/platform-tools/adb" ]; then
    zip="$DL/platform-tools.zip"
    download "https://dl.google.com/android/repository/platform-tools_r37.0.4-linux.zip" "$zip"
    verify_sha256 "dc3b78d8707b2163a510bc6a4715315e7735df71282d5112544fceeb96ad9ec8" "$zip"
    unzip -q "$zip" -d "$SDK"
fi

if [ ! -f "$SDK/cmake/3.22.1/bin/cmake" ]; then
    zip="$DL/cmake-3.22.1-linux.zip"
    download "https://dl.google.com/android/repository/cmake-3.22.1-linux.zip" "$zip"
    verify_sha1 "fd0a48b4a758310df8c7aa51f59840ed48fe7ed8" "$zip"
    mkdir -p "$SDK/cmake/3.22.1"
    unzip -q "$zip" -d "$SDK/cmake/3.22.1"
fi

if [ ! -f "$SDK/ndk/21.1.6352462/source.properties" ]; then
    zip="$DL/android-ndk-r21b-linux-x86_64.zip"
    download "https://dl.google.com/android/repository/android-ndk-r21b-linux-x86_64.zip" "$zip"
    verify_sha1 "50250fcba479de477b45801e2699cca47f7e1267" "$zip"
    rm -rf "$SDK/ndk/21.1.6352462"
    mkdir -p "$SDK/ndk/21.1.6352462"
    unzip -q "$zip" -d "$TMP/ndk-extract"
    mv "$TMP/ndk-extract/android-ndk-r21b/"* "$SDK/ndk/21.1.6352462/"
    rm -rf "$TMP/ndk-extract"
fi

# cmdline-tools are optional for building; keep them if already installed.
if [ ! -d "$SDK/cmdline-tools/latest" ]; then
    echo "Note: Android cmdline-tools are not installed; the build uses the checked-out SDK packages directly." >&2
fi

# --- Ragel 6.10 (needed to generate ROC parsers) -----------------------------
if [ ! -x "$ROCLET_DEV_DIR/tools/ragel/bin/ragel" ]; then
    tarfile="$DL/ragel-6.10.tar.gz"
    download "https://www.colm.net/files/ragel/ragel-6.10.tar.gz" "$tarfile"
    verify_sha256 "5f156edb65d20b856d638dd9ee2dfb43285914d9aa2b6ec779dac0270cd56c3f" "$tarfile"
    rm -rf "$TMP/ragel-6.10" "$TMP/ragel-6.10.src"
    mkdir -p "$TMP/ragel-6.10.src"
    tar xzf "$tarfile" -C "$TMP/ragel-6.10.src"
    (
        cd "$TMP/ragel-6.10.src/ragel-6.10"
        ./configure --prefix="$ROCLET_DEV_DIR/tools/ragel" >/dev/null
        make -j"$(nproc)" >/dev/null
        make install >/dev/null
    )
fi

# --- SCons in a project-local virtualenv ------------------------------------
if [ ! -x "$ROCLET_DEV_DIR/venv/bin/scons" ]; then
    python3 -m venv "$ROCLET_DEV_DIR/venv"
    "$ROCLET_DEV_DIR/venv/bin/pip" install --quiet 'scons==4.11.1'
fi

# --- Android user directory --------------------------------------------------
mkdir -p "$ROCLET_DEV_DIR/android-user" "$ROCLET_DEV_DIR/gradle" "$TMP"

echo "Environment ready. Source .dev/scripts/env.sh to use it."
