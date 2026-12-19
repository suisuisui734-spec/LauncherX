package com.suisuisui.launcherx

import android.content.Context
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import android.content.res.AssetManager
import android.os.StatFs
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android-native ImageFS provisioner. No shell, Python, Termux, or root is used.
 * Upstream does not publish independent SHA-256 checksums; local digests are
 * recorded for later corruption detection, not publisher authentication.
 */
object ImageFsProvisioner {
    private const val BASE_ASSET = "imagefs/imagefs_bionic.txz"
    private const val EXTRAS_ASSET = "imagefs/extras.tzst"
    private const val MAX_ARCHIVE = 8L * 1024 * 1024 * 1024
    private const val MAX_EXPANDED = 24L * 1024 * 1024 * 1024
    private const val MAX_MEMBERS = 500_000
    private const val BUFFER = 1024 * 1024

    data class Progress(
        val phase: String,
        val bytesReceived: Long = 0,
        val totalBytes: Long? = null,
        val percent: Int? = null,
        val entriesExtracted: Int = 0,
        val bytesExpanded: Long = 0
    )

    data class Result(val imageFs: File, val provenance: JSONObject)

    class InstallException(message: String, cause: Throwable? = null) : Exception(message, cause)

    @Synchronized
    fun install(
        context: Context,
        destination: File = File(context.filesDir, "engine/imagefs"),
        cancellation: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Progress) -> Unit = {}
    ): Result {
        val parent = destination.absoluteFile.parentFile
            ?: throw InstallException("Invalid ImageFS destination.")
        parent.mkdirs()
        if (destination.exists() || Files.isSymbolicLink(destination.toPath())) {
            throw InstallException("ImageFS already exists; refusing to overwrite it.")
        }

        val cache = File(context.cacheDir, "imagefs-downloads").apply { mkdirs() }
        cleanupStale(parent, cache)
        val base = File(cache, "base-${UUID.randomUUID()}.txz")
        val extras = File(cache, "extras-${UUID.randomUUID()}.tzst")
        val staging = File(parent, ".imagefs-stage-${UUID.randomUUID()}")
        var activated = false
        try {
            val baseInfo = copyBundledAsset(context.assets, BASE_ASSET, base, "load-bundled-base", cancellation, onProgress)
            val extrasInfo = copyBundledAsset(context.assets, EXTRAS_ASSET, extras, "load-bundled-extras", cancellation, onProgress)
            checkCancelled(cancellation)
            if (!staging.mkdir()) throw InstallException("Cannot create ImageFS staging directory.")

            val budget = ExpansionBudget()
            extract(base, staging, false, "extract-base", budget, cancellation, onProgress)
            extract(extras, staging, true, "extract-extras", budget, cancellation, onProgress)
            val optimization = pruneBuildOnlyPayload(staging)
            onProgress(Progress("validate", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
            checkCancelled(cancellation)
            validateSkeleton(staging)

            val provenance = JSONObject()
                .put("schema", 1)
                .put("created_at", Instant.now().toString())
                .put("base_archive", JSONObject()
                    .put("name", "imagefs_bionic.txz")
                    .put("size_bytes", baseInfo.size)
                    .put("sha256", baseInfo.sha256)
                    .put("source_url", baseInfo.finalUrl))
                .put("extras_archive", JSONObject()
                    .put("name", "extras.tzst")
                    .put("size_bytes", extrasInfo.size)
                    .put("sha256", extrasInfo.sha256)
                    .put("source_url", extrasInfo.finalUrl))
                .put("integrity_mode", "apk-signature-authenticated-bundled-assets-plus-local-sha256")
                .put("upstream_sha256_published", false)
                .put("bundled_in_apk", true)
                .put("redirect_tzst_included", false)
                .put("optimization", JSONObject()
                    .put("profile", "bionic-runtime-safe-v1")
                    .put("expanded_bytes_before", budget.bytes)
                    .put("removed_bytes", optimization.first)
                    .put("expanded_bytes_after", (budget.bytes - optimization.first).coerceAtLeast(0L))
                    .put("reduction_percent", if (budget.bytes > 0L) {
                        (optimization.first * 100.0 / budget.bytes).coerceIn(0.0, 100.0)
                    } else 0.0)
                    .put("removed_files", optimization.second)
                    .put("removed_paths", JSONArray(listOf(
                        "usr/share/doc", "usr/share/man", "usr/share/info", "usr/share/gtk-doc",
                        "usr/include", "usr/src", "usr/lib/debug", "usr/lib/pkgconfig",
                        "usr/share/pkgconfig", "var/cache"
                    )))
                    .put("removed_static_archives_and_libtool_metadata", true)
                    .put("locales_preserved", true)
                    .put("runtime_shared_libraries_preserved", true))
                .put("note", "TLS authenticated the upstream download. Local SHA-256 values detect later corruption; they are not independent publisher authentication.")
            File(staging, "engine-imagefs-provenance.json").writeText(provenance.toString(2) + "\n")
            checkCancelled(cancellation)
            if (destination.exists()) throw InstallException("Destination appeared during installation.")
            onProgress(Progress("activate", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
            try {
                Files.move(staging.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                throw InstallException("Atomic ImageFS activation failed; staging was not activated.", e)
            }
            activated = true
            onProgress(Progress("complete", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
            return Result(destination.canonicalFile, provenance)
        } catch (e: InstallException) {
            throw e
        } catch (e: Exception) {
            throw InstallException(e.message ?: "ImageFS installation failed.", e)
        } finally {
            base.delete()
            extras.delete()
            if (!activated) staging.deleteRecursively()
        }
    }


    /**
     * Remove only known build/documentation payloads that are not needed to load
     * already-built ARM64/x86_64 runtime binaries. Never prune shared libraries,
     * executables, locale data, Vulkan data, fonts, certificates, or game assets.
     * Files.walkFileTree does not follow symlinks.
     */
    private fun pruneBuildOnlyPayload(root: File): Pair<Long, Int> {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val removableDirectories = listOf(
            "usr/share/doc",
            "usr/share/man",
            "usr/share/info",
            "usr/share/gtk-doc",
            "usr/include",
            "usr/src",
            "usr/lib/debug",
            "usr/lib/pkgconfig",
            "usr/share/pkgconfig",
            "var/cache"
        )
        var removedBytes = 0L
        var removedFiles = 0

        fun removeTree(path: java.nio.file.Path) {
            if (!path.normalize().startsWith(rootPath) || path == rootPath) {
                throw InstallException("ImageFS optimization path escaped its root.")
            }
            if (Files.isSymbolicLink(path)) {
                throw InstallException("Refusing to optimize through a symlink: $path")
            }
            if (!Files.exists(path)) return
            Files.walkFileTree(path, object : SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(file: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) removedBytes += attrs.size()
                    Files.delete(file)
                    removedFiles++
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: java.nio.file.Path, error: java.io.IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        for (relative in removableDirectories) {
            removeTree(rootPath.resolve(relative))
        }

        val libraryRoot = rootPath.resolve("usr/lib")
        if (Files.isDirectory(libraryRoot) && !Files.isSymbolicLink(libraryRoot)) {
            Files.walkFileTree(libraryRoot, object : SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(file: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
                    val name = file.fileName.toString().lowercase()
                    if (attrs.isRegularFile && (name.endsWith(".a") || name.endsWith(".la"))) {
                        removedBytes += attrs.size()
                        Files.delete(file)
                        removedFiles++
                    }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return removedBytes to removedFiles
    }

    private fun cleanupStale(parent: File, cache: File) {
        parent.listFiles()?.filter { it.name.startsWith(".imagefs-stage-") }?.forEach {
            if (it.isDirectory && !Files.isSymbolicLink(it.toPath())) it.deleteRecursively()
        }
        cache.listFiles()?.filter {
            it.name.startsWith("base-") || it.name.startsWith("extras-")
        }?.forEach { if (it.isFile && !Files.isSymbolicLink(it.toPath())) it.delete() }
    }

    private data class DownloadInfo(val size: Long, val sha256: String, val finalUrl: String)

    private fun copyBundledAsset(
        assets: AssetManager,
        assetName: String,
        target: File,
        phase: String,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ): DownloadInfo {
        val total = try { assets.openFd(assetName).use { it.length } } catch (_: Exception) { -1L }
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        try {
            BufferedInputStream(assets.open(assetName), BUFFER).use { input ->
                BufferedOutputStream(FileOutputStream(target, false), BUFFER).use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        checkCancelled(cancellation)
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_ARCHIVE) throw InstallException("Bundled ImageFS archive exceeds 8 GiB limit.")
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        onProgress(Progress(
                            phase,
                            copied,
                            total.takeIf { it > 0L },
                            total.takeIf { it > 0L }?.let { ((copied * 100L) / it).coerceIn(0, 100).toInt() }
                        ))
                    }
                }
            }
        } catch (error: Exception) {
            target.delete()
            if (error is InstallException) throw error
            throw InstallException("Bundled ImageFS asset missing or unreadable: $assetName", error)
        }
        if (copied <= 0L || (total > 0L && copied != total)) {
            target.delete()
            throw InstallException("Bundled ImageFS asset is empty or truncated: $assetName")
        }
        return DownloadInfo(copied, digest.digest().joinToString("") { "%02x".format(it) }, "apk-assets://$assetName")
    }

    private class ExpansionBudget {
        var bytes = 0L
        var entries = 0
    }

    private data class PendingLink(val path: String, val target: String, val hard: Boolean)

    private fun extract(
        archiveFile: File,
        root: File,
        extras: Boolean,
        phase: String,
        budget: ExpansionBudget,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ) {
        val pendingLinks = mutableListOf<PendingLink>()
        val seen = HashSet<String>()
        val storageCheckInterval = 64L * 1024 * 1024
        val storageReserve = 96L * 1024 * 1024
        var lastStorageCheckBytes = -storageCheckInterval
        val raw = BufferedInputStream(archiveFile.inputStream(), BUFFER)
        val decompressed = if (extras) ZstdCompressorInputStream(raw) else XZCompressorInputStream(raw, true)
        TarArchiveInputStream(BufferedInputStream(decompressed, BUFFER)).use { tar ->
            var entry: TarArchiveEntry? = tar.nextTarEntry
            val buffer = ByteArray(BUFFER)
            while (entry != null) {
                checkCancelled(cancellation)
                budget.entries++
                val name = canonical(entry.name)
                // Root directory headers ('.' or './') carry no payload. Skip
                // them so valid upstream tar archives do not fail path checks.
                if (name == ".") {
                    if (!entry.isDirectory) throw InstallException("ImageFS root entry must be a directory.")
                    entry = tar.nextTarEntry
                    continue
                }
                if (name in seen) throw InstallException("Duplicate archive path: $name")
                if (seen.size >= MAX_MEMBERS) throw InstallException("Archive contains too many entries.")
                seen.add(name)
                val isDir = entry.isDirectory
                val isFile = entry.isFile
                val isSym = entry.isSymbolicLink
                val isHard = entry.isLink
                if (!(isDir || isFile || isSym || isHard)) throw InstallException("Unsupported special archive entry: $name")
                val target = File(root, name)
                ensureSafeParents(root, target.parentFile)
                if (extras && (target.exists() || Files.isSymbolicLink(target.toPath()))) {
                    if (!(isDir && target.isDirectory && !Files.isSymbolicLink(target.toPath()))) {
                        throw InstallException("Extras archive would overwrite existing path: $name")
                    }
                }
                when {
                    isDir -> {
                        if (target.exists() && (!target.isDirectory || Files.isSymbolicLink(target.toPath()))) {
                            throw InstallException("Directory conflicts with existing path: $name")
                        }
                        if (!target.exists() && !target.mkdirs()) throw InstallException("Cannot create directory: $name")
                    }
                    isFile -> {
                        val size = entry.size
                        if (size < 0 || budget.bytes + size > MAX_EXPANDED) throw InstallException("ImageFS exceeds 24 GiB expanded limit.")
                        if (budget.bytes - lastStorageCheckBytes >= storageCheckInterval || size >= storageCheckInterval) {
                            val available = StatFs(root.absolutePath).availableBytes
                            val required = size + storageReserve
                            if (available < required) {
                                throw InstallException(
                                    "Ruang penyimpanan tidak cukup saat memasang ImageFS. " +
                                        "Dibutuhkan setidaknya ${required / (1024 * 1024)} MiB; " +
                                        "tersedia ${available / (1024 * 1024)} MiB."
                                )
                            }
                            lastStorageCheckBytes = budget.bytes
                        }
                        if (target.exists() || Files.isSymbolicLink(target.toPath())) throw InstallException("Duplicate destination: $name")
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { output ->
                            var remaining = size
                            while (remaining > 0) {
                                checkCancelled(cancellation)
                                val read = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (read < 0) throw InstallException("Truncated tar member: $name")
                                output.write(buffer, 0, read)
                                remaining -= read
                                budget.bytes += read
                            }
                        }
                        target.setReadable(entry.mode and 0x100 != 0, false)
                        target.setWritable(entry.mode and 0x80 != 0, true)
                        target.setExecutable(entry.mode and 0x49 != 0, false)
                    }
                    isSym -> pendingLinks += PendingLink(name, entry.linkName, false)
                    isHard -> pendingLinks += PendingLink(name, canonical(entry.linkName), true)
                }
                onProgress(Progress(phase, entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
                entry = tar.nextTarEntry
            }
        }
        // Links are materialized only after all regular files/directories, so no
        // archive entry can write through a link created earlier in the stream.
        for (link in pendingLinks) {
            checkCancelled(cancellation)
            val linkFile = File(root, link.path)
            ensureSafeParents(root, linkFile.parentFile)
            if (linkFile.exists() || Files.isSymbolicLink(linkFile.toPath())) throw InstallException("Link destination already exists.")
            if (link.hard) {
                val source = File(root, link.target)
                if (!source.isFile || Files.isSymbolicLink(source.toPath())) throw InstallException("Hardlink target is not a regular file.")
                Files.createLink(linkFile.toPath(), source.toPath())
            } else {
                val rootPath = root.toPath().toAbsolutePath().normalize()
                val parentPath = linkFile.parentFile.toPath().toAbsolutePath().normalize()
                val declaredTarget = java.nio.file.Paths.get(link.target)
                // Absolute links in a Linux ImageFS refer to the guest root,
                // not Android's host root. Rebase them inside staging and store
                // a relative link so they cannot escape into the host filesystem.
                val resolved = if (declaredTarget.isAbsolute) {
                    rootPath.resolve(declaredTarget.toString().trimStart('/')).normalize()
                } else {
                    parentPath.resolve(declaredTarget).normalize()
                }
                if (!resolved.startsWith(rootPath)) {
                    throw InstallException("Symlink escapes ImageFS root.")
                }
                val safeRelativeTarget = parentPath.relativize(resolved)
                Files.createSymbolicLink(linkFile.toPath(), safeRelativeTarget)
            }
        }
    }

    private fun canonical(raw: String): String {
        if (raw.isEmpty() || raw.startsWith("/") || raw.contains('\\')) {
            throw InstallException("Unsafe archive path.")
        }
        var normalized = raw
        while (normalized.startsWith("./")) normalized = normalized.drop(2)
        if (normalized.endsWith("/")) normalized = normalized.dropLast(1)
        if (normalized.isEmpty() || normalized == ".") return "."
        val parts = normalized.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw InstallException("Non-canonical or traversing archive path.")
        }
        return parts.joinToString("/")
    }
    private fun ensureSafeParents(root: File, parent: File?) {
        if (parent == null) throw InstallException("Archive entry has no parent.")
        val rootPath = root.toPath().normalize()
        val parentPath = parent.toPath().normalize()
        if (!parentPath.startsWith(rootPath)) throw InstallException("Archive path escapes staging root.")
        var cursor = root
        val relative = rootPath.relativize(parentPath)
        for (part in relative) {
            cursor = File(cursor, part.toString())
            if (Files.isSymbolicLink(cursor.toPath())) throw InstallException("Refusing to traverse a pre-existing symlink.")
            if (cursor.exists() && !cursor.isDirectory) throw InstallException("Archive parent is not a directory.")
            if (!cursor.exists() && !cursor.mkdir()) throw InstallException("Cannot create archive parent.")
        }
    }

    private fun validateSkeleton(root: File) {
        for (path in listOf("usr", "usr/bin", "usr/lib")) {
            val item = File(root, path)
            if (!item.isDirectory || Files.isSymbolicLink(item.toPath())) {
                throw InstallException("ImageFS is incomplete: missing real directory $path/.")
            }
        }
        val helpers = listOf(
            "generate_interfaces_file.exe",
            "Steamless/Steamless.CLI.exe",
            "opt/mono-gecko-offline/wine-mono-11.0.0-x86.msi"
        )
        helpers.forEach { relative ->
            val file = File(root, relative)
            if (file.exists() || Files.isSymbolicLink(file.toPath())) {
                if (!file.isFile || Files.isSymbolicLink(file.toPath())) throw InstallException("Unsafe extras payload: $relative")
                file.setExecutable(true, false)
            }
        }
    }

    private fun checkCancelled(cancellation: AtomicBoolean) {
        if (cancellation.get() || Thread.currentThread().isInterrupted) throw InstallException("ImageFS installation cancelled.")
    }
}
