package com.suisuisui.launcherx

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads the public Engine release, verifies its published SHA-256 asset,
 * and atomically installs the immutable runtime bundle in app-private storage.
 * No shell, Python, Termux, or root is used.
 */
object RuntimeProvisioner {
    private const val OWNER = "suisuisui734-spec"
    private const val REPOSITORY = "Engine"
    private const val RELEASE_TAG = "runtime-latest"
    private const val ARCHIVE_NAME = "Engine-Runtime-Lite-arm64-bionic-mali-g57.tar.zst"
    private const val CHECKSUM_NAME = "$ARCHIVE_NAME.sha256"
    private const val EXPECTED_ENGINE_VERSION = "0.4.0"
    private const val RELEASE_API = "https://api.github.com/repos/$OWNER/$REPOSITORY/releases/tags/$RELEASE_TAG"
    private const val MAX_ARCHIVE = 2L * 1024 * 1024 * 1024
    private const val MAX_EXPANDED = 4L * 1024 * 1024 * 1024
    private const val MAX_MEMBERS = 100_000
    private const val BUFFER = 1024 * 1024
    private val allowedHosts = setOf(
        "api.github.com",
        "github.com",
        "release-assets.githubusercontent.com",
        "objects.githubusercontent.com"
    )

    data class Progress(
        val phase: String,
        val bytesReceived: Long = 0,
        val totalBytes: Long? = null,
        val percent: Int? = null,
        val entriesExtracted: Int = 0,
        val bytesExpanded: Long = 0
    )

    data class Result(val runtime: File, val version: String, val archiveSha256: String)

    class InstallException(message: String, cause: Throwable? = null) : Exception(message, cause)

