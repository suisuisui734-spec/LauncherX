package com.suisuisui.launcherx

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Prepares mutable ImageFS state from a verified immutable Engine bundle.
 * This is intentionally implemented with Android/JVM file APIs: the desktop
 * shell helper depends on utilities that are not guaranteed on Android.
 */
object EngineSetupProvisioner {
    data class Result(val imageFs: File, val prefix: File, val protonComponent: File, val overlayFiles: Int)
    data class Progress(
        val phase: String,
        val completedFiles: Int = 0,
        val totalFiles: Int = 0,
        val bytesCompleted: Long = 0,
        val totalBytes: Long = 0
    )

    class SetupException(message: String, cause: Throwable? = null) : Exception(message, cause)

    @Synchronized
    fun prepare(
        context: Context,
        cancellation: AtomicBoolean = AtomicBoolean(false),
        onProgress: (Progress) -> Unit = {}
    ): Result {
        checkCancelled(cancellation)
        val imageFs = File(context.filesDir, "engine/imagefs")
        val runtime = RuntimeProvisioner.installedRuntime(context)
            ?: throw SetupException("Engine Runtime belum terpasang atau tidak valid.")
        val provenance = File(imageFs, "engine-imagefs-provenance.json")
        if (!imageFs.isDirectory || Files.isSymbolicLink(imageFs.toPath()) || !provenance.isFile) {
            throw SetupException("ImageFS Bionic belum terpasang dengan benar.")
        }
        listOf("usr", "usr/bin", "usr/lib").forEach {
            val dir = File(imageFs, it)
            if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) {
                throw SetupException("Struktur ImageFS tidak valid: $it")
            }
        }

        val manifest = JSONObject(File(runtime, "runtime-manifest.json").readText())
        val components = manifest.optJSONArray("components") ?: throw SetupException("Manifest komponen hilang.")
        var protonRelative: String? = null
        for (i in 0 until components.length()) {
            val item = components.getJSONObject(i)
            if (item.optString("category") == "proton") protonRelative = item.optString("relative_path")
        }
        val protonPath = protonRelative ?: throw SetupException("Komponen Proton tidak tercatat.")
        val proton = safeChild(runtime, protonPath)
        if (!proton.name.startsWith("proton-") ||
            !File(proton, "bin/wine").isFile || !File(proton, "bin/wine").canExecute() ||
            !File(proton, "bin/wineboot").isFile || !File(proton, "bin/wineboot").canExecute()) {
            throw SetupException("Komponen Proton tidak lengkap atau tidak executable.")
        }

        // Install the prefix before overlay files, because Proton files may target
        // home/xuser/.wine/drive_c/windows/system32 and syswow64.
        val template = File(runtime, "proton-prefix-template")
        val templateChecksums = File(template, "proton-prefix-template.sha256")
        val sourcePrefix = File(template, ".wine")
        val prefixParent = File(imageFs, "home/xuser")
        ensureRealDirectory(imageFs, File(imageFs, "home"))
        ensureRealDirectory(imageFs, prefixParent)
        val targetPrefix = File(prefixParent, ".wine")
        if (!targetPrefix.exists() && !Files.isSymbolicLink(targetPrefix.toPath())) {
            copyPrefix(sourcePrefix, targetPrefix, imageFs, templateChecksums, cancellation, onProgress)
            validatePrefix(targetPrefix, imageFs)
        } else {
            migrateLegacyZDrive(targetPrefix, imageFs)
            validatePrefix(targetPrefix, imageFs)
        }

        checkCancelled(cancellation)
        val overlay = File(runtime, "imagefs-overlay")
        val overlayChecksums = File(runtime, "imagefs-overlay.sha256")
        val overlayCount = installOverlay(imageFs, overlay, overlayChecksums, cancellation, onProgress)

        val opt = File(imageFs, "opt")
        ensureRealDirectory(imageFs, opt)
        val link = File(opt, proton.name)
        if (Files.isSymbolicLink(link.toPath())) {
            val existing = Files.readSymbolicLink(link.toPath()).toString()
            if (File(existing).canonicalFile != proton.canonicalFile) {
                throw SetupException("Tautan Proton yang sudah ada menunjuk ke lokasi berbeda.")
            }
        } else if (link.exists()) {
            throw SetupException("Lokasi komponen Proton sudah digunakan.")
        } else {
            Files.createSymbolicLink(link.toPath(), proton.canonicalFile.toPath())
        }

