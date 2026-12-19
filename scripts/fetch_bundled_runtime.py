#!/usr/bin/env python3
"""Fetch the pinned Engine Runtime payload for offline bundling in LauncherX APK."""
from pathlib import Path
from urllib.parse import urljoin, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
import hashlib
import json
import posixpath
import subprocess
import sys
import tarfile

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




def inspect_runtime_archive(path):
    """Stream the tar.zst once to calculate expansion size and reject unsafe members."""
    process = subprocess.Popen(
        ["zstd", "-q", "-d", "-c", str(path)],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    if process.stdout is None:
        raise RuntimeError("Could not open the Engine Runtime decompressor.")

    entries = 0
    expanded = 0
    seen = set()
    try:
        with tarfile.open(fileobj=process.stdout, mode="r|") as archive:
            for member in archive:
                entries += 1
                if entries > 100_000:
                    raise RuntimeError("Engine Runtime contains too many archive entries.")
                name = member.name
                if not name or name.startswith("/") or "\\\\" in name:
                    raise RuntimeError(f"Unsafe Engine Runtime path: {name!r}")
                while name.startswith("./"):
                    name = name[2:]
                if name.endswith("/"):
                    name = name[:-1]
                if name in ("", "."):
                    if not member.isdir():
                        raise RuntimeError("Engine Runtime root header must be a directory.")
                    continue
                parts = name.split("/")
                if any(part in ("", ".", "..") for part in parts):
                    raise RuntimeError(f"Unsafe Engine Runtime path: {member.name!r}")
                if name != "runtime" and not name.startswith("runtime/"):
                    raise RuntimeError(f"Engine Runtime path outside runtime/: {member.name}")
                if name in seen:
                    raise RuntimeError(f"Duplicate Engine Runtime member: {name}")
                seen.add(name)

                if member.isdir():
                    continue
                if member.isfile():
                    if getattr(member, "sparse", None):
                        raise RuntimeError(f"Sparse runtime members are not supported: {name}")
                    if member.size < 0:
                        raise RuntimeError(f"Invalid runtime member size: {name}")
                    expanded += member.size
                    if expanded > 4 * 1024 * 1024 * 1024:
                        raise RuntimeError("Engine Runtime expands beyond the 4 GiB safety limit.")
                    continue
                if member.issym():
                    target = member.linkname
                    if name == "runtime/proton-prefix-template/.wine/dosdevices/z:" and target == "/":
                        continue
                    if not target or target.startswith("/") or "\\\\" in target:
                        raise RuntimeError(f"Unsafe Engine Runtime symlink: {name} -> {target}")
                    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
                    if resolved == ".." or resolved.startswith("../") or not resolved.startswith("runtime/"):
                        raise RuntimeError(f"Engine Runtime symlink escapes runtime/: {name} -> {target}")
                    continue
                if member.islnk():
                    target = member.linkname
                    while target.startswith("./"):
                        target = target[2:]
                    if target.startswith("/") or "\\\\" in target or ".." in target.split("/"):
                        raise RuntimeError(f"Unsafe Engine Runtime hardlink: {name} -> {target}")
                    if target != "runtime" and not target.startswith("runtime/"):
                        raise RuntimeError(f"Engine Runtime hardlink escapes runtime/: {name} -> {target}")
                    continue
                raise RuntimeError(f"Unsupported Engine Runtime entry type: {name}")
        # Drain the decompressor to EOF so the Zstandard frame checksum is checked.
        process.stdout.read()
        code = process.wait()
        if code != 0:
            detail = process.stderr.read().decode("utf-8", "replace")[-1200:] if process.stderr else ""
            raise RuntimeError(f"Engine Runtime Zstandard validation failed: {detail or code}")
        if not entries or "runtime" not in seen:
            raise RuntimeError("Engine Runtime archive has no runtime/ root.")
        return {"entry_count": entries, "expanded_size_bytes": expanded}
    except Exception:
        if process.poll() is None:
            process.terminate()
            process.wait()
        raise
    finally:
        if process.stdout:
            process.stdout.close()
        if process.stderr:
            process.stderr.close()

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

        archive_info = inspect_runtime_archive(temporary)
        temporary.replace(target)
        manifest = {
            "schema": 1,
            "bundled": True,
            "archive": ARCHIVE_NAME,
            "size_bytes": copied,
            "sha256": actual,
            "source_url": SOURCE,
            "engine_version": "0.4.0",
            **archive_info,
        }
        (ASSETS / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        print()
        print(f"VERIFIED {ARCHIVE_NAME}: {copied:,} bytes; SHA-256 OK")
        print(f"Runtime expansion: {archive_info['expanded_size_bytes']:,} bytes in {archive_info['entry_count']:,} entries")
    except Exception:
        temporary.unlink(missing_ok=True)
        raise


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"Engine Runtime bundling failed: {error}", file=sys.stderr)
        sys.exit(1)
