#!/usr/bin/env python3
"""Fetch GameNative Bionic ImageFS archives for bundling into LauncherX APK."""
from pathlib import Path
from urllib.parse import urljoin, urlsplit
from urllib.request import Request, build_opener, HTTPRedirectHandler
import hashlib, json, sys

ASSETS = Path("app/src/main/assets/imagefs")
MAX_BYTES = 8 * 1024 * 1024 * 1024
ALLOWED = {"downloads.gamenative.app", "pub-9fcd5294bd0d4b85a9d73615bf98f3b5.r2.dev"}
SOURCES = {
    "imagefs_bionic.txz": "https://downloads.gamenative.app/imagefs_bionic.txz",
    "extras.tzst": "https://downloads.gamenative.app/container_files/extras.tzst",
}
def validate(url):
    p = urlsplit(url)
    if p.scheme != "https" or p.hostname not in ALLOWED or p.username or p.password:
        raise RuntimeError(f"Blocked ImageFS URL/redirect: {url}")
class SafeRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        resolved = urljoin(req.full_url, newurl)
        validate(resolved)
        return super().redirect_request(req, fp, code, msg, headers, resolved)
def main():
    ASSETS.mkdir(parents=True, exist_ok=True)
    opener = build_opener(SafeRedirect())
    manifest = {"schema": 1, "bundled": True, "assets": {}}
    total = 0
    for name, url in SOURCES.items():
        validate(url)
        target = ASSETS / name
        request = Request(url, headers={"User-Agent": "LauncherX-ImageFS-Bundler/1.0"})
        digest, size = hashlib.sha256(), 0
        with opener.open(request, timeout=60) as response, target.open("wb") as output:
            validate(response.geturl())
            expected = response.headers.get("Content-Length")
            while True:
                chunk = response.read(1024 * 1024)
                if not chunk: break
                size += len(chunk)
                if size > MAX_BYTES: raise RuntimeError(f"{name} exceeds 8 GiB limit")
                output.write(chunk)
                digest.update(chunk)
        if not size or (expected and size != int(expected)):
            raise RuntimeError(f"{name} is empty or truncated")
        manifest["assets"][name] = {"size_bytes": size, "sha256": digest.hexdigest(), "source_url": url}
        total += size
        print(f"{name}: {size:,} bytes ({size / 1048576:.2f} MiB), SHA-256 {digest.hexdigest()}")
    (ASSETS / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Total bundled compressed ImageFS payload: {total:,} bytes ({total / 1048576:.2f} MiB)")
if __name__ == "__main__":
    try: main()
    except Exception as exc:
        print(f"ImageFS bundling failed: {exc}", file=sys.stderr)
        sys.exit(1)
