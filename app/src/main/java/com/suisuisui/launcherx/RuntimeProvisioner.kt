package com.suisuisui.launcherx

import android.content.Context
import android.content.res.AssetManager
import android.os.StatFs
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs the pinned Engine Runtime from an APK asset.
 *
 * The APK signature authenticates the bundled archive. Its pinned SHA-256 is
 * checked again before extraction. No network, shell, Python, Termux, or root
 * is required during runtime installation.
 */
object RuntimeProvisioner {
    private const val EXPECTED_ENGINE_VERSION = "0.4.0"
    private const val ARCHIVE_NAME = "Engine-Runtime-Lite-arm64-bionic-mali-g57.tar.zst"
    private const val BUNDLED_ASSET = "engine/$ARCHIVE_NAME"
    private const val EXPECTED_ARCHIVE_BYTES = 81_032_781L
    private const val EXPECTED_ARCHIVE_SHA256 =
        "032a4d42b94f23b607dac03484d04e040b45f36fe9232b0fbb0930c46811aee5"
    private const val MAX_ARCHIVE = 256L * 1024 * 1024
    private const val MAX_EXPANDED = 4L * 1024 * 1024 * 1024
    private const val MAX_MEMBERS = 100_000
    private const val BUFFER = 256 * 1024
    private const val DESTINATION_NAME = "runtime-$EXPECTED_ENGINE_VERSION"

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

    private data class ArchiveInfo(val size: Long, val sha256: String)
    private data class PendingLink(val path: String, val target: String, val hard: Boolean)
    private class ExpansionBudget {
        var bytes = 0L
        var entries = 0
    }

