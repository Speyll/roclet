# Isolated local development environment

These scripts bootstrap a self-contained x86_64 Linux toolchain under `.dev/`:
JDK 17, Android SDK platform/build-tools 36, platform-tools, NDK 21.1.6352462,
CMake, Ragel 6.10, and SCons in a local virtualenv. Nothing is installed
system-wide, and everything generated is gitignored except these scripts and
this README.

## Quick start

Host prerequisites: `bash`, `curl`, `tar`, `unzip`, `sha256sum`, `python3`
with `venv`, `make`, a C/C++ compiler, and `git` (used by the native build).

```sh
.dev/scripts/setup.sh
.dev/scripts/build.sh all
.dev/scripts/test.sh
```

`setup.sh` is safe to re-run and verifies pinned download hashes.

## Scripts

- `env.sh` — source it to export the isolated `JAVA_HOME`, `ANDROID_HOME`,
  `ANDROID_NDK_HOME`, `GRADLE_USER_HOME`, `ANDROID_USER_HOME`, `TMPDIR`, and
  `PATH` for the current shell.
- `setup.sh` — downloads and unpacks the pinned toolchains into `.dev/`.
- `build.sh [debug|release|all]` — builds the native dependencies when missing
  and then assembles the requested APK(s).
- `test.sh` — runs JVM unit tests and Android lint. Pre-existing lint errors are
  reported without failing the script; set `LINT_FATAL=1` to make lint fatal.
- `verify-release.sh [apk]` — checks release package metadata, v2 signature,
  signing certificate, and bundled native libraries. It defaults to
  `app/build/outputs/apk/release/app-release.apk`.

## Signing

Release builds require a local signing-properties file containing `storeFile`,
`storeType`, `storePassword`, `keyAlias`, and `keyPassword`. By default it is
read from `~/.local/share/roclet/signing/release-signing.properties`; override
that path with `ROCLET_SIGNING_PROPERTIES`. Relative `storeFile` values resolve
against the properties file. Keep signing files and secrets out of git.
`verify-release.sh` checks against the Roclet release certificate fingerprint.

Unsigned release builds (for example F-Droid) can omit the properties file.
