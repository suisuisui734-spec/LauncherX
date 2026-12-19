package com.suisuisui.launcherx

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private enum class Page { GAMES, RUNTIME, SETTINGS }
    private data class GameEntry(
        val uri: String,
        val name: String,
        val executablePath: String? = null,
        val gameRoot: String? = null
    )

    private val prefs by lazy { getSharedPreferences("launcherx", MODE_PRIVATE) }
    private var page = Page.GAMES
    private var installCancellation: AtomicBoolean? = null
    private var gameImportCancellation: AtomicBoolean? = null
    private var pendingProgressText = "Siap memasang paket offline."
    private var pendingProgressPercent: Int? = null

    private lateinit var pageContent: LinearLayout
    private lateinit var navGames: TextView
    private lateinit var navRuntime: TextView
    private lateinit var navSettings: TextView

    private var runtimeStatus: TextView? = null
    private var imageFsStatus: TextView? = null
    private var setupStatus: TextView? = null
    private var installStatus: TextView? = null
    private var installProgress: ProgressBar? = null
    private var installButton: TextView? = null
    private var displayStatus: TextView? = null
    private var graphicsStatus: TextView? = null

    private val chooseGameFile = 4101
    private val chooseGameFolder = 4102
    private val chooseGameFolderImport = 4103

    companion object {
        private const val BG = 0xFF0A1020.toInt()
        private const val SURFACE = 0xFF141F35.toInt()
        private const val SURFACE_ALT = 0xFF1B2A46.toInt()
        private const val BORDER = 0xFF2B3B5C.toInt()
        private const val TEXT = 0xFFF4F7FF.toInt()
        private const val MUTED = 0xFFA6B5D0.toInt()
        private const val BLUE = 0xFF7EA6FF.toInt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        applyKeepScreenOn()
        renderShell()
        showPage(Page.GAMES)
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOn()
    }

    private fun renderShell() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(14))
        }
        val headerLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerLine.addView(text("LAUNCHERX", 12, BLUE, true), LinearLayout.LayoutParams(0, -2, 1f))
        headerLine.addView(text("ARM64  •  MALI", 10, MUTED, true).apply {
            background = rounded(SURFACE_ALT, dp(20))
            setPadding(dp(10), dp(6), dp(10), dp(6))
        })
        header.addView(headerLine)
        header.addView(text("PC gaming,\non Android.", 29, TEXT, true).apply {
            setPadding(0, dp(13), 0, dp(3))
        })
        header.addView(text("Library game dan runtime dalam satu aplikasi.", 13, MUTED, false))
        root.addView(header)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        pageContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(20))
        }
        scroll.addView(pageContent)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(9), dp(10), dp(12))
            background = rounded(SURFACE, dp(22)).apply { setStroke(dp(1), BORDER) }
        }
        navGames = navItem("▦", "Games", Page.GAMES)
        navRuntime = navItem("◈", "Runtime", Page.RUNTIME)
        navSettings = navItem("⚙", "Settings", Page.SETTINGS)
        nav.addView(navGames, LinearLayout.LayoutParams(0, dp(56), 1f))
        nav.addView(navRuntime, LinearLayout.LayoutParams(0, dp(56), 1f))
        nav.addView(navSettings, LinearLayout.LayoutParams(0, dp(56), 1f))
        root.addView(nav, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(14), dp(4), dp(14), dp(8))
        })
        setContentView(root)
    }

    private fun navItem(symbol: String, title: String, target: Page) =
        TextView(this).apply {
            text = symbol + "\n" + title
            textSize = 11f
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setOnClickListener { showPage(target) }
        }

    private fun showPage(next: Page) {
        page = next
        pageContent.removeAllViews()
        runtimeStatus = null
        imageFsStatus = null
        setupStatus = null
        installStatus = null
        installProgress = null
        installButton = null
        styleNav(navGames, next == Page.GAMES)
        styleNav(navRuntime, next == Page.RUNTIME)
        styleNav(navSettings, next == Page.SETTINGS)
        when (next) {
            Page.GAMES -> renderGamesPage()
            Page.RUNTIME -> renderRuntimePage()
            Page.SETTINGS -> renderSettingsPage()
        }
    }

    private fun styleNav(view: TextView, selected: Boolean) {
        view.setTextColor(if (selected) BLUE else MUTED)
        view.background = rounded(if (selected) SURFACE_ALT else Color.TRANSPARENT, dp(15))
        view.setTypeface(Typeface.DEFAULT, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun renderGamesPage() {
        pageContent.addView(sectionHeading("GAME LIBRARY", "Game yang kamu tambahkan akan muncul di sini."))
        val games = loadGames()
        val summary = card()
        val summaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val summaryText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        summaryText.addView(text(games.size.toString() + " game tersimpan", 19, TEXT, true))
        summaryText.addView(text("Windows executable (.exe)", 12, MUTED, false).apply {
            setPadding(0, dp(3), 0, 0)
        })
        summaryRow.addView(summaryText, LinearLayout.LayoutParams(0, -2, 1f))
        summaryRow.addView(actionButton("Import folder", true) { openGameImportPicker() },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        summaryRow.addView(actionButton("Add .exe ref", false) { openGamePicker() },
            LinearLayout.LayoutParams(0, dp(46), 1f).apply { leftMargin = dp(8) })
        summary.addView(summaryRow)
        pageContent.addView(summary, margin(0, 0, 0, 14))

        if (games.isEmpty()) {
            val empty = card()
            empty.gravity = Gravity.CENTER_HORIZONTAL
            empty.setPadding(dp(24), dp(28), dp(24), dp(28))
            empty.addView(text("▧", 34, BLUE, true).apply { gravity = Gravity.CENTER })
            empty.addView(text("Library masih kosong", 18, TEXT, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, dp(6))
            })
            empty.addView(text(
                "Impor seluruh folder game agar executable dan aset pendukung tersalin ke penyimpanan privat aplikasi. Menambahkan .exe saja hanya membuat referensi.",
                13, MUTED, false
            ).apply { gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER })
            empty.addView(actionButton("Import folder game", true) { openGameImportPicker() }, margin(18))
            empty.addView(actionButton("Tambah referensi .exe", false) { openGamePicker() }, margin(8))
            pageContent.addView(empty)
        } else {
            games.forEachIndexed { index, game ->
                val gameCard = card()
                val titleRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val titleColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                titleColumn.addView(text(game.name, 16, TEXT, true))
                titleColumn.addView(text("WINDOWS PC GAME", 10, BLUE, true).apply {
                    setPadding(0, dp(5), 0, 0)
                })
                titleRow.addView(titleColumn, LinearLayout.LayoutParams(0, -2, 1f))
                titleRow.addView(text("EXE", 10, MUTED, true).apply {
                    background = rounded(SURFACE_ALT, dp(8))
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                })
                gameCard.addView(titleRow)
                val gameLocation = game.executablePath?.let { "SALINAN LOKAL • " + it }
                    ?: "REFERENSI SAF • " + game.uri
                gameCard.addView(text(gameLocation, 10, MUTED, false).apply {
                    maxLines = 2
                    setPadding(0, dp(10), 0, dp(12))
                })
                val actionRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                actionRow.addView(actionButton("▶  Play", true) { handlePlay(game) },
                    LinearLayout.LayoutParams(0, dp(46), 1f))
                actionRow.addView(actionButton("Remove", false) { confirmRemoveGame(game) },
                    LinearLayout.LayoutParams(dp(104), dp(46)).apply { leftMargin = dp(8) })
                gameCard.addView(actionRow)
                pageContent.addView(gameCard, margin(if (index == 0) 0 else 12))
            }
        }

        val note = card()
        note.addView(text("STATUS", 10, BLUE, true))
        val ready = EngineSetupProvisioner.isReady(this)
        note.addView(text(
            if (ready) "Runtime dan prefix siap. Folder game lokal harus diimpor; display, input, dan audio masih menjadi prasyarat Play."
            else "Pasang paket Engine dari tab Runtime sebelum mencoba menjalankan game.",
            13, MUTED, false
        ).apply { setPadding(0, dp(7), 0, 0) })
        pageContent.addView(note, margin(16))
    }

    private fun renderRuntimePage() {
        pageContent.addView(sectionHeading("RUNTIME MANAGER", "Semua komponen utama disimpan di dalam APK."))
        val engineCard = card()
        engineCard.addView(text("ENGINE RUNTIME", 10, BLUE, true))
        runtimeStatus = text(runtimeStateLabel(), 18, TEXT, true).apply {
            setPadding(0, dp(8), 0, dp(4))
        }
        engineCard.addView(runtimeStatus)
        engineCard.addView(text(
            "Box64 + Proton/Wine + overlay + template prefix. Tidak perlu download runtime setelah aplikasi dipasang.",
            12, MUTED, false
        ))
        pageContent.addView(engineCard, margin(0, 0, 0, 12))

        val displayCard = card()
        displayCard.addView(text("ANDROID-NATIVE DISPLAY", 10, BLUE, true))
        displayStatus = text("Belum terintegrasi", 17, TEXT, true).apply {
            setPadding(0, dp(8), 0, dp(4))
        }
        displayCard.addView(displayStatus)
        displayCard.addView(text(
            "LauncherX belum memiliki display server dan native frame renderer tertanam. Endpoint X11 eksternal saja tidak membuktikan output 3D game dapat ditampilkan di Android.",
            12, MUTED, false
        ))
        pageContent.addView(displayCard, margin(0, 0, 0, 12))

        val imageCard = card()
        imageCard.addView(text("BIONIC IMAGEFS", 10, BLUE, true))
        imageFsStatus = text(imageFsStateLabel(), 18, TEXT, true).apply {
            setPadding(0, dp(8), 0, dp(4))
        }
        imageCard.addView(imageFsStatus)
        imageCard.addView(text(
            "Bionic base dan extras dibundel dalam APK, diekstrak ke penyimpanan privat aplikasi saat instalasi pertama.",
            12, MUTED, false
        ))
        pageContent.addView(imageCard, margin(0, 0, 0, 12))

        val setupCard = card()
        setupCard.addView(text("OVERLAY + WINE PREFIX", 10, BLUE, true))
        setupStatus = text(
            if (EngineSetupProvisioner.isReady(this)) "Siap" else "Belum disiapkan",
            18, TEXT, true
        ).apply { setPadding(0, dp(8), 0, dp(4)) }
        setupCard.addView(setupStatus)
        setupCard.addView(text(
            "Memasang Box64 ke ImageFS, menautkan Proton, dan menyiapkan prefix Wine yang dapat ditulis.",
            12, MUTED, false
        ))
        pageContent.addView(setupCard, margin(0, 0, 0, 14))

        val installCard = card()
        installCard.addView(text("ONE-TAP SETUP", 10, BLUE, true))
        installCard.addView(text("Install / Repair Engine", 20, TEXT, true).apply {
            setPadding(0, dp(7), 0, dp(5))
        })
        installCard.addView(text(
            "Satu alur untuk Engine Runtime, ImageFS, overlay, dan prefix. Proses memakai arsip bawaan APK dan bisa dibatalkan.",
            12, MUTED, false
        ))
        installStatus = text(pendingProgressText, 12, MUTED, false).apply {
            setPadding(0, dp(12), 0, dp(7))
        }
        installCard.addView(installStatus)
        installProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = pendingProgressPercent ?: 0
            isIndeterminate = pendingProgressPercent == null && installCancellation != null
        }
        installCard.addView(installProgress, LinearLayout.LayoutParams(-1, dp(7)))
        installButton = actionButton(
            if (installCancellation == null) "Install / Repair semua komponen" else "Batalkan instalasi",
            true
        ) { startBundleInstall() }
        installCard.addView(installButton, margin(15))
        if (installCancellation != null) installButton?.text = "Batalkan instalasi"
        pageContent.addView(installCard)

        val safety = card()
        safety.addView(text("INTEGRITY", 10, BLUE, true))
        safety.addView(text(
            "Engine Runtime diverifikasi dengan SHA-256 yang dipatok. Arsip ImageFS diverifikasi terhadap manifest internal; upstream tidak menerbitkan checksum independen untuk ImageFS.",
            12, MUTED, false
        ).apply { setPadding(0, dp(7), 0, 0) })
        pageContent.addView(safety, margin(14))
    }

    private fun renderSettingsPage() {
        pageContent.addView(sectionHeading("SETTINGS", "Preferensi launcher dan diagnosa perangkat."))
        val displayCard = card()
        displayCard.addView(text("DISPLAY", 10, BLUE, true))
        displayCard.addView(Switch(this).apply {
            text = "Keep screen on"
            textSize = 14f
            setTextColor(TEXT)
            isChecked = prefs.getBoolean("keep_screen_on", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("keep_screen_on", checked).apply()
                applyKeepScreenOn()
            }
        }, margin(8))
        displayCard.addView(text(
            "Mencegah layar mati otomatis saat launcher digunakan. Tidak mengubah resolusi atau FPS game.",
            11, MUTED, false
        ))
        pageContent.addView(displayCard, margin(0, 0, 0, 12))

        val libraryCard = card()
        libraryCard.addView(text("GAME LIBRARY", 10, BLUE, true))
        libraryCard.addView(text(savedFolderLabel(), 14, TEXT, true).apply {
            setPadding(0, dp(8), 0, dp(9))
        })
        libraryCard.addView(actionButton("Pilih folder game", false) { openGameFolderPicker() })
        libraryCard.addView(Switch(this).apply {
            text = "Confirm before removing games"
            textSize = 13f
            setTextColor(TEXT)
            isChecked = prefs.getBoolean("confirm_remove_game", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("confirm_remove_game", checked).apply()
            }
        }, margin(10))
        pageContent.addView(libraryCard, margin(0, 0, 0, 12))

        val graphicsCard = card()
        graphicsCard.addView(text("GRAPHICS POLICY", 10, BLUE, true))
        graphicsCard.addView(text("Mali system driver • Turnip disabled", 16, TEXT, true).apply {
            setPadding(0, dp(8), 0, dp(5))
        })
        graphicsCard.addView(text(
            "Renderer host diperiksa lewat EGL/OpenGL ES. Status Vulkan di sini hanya kapabilitas yang diumumkan Android, bukan bukti bahwa DXVK/VKD3D dapat berjalan di guest.",
            12, MUTED, false
        ))
        graphicsStatus = text("Belum diperiksa", 12, MUTED, false).apply {
            setPadding(0, dp(10), 0, dp(7))
        }
        graphicsCard.addView(graphicsStatus)
        graphicsCard.addView(actionButton("Diagnosa GPU / Vulkan", false) {
            checkGraphicsCapabilities()
        }, margin(8))
        pageContent.addView(graphicsCard, margin(0, 0, 0, 12))

        val diagnosticsCard = card()
        diagnosticsCard.addView(text("DIAGNOSTICS", 10, BLUE, true))
        diagnosticsCard.addView(Switch(this).apply {
            text = "Detailed installation progress"
            textSize = 13f
            setTextColor(TEXT)
            isChecked = prefs.getBoolean("detailed_progress", true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("detailed_progress", checked).apply()
            }
        }, margin(8))
        diagnosticsCard.addView(text(
            "Menampilkan jumlah file dan byte yang sudah diproses selama instalasi.",
            11, MUTED, false
        ))
        diagnosticsCard.addView(actionButton("Buka Runtime Manager", false) {
            showPage(Page.RUNTIME)
        }, margin(12))
        pageContent.addView(diagnosticsCard, margin(0, 0, 0, 12))

        pageContent.addView(text(
            "LauncherX 0.1.0  •  Engine Runtime 0.4.0  •  ARM64 / Mali",
            10, MUTED, false
        ).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(8)) })
    }

    private fun sectionHeading(kicker: String, description: String): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(text(kicker, 10, BLUE, true))
        val title = when (kicker) {
            "GAME LIBRARY" -> "Your games"
            "RUNTIME MANAGER" -> "Runtime setup"
            else -> "Launcher preferences"
        }
        column.addView(text(title, 24, TEXT, true).apply {
            setPadding(0, dp(5), 0, dp(4))
        })
        column.addView(text(description, 12, MUTED, false))
        return column.apply { setPadding(2, dp(6), 2, dp(16)) }
    }

    private fun startBundleInstall() {
        val active = installCancellation
        if (active != null) {
            active.set(true)
            updateInstallProgress("Membatalkan instalasi…", null)
            installButton?.isEnabled = false
            return
        }

        val cancellation = AtomicBoolean(false)
        installCancellation = cancellation
        pendingProgressText = "Memulai pemasangan paket bawaan APK…"
        pendingProgressPercent = null
        showPage(Page.RUNTIME)
        installButton?.text = "Batalkan instalasi"
        installButton?.isEnabled = true
        updateInstallProgress(pendingProgressText, null)

        Thread({
            try {
                RuntimeProvisioner.install(this, cancellation) { progress ->
                    val detail = if (prefs.getBoolean("detailed_progress", true)) {
                        val bytes = if (progress.bytesExpanded > 0L) {
                            " • " + (progress.bytesExpanded / (1024 * 1024)) + " MiB diekstrak"
                        } else ""
                        val entries = if (progress.entriesExtracted > 0) {
                            " • " + progress.entriesExtracted + " entri"
                        } else ""
                        bytes + entries
                    } else ""
                    updateInstallProgress(progress.phase + detail, progress.percent)
                }

                if (!imageFsReady()) {
                    ImageFsProvisioner.install(this, cancellation = cancellation) { progress ->
                        val detail = if (prefs.getBoolean("detailed_progress", true)) {
                            val bytes = if (progress.bytesExpanded > 0L) {
                                " • " + (progress.bytesExpanded / (1024 * 1024)) + " MiB diekstrak"
                            } else ""
                            val entries = if (progress.entriesExtracted > 0) {
                                " • " + progress.entriesExtracted + " entri"
                            } else ""
                            bytes + entries
                        } else ""
                        updateInstallProgress(progress.phase + detail, progress.percent)
                    }
                }

                EngineSetupProvisioner.prepare(this, cancellation) { progress ->
                    val detail = if (prefs.getBoolean("detailed_progress", true)) {
                        " • " + progress.completedFiles + "/" + progress.totalFiles +
                            " file • " + (progress.bytesCompleted / (1024 * 1024)) + " MiB"
                    } else ""
                    updateInstallProgress(progress.phase + detail, null)
                }

                runOnUiThread {
                    installCancellation = null
                    pendingProgressText = "Selesai. Engine Runtime, ImageFS, overlay, dan prefix berhasil disiapkan."
                    pendingProgressPercent = 100
                    showPage(Page.RUNTIME)
                    Toast.makeText(this, "Runtime berhasil disiapkan", Toast.LENGTH_LONG).show()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    installCancellation = null
                    pendingProgressText = error.message ?: "Instalasi gagal. Periksa detail diagnosa."
                    pendingProgressPercent = null
                    showPage(Page.RUNTIME)
                    Toast.makeText(this, pendingProgressText, Toast.LENGTH_LONG).show()
                }
            }
        }, "LauncherX-Bundle-Install").start()
    }

    private fun updateInstallProgress(message: String, percent: Int?) {
        pendingProgressText = message
        pendingProgressPercent = percent
        runOnUiThread {
            installStatus?.text = message
            installProgress?.apply {
                isIndeterminate = percent == null && installCancellation != null
                if (percent != null) progress = percent
            }
            installButton?.text = if (installCancellation != null) "Batalkan instalasi" else "Install / Repair semua komponen"
        }
    }

    private fun checkGraphicsCapabilities() {
        graphicsStatus?.text = "Memeriksa EGL dan fitur grafis Android…"
        Thread({
            val result = GraphicsCapabilityProbe.inspect(this)
            runOnUiThread {
                graphicsStatus?.text = result.toDisplayText()
            }
        }, "LauncherX-Graphics-Probe").start()
    }

    private fun runtimeStateLabel(): String =
        if (RuntimeProvisioner.installedRuntime(this) != null) "Engine Runtime 0.4.0 terpasang"
        else "Engine Runtime belum dipasang"

    private fun imageFsStateLabel(): String =
        if (imageFsReady()) "Bionic ImageFS terpasang" else "ImageFS belum dipasang"

    private fun imageFsReady(): Boolean {
        val root = File(filesDir, "engine/imagefs")
        val provenanceFile = File(root, "engine-imagefs-provenance.json")
        if (!provenanceFile.isFile || java.nio.file.Files.isSymbolicLink(root.toPath())) return false
        return try {
            val metadata = JSONObject(provenanceFile.readText())
            metadata.optInt("schema", -1) == 1 &&
                listOf("usr", "usr/bin", "usr/lib").all { relative ->
                    val item = File(root, relative)
                    item.isDirectory && !java.nio.file.Files.isSymbolicLink(item.toPath())
                }
        } catch (_: Exception) {
            false
        }
    }

    private fun handlePlay(game: GameEntry) {
        if (!isImportedGameAvailable(game)) {
            AlertDialog.Builder(this)
                .setTitle("Folder game belum diimpor")
                .setMessage(
                    "Entri ini belum memiliki salinan folder game lengkap di penyimpanan privat. " +
                        "Pilih folder utama game agar file executable dan aset pendukung tetap memiliki struktur yang benar."
                )
                .setNegativeButton("Nanti", null)
                .setPositiveButton("Import folder") { _, _ -> openGameImportPicker() }
                .show()
            return
        }

        val missing = mutableListOf<String>()
        if (RuntimeProvisioner.installedRuntime(this) == null) missing += "Engine Runtime"
        if (!imageFsReady()) missing += "ImageFS"
        if (!EngineSetupProvisioner.isReady(this)) missing += "overlay dan prefix Wine"
        if (missing.isNotEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Runtime belum siap")
                .setMessage("Komponen berikut belum siap: " + missing.joinToString(", ") +
                    ".\n\nBuka Runtime Manager untuk memasangnya.")
                .setNegativeButton("Nanti", null)
                .setPositiveButton("Runtime Manager") { _, _ -> showPage(Page.RUNTIME) }
                .show()
            return
        }

        val launchPlan = try {
            EngineSessionManager.prepare(
                this,
                game.gameRoot ?: throw EngineSessionManager.SessionException("Folder game lokal tidak tercatat."),
                game.executablePath ?: throw EngineSessionManager.SessionException("Executable game tidak tercatat.")
            )
        } catch (error: Exception) {
            AlertDialog.Builder(this)
                .setTitle("Persiapan sesi Engine gagal")
                .setMessage(error.message ?: "Path runtime atau executable tidak valid.")
                .setPositiveButton("Mengerti", null)
                .show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Sesi Engine sudah dipetakan")
            .setMessage(
                "Path Box64, Proton, prefix Wine, dan executable " + game.name +
                    " berhasil divalidasi. Folder game akan dipetakan ke drive G: saat sesi dimulai. " +
                    "Namun display server/renderer Android, bridge input, dan audio belum tersedia. " +
                    "Engine belum dijalankan; Play tetap dikunci.\n\nExecutable: " +
                    launchPlan.gameExecutable.name
            )
            .setPositiveButton("Mengerti", null)
            .show()
    }

    private fun isImportedGameAvailable(game: GameEntry): Boolean {
        val executablePath = game.executablePath ?: return false
        val gameRootPath = game.gameRoot ?: return false
        return try {
            val gamesRoot = File(filesDir, "games").canonicalFile.toPath()
            val gameRoot = File(gameRootPath)
            val executable = File(executablePath)
            if (java.nio.file.Files.isSymbolicLink(gameRoot.toPath()) ||
                java.nio.file.Files.isSymbolicLink(executable.toPath())) return false
            val rootPath = gameRoot.canonicalFile.toPath()
            val exePath = executable.canonicalFile.toPath()
            rootPath.parent == gamesRoot && rootPath.startsWith(gamesRoot) &&
                exePath.startsWith(rootPath) && java.nio.file.Files.isRegularFile(exePath)
        } catch (_: Exception) {
            false
        }
    }

    private fun deleteImportedGameRoot(path: String) {
        try {
            val gamesRoot = File(filesDir, "games").canonicalFile
            val requested = File(path)
            if (java.nio.file.Files.isSymbolicLink(requested.toPath())) return
            val candidate = requested.canonicalFile
            if (candidate.parentFile == gamesRoot && candidate.name.startsWith("game-")) {
                candidate.deleteRecursively()
            }
        } catch (_: Exception) {
            // Removing a library entry must not crash the launcher.
        }
    }

    private fun openGamePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/x-msdownload",
                "application/vnd.microsoft.portable-executable",
                "application/octet-stream"
            ))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, chooseGameFile)
    }

    private fun openGameImportPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, chooseGameFolderImport)
    }

    private fun openGameFolderPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, chooseGameFolder)
    }

    @Deprecated("Deprecated by Android, retained for API compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
            when (requestCode) {
                chooseGameFile -> {
                    val name = queryDisplayName(uri)
                    if (!name.endsWith(".exe", ignoreCase = true)) {
                        Toast.makeText(this, "Pilih file Windows .exe", Toast.LENGTH_LONG).show()
                        return
                    }
                    val games = loadGames().toMutableList()
                    if (games.none { it.uri == uri.toString() }) {
                        games += GameEntry(uri.toString(), name)
                        saveGames(games)
                    }
                    showPage(Page.GAMES)
                }
                chooseGameFolder -> {
                    prefs.edit().putString("game_tree_uri", uri.toString()).apply()
                    showPage(Page.SETTINGS)
                }
                chooseGameFolderImport -> {
                    prefs.edit().putString("game_tree_uri", uri.toString()).apply()
                    importGameFolder(uri)
                }
            }
        } catch (_: SecurityException) {
            Toast.makeText(this, "Izin file/folder tidak dapat disimpan.", Toast.LENGTH_LONG).show()
        }
    }


    private fun importGameFolder(treeUri: Uri) {
        if (gameImportCancellation != null) return
        val cancellation = AtomicBoolean(false)
        gameImportCancellation = cancellation

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(8))
        }
        val status = text("Memindai struktur folder…", 12, MUTED, false)
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        panel.addView(status)
        panel.addView(progressBar, LinearLayout.LayoutParams(-1, dp(8)).apply {
            topMargin = dp(12)
        })

        val dialog = AlertDialog.Builder(this)
            .setTitle("Import folder game")
            .setView(panel)
            .setNegativeButton("Batalkan", null)
            .create()
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                cancellation.set(true)
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                status.text = "Membatalkan… file sementara akan dibersihkan."
            }
        }
        dialog.show()

        Thread({
            try {
                val result = GameFolderImporter(this).importFolder(treeUri, cancellation) { update ->
                    runOnUiThread {
                        status.text = buildString {
                            append(update.phase)
                            if (update.totalFiles > 0) {
                                append(" • ")
                                append(update.completedFiles)
                                append("/")
                                append(update.totalFiles)
                                append(" file")
                            }
                            append(" • ")
                            append(update.copiedBytes / (1024L * 1024L))
                            append(" MiB")
                            if (update.currentPath.isNotBlank()) {
                                append("\n")
                                append(update.currentPath)
                            }
                        }
                        if (update.totalBytes != null && update.totalBytes > 0L) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = ((update.copiedBytes * 100L) / update.totalBytes)
                                .toInt().coerceIn(0, 99)
                        } else {
                            progressBar.isIndeterminate = true
                        }
                    }
                }
                runOnUiThread {
                    gameImportCancellation = null
                    dialog.dismiss()
                    showImportedExecutables(result)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    gameImportCancellation = null
                    dialog.dismiss()
                    val message = if (cancellation.get()) "Impor dibatalkan."
                        else error.message ?: "Impor folder game gagal."
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                }
            }
        }, "LauncherX-Game-Folder-Import").start()
    }

    private fun showImportedExecutables(result: GameFolderImporter.Result) {
        val choices = result.relativeExecutablePaths.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Pilih executable utama")
            .setMessage(
                result.folderName + " • " +
                    (result.copiedBytes / (1024L * 1024L)) + " MiB disalin ke penyimpanan privat."
            )
            .setItems(choices) { _, which ->
                val executable = result.executables[which]
                val relativePath = result.relativeExecutablePaths[which]
                val key = "import:" + result.directory.name + ":" + relativePath
                val games = loadGames().toMutableList()
                games.removeAll { it.uri == key }
                games += GameEntry(
                    key,
                    executable.name,
                    executable.absolutePath,
                    result.directory.absolutePath
                )
                saveGames(games)
                showPage(Page.GAMES)
                Toast.makeText(this, "Folder game berhasil diimpor", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Hapus salinan") { _, _ ->
                deleteImportedGameRoot(result.directory.absolutePath)
            }
            .setOnCancelListener {
                deleteImportedGameRoot(result.directory.absolutePath)
            }
            .create()
        dialog.show()
    }

    private fun queryDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index) ?: "Windows game.exe"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Windows game.exe"
    }

    private fun loadGames(): List<GameEntry> {
        return try {
            val json = JSONArray(prefs.getString("games_json", "[]"))
            buildList {
                for (i in 0 until json.length()) {
                    val item = json.getJSONObject(i)
                    val uri = item.optString("uri")
                    val name = item.optString("name")
                    if (uri.isNotBlank() && name.isNotBlank()) {
                        add(
                            GameEntry(
                                uri,
                                name,
                                item.optString("executablePath").takeIf { it.isNotBlank() },
                                item.optString("gameRoot").takeIf { it.isNotBlank() }
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveGames(games: List<GameEntry>) {
        val json = JSONArray()
        games.forEach { game ->
            val item = JSONObject().put("uri", game.uri).put("name", game.name)
            game.executablePath?.let { item.put("executablePath", it) }
            game.gameRoot?.let { item.put("gameRoot", it) }
            json.put(item)
        }
        prefs.edit().putString("games_json", json.toString()).apply()
    }

    private fun confirmRemoveGame(game: GameEntry) {
        val remove = {
            val remaining = loadGames().filterNot { it.uri == game.uri }
            saveGames(remaining)
            if (game.gameRoot != null && remaining.none { it.gameRoot == game.gameRoot }) {
                deleteImportedGameRoot(game.gameRoot)
            }
            showPage(Page.GAMES)
        }
        if (!prefs.getBoolean("confirm_remove_game", true)) {
            remove()
        } else {
            AlertDialog.Builder(this)
                .setTitle("Remove game?")
                .setMessage(game.name + " akan dihapus dari library launcher. File asli tidak dihapus.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove") { _, _ -> remove() }
                .show()
        }
    }

    private fun savedFolderLabel(): String {
        val saved = prefs.getString("game_tree_uri", null)
        return if (saved == null) "Belum ada folder game yang dipilih"
        else Uri.parse(saved).lastPathSegment ?: "Folder game tersimpan"
    }

    private fun applyKeepScreenOn() {
        if (prefs.getBoolean("keep_screen_on", true)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(17), dp(17), dp(17), dp(17))
        background = rounded(SURFACE, dp(19)).apply { setStroke(dp(1), BORDER) }
    }

    private fun text(value: String, size: Int, color: Int, bold: Boolean) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD)
                else Typeface.create("sans-serif", Typeface.NORMAL)
            gravity = Gravity.START
            includeFontPadding = true
        }

    private fun actionButton(title: String, primary: Boolean, onClick: () -> Unit) =
        TextView(this).apply {
            text = title
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(if (primary) BG else TEXT)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            background = rounded(if (primary) BLUE else SURFACE_ALT, dp(13)).apply {
                if (!primary) setStroke(dp(1), BORDER)
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun margin(top: Int) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
    }

    private fun margin(start: Int, top: Int, end: Int, bottom: Int) =
        LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(dp(start), dp(top), dp(end), dp(bottom))
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