    @Synchronized
    fun install(
        context: Context,
        cancellation: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Progress) -> Unit = {}
    ): Result {
        val parent = File(context.filesDir, "engine")
        if (!parent.exists() && !parent.mkdirs()) {
            throw InstallException("Tidak bisa membuat direktori Engine.")
        }
        if (Files.isSymbolicLink(parent.toPath()) || !parent.isDirectory) {
            throw InstallException("Direktori Engine tidak aman.")
        }

        val bundledManifest = readBundledManifest(context.assets)
        val requiredFreeBytes = EXPECTED_ARCHIVE_BYTES +
            bundledManifest.expandedSizeBytes + 128L * 1024 * 1024
        val availableBytes = StatFs(parent.absolutePath).availableBytes
        if (availableBytes < requiredFreeBytes) {
            throw InstallException(
                "Ruang penyimpanan tidak cukup untuk Engine Runtime. " +
                    "Dibutuhkan sekitar ${requiredFreeBytes / (1024 * 1024)} MiB; " +
                    "tersedia ${availableBytes / (1024 * 1024)} MiB."
            )
        }

        val destination = File(parent, DESTINATION_NAME)
        if (destination.exists() || Files.isSymbolicLink(destination.toPath())) {
            try {
                return validateInstalled(destination, EXPECTED_ARCHIVE_SHA256)
            } catch (invalid: Exception) {
                // Only remove this app-owned, versioned destination. Keep the
                // failed copy quarantined until its rename succeeds.
                if (Files.isSymbolicLink(destination.toPath()) || !destination.isDirectory) {
                    throw InstallException("Folder runtime lama tidak aman; pemulihan otomatis dihentikan.", invalid)
                }
                val quarantine = File(parent, ".runtime-invalid-${UUID.randomUUID()}")
                try {
                    Files.move(destination.toPath(), quarantine.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    quarantine.deleteRecursively()
                } catch (error: Exception) {
                    throw InstallException("Runtime lama tidak valid dan tidak dapat dipindahkan untuk perbaikan.", error)
                }
            }
        }

        val cache = File(context.cacheDir, "engine-runtime").apply { mkdirs() }
        if (Files.isSymbolicLink(cache.toPath()) || !cache.isDirectory) {
            throw InstallException("Cache runtime tidak aman.")
        }
        cleanupStale(parent, cache)

        val archive = File(cache, "runtime-${UUID.randomUUID()}.tar.zst")
        val staging = File(parent, ".runtime-stage-${UUID.randomUUID()}")
        var activated = false
        try {
            checkCancelled(cancellation)
            onProgress(Progress("Memuat Engine Runtime bawaan APK"))
            val archiveInfo = copyBundledAsset(
                context.assets,
                BUNDLED_ASSET,
                archive,
                cancellation,
                onProgress
            )
            if (archiveInfo.size != EXPECTED_ARCHIVE_BYTES ||
                !archiveInfo.sha256.equals(EXPECTED_ARCHIVE_SHA256, ignoreCase = true)) {
                throw InstallException("Engine Runtime bawaan APK gagal verifikasi SHA-256.")
            }
            checkCancelled(cancellation)

            if (!staging.mkdir()) throw InstallException("Tidak bisa membuat direktori staging runtime.")
            val budget = ExpansionBudget()
            extract(archive, staging, budget, cancellation, onProgress)

            checkCancelled(cancellation)
            val runtimeRoot = File(staging, "runtime")
            val validated = validateInstalled(runtimeRoot, EXPECTED_ARCHIVE_SHA256)
            if (destination.exists() || Files.isSymbolicLink(destination.toPath())) {
                throw InstallException("Tujuan runtime muncul saat pemasangan.")
            }

            onProgress(Progress("Mengaktifkan Engine Runtime", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
            try {
                Files.move(runtimeRoot.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (error: Exception) {
                throw InstallException("Aktivasi runtime atomik gagal; runtime belum diaktifkan.", error)
            }
            activated = true
            File(destination, "launcherx-runtime-provenance.json").writeText(
                JSONObject()
                    .put("schema", 1)
                    .put("engine_version", EXPECTED_ENGINE_VERSION)
                    .put("archive", ARCHIVE_NAME)
                    .put("size_bytes", archiveInfo.size)
                    .put("sha256", archiveInfo.sha256)
                    .put("bundled_in_apk", true)
                    .put("integrity_mode", "apk-signature-plus-pinned-sha256")
                    .toString(2) + "\n"
            )
            onProgress(Progress("Engine Runtime siap", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
            return Result(destination.canonicalFile, validated.version, archiveInfo.sha256)
        } catch (error: InstallException) {
            throw error
        } catch (error: Exception) {
            throw InstallException(error.message ?: "Pemasangan Engine Runtime gagal.", error)
        } finally {
            archive.delete()
            if (!activated && staging.exists() && !Files.isSymbolicLink(staging.toPath())) {
                staging.deleteRecursively()
            }
        }
    }

    fun installedRuntime(context: Context): File? {
        val candidate = File(context.filesDir, "engine/$DESTINATION_NAME")
        return try {
            validateInstalled(candidate, EXPECTED_ARCHIVE_SHA256).runtime
        } catch (_: Exception) {
            null
        }
    }

    private data class BundledManifest(
        val expandedSizeBytes: Long
    )

    private fun readBundledManifest(assets: AssetManager): BundledManifest {
        return try {
            val manifest = assets.open("engine/manifest.json").bufferedReader().use {
                JSONObject(it.readText())
            }
            if (manifest.optInt("schema", -1) != 1 ||
                manifest.optString("archive") != ARCHIVE_NAME ||
                manifest.optString("engine_version") != EXPECTED_ENGINE_VERSION ||
                manifest.optLong("size_bytes", -1L) != EXPECTED_ARCHIVE_BYTES ||
                !manifest.optString("sha256").equals(EXPECTED_ARCHIVE_SHA256, ignoreCase = true)) {
                throw InstallException("Manifest Engine Runtime di APK tidak cocok dengan versi yang dipatok.")
            }
            val expanded = manifest.optLong("expanded_size_bytes", -1L)
            val entries = manifest.optLong("entry_count", -1L)
            if (expanded <= 0L || expanded > MAX_EXPANDED || entries <= 0L || entries > MAX_MEMBERS) {
                throw InstallException("Metadata ukuran ekstraksi Engine Runtime tidak valid.")
            }
            BundledManifest(expanded)
        } catch (error: InstallException) {
            throw error
        } catch (error: Exception) {
            throw InstallException("Manifest Engine Runtime bawaan APK tidak dapat dibaca.", error)
        }
    }

    private fun validateInstalled(root: File, archiveHash: String): Result {
        if (!root.isDirectory || Files.isSymbolicLink(root.toPath())) {
            throw InstallException("Runtime Engine belum lengkap.")
        }
        val manifestFile = File(root, "runtime-manifest.json")
        val engine = File(root, "bin/engine")
        val imagefsHelper = File(root, "bin/engine-imagefs")
        val overlay = File(root, "imagefs-overlay")
        val overlayChecksums = File(root, "imagefs-overlay.sha256")
        val prefix = File(root, "proton-prefix-template/.wine")
        val prefixChecksums = File(root, "proton-prefix-template/proton-prefix-template.sha256")
        if (!manifestFile.isFile || !engine.isFile || !imagefsHelper.isFile ||
            !overlay.isDirectory || !overlayChecksums.isFile ||
            !prefix.isDirectory || !prefixChecksums.isFile) {
            throw InstallException("Isi runtime Engine tidak lengkap.")
        }
        if (!engine.canRead() || !imagefsHelper.canRead()) {
            throw InstallException("Launcher Engine tidak dapat dibaca.")
        }
        val script = engine.readText()
        if (!script.contains("VERSION=\"$EXPECTED_ENGINE_VERSION\"")) {
            throw InstallException("Versi launcher Engine tidak cocok.")
        }
        val manifest = JSONObject(manifestFile.readText())
        if (manifest.optInt("schema", -1) != 1 ||
            manifest.optString("name") != "MediaTek Mali-G57 / Android ARM64" ||
            manifest.optString("self_booting").toBoolean()) {
            throw InstallException("Manifest runtime bukan paket ARM64 Mali-G57 yang diharapkan.")
        }
        val components = manifest.optJSONArray("components")
            ?: throw InstallException("Daftar komponen runtime hilang.")
        var protonPath: String? = null
        var hasBox64 = false
        for (i in 0 until components.length()) {
            val component = components.getJSONObject(i)
            when (component.optString("category")) {
                "proton" -> protonPath = component.optString("relative_path")
                "box64" -> hasBox64 = true
            }
        }
        if (!hasBox64) throw InstallException("Komponen Box64 tidak tercatat.")
        val relative = protonPath ?: throw InstallException("Komponen Proton tidak tercatat.")
        validateRelative(relative)
        val proton = safeChild(root, relative)
        if (!File(proton, "bin/wine").isFile || !File(proton, "bin/wineboot").isFile) {
            throw InstallException("Launcher Wine/Proton tidak ditemukan.")
        }
        for (name in listOf("system.reg", "user.reg", "userdef.reg")) {
            if (!File(prefix, name).isFile) throw InstallException("Template prefix tidak memiliki $name.")
        }
        val c = File(prefix, "dosdevices/c:")
        val z = File(prefix, "dosdevices/z:")
        if (!Files.isSymbolicLink(c.toPath()) ||
            Files.readSymbolicLink(c.toPath()).toString() != "../drive_c" ||
            !Files.isSymbolicLink(z.toPath()) ||
            Files.readSymbolicLink(z.toPath()).toString() != "/") {
            throw InstallException("Tautan DOS prefix Engine tidak valid.")
        }
        return Result(root.canonicalFile, EXPECTED_ENGINE_VERSION, archiveHash)
    }

    private fun copyBundledAsset(
        assets: AssetManager,
        assetName: String,
        target: File,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ): ArchiveInfo {
        val digest = MessageDigest.getInstance("SHA-256")
        var copied = 0L
        try {
            BufferedInputStream(assets.open(assetName, AssetManager.ACCESS_STREAMING), BUFFER).use { input ->
                BufferedOutputStream(FileOutputStream(target, false), BUFFER).use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        checkCancelled(cancellation)
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_ARCHIVE || copied > EXPECTED_ARCHIVE_BYTES) {
                            throw InstallException("Engine Runtime bawaan APK melewati batas ukuran.")
                        }
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        onProgress(
                            Progress(
                                "Menyalin Engine Runtime",
                                copied,
                                EXPECTED_ARCHIVE_BYTES,
                                ((copied * 100L) / EXPECTED_ARCHIVE_BYTES).coerceIn(0, 100).toInt()
                            )
                        )
                    }
                }
            }
        } catch (error: Exception) {
            target.delete()
            if (error is InstallException) throw error
            throw InstallException("Aset Engine Runtime tidak ditemukan atau tidak dapat dibaca: $assetName", error)
        }
        if (copied != EXPECTED_ARCHIVE_BYTES) {
            target.delete()
            throw InstallException("Aset Engine Runtime terpotong: $copied/$EXPECTED_ARCHIVE_BYTES bytes.")
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        return ArchiveInfo(copied, hash)
    }

    private fun extract(
        archive: File,
        root: File,
        budget: ExpansionBudget,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ) {
        val pendingLinks = mutableListOf<PendingLink>()
        val directoryModes = LinkedHashMap<String, Int>()
        val seen = HashSet<String>()
        val raw = BufferedInputStream(archive.inputStream(), BUFFER)
        val decompressed = ZstdCompressorInputStream(raw)
        TarArchiveInputStream(BufferedInputStream(decompressed, BUFFER)).use { tar ->
            var entry: TarArchiveEntry? = tar.nextTarEntry
            val buffer = ByteArray(BUFFER)
            while (entry != null) {
                checkCancelled(cancellation)
                budget.entries++
                if (budget.entries > MAX_MEMBERS) {
                    throw InstallException("Arsip runtime memiliki terlalu banyak entri.")
                }
                val name = canonical(entry.name)
                if (name == ".") {
                    if (!entry.isDirectory) throw InstallException("Root arsip runtime harus berupa direktori.")
                    entry = tar.nextTarEntry
                    continue
                }
                if ((name != "runtime" && !name.startsWith("runtime/")) || !seen.add(name)) {
                    throw InstallException("Path runtime duplikat atau di luar root arsip: $name")
                }

                val directory = entry.isDirectory
                val regular = entry.isFile
                val symbolic = entry.isSymbolicLink
                val hard = entry.isLink
                if (!(directory || regular || symbolic || hard)) {
                    throw InstallException("Jenis entri runtime tidak didukung: $name")
                }

                val target = File(root, name)
                ensureSafeParents(root, target.parentFile)
                when {
                    directory -> {
                        if (Files.isSymbolicLink(target.toPath()) ||
                            (target.exists() && !target.isDirectory)) {
                            throw InstallException("Direktori runtime bertabrakan dengan file lain: $name")
                        }
                        if (!target.exists() && !target.mkdirs()) {
                            throw InstallException("Tidak bisa membuat direktori runtime: $name")
                        }
                        // Apply directory modes after all descendants are written;
                        // upstream may mark some directories read-only.
                        directoryModes[name] = entry.mode
                    }
                    regular -> {
                        val size = entry.size
                        if (size < 0 || budget.bytes + size > MAX_EXPANDED) {
                            throw InstallException("Isi runtime melewati batas ekstraksi 4 GiB.")
                        }
                        if (target.exists() || Files.isSymbolicLink(target.toPath())) {
                            throw InstallException("File runtime bertabrakan dengan entri lain: $name")
                        }
                        target.parentFile?.let {
                            if (!it.exists() && !it.mkdirs()) {
                                throw InstallException("Tidak bisa membuat parent runtime: $name")
                            }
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
                        target.setReadable((entry.mode and 0x124) != 0, false)
                        target.setWritable((entry.mode and 0x92) != 0, true)
                        target.setExecutable((entry.mode and 0x49) != 0, false)
                    }
                    symbolic -> pendingLinks += PendingLink(name, entry.linkName, false)
                    hard -> pendingLinks += PendingLink(name, entry.linkName, true)
                }
                onProgress(Progress("Mengekstrak Engine Runtime", entriesExtracted = budget.entries, bytesExpanded = budget.bytes))
                entry = tar.nextTarEntry
            }
        }

        // Materialize hard links only after regular files are available.
        for (link in pendingLinks.filter { it.hard }) {
            checkCancelled(cancellation)
            val linkFile = File(root, link.path)
            ensureSafeParents(root, linkFile.parentFile)
            if (linkFile.exists() || Files.isSymbolicLink(linkFile.toPath())) {
                throw InstallException("Tujuan hardlink runtime sudah ada: ${link.path}")
            }
            val targetName = canonical(link.target)
            if (targetName != "runtime" && !targetName.startsWith("runtime/")) {
                throw InstallException("Target hardlink keluar dari root runtime: ${link.path}")
            }
            val target = File(root, targetName)
            if (!target.isFile || Files.isSymbolicLink(target.toPath())) {
                throw InstallException("Target hardlink runtime tidak valid: ${link.target}")
            }
            Files.createLink(linkFile.toPath(), target.toPath())
        }

        for (link in pendingLinks.filterNot { it.hard }) {
            checkCancelled(cancellation)
            val linkFile = File(root, link.path)
            ensureSafeParents(root, linkFile.parentFile)
            if (linkFile.exists() || Files.isSymbolicLink(linkFile.toPath())) {
                throw InstallException("Tujuan symlink runtime sudah ada: ${link.path}")
            }
            if (link.target == "/") {
                if (link.path != "runtime/proton-prefix-template/.wine/dosdevices/z:") {
                    throw InstallException("Symlink absolut runtime tidak diizinkan: ${link.path}")
                }
            } else {
                if (link.target.isEmpty() || link.target.contains('\\\\')) {
                    throw InstallException("Target symlink runtime tidak valid: ${link.path}")
                }
                val resolved = linkFile.parentFile.toPath().resolve(link.target).normalize()
                if (!resolved.startsWith(root.toPath().normalize())) {
                    throw InstallException("Symlink runtime keluar dari direktori staging: ${link.path}")
                }
            }
            Files.createSymbolicLink(linkFile.toPath(), java.nio.file.Paths.get(link.target))
        }

        for ((name, mode) in directoryModes.entries.sortedByDescending { it.key.count { char -> char == '/' } }) {
            checkCancelled(cancellation)
            val directory = File(root, name)
            directory.setReadable((mode and 0x124) != 0, false)
            directory.setWritable((mode and 0x92) != 0, true)
            directory.setExecutable((mode and 0x49) != 0, false)
        }
    }

    private fun canonical(raw: String): String {
        if (raw.isEmpty() || raw.startsWith("/") || raw.contains('\\\\')) {
            throw InstallException("Path arsip runtime tidak aman.")
        }
        var value = raw
        while (value.startsWith("./")) value = value.drop(2)
        if (value.endsWith("/")) value = value.dropLast(1)
        if (value.isEmpty() || value == ".") return "."
        val parts = value.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw InstallException("Path arsip runtime mengandung traversal.")
        }
        return parts.joinToString("/")
    }

    private fun safeChild(root: File, relative: String): File {
        validateRelative(relative)
        val base = root.absoluteFile.toPath().normalize()
        val child = base.resolve(relative).normalize()
        if (!child.startsWith(base)) throw InstallException("Path keluar dari direktori runtime.")
        var cursor = base
        val parts = base.relativize(child)
        for ((index, part) in parts.withIndex()) {
            cursor = cursor.resolve(part)
            if (index < parts.nameCount - 1 && Files.isSymbolicLink(cursor)) {
                throw InstallException("Path runtime melewati symlink: $relative")
            }
        }
        return child.toFile()
    }

    private fun validateRelative(value: String) {
        if (value.isBlank() || value.startsWith("/") || value.contains('\\\\') ||
            value.split('/').any { it.isBlank() || it == "." || it == ".." }) {
            throw InstallException("Path relatif runtime tidak aman: $value")
        }
    }

    private fun ensureSafeParents(root: File, parent: File?) {
        if (parent == null) throw InstallException("Entri runtime tidak memiliki parent.")
        val base = root.toPath().toAbsolutePath().normalize()
        val target = parent.toPath().toAbsolutePath().normalize()
        if (!target.startsWith(base)) throw InstallException("Path parent runtime keluar dari staging.")
        var cursor = root
        for (part in base.relativize(target)) {
            cursor = File(cursor, part.toString())
            if (Files.isSymbolicLink(cursor.toPath())) {
                throw InstallException("Tidak boleh mengekstrak runtime melalui symlink.")
            }
            if (cursor.exists() && !cursor.isDirectory) {
                throw InstallException("Parent runtime bukan direktori.")
            }
            if (!cursor.exists() && !cursor.mkdir()) {
                throw InstallException("Gagal membuat parent runtime.")
            }
        }
    }

    private fun cleanupStale(parent: File, cache: File) {
        parent.listFiles()?.filter {
            it.name.startsWith(".runtime-stage-")
        }?.forEach {
            if (it.isDirectory && !Files.isSymbolicLink(it.toPath())) it.deleteRecursively()
        }
        cache.listFiles()?.filter {
            it.name.startsWith("runtime-")
        }?.forEach {
            if (it.isFile && !Files.isSymbolicLink(it.toPath())) it.delete()
        }
    }

    private fun checkCancelled(cancellation: AtomicBoolean) {
        if (cancellation.get() || Thread.currentThread().isInterrupted) {
            throw InstallException("Pemasangan runtime dibatalkan.")
        }
    }
}
