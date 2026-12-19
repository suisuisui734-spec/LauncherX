package com.suisuisui.launcherx

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("launcherx", MODE_PRIVATE) }
    private lateinit var folderStatus: TextView
    private val chooseGameFolder = 4101
    private lateinit var runtimeStatus: TextView
    private lateinit var installButton: Button
    private lateinit var engineStatus: TextView
    private lateinit var engineInstallButton: Button
    private lateinit var setupStatus: TextView
    private lateinit var setupButton: Button
    private var installCancellation: AtomicBoolean? = null
    private var runtimeInstallCancellation: AtomicBoolean? = null
    private var setupCancellation: AtomicBoolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(11, 16, 32)
        window.navigationBarColor = Color.rgb(11, 16, 32)
        render()
    }

    private fun render() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(24))
            setBackgroundColor(Color.rgb(11, 16, 32))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(page)
        }

        page.addView(label("LAUNCHER X  /  ANDROID", 12, Color.rgb(125, 160, 255), true))
        page.addView(label("PC games.\nOn Android.", 34, Color.WHITE, true).apply {
            setPadding(0, dp(18), 0, dp(8))
        })
        page.addView(label("ARM64 runtime host • Mali-first device policy", 14, Color.rgb(166, 178, 202), false))

        val engineCard = card()
        engineCard.addView(label("ENGINE RUNTIME", 11, Color.rgb(125, 160, 255), true))
        engineStatus = label(engineRuntimeStateLabel(), 20, Color.WHITE, true).apply {
            setPadding(0, dp(8), 0, dp(4))
        }
        engineCard.addView(engineStatus)
        engineCard.addView(label(
            "Paket Engine ARM64 + Box64 + Proton diunduh terpisah dari GitHub Release dan diverifikasi dengan SHA-256 sebelum dipasang.",
            13, Color.rgb(183, 192, 211), false
        ))
        engineInstallButton = Button(this).apply {
            text = if (RuntimeProvisioner.installedRuntime(this@MainActivity) != null) "Engine Runtime sudah terpasang" else "Pasang Engine Runtime (~78 MiB)"
            isAllCaps = false
            isEnabled = RuntimeProvisioner.installedRuntime(this@MainActivity) == null
            setOnClickListener { startRuntimeInstall() }
        }
        engineCard.addView(engineInstallButton, marginParams(12))
        page.addView(engineCard, marginParams(24))

        val runtimeCard = card()
        runtimeCard.addView(label("BIONIC IMAGEFS", 11, Color.rgb(125, 160, 255), true))
        runtimeStatus = label(runtimeStateLabel(), 21, Color.WHITE, true).apply {
            setPadding(0, dp(8), 0, dp(4))
        }
        runtimeCard.addView(runtimeStatus)
        runtimeCard.addView(label(
            "ImageFS Bionic sudah dibundel di dalam APK. Saat pertama kali dipasang, arsip diekstrak ke penyimpanan privat aplikasi.",
            13, Color.rgb(183, 192, 211), false
        ))
        installButton = Button(this).apply {
            text = if (imageFsReady()) "ImageFS sudah terpasang" else "Ekstrak ImageFS bawaan APK"
            isAllCaps = false
            isEnabled = !imageFsReady()
            setOnClickListener { startImageFsInstall() }
        }
        runtimeCard.addView(installButton, marginParams(12))
        page.addView(runtimeCard, marginParams(26))

        val setupCard = card()
        setupCard.addView(label("ENGINE SETUP", 11, Color.rgb(125, 160, 255), true))
        setupStatus = label(engineSetupStateLabel(), 18, Color.WHITE, true).apply {
            setPadding(0, dp(8), 0, dp(4))
        }
        setupCard.addView(setupStatus)
        setupCard.addView(label(
            "Memasang file overlay terverifikasi ke ImageFS dan menyalin template prefix Wine ke area data yang dapat ditulis. Tidak menjalankan shell eksternal.",
            13, Color.rgb(183, 192, 211), false
        ))
        setupButton = Button(this).apply {
            text = if (engineSetupReady()) "Engine siap untuk tahap integrasi host" else "Siapkan Engine + Prefix"
            isAllCaps = false
            isEnabled = !engineSetupReady() && RuntimeProvisioner.installedRuntime(this@MainActivity) != null && imageFsReady()
            setOnClickListener { startEngineSetup() }
        }
        setupCard.addView(setupButton, marginParams(12))
        page.addView(setupCard, marginParams(16))

        val gameCard = card()
        gameCard.addView(label("FOLDER GAME", 11, Color.rgb(125, 160, 255), true))
        folderStatus = label(savedFolderLabel(), 14, Color.WHITE, false).apply {
            setPadding(0, dp(10), 0, dp(12))
        }
        gameCard.addView(folderStatus)
        val chooseButton = Button(this).apply {
            text = "Pilih folder game"
            isAllCaps = false
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                startActivityForResult(intent, chooseGameFolder)
            }
        }
        gameCard.addView(chooseButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
        ))
        page.addView(gameCard, marginParams(16))

        val launchButton = Button(this).apply {
            text = "Runtime belum siap"
            isAllCaps = false
            isEnabled = false
        }
        page.addView(launchButton, marginParams(18))
        page.addView(label(
            "Tahap berikutnya: pemasangan runtime terverifikasi, ImageFS native, display, input, audio, dan pemeriksaan Vulkan. Tombol mulai game akan aktif setelah seluruh prasyarat nyata tersedia.",
            12, Color.rgb(145, 157, 180), false
        ).apply { setPadding(2, dp(22), 2, 0) })
        setContentView(scroll)
    }

    @Deprecated("Deprecated by Android, retained for broad API compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != chooseGameFolder || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
            prefs.edit().putString("game_tree_uri", uri.toString()).apply()
            folderStatus.text = uri.lastPathSegment ?: "Folder game dipilih"
        } catch (_: SecurityException) {
            folderStatus.text = "Izin folder tidak dapat disimpan"
        }
    }

    private fun savedFolderLabel(): String {
        val saved = prefs.getString("game_tree_uri", null)
        return if (saved == null) "Belum ada folder yang dipilih"
        else Uri.parse(saved).lastPathSegment ?: "Folder game tersimpan"
    }

    private fun imageFsReady(): Boolean {
        val root = File(filesDir, "engine/imagefs")
        val provenanceFile = File(root, "engine-imagefs-provenance.json")
        if (!provenanceFile.isFile) return false
        return try {
            val metadata = org.json.JSONObject(provenanceFile.readText())
            metadata.optInt("schema", -1) == 1 &&
                listOf("usr", "usr/bin", "usr/lib").all { path ->
                    val item = File(root, path)
                    item.isDirectory && !java.nio.file.Files.isSymbolicLink(item.toPath())
                }
        } catch (_: Exception) {
            false
        }
    }

    private fun runtimeStateLabel(): String =
        if (imageFsReady()) "ImageFS terpasang dan terdeteksi" else "ImageFS belum terpasang / perlu dipulihkan"

    private fun engineRuntimeStateLabel(): String =
        RuntimeProvisioner.installedRuntime(this)?.let { "Engine Runtime 0.4.0 terpasang" }
            ?: "Engine Runtime belum dipasang"

    private fun engineSetupReady(): Boolean = EngineSetupProvisioner.isReady(this)

    private fun engineSetupStateLabel(): String =
        if (engineSetupReady()) "Overlay + prefix sudah disiapkan"
        else "Overlay + prefix belum disiapkan"

    private fun refreshSetupUi() {
        if (!::setupStatus.isInitialized || !::setupButton.isInitialized) return
        if (setupCancellation != null) return
        val ready = engineSetupReady()
        setupStatus.text = if (ready) "Overlay + prefix sudah disiapkan" else "Overlay + prefix belum disiapkan"
        setupButton.isEnabled = !ready &&
            RuntimeProvisioner.installedRuntime(this) != null && imageFsReady()
        setupButton.text = if (ready) "Setup selesai" else "Siapkan Engine + Prefix"
    }

    private fun startEngineSetup() {
        val active = setupCancellation
        if (active != null) {
            active.set(true)
            setupStatus.text = "Membatalkan persiapan Engine…"
            setupButton.isEnabled = false
            return
        }
        if (RuntimeProvisioner.installedRuntime(this) == null || !imageFsReady()) {
            setupStatus.text = "Pasang Engine Runtime dan ImageFS terlebih dahulu"
            return
        }
        val cancellation = AtomicBoolean(false)
        setupCancellation = cancellation
        setupButton.text = "Batalkan persiapan"
        setupButton.isEnabled = true
        setupStatus.text = "Memverifikasi template prefix…"
        Thread({
            try {
                val result = EngineSetupProvisioner.prepare(this, cancellation) { progress ->
                    runOnUiThread {
                        val percent = if (progress.totalBytes > 0L) {
                            " • ${(progress.bytesCompleted * 100L / progress.totalBytes).coerceIn(0, 100)}%"
                        } else ""
                        val files = if (progress.totalFiles > 0) {
                            " • ${progress.completedFiles}/${progress.totalFiles} file"
                        } else ""
                        val size = if (progress.totalBytes > 0L) {
                            " • ${progress.bytesCompleted / (1024 * 1024)} / ${progress.totalBytes / (1024 * 1024)} MiB"
                        } else ""
                        setupStatus.text = progress.phase + percent + files + size
                    }
                }
                runOnUiThread {
                    setupCancellation = null
                    refreshSetupUi()
                    setupStatus.text = "Overlay ${result.overlayFiles} file + prefix Wine berhasil disiapkan"
                }
            } catch (error: Exception) {
                runOnUiThread {
                    setupCancellation = null
                    refreshSetupUi()
                    setupStatus.text = error.message ?: "Persiapan Engine gagal"
                    if (!engineSetupReady()) setupButton.text = "Coba siapkan lagi"
                }
            }
        }, "LauncherX-Engine-Setup").start()
    }

    private fun startRuntimeInstall() {
        val active = runtimeInstallCancellation
        if (active != null) {
            active.set(true)
            engineStatus.text = "Membatalkan pemasangan Engine Runtime…"
            engineInstallButton.isEnabled = false
            return
        }
        val cancellation = AtomicBoolean(false)
        runtimeInstallCancellation = cancellation
        engineInstallButton.text = "Batalkan pemasangan"
        engineInstallButton.isEnabled = true
        engineStatus.text = "Menghubungi GitHub Release…"
        Thread({
            try {
                val result = RuntimeProvisioner.install(this, cancellation = cancellation) { progress ->
                    runOnUiThread {
                        val percent = progress.percent?.let { " • $it%" } ?: ""
                        val bytes = if (progress.bytesReceived > 0) {
                            " • ${progress.bytesReceived / (1024 * 1024)} MiB"
                        } else ""
                        engineStatus.text = "${progress.phase}$percent$bytes"
                    }
                }
                runOnUiThread {
                    engineStatus.text = "Engine Runtime ${result.version} terpasang dan checksum valid"
                    engineInstallButton.text = "Engine Runtime sudah terpasang"
                    engineInstallButton.isEnabled = false
                    runtimeInstallCancellation = null
                    refreshSetupUi()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    engineStatus.text = error.message ?: "Pemasangan Engine Runtime gagal"
                    engineInstallButton.text = "Coba pasang lagi"
                    engineInstallButton.isEnabled = true
                    runtimeInstallCancellation = null
                }
            }
        }, "LauncherX-Engine-Runtime").start()
    }

    private fun startImageFsInstall() {
        val active = installCancellation
        if (active != null) {
            active.set(true)
            runtimeStatus.text = "Membatalkan pemasangan…"
            installButton.isEnabled = false
            return
        }
        val cancellation = AtomicBoolean(false)
        installCancellation = cancellation
        installButton.text = "Batalkan pemasangan"
        installButton.isEnabled = true
        runtimeStatus.text = "Menyiapkan pemasangan ImageFS…"
        Thread({
            try {
                val result = ImageFsProvisioner.install(this, cancellation = cancellation) { progress ->
                    runOnUiThread {
                        val percent = progress.percent?.let { " • $it%" } ?: ""
                        val bytes = if (progress.bytesReceived > 0) {
                            " • ${progress.bytesReceived / (1024 * 1024)} MiB"
                        } else ""
                        runtimeStatus.text = "${progress.phase}$percent$bytes"
                    }
                }
                runOnUiThread {
                    runtimeStatus.text = "ImageFS terpasang dan tervalidasi"
                    installButton.text = "ImageFS sudah terpasang"
                    installButton.isEnabled = false
                    installCancellation = null
                    refreshSetupUi()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    runtimeStatus.text = error.message ?: "Pemasangan ImageFS gagal"
                    installButton.text = "Coba lagi"
                    installButton.isEnabled = true
                    installCancellation = null
                }
            }
        }, "LauncherX-ImageFS").start()
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(18), dp(18), dp(18))
        background = GradientDrawable().apply {
            setColor(Color.rgb(22, 30, 52))
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), Color.rgb(43, 57, 88))
        }
    }

    private fun label(text: String, size: Int, color: Int, bold: Boolean) =
        TextView(this).apply {
            this.text = text
            textSize = size.toFloat()
            setTextColor(color)
            typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD)
            else Typeface.create("sans-serif", Typeface.NORMAL)
            gravity = Gravity.START
        }

    private fun marginParams(top: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
