# LauncherX

LauncherX is the Android host application for the independent Engine Runtime project. It targets ARM64 Android devices with a Mali-first graphics policy.

This repository is separate from the runtime payload repository:
- Runtime payload: https://github.com/suisuisui734-spec/Engine
- Android host: this repository

LauncherX is not a Winlator fork or re-skin. It owns Android lifecycle, storage access, installation UX, display/input/audio bridges, and device diagnostics. Engine owns Box64 + Proton/Wine and the Bionic ImageFS runtime payload.

## Current milestone

Android shell foundation (not game-ready yet):
- Native Android application module and CI debug-APK build.
- SAF folder picker with persisted access permission for the selected game directory.
- Explicit runtime-not-installed state; game launch remains disabled until runtime and required host services are integrated.

Not implemented yet: runtime archive installation, Android-native ImageFS provisioning, Wine prefix setup, display server, touch/controller input bridge, audio bridge, Vulkan probing, or Windows game launch. No placeholder launch command is presented as working.

## Build

Open the project in Android Studio, or use GitHub Actions to build app-debug.apk.

Requirements: JDK 17, Android SDK Platform 35, Android Gradle Plugin 8.7.3, Gradle 8.9.

## Architecture boundary

The Android host must consume a versioned Engine runtime archive and verify its SHA-256 before activation. Runtime files are immutable; ImageFS, Wine prefixes, game files, and logs live in app-private mutable storage. See Engine's Android Host Integration Contract and Android ImageFS Provisioner Contract in the Engine repository.

## Device target

Initial target: ARM64 Android, MediaTek/Helio class devices with ARM Mali GPUs. GPU model detection alone must never be treated as proof that Vulkan/DXVK works. Turnip must not be forced on Mali.
