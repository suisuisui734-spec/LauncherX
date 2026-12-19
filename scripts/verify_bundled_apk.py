#!/usr/bin/env python3
"""Verify that both ImageFS payloads are embedded uncompressed in the APK."""
from pathlib import Path
from zipfile import ZipFile, ZIP_STORED
import hashlib, json, sys

APK = Path("app/build/outputs/apk/debug/app-debug.apk")
MANIFEST = Path("app/src/main/assets/imagefs/manifest.json")
EXPECTED = ("imagefs_bionic.txz", "extras.tzst")
RUNTIME_NAME = "Engine-Runtime-Lite-arm64-bionic-mali-g57.tar.zst"
RUNTIME_MANIFEST = Path("app/src/main/assets/engine/manifest.json")

def main():
    if not APK.is_file():
        raise RuntimeError(f"APK not found: {APK}")
    manifest = json.loads(MANIFEST.read_text())
    with ZipFile(APK) as apk:
        names = set(apk.namelist())
        for name in EXPECTED:
            asset_path = f"assets/imagefs/{name}"
            if asset_path not in names:
                raise RuntimeError(f"Missing bundled APK asset: {asset_path}")
            info = apk.getinfo(asset_path)
            expected = manifest["assets"][name]
            if info.compress_type != ZIP_STORED:
                raise RuntimeError(f"{asset_path} was compressed inside APK; expected ZIP_STORED")
            if info.file_size != expected["size_bytes"]:
                raise RuntimeError(f"{asset_path} size mismatch: APK={info.file_size}, manifest={expected['size_bytes']}")
            digest = hashlib.sha256()
            with apk.open(asset_path) as stream:
                for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(chunk)
            actual = digest.hexdigest()
            if actual != expected["sha256"]:
                raise RuntimeError(f"{asset_path} SHA-256 mismatch: {actual}")
            print(f"VERIFIED {asset_path}: {info.file_size:,} bytes, stored, SHA-256 OK")
        if "assets/imagefs/manifest.json" not in names:
            raise RuntimeError("Bundled ImageFS manifest is missing from APK")
    runtime_manifest = json.loads(RUNTIME_MANIFEST.read_text())
    with ZipFile(APK) as apk:
        runtime_path = f"assets/engine/{RUNTIME_NAME}"
        if runtime_path not in apk.namelist():
            raise RuntimeError(f"Missing bundled Engine Runtime: {runtime_path}")
        info = apk.getinfo(runtime_path)
        if info.compress_type != ZIP_STORED:
            raise RuntimeError("Bundled Engine Runtime must remain ZIP_STORED")
        if info.file_size != runtime_manifest["size_bytes"]:
            raise RuntimeError("Bundled Engine Runtime size does not match its manifest")
        digest = hashlib.sha256()
        with apk.open(runtime_path) as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(chunk)
        if digest.hexdigest() != runtime_manifest["sha256"]:
            raise RuntimeError("Bundled Engine Runtime SHA-256 mismatch")
        print(f"VERIFIED {runtime_path}: {info.file_size:,} bytes, stored, SHA-256 OK")
        if "assets/engine/manifest.json" not in apk.namelist():
            raise RuntimeError("Bundled Engine Runtime manifest is missing")
    print(f"APK VERIFIED: {APK.stat().st_size:,} bytes ({APK.stat().st_size / 1048576:.2f} MiB)")
if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"APK ImageFS verification failed: {error}", file=sys.stderr)
        sys.exit(1)
