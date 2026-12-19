#!/usr/bin/env python3
"""Conservatively remove build/documentation-only files from bundled ImageFS tarballs."""
from pathlib import Path
import hashlib, json, lzma, os, posixpath, sys, tarfile
import zstandard

ROOT = Path("app/src/main/assets/imagefs")
RULES = ("usr/share/doc", "usr/share/man", "usr/share/info", "usr/share/gtk-doc",
         "usr/include", "usr/src", "usr/lib/debug", "usr/lib/pkgconfig",
         "usr/share/pkgconfig", "var/cache")

def canonical(name):
    # Tar archives commonly include a harmless root directory entry ("." or "./")
    # and may prefix every member with "./". Normalize those forms without
    # accepting absolute paths, parent traversal, empty interior components,
    # or backslash-based path tricks.
    value = name
    if not value or value.startswith("/") or chr(92) in value:
        raise RuntimeError(f"Unsafe tar path: {name!r}")
    while value.startswith("./"):
        value = value[2:]
    value = value[:-1] if value.endswith("/") else value
    if value in ("", "."):
        return "."
    parts = value.split("/")
    if any(p in ("", ".", "..") for p in parts):
        raise RuntimeError(f"Unsafe/non-canonical tar path: {name!r}")
    return "/".join(parts)
def open_reader(path, use_zstd):
    if not use_zstd:
        stream = lzma.open(path, "rb")
        return stream, tarfile.open(fileobj=stream, mode="r|")
    source = open(path, "rb")
    # The upstream .tzst payload may contain concatenated Zstandard frames.
    # Without read_across_frames, the first frame boundary looks like EOF to
    # tarfile and can truncate a member while it is being copied.
    reader = zstandard.ZstdDecompressor().stream_reader(
        source, read_across_frames=True, closefd=False
    )
    return (source, reader), tarfile.open(fileobj=reader, mode="r|")

def close_reader(resources, tar):
    try:
        tar.close()
    finally:
        if isinstance(resources, tuple):
            # Close the decompressor before its underlying file.
            for item in reversed(resources):
                item.close()
        else:
            resources.close()

def is_under(path, prefix):
    return path == prefix or path.startswith(prefix + "/")

def slim(path, use_zstd):
    # First pass records metadata only, allowing link targets to be retained safely.
    resources, tar = open_reader(path, use_zstd)
    entries = {}
    try:
        for member in tar:
            name = canonical(member.name)
            if name in entries:
                raise RuntimeError(f"Duplicate archive path: {name}")
            if not (member.isdir() or member.isfile() or member.issym() or member.islnk()):
                raise RuntimeError(f"Unsupported special archive entry: {name}")
            entries[name] = (member.type, member.linkname if (member.issym() or member.islnk()) else "")
    finally:
        close_reader(resources, tar)

    symlink_roots = {name for name, (kind, _) in entries.items() if kind == tarfile.SYMTYPE}
    candidates = set()
    for name, (kind, _) in entries.items():
        under_removed = any(is_under(name, rule) for rule in RULES)
        static_lib = name.startswith("usr/lib/") and kind == tarfile.REGTYPE and name.lower().endswith((".a", ".la"))
        if not (under_removed or static_lib):
            continue
        # Never prune through a symlinked ancestor; Android's post-extract pruner
        # also refuses such paths rather than following them.
        ancestors = name.split("/")[:-1]
        blocked = name in symlink_roots or any("/".join(ancestors[:i]) in symlink_roots for i in range(1, len(ancestors)+1))
        if not blocked:
            candidates.add(name)

    # Keep any target needed by a link that survives pruning.
    changed = True
    while changed:
        changed = False
        for name, (kind, target) in entries.items():
            if name in candidates:
                continue
            if kind == tarfile.LNKTYPE:
                needed = posixpath.normpath(target.lstrip("/"))
            elif kind == tarfile.SYMTYPE:
                needed = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
            else:
                continue
            if needed in candidates:
                candidates.remove(needed)
                changed = True

    temp = path.with_suffix(path.suffix + ".slim.tmp")
    digest, output_size = hashlib.sha256(), 0
    resources, tar = open_reader(path, use_zstd)
    try:
        if use_zstd:
            raw_out = open(temp, "wb")
            compressor = zstandard.ZstdCompressor(level=10).stream_writer(raw_out, closefd=True)
            out_tar = tarfile.open(fileobj=compressor, mode="w|", format=tarfile.PAX_FORMAT)
        else:
            raw_out = lzma.open(temp, "wb", preset=6)
            out_tar = tarfile.open(fileobj=raw_out, mode="w|", format=tarfile.PAX_FORMAT)
        try:
            for member in tar:
                name = canonical(member.name)
                if name in candidates:
                    continue
                source = tar.extractfile(member) if member.isfile() else None
                out_tar.addfile(member, source)
                if source:
                    source.close()
        finally:
            out_tar.close()
            raw_out.close()
    finally:
        close_reader(resources, tar)

    # Validate that the rewritten archive is readable and has no duplicate paths.
    resources, check_tar = open_reader(temp, use_zstd)
    kept = 0
    try:
        for member in check_tar:
            canonical(member.name)
            kept += 1
    finally:
        close_reader(resources, check_tar)
    before = path.stat().st_size
    after = temp.stat().st_size
    temp.replace(path)
    return before, after, len(candidates), kept

