# LauncherX

LauncherX is the Android host application for the independent Engine Runtime project. It targets ARM64 Android devices with a Mali-first graphics policy.

This repository is separate from the runtime payload repository:
- Runtime payload: https://github.com/suisuisui734-spec/Engine
- Android host: this repository

LauncherX is not a Winlator fork or re-skin. It owns Android lifecycle, storage access, installation UX, display/input/audio bridges, and device diagnostics. Engine owns Box64 + Proton/Wine and the Bionic ImageFS runtime payload.

## Current milestone

Android host foundation (not game-ready yet):
- Native Android application module and CI debug-APK build.
- SAF folder picker with persisted access permission for the selected game directory.
- ImageFS Bionic base and extras archives are downloaded during CI and bundled directly inside the APK assets. First launch extracts the bundled archives into app-private storage; no post-install ImageFS download is required.
- Android-native Engine runtime installer: discovers the pinned public GitHub Release asset, downloads the runtime and SHA-256 checksum, verifies the archive before extraction, rejects unsafe tar paths/types/links, and atomically activates the immutable runtime bundle.
- Engine runtime is installed separately from ImageFS; only Engine Runtime (~77.3 MiB compressed) remains a separate download. The Bionic ImageFS archives are bundled in the APK.
- In-process XZ and Zstandard decompression; no shell, Python, Termux, or root dependency.
- ImageFS slimming is aligned with the installer's existing cleanup rules: CI repacks only the Bionic base archive and removes regular files/links under documentation, headers, source, debug, pkg-config, and cache trees plus static `.a`/`.la` files under `usr/lib`. It keeps shared libraries, executables, locales, graphics data, fonts, certificates, and game/runtime assets. The repacked archive is validated end-to-end, including retained file hashes and metadata; if it is not smaller, CI keeps the original bytes. The `extras.tzst` archive is always preserved byte-for-byte.
- CI-only HTTPS host/redirect allow-list for bundled payload acquisition, SHA-256 provenance, bounded extraction, path/link checks, cancellation, staging, and atomic activation.
- Bundled ImageFS extraction progress and cancel controls in the launcher UI.
- Game launch remains disabled until runtime overlay, prefix, display/input/audio bridges, and diagnostics are integrated.

Not implemented or device-validated yet: Engine ImageFS doctor integration on Android, Wine prefix setup, display server, touch/controller input bridge, audio bridge, Vulkan probing, and Windows game launch. The first end-to-end bundled ImageFS extraction has not yet been device-validated. ImageFS slimming is conservative and has not yet been validated against a real game workload. Actual size reduction is measured on-device during installation and stored in `engine-imagefs-provenance.json`. A successful APK build does not prove the bundled archives install correctly on a physical Android device.

## Build

Open the project in Android Studio, or use GitHub Actions to build app-debug.apk.

Requirements: JDK 17, Android SDK Platform 35, Android Gradle Plugin 8.7.3, Gradle 8.9.

## Architecture boundary

The Android host must consume a versioned Engine runtime archive and verify its SHA-256 before activation. Runtime files are immutable; ImageFS, Wine prefixes, game files, and logs live in app-private mutable storage. See Engine's Android Host Integration Contract and Android ImageFS Provisioner Contract in the Engine repository.

## Device target

Initial target: ARM64 Android, MediaTek/Helio class devices with ARM Mali GPUs. GPU model detection alone must never be treated as proof that Vulkan/DXVK works. Turnip must not be forced on Mali.


## ImageFS installer dependencies

- Apache Commons Compress 1.27.1 — Apache-2.0
- XZ for Java 1.10 — public domain
- zstd-jni 1.5.6-9 — BSD-2-Clause (bundled Zstandard code is BSD-3-Clause)

The upstream ImageFS endpoints do not publish independent SHA-256 checksums. LauncherX records locally computed hashes for later corruption detection and explicitly does not treat them as publisher authentication.
