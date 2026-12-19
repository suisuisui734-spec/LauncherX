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
- ImageFS Bionic base and extras archives plus the pinned Engine Runtime 0.4.0 archive are downloaded and checksum-verified during CI, then bundled directly inside the APK assets. First setup extracts them into app-private storage; no post-install runtime or ImageFS download is required.
- Android-native Engine runtime installer: copies the pinned archive from APK assets, checks its pinned SHA-256, rejects unsafe tar paths/types/links, and atomically activates the immutable runtime bundle. It supports safe hardlinks, harmless root tar headers, and recovery of an incomplete app-owned runtime directory.
- Engine Runtime and both ImageFS archives are bundled in one APK. The runtime archive is stored without APK recompression and verified again at install time.
- In-process XZ and Zstandard decompression; no shell, Python, Termux, or root dependency.
- ImageFS slimming is aligned with the installer's existing cleanup rules: CI repacks only the Bionic base archive and removes regular files/links under documentation, headers, source, debug, pkg-config, and cache trees plus static `.a`/`.la` files under `usr/lib`. It keeps shared libraries, executables, locales, graphics data, fonts, certificates, and game/runtime assets. The repacked archive is validated end-to-end, including retained file hashes and metadata; if it is not smaller, CI keeps the original bytes. The `extras.tzst` archive is always preserved byte-for-byte.
- CI-only HTTPS host/redirect allow-list for bundled payload acquisition, SHA-256 provenance, bounded extraction, path/link checks, cancellation, staging, and atomic activation.
- Three-page launcher UI: Games library, Runtime Manager, and Settings. The library can import a complete game folder through Android's Storage Access Framework into app-private storage, preserving relative paths and showing byte/file progress with cancellation. The user chooses the executable after import. Adding a single `.exe` remains reference-only; it is not treated as runnable.
- One-tap Install/Repair flow provisions the bundled Engine Runtime, ImageFS, Box64 overlay, and Wine prefix with progress and cancellation.
- Engine session planning is implemented: the host resolves Box64 from the runtime ELF manifest, resolves the Proton component, validates the ImageFS/prefix/game paths, builds a shell-safe argument-array launch command, and defines a per-session Wine `G:` mapping to the imported game directory with cleanup. The process runner requires caller-supplied ready display and PulseAudio endpoints; it is not invoked while those host bridges are absent. The UI runs path validation only and keeps Play blocked.
- Graphics diagnostics create a real Android EGL context, prefer a GLES 3 context with GLES 2 fallback, and report host renderer/vendor, texture limits, selected extensions, plus Vulkan feature levels advertised by Android. This is host capability information only; it does not implement guest GLX/EGL, prove Vulkan works inside the guest, or enable DXVK/VKD3D.

Not implemented or device-validated yet: an embedded Android display server and native 3D frame renderer, touch/controller input bridge, audio bridge, wiring the future display/audio services into the Engine process runner, and Windows game launch. The Wine `G:` game-directory mapping is implemented but still needs guest-side validation on a real device. The combined on-device installation and Wine prefix migration still require physical-device validation. ImageFS slimming is conservative and has not yet been validated against a real game workload. Actual size reduction is measured on-device during installation and stored in `engine-imagefs-provenance.json`. A successful APK build does not prove the bundled archives install correctly on a physical Android device.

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