        return Result(imageFs.canonicalFile, targetPrefix.canonicalFile, proton.canonicalFile, overlayCount)
    }

    private fun installOverlay(
        imageFs: File,
        overlay: File,
        checksums: File,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ): Int {
        if (!overlay.isDirectory || Files.isSymbolicLink(overlay.toPath()) || !checksums.isFile) {
            throw SetupException("Payload overlay Engine tidak lengkap.")
        }
        val entries = readChecksums(checksums)
        if (entries.isEmpty()) throw SetupException("Daftar checksum overlay kosong.")
        val totalBytes = entries.sumOf { safeChild(overlay, it.first).length() }
        var completedBytes = 0L
        var installed = 0
        for ((index, item) in entries.withIndex()) {
            checkCancelled(cancellation)
            val (relative, expected) = item
            val source = safeChild(overlay, relative)
            if (!source.isFile || Files.isSymbolicLink(source.toPath())) {
                throw SetupException("File overlay hilang atau berupa symlink: $relative")
            }
            if (sha256(source, cancellation) != expected) throw SetupException("Checksum overlay tidak cocok: $relative")
            val destination = safeChild(imageFs, relative)
            ensureParents(imageFs, destination.parentFile!!)
            if (destination.isDirectory || Files.isSymbolicLink(destination.toPath())) {
                throw SetupException("Tujuan overlay tidak aman: $relative")
            }
            val sourceBytes = source.length()
            if (destination.isFile && sha256(destination, cancellation) == expected) {
                completedBytes += sourceBytes
                onProgress(Progress("Memasang overlay", index + 1, entries.size, completedBytes, totalBytes))
                continue
            }
            val temp = File(destination.parentFile, destination.name + ".engine-tmp")
            if (Files.isSymbolicLink(temp.toPath()) || (temp.exists() && !temp.isFile)) {
                throw SetupException("File sementara overlay lama tidak aman: $relative")
            }
            if (temp.exists() && !temp.delete()) {
                throw SetupException("File sementara overlay lama tidak dapat dibersihkan: $relative")
            }
            try {
                Files.copy(source.toPath(), temp.toPath())
                if (sha256(temp, cancellation) != expected) {
                    throw SetupException("Verifikasi file sementara overlay gagal: $relative")
                }
            } catch (error: Exception) {
                temp.delete()
                throw error
            }
            copyMode(source, temp)
            try {
                Files.move(temp.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                temp.delete()
                throw SetupException("Tidak dapat mengaktifkan overlay: $relative", e)
            }
            installed++
            completedBytes += sourceBytes
            onProgress(Progress("Memasang overlay", index + 1, entries.size, completedBytes, totalBytes))
        }
        return installed
    }

    private fun copyPrefix(
        source: File,
        target: File,
        imageFsRoot: File,
        checksums: File,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ) {
        if (!source.isDirectory || Files.isSymbolicLink(source.toPath())) throw SetupException("Template prefix tidak valid.")
        val parent = target.parentFile ?: throw SetupException("Lokasi prefix tidak valid.")
        ensureRealDirectory(parent.parentFile ?: throw SetupException("Parent prefix tidak valid."), parent)
        val staging = File(parent, ".wine-stage")
        if (Files.isSymbolicLink(staging.toPath()) || (staging.exists() && !staging.isDirectory)) {
            throw SetupException("Prefix staging lama tidak aman.")
        }
        if (staging.exists() && !staging.deleteRecursively()) {
            throw SetupException("Prefix staging lama tidak dapat dibersihkan.")
        }
        if (!staging.mkdir()) throw SetupException("Tidak dapat membuat staging prefix.")
        val stagedWine = File(staging, ".wine")
        val checksumEntries = readChecksums(checksums)
        val totalBytes = checksumEntries.sumOf { safeChild(source.parentFile, it.first).length() }
        var completedFiles = 0
        var completedBytes = 0L
        try {
            Files.walkFileTree(source.toPath(), object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkCancelled(cancellation)
                    val rel = source.toPath().relativize(dir)
                    val out = stagedWine.toPath().resolve(rel)
                    Files.createDirectories(out)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkCancelled(cancellation)
                    val rel = source.toPath().relativize(file)
                    val out = stagedWine.toPath().resolve(rel)
                    if (Files.isSymbolicLink(file)) {
                        val linkTarget = Files.readSymbolicLink(file).toString()
                        val name = rel.toString().replace(File.separatorChar, '/')
                        val valid = (name == "dosdevices/c:" && linkTarget == "../drive_c") ||
                            (name == "dosdevices/z:" && linkTarget == "/")
                        if (!valid) throw SetupException("Symlink prefix tidak diizinkan: $name")
                        val targetPath = if (name == "dosdevices/z:" && linkTarget == "/") {
                            target.toPath().resolve(rel).parent.relativize(imageFsRoot.toPath().toAbsolutePath().normalize())
                        } else {
                            java.nio.file.Paths.get(linkTarget)
                        }
                        Files.createSymbolicLink(out, targetPath)
                    } else {
                        Files.copy(file, out)
                        copyMode(file.toFile(), out.toFile())
                        completedFiles++
                        completedBytes += attrs.size()
                        onProgress(Progress(
                            "Menyalin prefix Wine",
                            completedFiles,
                            checksumEntries.size,
                            completedBytes,
                            totalBytes
                        ))
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            validatePrefix(stagedWine, imageFsRoot, target)
            verifyChecksums(staging, checksums, cancellation, onProgress)
            if (target.exists() || Files.isSymbolicLink(target.toPath())) throw SetupException("Prefix muncul saat pemasangan.")
            Files.move(stagedWine.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            staging.deleteRecursively()
            if (e is SetupException) throw e
            throw SetupException("Pemasangan prefix gagal.", e)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun migrateLegacyZDrive(prefix: File, imageFsRoot: File) {
        val z = File(prefix, "dosdevices/z:")
        val existingLink = Files.isSymbolicLink(z.toPath())
        if (existingLink) {
            val current = Files.readSymbolicLink(z.toPath()).toString()
            if (current != "/") return
            // Earlier builds copied the guest-root link literally to Android's
            // host root. Rebase this known prefix link safely within ImageFS.
            Files.delete(z.toPath())
        } else if (z.exists()) {
            throw SetupException("Tautan drive Z: lama bukan symlink yang aman.")
        }

        // Also recover from process death after the old link was removed but
        // before the replacement symlink could be created.
        val parent = z.parentFile
        if (parent == null || !parent.isDirectory || Files.isSymbolicLink(parent.toPath())) {
            throw SetupException("Direktori dosdevices untuk drive Z: tidak valid.")
        }
        val relative = parent.toPath().toAbsolutePath().normalize()
            .relativize(imageFsRoot.toPath().toAbsolutePath().normalize())
        Files.createSymbolicLink(z.toPath(), relative)
    }

    private fun validatePrefix(prefix: File, imageFsRoot: File, resolvedAt: File = prefix) {
        if (!prefix.isDirectory || Files.isSymbolicLink(prefix.toPath())) throw SetupException("Prefix Wine tidak valid.")
        listOf("system.reg", "user.reg", "userdef.reg").forEach {
            if (!File(prefix, it).isFile) throw SetupException("Prefix tidak memiliki $it.")
        }
        val c = File(prefix, "dosdevices/c:")
        val z = File(prefix, "dosdevices/z:")
        if (!Files.isSymbolicLink(c.toPath()) ||
            Files.readSymbolicLink(c.toPath()).toString() != "../drive_c" ||
            !Files.isSymbolicLink(z.toPath())) {
            throw SetupException("Tautan drive pada prefix tidak valid.")
        }
        val zTarget = resolvedAt.toPath().toAbsolutePath().normalize()
            .resolve("dosdevices")
            .resolve(Files.readSymbolicLink(z.toPath())).normalize()
        val expectedRoot = imageFsRoot.toPath().toAbsolutePath().normalize()
        if (zTarget != expectedRoot) {
            throw SetupException("Tautan drive Z: harus menunjuk ke root ImageFS, bukan root Android.")
        }
    }

    private fun verifyChecksums(
        root: File,
        file: File,
        cancellation: AtomicBoolean,
        onProgress: (Progress) -> Unit
    ) {
        val entries = readChecksums(file)
        val totalBytes = entries.sumOf { safeChild(root, it.first).length() }
        var completedBytes = 0L
        for ((index, item) in entries.withIndex()) {
            checkCancelled(cancellation)
            val (relative, expected) = item
            val target = safeChild(root, relative)
            if (!target.isFile || Files.isSymbolicLink(target.toPath()) ||
                sha256(target, cancellation) != expected) {
                throw SetupException("Checksum template prefix tidak cocok: $relative")
            }
            completedBytes += target.length()
            onProgress(Progress("Memverifikasi prefix Wine", index + 1, entries.size, completedBytes, totalBytes))
        }
    }

    private fun readChecksums(file: File): List<Pair<String, String>> {
        if (!file.isFile) throw SetupException("File checksum tidak ditemukan.")
        val entries = file.readLines().filter { it.isNotBlank() }.map { line ->
            val match = Regex("^([0-9a-fA-F]{64})\\s+\\*?(.+)$").matchEntire(line.trim())
                ?: throw SetupException("Format checksum tidak valid.")
            val path = match.groupValues[2]
            validateRelative(path)
            path to match.groupValues[1].lowercase()
        }
        if (entries.map { it.first }.toSet().size != entries.size) {
            throw SetupException("Daftar checksum memiliki path duplikat.")
        }
        return entries
    }

    private fun sha256(file: File, cancellation: AtomicBoolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                checkCancelled(cancellation)
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun isReady(context: Context): Boolean {
        return try {
            val imageFs = File(context.filesDir, "engine/imagefs")
            val runtime = RuntimeProvisioner.installedRuntime(context)
                ?: throw SetupException("Engine runtime not installed.")
            if (!imageFs.isDirectory || Files.isSymbolicLink(imageFs.toPath()) ||
                !File(imageFs, "engine-imagefs-provenance.json").isFile) {
                throw SetupException("ImageFS not ready.")
            }
            for (relative in listOf("usr", "usr/bin", "usr/lib")) {
                val dir = File(imageFs, relative)
                if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) {
                    throw SetupException("ImageFS structure is incomplete.")
                }
            }

            val overlayEntries = readChecksums(File(runtime, "imagefs-overlay.sha256"))
            val box64Ready = overlayEntries.any { (relative, _) ->
                relative.endsWith("/box64") &&
                    runCatching { safeChild(imageFs, relative) }.getOrNull()?.let {
                        it.isFile && it.canExecute() && !Files.isSymbolicLink(it.toPath())
                    } == true
            }
            if (!box64Ready) throw SetupException("Box64 overlay missing.")

            val manifest = JSONObject(File(runtime, "runtime-manifest.json").readText())
            val components = manifest.optJSONArray("components")
                ?: throw SetupException("Runtime component list missing.")
            var protonRelative: String? = null
            for (i in 0 until components.length()) {
                val component = components.getJSONObject(i)
                if (component.optString("category") == "proton") {
                    protonRelative = component.optString("relative_path")
                }
            }
            val proton = protonRelative?.let { safeChild(runtime, it) }
                ?: throw SetupException("Proton component missing.")
            if (!File(proton, "bin/wine").canExecute() ||
                !File(proton, "bin/wineboot").canExecute()) {
                throw SetupException("Proton launcher missing.")
            }

            val prefix = File(imageFs, "home/xuser/.wine")
            validatePrefix(prefix, imageFs)
            val optDirectory = safeChild(imageFs, "opt")
            if (!optDirectory.isDirectory || Files.isSymbolicLink(optDirectory.toPath())) {
                throw SetupException("Direktori opt ImageFS tidak valid.")
            }
            // The final path is intentionally a symlink. Validate its real
            // parent separately instead of passing the leaf through safeChild().
            val protonLink = File(optDirectory, proton.name)
            if (!Files.isSymbolicLink(protonLink.toPath())) {
                throw SetupException("Proton component link is missing.")
            }
            val linkedTarget = protonLink.parentFile.toPath()
                .resolve(Files.readSymbolicLink(protonLink.toPath())).normalize().toFile().canonicalFile
            if (linkedTarget != proton.canonicalFile) {
                throw SetupException("Proton component link points to the wrong runtime.")
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun validateRelative(value: String) {
        if (value.isBlank() || value.startsWith("/") || value.contains('\\') ||
            value.split('/').any { it.isBlank() || it == "." || it == ".." }) {
            throw SetupException("Path relatif tidak aman: $value")
        }
    }

    private fun safeChild(root: File, relative: String): File {
        validateRelative(relative)
        val base = root.absoluteFile.toPath().normalize()
        val child = base.resolve(relative).normalize()
        if (!child.startsWith(base)) throw SetupException("Path keluar dari direktori yang diizinkan.")
        var cursor = base
        for (part in base.relativize(child)) {
            cursor = cursor.resolve(part)
            if (Files.isSymbolicLink(cursor)) throw SetupException("Path melewati symlink: $relative")
        }
        return child.toFile()
    }

    private fun ensureParents(root: File, parent: File) {
        val base = root.canonicalFile.toPath()
        val dest = parent.absoluteFile.toPath().normalize()
        if (!dest.startsWith(base)) throw SetupException("Parent tujuan keluar dari ImageFS.")
        var current = root
        for (part in base.relativize(dest)) {
            current = File(current, part.toString())
            if (Files.isSymbolicLink(current.toPath())) throw SetupException("Menolak parent symlink: $current")
            if (current.exists() && !current.isDirectory) throw SetupException("Parent bukan direktori: $current")
            if (!current.exists() && !current.mkdir()) throw SetupException("Gagal membuat direktori: $current")
        }
    }

    private fun ensureRealDirectory(root: File, directory: File) {
        ensureParents(root, directory)
        if (Files.isSymbolicLink(directory.toPath()) || !directory.isDirectory) {
            throw SetupException("Direktori tidak aman: $directory")
        }
    }

    private fun checkCancelled(cancellation: AtomicBoolean) {
        if (cancellation.get() || Thread.currentThread().isInterrupted) {
            throw SetupException("Persiapan Engine dibatalkan.")
        }
    }

    private fun copyMode(source: File, target: File) {
        target.setReadable(source.canRead(), false)
        target.setWritable(source.canWrite(), true)
        target.setExecutable(source.canExecute(), false)
    }
}
