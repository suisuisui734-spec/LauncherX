package com.suisuisui.launcherx

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Resolves the verified Engine bundle into an argument-safe launch plan.
 * The process is started only after real display and audio endpoints are ready.
 */
internal object EngineSessionManager {

    data class LaunchPlan internal constructor(
        val runtimeRoot: File,
        val imageFs: File,
        val engineScript: File,
        val box64: File,
        val protonComponent: File,
        val prefix: File,
        val gameRoot: File,
        val gameExecutable: File,
        val gameDrive: File
    )

    class SessionException(message: String, cause: Throwable? = null) : IOException(message, cause)

    class RunningSession internal constructor(
        val process: Process,
        val logFile: File,
        private val driveLink: File,
        private val gameRoot: File
    ) : AutoCloseable {
        @Volatile private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            try {
                if (process.isAlive) {
                    process.destroy()
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(2, TimeUnit.SECONDS)
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                process.destroyForcibly()
            } finally {
                EngineSessionManager.removeGameDrive(driveLink, gameRoot)
            }
        }
    }

    /** Validates every Engine path and resolves Box64/Proton from the runtime manifest. */
    fun prepare(context: Context, gameRootPath: String, executablePath: String): LaunchPlan {
        try {
            val filesRoot = context.filesDir.canonicalFile
            val gamesRootInput = File(filesRoot, "games")
            rejectSymlink(gamesRootInput, "Penyimpanan game privat")
            val gamesRoot = gamesRootInput.canonicalFile
            requireRealDirectory(gamesRoot, "Penyimpanan game privat")

            val gameRootInput = File(gameRootPath)
            val executableInput = File(executablePath)
            rejectSymlink(gameRootInput, "Folder game")
            rejectSymlink(executableInput, "Executable game")

            val gameRoot = gameRootInput.canonicalFile
            val executable = executableInput.canonicalFile
            if (gameRoot.parentFile != gamesRoot || !gameRoot.isDirectory) {
                throw SessionException("Folder game tidak berada di penyimpanan privat LauncherX.")
            }
            if (!executable.toPath().startsWith(gameRoot.toPath()) ||
                !Files.isRegularFile(executable.toPath()) || !executable.canRead() ||
                !executable.name.endsWith(".exe", ignoreCase = true)) {
                throw SessionException("Executable game tidak valid atau berada di luar folder game.")
            }

            val runtime = RuntimeProvisioner.installedRuntime(context)
                ?: throw SessionException("Engine Runtime belum terpasang atau checksum tidak valid.")
            val engine = File(runtime, "bin/engine")
            if (!engine.isFile || Files.isSymbolicLink(engine.toPath()) || !engine.canRead()) {
                throw SessionException("Launcher Engine tidak ditemukan.")
            }

            val imageFs = File(filesRoot, "engine/imagefs")
            requireRealDirectory(imageFs, "ImageFS Bionic")
            for (relative in listOf("usr", "usr/bin", "usr/lib")) {
                requireRealDirectory(File(imageFs, relative), "ImageFS/$relative")
            }
            if (!EngineSetupProvisioner.isReady(context)) {
                throw SessionException("Overlay Box64, komponen Proton, atau prefix Wine belum siap.")
            }

            val manifestFile = File(runtime, "runtime-manifest.json")
            if (!manifestFile.isFile || Files.isSymbolicLink(manifestFile.toPath())) {
                throw SessionException("Manifest runtime tidak ditemukan.")
            }
            val manifest = JSONObject(manifestFile.readText())
            val box64Relative = manifest.optJSONObject("elf_validation")
                ?.optJSONObject("box64")
                ?.optString("path")
                ?.takeIf { !it.isNullOrBlank() }
                ?: throw SessionException("Path Box64 tidak tercatat di manifest runtime.")
            val box64 = safeChild(imageFs, box64Relative)
            if (!box64.isFile || !box64.canExecute()) {
                throw SessionException("Box64 tidak tersedia atau tidak executable di ImageFS.")
            }

            val components = manifest.optJSONArray("components")
                ?: throw SessionException("Daftar komponen runtime hilang.")
            var protonRelative: String? = null
            for (index in 0 until components.length()) {
                val component = components.getJSONObject(index)
                if (component.optString("category") == "proton") {
                    protonRelative = component.optString("relative_path")
                    break
                }
            }
            val protonPath = protonRelative?.takeIf { it.isNotBlank() }
                ?: throw SessionException("Komponen Proton tidak tercatat di manifest.")
            val proton = safeChild(runtime, protonPath)
            if (!proton.isDirectory ||
                !File(proton, "bin/wine").canExecute() ||
                !File(proton, "bin/wineboot").canExecute()) {
                throw SessionException("Launcher Wine/Proton tidak lengkap.")
            }

            val prefix = File(imageFs, "home/xuser/.wine")
            requireRealDirectory(prefix, "Wine prefix")
            val dosDevices = File(prefix, "dosdevices")
            requireRealDirectory(dosDevices, "Wine dosdevices")
            val gameDrive = File(dosDevices, "g:")
            if (gameDrive.exists() && !Files.isSymbolicLink(gameDrive.toPath())) {
                throw SessionException("Drive G: sudah digunakan oleh prefix Wine.")
            }

            return LaunchPlan(
                runtime.canonicalFile, imageFs.canonicalFile, engine.canonicalFile,
                box64.canonicalFile, proton.canonicalFile, prefix.canonicalFile,
                gameRoot, executable, gameDrive
            )
        } catch (error: SessionException) {
            throw error
        } catch (error: Exception) {
            throw SessionException(error.message ?: "Persiapan sesi Engine gagal.", error)
        }
    }

