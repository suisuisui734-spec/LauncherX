#!/usr/bin/env python3
"""Safely remove installer-pruned files and links from the Bionic base archive.

Only paths already removed by LauncherX after extraction are candidates. The
extras.tzst archive is never rewritten. The original base archive is retained
when the repacked result is not smaller.
"""
from pathlib import Path
import hashlib
import json
import lzma
import os
import posixpath
import shutil
import subprocess
import sys
import tarfile
import tempfile

ROOT = Path("app/src/main/assets/imagefs")
BASE_NAME = "imagefs_bionic.txz"
EXTRAS_NAME = "extras.tzst"
MAX_MEMBERS = 500_000
MAX_EXPANDED = 24 * 1024 * 1024 * 1024
RULES = (
    "usr/share/doc",
    "usr/share/man",
    "usr/share/info",
    "usr/share/gtk-doc",
    "usr/include",
    "usr/src",
    "usr/lib/debug",
    "usr/lib/pkgconfig",
    "usr/share/pkgconfig",
    "var/cache",
)


class SlimError(RuntimeError):
    pass


def canonical(name):
    if not name or name.startswith("/") or "\\" in name:
        raise SlimError(f"Unsafe tar path: {name!r}")
    value = name
    while value.startswith("./"):
        value = value[2:]
    if value.endswith("/"):
        value = value[:-1]
    if value in ("", "."):
        return "."
    parts = value.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise SlimError(f"Unsafe/non-canonical tar path: {name!r}")
    return "/".join(parts)


def is_under(path, prefix):
    return path == prefix or path.startswith(prefix + "/")


def open_tar_xz(path):
    raw = path.open("rb")
    decompressed = lzma.LZMAFile(raw, "rb")
    archive = tarfile.open(fileobj=decompressed, mode="r|")
    return raw, decompressed, archive


def close_tar_xz(resources):
    raw, decompressed, archive = resources
    try:
        archive.close()
    finally:
        try:
            decompressed.close()
        finally:
            raw.close()


def member_kind(member):
    if member.isdir():
        return "directory"
    if member.isfile():
        if getattr(member, "sparse", None):
            raise SlimError(f"Unsupported sparse archive member: {member.name}")
        return "file"
    if member.issym():
        return "symlink"
    if member.islnk():
        return "hardlink"
    raise SlimError(f"Unsupported special archive entry: {member.name}")


def link_target(path, member, kind):
    target = member.linkname
    if not target or "\\" in target:
        raise SlimError(f"Invalid link target at {path}: {target!r}")
    if kind == "hardlink":
        resolved = canonical(target)
    else:
        # Absolute symlink targets in a Linux rootfs are guest-root-relative.
        # Map them below ImageFS root; reject any normalized path that escapes.
        if target.startswith("/"):
            resolved = posixpath.normpath(target.lstrip("/"))
        else:
            resolved = posixpath.normpath(posixpath.join(posixpath.dirname(path), target))
        if resolved in ("..",) or resolved.startswith("../") or resolved.startswith("/"):
            raise SlimError(f"Symlink escapes ImageFS root at {path}: {target!r}")
    return resolved


def is_pruned_path(path, kind):
    # The Android installer removes all non-directory entries below these
    # same trees after extraction, including links.
    if any(is_under(path, prefix) for prefix in RULES):
        return kind != "directory"
    # The Android installer also removes regular files and hard links with
    # static-library/libtool suffixes under usr/lib, but not symlinks.
    return (
        kind in ("file", "hardlink")
        and path.startswith("usr/lib/")
        and path.lower().endswith((".a", ".la"))
    )


def archive_metadata(path):
    metadata = {}
    candidates = set()
    targets = {}
    total_expanded = 0
    resources = open_tar_xz(path)
    try:
        for member in resources[2]:
            name = canonical(member.name)
            kind = member_kind(member)

            # Root directory aliases such as "." and "./" are harmless. The
            # Android installer skips these entries; keep at most one.
            if name == "." and kind == "directory" and "." in metadata:
                continue
            if name in metadata:
                raise SlimError(f"Duplicate archive path: {name}")

            size = member.size if kind == "file" else 0
            if size < 0:
                raise SlimError(f"Negative member size: {name}")
            if kind == "file":
                total_expanded += size
                if total_expanded > MAX_EXPANDED:
                    raise SlimError("Base archive exceeds the 24 GiB expanded-size limit.")

            target = link_target(name, member, kind) if kind in ("symlink", "hardlink") else ""
            metadata[name] = {
                "kind": kind,
                "size": size,
                "mode": member.mode,
                "linkname": member.linkname if kind in ("symlink", "hardlink") else "",
                "type": member.type,
            }
            if kind in ("symlink", "hardlink"):
                targets[name] = target
            if is_pruned_path(name, kind):
                candidates.add(name)

            if len(metadata) > MAX_MEMBERS:
                raise SlimError("Base archive contains too many entries.")

    finally:
        close_tar_xz(resources)

    # Reject archive members that would need to write through a non-directory
    # parent. This matches the Android extractor's fail-closed path policy.
    for name, info in metadata.items():
        if name == ".":
            continue
        parts = name.split("/")
        for index in range(1, len(parts)):
            ancestor = "/".join(parts[:index])
            parent = metadata.get(ancestor)
            if parent and parent["kind"] != "directory":
                raise SlimError(f"Non-directory archive parent {ancestor!r} for {name!r}")

    # A surviving link may refer to a file in a prunable directory. Keep that
    # target so archive slimming cannot make the link dangling.
    for name, target in targets.items():
        if is_pruned_path(name, metadata[name]["kind"]):
            continue
        if target in candidates:
            candidates.discard(target)

    # Hard links must resolve to a regular file included in the archive.
    for name, target in targets.items():
        if metadata[name]["kind"] == "hardlink":
            if target not in metadata or metadata[target]["kind"] != "file":
                raise SlimError(f"Hardlink target is not an archive file: {name} -> {target}")

    return metadata, candidates, total_expanded