    @Synchronized
    fun install(
        context: Context,
        cancellation: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Progress) -> Unit = {}
    ): Result {
        val parent = File(context.filesDir, "engine")
        if (!parent.exists() && !parent.mkdirs()) throw InstallException("Tidak bisa membuat direktori Engine.")
        if (Files.isSymbolicLink(parent.toPath()) || !parent.isDirectory) {
            throw InstallException("Direktori Engine tidak aman.")
        }
        val destination = File(parent, "runtime-$EXPECTED_ENGINE_VERSION")
        if (destination.exists()) {
            return validateInstalled(destination, null)
        }

        val cache = File(context.cacheDir, "engine-runtime-downloads").apply { mkdirs() }
        cleanupStale(parent, cache)
        val archive = File(cache, "runtime-$EXPECTED_ENGINE_VERSION-${UUID.randomUUID()}.tar.zst")
        val staging = File(parent, ".runtime-stage-${UUID.randomUUID()}")
        var activated = false
        try {
            checkCancelled(cancellation)
            onProgress(Progress("release-metadata"))
            val release = JSONObject(fetchText(RELEASE_API, 1024 * 1024))
            if (release.optString("tag_name") != RELEASE_TAG) {
                throw InstallException("Tag runtime Engine tidak sesuai.")
            }
            val assets = release.optJSONArray("assets") ?: throw InstallException("Daftar aset runtime tidak ditemukan.")
            var archiveUrl: String? = null
            var checksumUrl: String? = null
            var archiveSize = -1L
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                when (asset.optString("name")) {
                    ARCHIVE_NAME -> {
                        archiveUrl = asset.optString("browser_download_url")
                        archiveSize = asset.optLong("size", -1L)
                    }
                    CHECKSUM_NAME -> checksumUrl = asset.optString("browser_download_url")
                }
            }
            val source = archiveUrl ?: throw InstallException("Arsip runtime belum dipublikasikan.")
            val checksumSource = checksumUrl ?: throw InstallException("Checksum runtime belum dipublikasikan.")
            if (archiveSize <= 0L || archiveSize > MAX_ARCHIVE) throw InstallException("Ukuran arsip runtime tidak valid.")
            validateUrl(source)
            validateUrl(checksumSource)

            onProgress(Progress("download-checksum"))
            val checksumText = fetchText(checksumSource, 4096)
            val checksumPattern = Regex("(?m)^([0-9a-fA-F]{64})\\s+\\*?" + Regex.escape(ARCHIVE_NAME) + "\\s*$")
            val expectedHash = checksumPattern.find(checksumText)?.groupValues?.get(1)?.lowercase()
                ?: throw InstallException("Format checksum runtime tidak valid.")

            val downloadInfo = download(source, archive, archiveSize, cancellation, onProgress)
            checkCancelled(cancellation)
            if (!downloadInfo.sha256.equals(expectedHash, ignoreCase = true)) {
                throw InstallException("SHA-256 runtime tidak cocok; arsip ditolak.")
            }

            if (!staging.mkdir()) throw InstallException("Tidak bisa membuat direktori staging runtime.")
            val budget = ExpansionBudget()
            extract(archive, staging, budget, cancellation, onProgress)
            checkCancelled(cancellation)
            val runtimeRoot = File(staging, "runtime")
            val validated = validateInstalled(runtimeRoot, expectedHash)
            if (destination.exists() || Files.isSymbolicLink(destination.toPath())) {
                throw InstallException("Tujuan runtime muncul saat pemasangan.")
            }
            onProgress(Progress("activate", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
            try {
                Files.move(runtimeRoot.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (error: Exception) {
                throw InstallException("Aktivasi runtime atomik gagal.", error)
            }
            activated = true
            onProgress(Progress("complete", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
            return Result(destination.canonicalFile, validated.version, expectedHash)
        } catch (error: InstallException) {
            throw error
        } catch (error: Exception) {
            throw InstallException(error.message ?: "Pemasangan runtime Engine gagal.", error)
        } finally {
            archive.delete()
            if (!activated) staging.deleteRecursively()
        }
    }

    fun installedRuntime(context: Context): File? {
        val candidate = File(context.filesDir, "engine/runtime-$EXPECTED_ENGINE_VERSION")
        return try {
            validateInstalled(candidate, null).runtime
        } catch (_: Exception) {
            null
        }
    }

    private fun validateInstalled(root: File, archiveHash: String?): Result {
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) {
            throw InstallException("Runtime Engine belum lengkap.")
        }
        val manifestFile = File(root, "runtime-manifest.json")
        val engine = File(root, "bin/engine")
        val imagefsHelper = File(root, "bin/engine-imagefs")
        val overlay = File(root, "imagefs-overlay")
        val overlayChecksums = File(root, "imagefs-overlay.sha256")
        if (!manifestFile.isFile || !engine.isFile || !imagefsHelper.isFile ||
            !overlay.isDirectory || !overlayChecksums.isFile) {
            throw InstallException("Isi runtime Engine tidak lengkap.")
        }
        val script = engine.readText()
        if (!script.contains("VERSION=\"$EXPECTED_ENGINE_VERSION\"")) {
            throw InstallException("Versi launcher Engine tidak cocok.")
        }
        val manifest = JSONObject(manifestFile.readText())
        if (manifest.optInt("schema", -1) != 1 ||
            manifest.optString("name") != "MediaTek Mali-G57 / Android ARM64") {
            throw InstallException("Manifest runtime bukan profil ARM64 Mali-G57 yang diharapkan.")
        }
        val components = manifest.optJSONArray("components") ?: throw InstallException("Daftar komponen runtime hilang.")
        var protonPath: String? = null
        for (i in 0 until components.length()) {
            val component = components.getJSONObject(i)
            if (component.optString("category") == "proton") protonPath = component.optString("relative_path")
        }
        val proton = protonPath?.let { File(root, it) } ?: throw InstallException("Komponen Proton tidak tercatat.")
        if (!File(proton, "bin/wine").exists() || !File(proton, "bin/wineboot").exists()) {
            throw InstallException("Launcher Wine/Proton tidak ditemukan.")
        }
        return Result(root.canonicalFile, EXPECTED_ENGINE_VERSION, archiveHash ?: "")
    }

    private data class DownloadInfo(val size: Long, val sha256: String)
    private fun download(
        source: String,
        target: File,
        expectedSize: Long,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ): DownloadInfo {
        var current = source
        var connection: HttpURLConnection? = null
        try {
            repeat(11) { hop ->
                validateUrl(current)
                connection = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 120_000
                    setRequestProperty("User-Agent", "LauncherX-Engine-Provisioner/1.0")
                    connect()
                }
                val code = connection!!.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection!!.getHeaderField("Location")
                        ?: throw InstallException("Redirect runtime tidak memiliki Location.")
                    val next = URL(URL(current), location).toString()
                    connection!!.disconnect()
                    connection = null
                    if (hop == 10) throw InstallException("Terlalu banyak redirect unduhan runtime.")
                    validateUrl(next)
                    current = next
                } else {
                    if (code !in 200..299) throw InstallException("Unduhan runtime gagal: HTTP $code.")
                    val length = connection!!.contentLengthLong.takeIf { it > 0 }
                    if (length != null && length != expectedSize) throw InstallException("Ukuran arsip berbeda dari metadata GitHub.")
                    val digest = MessageDigest.getInstance("SHA-256")
                    var received = 0L
                    BufferedInputStream(connection!!.inputStream, BUFFER).use { input ->
                        BufferedOutputStream(FileOutputStream(target, false), BUFFER).use { output ->
                            val buffer = ByteArray(BUFFER)
                            while (true) {
                                checkCancelled(cancellation)
                                val count = input.read(buffer)
                                if (count < 0) break
                                received += count
                                if (received > MAX_ARCHIVE || received > expectedSize) {
                                    throw InstallException("Unduhan runtime melewati batas ukuran.")
                                }
                                output.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                onProgress(Progress(
                                    "download-runtime", received, expectedSize,
                                    ((received * 100L) / expectedSize).coerceIn(0, 100).toInt()
                                ))
                            }
                        }
                    }
                    if (received != expectedSize) throw InstallException("Unduhan runtime terpotong.")
                    return DownloadInfo(received, digest.digest().joinToString("") { "%02x".format(it) })
                }
            }
            throw InstallException("Batas redirect runtime terlampaui.")
        } finally {
            connection?.disconnect()
        }
    }

    private fun fetchText(source: String, maxBytes: Int): String {
        var current = source
        var connection: HttpURLConnection? = null
        try {
            repeat(11) { hop ->
                validateUrl(current)
                connection = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "LauncherX-Engine-Provisioner/1.0")
                    setRequestProperty("Accept", "application/vnd.github+json")
                    connect()
                }
                val code = connection!!.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection!!.getHeaderField("Location")
                        ?: throw InstallException("Redirect metadata tidak memiliki Location.")
                    val next = URL(URL(current), location).toString()
                    connection!!.disconnect()
                    connection = null
                    if (hop == 10) throw InstallException("Terlalu banyak redirect metadata.")
                    validateUrl(next)
                    current = next
                } else {
                    if (code !in 200..299) throw InstallException("Metadata runtime gagal: HTTP $code.")
                    val output = java.io.ByteArrayOutputStream()
                    connection!!.inputStream.use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (output.size() + count > maxBytes) throw InstallException("Metadata runtime terlalu besar.")
                            output.write(buffer, 0, count)
                        }
                    }
                    return output.toString(Charsets.UTF_8.name())
                }
            }
            throw InstallException("Batas redirect metadata terlampaui.")
        } finally {
            connection?.disconnect()
        }
    }

    private fun validateUrl(value: String) {
        val url = URL(value)
        if (url.protocol != "https" || url.host.lowercase() !in allowedHosts || url.userInfo != null) {
            throw InstallException("Host unduhan runtime tidak diizinkan.")
        }
    }

    private class ExpansionBudget {
        var bytes = 0L
        var entries = 0
    }

    private data class PendingLink(val path: String, val target: String)

    private fun extract(
        archive: File,
        root: File,
        budget: ExpansionBudget,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ) {
        val pendingLinks = mutableListOf<PendingLink>()
        val seen = HashSet<String>()
        val raw = BufferedInputStream(archive.inputStream(), BUFFER)
        val decompressed = ZstdCompressorInputStream(raw)
        TarArchiveInputStream(BufferedInputStream(decompressed, BUFFER)).use { tar ->
            var entry: TarArchiveEntry? = tar.nextTarEntry
            val buffer = ByteArray(BUFFER)
            while (entry != null) {
                checkCancelled(cancellation)
                budget.entries++
                if (budget.entries > MAX_MEMBERS) throw InstallException("Arsip runtime memiliki terlalu banyak entri.")
                val name = canonical(entry.name)
                if ((name != "runtime" && !name.startsWith("runtime/")) || name in seen) {
                    throw InstallException("Path runtime duplikat atau di luar root arsip: $name")
                }
                if (name == "runtime" && !entry.isDirectory) {
                    throw InstallException("Root arsip runtime harus berupa direktori.")
                }
                seen.add(name)
                val directory = entry.isDirectory
                val regular = entry.isFile
                val symbolic = entry.isSymbolicLink
                if (!(directory || regular || symbolic) || entry.isLink) {
                    throw InstallException("Jenis entri runtime tidak didukung: $name")
                }
                val target = File(root, name)
                ensureSafeParents(root, target.parentFile)
                when {
                    directory -> {
                        if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                            throw InstallException("Direktori runtime duplikat: $name")
                        }
                        if (!target.mkdir()) throw InstallException("Tidak bisa membuat direktori runtime: $name")
                    }
                    regular -> {
                        val size = entry.size
                        if (size < 0 || budget.bytes + size > MAX_EXPANDED) {
                            throw InstallException("Isi runtime melewati batas ekstraksi.")
                        }
                        if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                            throw InstallException("File runtime duplikat: $name")
                        }
                        FileOutputStream(target).use { output ->
                            var remaining = size
                            while (remaining > 0) {
                                checkCancelled(cancellation)
                                val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (count < 0) throw InstallException("Entri runtime terpotong: $name")
                                output.write(buffer, 0, count)
                                remaining -= count
                                budget.bytes += count
                            }
                        }
                        target.setReadable(entry.mode and 0x100 != 0, false)
                        target.setWritable(entry.mode and 0x80 != 0, true)
                        target.setExecutable(entry.mode and 0x49 != 0, false)
                    }
                    symbolic -> pendingLinks += PendingLink(name, entry.linkName)
                }
                onProgress(Progress("extract-runtime", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
                entry = tar.nextTarEntry
            }
        }
        for (link in pendingLinks) {
            checkCancelled(cancellation)
            val linkFile = File(root, link.path)
            ensureSafeParents(root, linkFile.parentFile)
            if (linkFile.exists() || Files.isSymbolicLink(linkFile.toPath())) {
                throw InstallException("Tujuan symlink runtime sudah ada.")
            }
            if (link.target == "/") {
                if (link.path != "runtime/proton-prefix-template/.wine/dosdevices/z:") {
                    throw InstallException("Symlink absolut runtime tidak diizinkan.")
                }
            } else {
                val resolved = linkFile.parentFile.toPath().resolve(link.target).normalize()
                if (!resolved.startsWith(root.toPath().normalize())) {
                    throw InstallException("Symlink runtime keluar dari direktori staging.")
                }
            }
            Files.createSymbolicLink(linkFile.toPath(), java.nio.file.Paths.get(link.target))
        }
    }

    private fun canonical(raw: String): String {
        val value = if (raw.endsWith("/")) raw.dropLast(1) else raw
        if (value.isEmpty() || value.startsWith("/") || value.contains('\\')) {
            throw InstallException("Path arsip runtime tidak aman.")
        }
        val parts = value.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw InstallException("Path arsip runtime mengandung traversal.")
        }
        return parts.joinToString("/")
    }

    private fun ensureSafeParents(root: File, parent: File?) {
        if (parent == null) throw InstallException("Entri runtime tidak memiliki parent.")
        val base = root.toPath().normalize()
        val target = parent.toPath().normalize()
        if (!target.startsWith(base)) throw InstallException("Path parent runtime keluar dari staging.")
        var cursor = root
        for (part in base.relativize(target)) {
            cursor = File(cursor, part.toString())
            if (Files.isSymbolicLink(cursor.toPath())) throw InstallException("Tidak boleh mengekstrak melalui symlink.")
            if (cursor.exists() && !cursor.isDirectory) throw InstallException("Parent runtime bukan direktori.")
            if (!cursor.exists() && !cursor.mkdir()) throw InstallException("Gagal membuat parent runtime.")
        }
    }

    private fun cleanupStale(parent: File, cache: File) {
        parent.listFiles()?.filter { it.name.startsWith(".runtime-stage-") }?.forEach {
            if (it.isDirectory && !Files.isSymbolicLink(it.toPath())) it.deleteRecursively()
        }
        cache.listFiles()?.filter { it.name.startsWith("runtime-") }?.forEach {
            if (it.isFile && !Files.isSymbolicLink(it.toPath())) it.delete()
        }
    }

    private fun checkCancelled(cancellation: AtomicBoolean) {
        if (cancellation.get() || Thread.currentThread().isInterrupted) {
            throw InstallException("Pemasangan runtime dibatalkan.")
        }
    }
}