    /**
     * Starts Engine only after the host has created and verified its display
     * and audio endpoints. Arguments are passed as an array, never eval'd.
     */
    fun start(
        context: Context,
        plan: LaunchPlan,
        displayEndpoint: String,
        pulseEndpoint: String
    ): RunningSession {
        validateEndpoint(displayEndpoint, "Display")
        validateEndpoint(pulseEndpoint, "Audio")

        var createdDrive = false
        try {
            val currentTarget = if (Files.isSymbolicLink(plan.gameDrive.toPath())) {
                Files.readSymbolicLink(plan.gameDrive.toPath())
            } else null
            if (currentTarget != null) {
                val resolved = plan.gameDrive.parentFile.toPath()
                    .resolve(currentTarget).normalize().toFile().canonicalFile
                if (resolved != plan.gameRoot.canonicalFile) {
                    throw SessionException("Drive G: sudah menunjuk ke folder lain.")
                }
            } else {
                Files.createSymbolicLink(plan.gameDrive.toPath(), plan.gameRoot.toPath())
                createdDrive = true
            }

            val logs = File(context.filesDir, "logs")
            if (Files.isSymbolicLink(logs.toPath())) throw SessionException("Folder log tidak aman.")
            if (!logs.exists() && !logs.mkdir()) throw SessionException("Tidak dapat membuat folder log.")
            if (!logs.isDirectory) throw SessionException("Lokasi log bukan direktori.")
            val logFile = File(logs, "engine-session-" + UUID.randomUUID() + ".log")
            val command = arrayListOf(
                "/system/bin/sh",
                plan.engineScript.absolutePath,
                "launch",
                "--imagefs", plan.imageFs.absolutePath,
                "--box64", plan.box64.absolutePath,
                "--proton-component", plan.protonComponent.absolutePath,
                "--game", plan.gameExecutable.absolutePath,
                "--prefix", plan.prefix.absolutePath,
                "--display", displayEndpoint,
                "--pulse", pulseEndpoint
            )
            val process = ProcessBuilder(command)
                .directory(plan.gameRoot)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                .start()
            return RunningSession(process, logFile, plan.gameDrive, plan.gameRoot)
        } catch (error: Exception) {
            if (createdDrive) removeGameDrive(plan.gameDrive, plan.gameRoot)
            if (error is SessionException) throw error
            throw SessionException(error.message ?: "Engine gagal dimulai.", error)
        }
    }

    private fun validateEndpoint(value: String, label: String) {
        if (value.isBlank() || value.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) {
            throw SessionException("$label endpoint belum valid atau belum siap.")
        }
    }

    private fun requireRealDirectory(directory: File, label: String) {
        rejectSymlink(directory, label)
        if (!directory.isDirectory) throw SessionException("$label tidak ditemukan.")
    }

    private fun rejectSymlink(file: File, label: String) {
        if (Files.isSymbolicLink(file.toPath())) throw SessionException("$label tidak boleh berupa symlink.")
    }

    private fun safeChild(root: File, relative: String): File {
        if (relative.isBlank() || relative.startsWith("/") || relative.contains('\\') ||
            relative.split('/').any { it.isBlank() || it == "." || it == ".." }) {
            throw SessionException("Path runtime tidak aman: $relative")
        }
        val base = root.canonicalFile.toPath()
        var current = base
        for (part in relative.split('/')) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) {
                throw SessionException("Path runtime melewati symlink: $relative")
            }
        }
        val result = current.toFile()
        if (!result.canonicalFile.toPath().startsWith(base)) {
            throw SessionException("Path runtime keluar dari direktori yang diizinkan.")
        }
        return result
    }

    private fun removeGameDrive(link: File, expectedTarget: File) {
        try {
            if (!Files.isSymbolicLink(link.toPath())) return
            val actual = link.parentFile.toPath()
                .resolve(Files.readSymbolicLink(link.toPath())).normalize().toFile().canonicalFile
            if (actual == expectedTarget.canonicalFile) Files.deleteIfExists(link.toPath())
        } catch (_: Exception) {
            // Never delete a drive mapping if its target cannot be verified.
        }
    }
}