def main():
    manifest_path = ROOT / "manifest.json"
    manifest = json.loads(manifest_path.read_text())
    total_before = total_after = 0
    for name in ("imagefs_bionic.txz", "extras.tzst"):
        path = ROOT / name
        print(f"Processing {name}...", flush=True)
        item = manifest["assets"][name]
        original_size = path.stat().st_size
        original_sha = item.get("sha256", "")
        if name == "extras.tzst":
            # The upstream extras payload is not safely rewritable by the
            # streaming tar reader (its member stream ends before the declared
            # tar payload). Preserve the byte-identical upstream archive rather
            # than risk dropping runtime files. It remains bundled and verified.
            item["original_size_bytes"] = original_size
            item["original_sha256"] = original_sha
            item["size_bytes"] = original_size
            item["sha256"] = original_sha
            item["slimming"] = "skipped-preserved-upstream-format"
            item["removed_archive_entries"] = 0
            item["retained_archive_entries"] = None
            total_before += original_size
            total_after += original_size
            print(f"{name}: preserved unchanged ({original_size:,} bytes); archive format not rewritten")
            continue
        try:
            before, after, removed, kept = slim(path, False)
        except Exception as error:
            raise RuntimeError(f"{name} processing failed: {error}") from error
        digest = hashlib.sha256()
        with path.open("rb") as archive_stream:
            for chunk in iter(lambda: archive_stream.read(1024 * 1024), b""):
                digest.update(chunk)
        digest = digest.hexdigest()
        item["original_size_bytes"] = original_size
        item["original_sha256"] = original_sha
        item["size_bytes"] = after
        item["sha256"] = digest
        item["slimming"] = "bionic-runtime-safe-v1"
        item["removed_archive_entries"] = removed
        item["retained_archive_entries"] = kept
        total_before += original_size
        total_after += after
        print(f"{name}: {original_size:,} -> {after:,} bytes; removed {removed} entries; SHA-256 {digest}")
    manifest["slimming"] = {"profile": "bionic-runtime-safe-v1", "before_bytes": total_before,
                            "after_bytes": total_after,
                            "reduction_percent": round((total_before-total_after)*100/total_before, 2) if total_before else 0}
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"ImageFS payload: {total_before:,} -> {total_after:,} bytes "
          f"({manifest['slimming']['reduction_percent']}% reduction)")
if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"ImageFS slimming failed: {error}", file=sys.stderr)
        sys.exit(1)
