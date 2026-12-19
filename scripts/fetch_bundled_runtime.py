#!/usr/bin/env python3
"""Fetch the pinned Engine Runtime payload for offline bundling in LauncherX APK."""
from pathlib import Path
from urllib.parse import urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
import hashlib
import json
import sys

ASSETS = Path("app/src/main/assets/engine")
ARCHIVE_NAME = "Engine-Runtime-Lite-arm64-bionic-mali-g57.tar.zst"
SOURCE = (
    "https://github.com/suisuisui734-spec/Engine/releases/download/"
    "runtime-latest/" + ARCHIVE_NAME
)
EXPECTED_BYTES = 81_032_781
EXPECTED_SHA256 = "032a4d42b94f23b607dac03484d04e040b45f36fe9232b0fbb0930c46811aee5"
MAX_BYTES = 256 * 1024 * 1024
ALLOWED_HOSTS = {
    "github.com",
    "release-assets.githubusercontent.com",
    "objects.githubusercontent.com",
}


def validate(url):
    parsed = urlsplit(url)
    if (parsed.scheme != "https" or parsed.hostname not in ALLOWED_HOSTS
            or parsed.username or parsed.password):
        raise RuntimeError(f"Blocked Engine Runtime URL/redirect: {url}")


class SafeRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        resolved = urljoin(req.full_url, newurl)
        validate(resolved)
        return super().redirect_request(req, fp, code, msg, headers, resolved)


def main():
    validate(SOURCE)
    ASSETS.mkdir(parents=True, exist_ok=True)
    target = ASSETS / ARCHIVE_NAME
    temporary = target.with_suffix(target.suffix + ".part")
    if temporary.exists():
        temporary.unlink()

    opener = build_opener(SafeRedirect())
    request = Request(SOURCE, headers={"User-Agent": "LauncherX-Runtime-Bundler/1.0"})
    digest = hashlib.sha256()
    copied = 0
    try:
        with opener.open(request, timeout=90) as response, temporary.open("wb") as output:
            validate(response.geturl())
            expected_length = response.headers.get("Content-Length")
            if expected_length and int(expected_length) != EXPECTED_BYTES:
                raise RuntimeError(
                    f"Engine Runtime size changed: expected {EXPECTED_BYTES}, "
                    f"server reports {expected_length}"
                )
            while True:
                block = response.read(1024 * 1024)
                if not block:
                    break
                copied += len(block)
                if copied > MAX_BYTES:
                    raise RuntimeError("Engine Runtime exceeded the 256 MiB bundle limit")
                output.write(block)
                digest.update(block)
                percent = min(100, copied * 100 // EXPECTED_BYTES)
                print(
                    f"\rEngine Runtime: {percent:3d}% "
                    f"({copied / 1048576:.1f}/{EXPECTED_BYTES / 1048576:.1f} MiB)",
                    end="",
                    flush=True,
                )

        actual = digest.hexdigest()
        if copied != EXPECTED_BYTES:
            raise RuntimeError(f"Truncated Engine Runtime: {copied}/{EXPECTED_BYTES} bytes")
        if actual != EXPECTED_SHA256:
            raise RuntimeError(f"Engine Runtime SHA-256 mismatch: {actual}")

        temporary.replace(target)
        manifest = {
            "schema": 1,
            "bundled": True,
            "archive": ARCHIVE_NAME,
            "size_bytes": copied,
            "sha256": actual,
            "source_url": SOURCE,
            "engine_version": "0.4.0",
        }
        (ASSETS / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        print()
        print(f"VERIFIED {ARCHIVE_NAME}: {copied:,} bytes; SHA-256 OK")
    except Exception:
        temporary.unlink(missing_ok=True)
        raise


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"Engine Runtime bundling failed: {error}", file=sys.stderr)
        sys.exit(1)