class HashingReader:
    def __init__(self, source):
        self.source = source
        self.digest = hashlib.sha256()
        self.bytes_read = 0

    def read(self, size=-1):
        block = self.source.read(size)
        if block:
            self.digest.update(block)
            self.bytes_read += len(block)
        return block


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def check_xz(path):
    xz = shutil.which("xz")
    if not xz:
        raise SlimError("xz command is required to validate and repack imagefs_bionic.txz.")
    result = subprocess.run([xz, "-t", str(path)], capture_output=True, text=True)
    if result.returncode != 0:
        raise SlimError(f"XZ integrity check failed for {path.name}: {result.stderr[-1000:]}")
    return xz


def write_repacked_archive(source_path, output_path, candidates, metadata, xz):
    error_log = tempfile.TemporaryFile()
    file_hashes = {}
    seen_root = False
    output_stream = output_path.open("wb")
    process = subprocess.Popen(
        [xz, "-T0", "-6", "-c"],
        stdin=subprocess.PIPE,
        stdout=output_stream,
        stderr=error_log,
    )
    try:
        if process.stdin is None:
            raise SlimError("Could not open the XZ compressor input stream.")
        resources = open_tar_xz(source_path)
        try:
            output_tar = tarfile.open(
                fileobj=process.stdin,
                mode="w|",
                format=tarfile.PAX_FORMAT,
            )
            try:
                for member in resources[2]:
                    name = canonical(member.name)
                    kind = member_kind(member)
                    if name == ".":
                        if seen_root:
                            continue
                        seen_root = True
                    if name in candidates:
                        continue

                    if kind == "file":
                        source = resources[2].extractfile(member)
                        if source is None:
                            raise SlimError(f"Cannot read archive member: {name}")
                        hashing_source = HashingReader(source)
                        output_tar.addfile(member, hashing_source)
                        source.close()
                        if hashing_source.bytes_read != member.size:
                            raise SlimError(
                                f"Truncated source member {name}: "
                                f"{hashing_source.bytes_read}/{member.size} bytes"
                            )
                        file_hashes[name] = hashing_source.digest.hexdigest()
                    else:
                        output_tar.addfile(member)
            finally:
                output_tar.close()
        finally:
            close_tar_xz(resources)

        process.stdin.close()
        return_code = process.wait()
        if return_code != 0:
            error_log.seek(0)
            detail = error_log.read().decode("utf-8", "replace")[-1200:]
            raise SlimError(f"XZ recompression failed: {detail or return_code}")
    except Exception:
        if process.poll() is None:
            process.terminate()
            process.wait()
        raise
    finally:
        output_stream.close()
        error_log.close()

    return file_hashes


def validate_repacked_archive(path, expected_metadata, expected_hashes, xz):
    # This validates the compressed stream checksum as well as the full tar
    # member stream before the original archive can be replaced.
    result = subprocess.run([xz, "-t", str(path)], capture_output=True, text=True)
    if result.returncode != 0:
        raise SlimError(f"Repacked XZ integrity check failed: {result.stderr[-1000:]}")

    observed = set()
    resources = open_tar_xz(path)
    try:
        for member in resources[2]:
            name = canonical(member.name)
            kind = member_kind(member)
            if name in observed:
                raise SlimError(f"Repacked archive contains duplicate path: {name}")
            observed.add(name)
            expected = expected_metadata.get(name)
            if expected is None:
                raise SlimError(f"Unexpected member in repacked archive: {name}")
            actual = {
                "kind": kind,
                "size": member.size if kind == "file" else 0,
                "mode": member.mode,
                "linkname": member.linkname if kind in ("symlink", "hardlink") else "",
            }
            for field in ("kind", "size", "mode", "linkname"):
                if actual[field] != expected[field]:
                    raise SlimError(f"Repacked member metadata changed for {name}: {field}")

            if kind == "file":
                source = resources[2].extractfile(member)
                if source is None:
                    raise SlimError(f"Cannot verify repacked member: {name}")
                digest = hashlib.sha256()
                count = 0
                with source:
                    for block in iter(lambda: source.read(1024 * 1024), b""):
                        digest.update(block)
                        count += len(block)
                if count != member.size or digest.hexdigest() != expected_hashes.get(name):
                    raise SlimError(f"Repacked member content mismatch: {name}")
    finally:
        close_tar_xz(resources)

    if observed != set(expected_metadata):
        missing = sorted(set(expected_metadata) - observed)[:8]
        raise SlimError(f"Repacked archive is missing retained members: {missing}")


