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
- Android-native ImageFS provisioner for the pinned Bionic base and extras archives.
- Android-native Engine runtime installer: discovers the pinned public GitHub Release asset, downloads the runtime and SHA-256 checksum, verifies the archive before extraction, rejects unsafe tar paths/types/links, and atomically activates the immutable runtime bundle.
- Engine runtime is installed separately from ImageFS; the runtime archive is not bundled in the APK. The current Engine payload is approximately 77.3 MiB compressed (based on the latest successful Engine artifact), before the separately provisioned Bionic ImageFS.
- In-process XZ and Zstandard decompression; no shell, Python, Termux, or root dependency.
- Conservative post-extraction ImageFS slimming: removes documentation, man/info pages, development headers, debug data, package metadata, build caches, static archives, and libtool metadata. Each install now records extracted bytes before slimming, bytes removed, final estimated payload bytes, and reduction percentage in provenance.
- Preserves runtime shared libraries, executables, locale data, fonts, certificates, Vulkan data, and game/runtime assets; optimization details are recorded in ImageFS provenance.
- HTTPS host/redirect allow-list, download-size limits, SHA-256 provenance, bounded extraction, path/link checks, cancellation, staging, and atomic activation.
- ImageFS install progress and cancel controls in the launcher UI.
- Game launch remains disabled until runtime overlay, prefix, display/input/audio bridges, and diagnostics are integrated.

Not implemented or device-validated yet: Engine ImageFS doctor integration on Android, Wine prefix setup, display server, touch/controller input bridge, audio bridge, Vulkan probing, and Windows game launch. The runtime installer is implemented but the first end-to-end Android download/extraction has not yet been device-validated. ImageFS slimming is conservative and has not yet been validated against a real game workload. Actual size reduction is measured on-device during installation and stored in `engine-imagefs-provenance.json`; CI cannot report a real reduction without downloading and extracting the full upstream archives. A successful APK build does not prove the ImageFS archives install correctly on a physical Android device.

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