def slim_base_archive(path):
    before_size = path.stat().st_size
    before_sha = sha256_file(path)
    xz = check_xz(path)
    metadata, candidates, expanded = archive_metadata(path)
    if not candidates:
        return {
            "before_size": before_size,
            "after_size": before_size,
            "before_sha256": before_sha,
            "after_sha256": before_sha,
            "removed_entries": 0,
            "removed_uncompressed_bytes": 0,
            "retained_entries": len(metadata),
            "result": "no-prunable-files",
        }

    removed_bytes = sum(metadata[name]["size"] for name in candidates)
    retained_metadata = {name: info for name, info in metadata.items() if name not in candidates}
    fd, temporary_name = tempfile.mkstemp(
        prefix=f".{path.name}.slim-",
        suffix=".tmp",
        dir=path.parent,
    )
    os.close(fd)
    temporary = Path(temporary_name)
    try:
        hashes = write_repacked_archive(path, temporary, candidates, metadata, xz)
        validate_repacked_archive(temporary, retained_metadata, hashes, xz)
        after_size = temporary.stat().st_size
        if after_size >= before_size:
            return {
                "before_size": before_size,
                "after_size": before_size,
                "before_sha256": before_sha,
                "after_sha256": before_sha,
                "removed_entries": 0,
                "removed_uncompressed_bytes": 0,
                "candidate_entries": len(candidates),
                "candidate_uncompressed_bytes": removed_bytes,
                "retained_entries": len(retained_metadata),
                "result": "original-kept-repacked-archive-not-smaller",
            }
        after_sha = sha256_file(temporary)
        os.replace(temporary, path)
        return {
            "before_size": before_size,
            "after_size": after_size,
            "before_sha256": before_sha,
            "after_sha256": after_sha,
            "removed_entries": len(candidates),
            "removed_uncompressed_bytes": removed_bytes,
            "retained_entries": len(retained_metadata),
            "result": "optimized-and-verified",
        }
    finally:
        temporary.unlink(missing_ok=True)


def main():
    manifest_path = ROOT / "manifest.json"
    manifest = json.loads(manifest_path.read_text())
    total_before = 0
    total_after = 0

    base_path = ROOT / BASE_NAME
    extras_path = ROOT / EXTRAS_NAME
    for path in (base_path, extras_path):
        if not path.is_file() or path.is_symlink():
            raise SlimError(f"Missing or unsafe ImageFS archive: {path}")
        total_before += path.stat().st_size

    base_item = manifest["assets"][BASE_NAME]
    original_size = base_path.stat().st_size
    original_sha = sha256_file(base_path)
    if original_size != base_item["size_bytes"] or original_sha != base_item["sha256"]:
        raise SlimError("Base archive does not match the fetch manifest.")
    print(f"Inspecting {BASE_NAME} ({original_size:,} bytes)...", flush=True)
    base_result = slim_base_archive(base_path)
    print(
        f"{BASE_NAME}: {base_result['before_size']:,} -> {base_result['after_size']:,} bytes; "
        f"removed {base_result['removed_entries']} non-directory entries; "
        f"result={base_result['result']}",
        flush=True,
    )
    base_item["original_size_bytes"] = original_size
    base_item["original_sha256"] = original_sha
    base_item["size_bytes"] = base_result["after_size"]
    base_item["sha256"] = base_result["after_sha256"]
    base_item["slimming"] = {
        "profile": "launcherx-runtime-safe-v2",
        **base_result,
    }

    extras_item = manifest["assets"][EXTRAS_NAME]
    extras_size = extras_path.stat().st_size
    extras_sha = sha256_file(extras_path)
    if extras_size != extras_item["size_bytes"] or extras_sha != extras_item["sha256"]:
        raise SlimError("Extras archive does not match the fetch manifest.")
    extras_item["original_size_bytes"] = extras_size
    extras_item["original_sha256"] = extras_sha
    extras_item["slimming"] = "preserved-byte-identically"

    total_after = base_path.stat().st_size + extras_path.stat().st_size
    manifest["slimming"] = {
        "profile": "launcherx-runtime-safe-v2",
        "base_archive": base_result,
        "extras_archive": "preserved-byte-identically",
        "before_bytes": total_before,
        "after_bytes": total_after,
        "reduction_percent": round((total_before - total_after) * 100 / total_before, 2)
        if total_before else 0,
        "rules": list(RULES) + ["regular *.a and *.la files directly under usr/lib"],
    }
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")
    print(
        f"Bundled ImageFS: {total_before:,} -> {total_after:,} bytes "
        f"({manifest['slimming']['reduction_percent']}% reduction)",
        flush=True,
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"ImageFS slimming failed safely; original archives were not activated: {error}", file=sys.stderr)
        sys.exit(1)
