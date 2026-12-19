package com.suisuisui.launcherx

import android.content.Context
import android.content.pm.PackageManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.util.Log
import java.util.Locale

/**
 * Host-side graphics diagnostics.
 *
 * This creates a real Android EGL context and prefers GLES 3.x, falling back
 * to GLES 2.0 only when the vendor driver cannot create an ES3 context.
 * It does not create a guest GLX/EGL implementation and is not a DXVK test.
 */
object GraphicsCapabilityProbe {
    private const val TAG = "LauncherX.GraphicsProbe"
    private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    private const val EGL_OPENGL_ES2_BIT = 0x0004

    data class Result(
        val eglReady: Boolean,
        val eglVendor: String,
        val eglVersion: String,
        val eglExtensions: String,
        val glVendor: String,
        val glRenderer: String,
        val glVersion: String,
        val glExtensions: String,
        val maxTextureSize: Int?,
        val maxTextureUnits: Int?,
        val contextClientVersion: Int?,
        val vulkanAdvertised: Boolean,
        val vulkanLevel: Int?,
        val vulkanVersion: Int?,
        val error: String?
    ) {
        fun toDisplayText(): String = buildString {
            appendLine("EGL host: ${if (eglReady) "OK" else "GAGAL"}")
            if (eglReady) {
                appendLine("GPU: ${glRenderer.ifBlank { "Tidak diketahui" }}")
                appendLine("Vendor: ${glVendor.ifBlank { eglVendor }}")
                appendLine("OpenGL ES: ${glVersion.ifBlank { "Tidak diketahui" }}")
                appendLine("Context diminta: ES ${contextClientVersion ?: "?"}")
                appendLine("Batas tekstur: ${maxTextureSize ?: "?"}")
                appendLine("Texture units: ${maxTextureUnits ?: "?"}")
                val ext = mutableListOf<String>()
                if (eglExtensions.contains("EGL_KHR_surfaceless_context")) ext += "surfaceless"
                if (eglExtensions.contains("EGL_ANDROID_presentation_time")) ext += "presentation-time"
                if (glExtensions.contains("GL_OES_EGL_image")) ext += "EGL-image"
                if (glExtensions.contains("GL_EXT_texture_format_BGRA8888")) ext += "BGRA8888"
                appendLine("Ekstensi penting: ${ext.takeIf { it.isNotEmpty() }?.joinToString() ?: "tidak terdeteksi"}")
                val renderer = glRenderer.lowercase(Locale.ROOT)
                appendLine("Keluarga GPU: ${when {
                    renderer.contains("mali") -> "ARM Mali"
                    renderer.contains("adreno") -> "Qualcomm Adreno"
                    renderer.contains("powervr") -> "Imagination PowerVR"
                    renderer.contains("xclipse") -> "Samsung Xclipse"
                    else -> "Tidak terklasifikasi"
                }}")
            }
            append("Vulkan diumumkan Android: ")
            append(if (vulkanAdvertised) "Ya" else "Tidak")
            if (vulkanLevel != null || vulkanVersion != null) {
                append(" (level=${vulkanLevel ?: "?"}, version=${vulkanVersion ?: "?"})")
            }
            if (!error.isNullOrBlank()) {
                appendLine()
                append("Catatan: $error")
            }
            appendLine()
            append("Turnip tetap nonaktif; driver vendor Android dipakai.")
            appendLine()
            append("Ini hanya profil GPU host. GLX/EGL guest dan DXVK belum diuji.")
        }
    }

    fun inspect(context: Context): Result {
        val features = context.packageManager.systemAvailableFeatures.orEmpty()
        val vulkanLevel = features.firstOrNull {
            it.name == PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL
        }?.version
        val vulkanVersion = features.firstOrNull {
            it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
        }?.version
        val vulkan = context.packageManager.hasSystemFeature(
            PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL
        ) || context.packageManager.hasSystemFeature(
            PackageManager.FEATURE_VULKAN_HARDWARE_VERSION
        )

        var display = EGL14.EGL_NO_DISPLAY
        var surface = EGL14.EGL_NO_SURFACE
        var eglContext = EGL14.EGL_NO_CONTEXT
        var eglReady = false
        var eglVendor = ""
        var eglVersion = ""
        var eglExtensions = ""
        var glVendor = ""
        var glRenderer = ""
        var glVersion = ""
        var glExtensions = ""
        var maxTextureSize: Int? = null
        var maxTextureUnits: Int? = null
        var selectedClientVersion: Int? = null
        var failure: String? = null

        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay gagal" }

            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) {
                "eglInitialize gagal"
            }

            eglVendor = EGL14.eglQueryString(display, EGL14.EGL_VENDOR).orEmpty()
            eglVersion = EGL14.eglQueryString(display, EGL14.EGL_VERSION).orEmpty()
            eglExtensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS).orEmpty()

            fun chooseConfig(renderableBit: Int): EGLConfig {
                val attributes = intArrayOf(
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, renderableBit,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val count = IntArray(1)
                check(EGL14.eglChooseConfig(
                    display, attributes, 0, configs, 0, configs.size, count, 0
                ) && count[0] > 0 && configs[0] != null) {
                    "Tidak ada EGL config untuk GLES"
                }
                return configs[0]!!
            }

            fun createContext(config: EGLConfig, clientVersion: Int) =
                EGL14.eglCreateContext(
                    display, config, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, clientVersion, EGL14.EGL_NONE),
                    0
                )

            // Prefer a real ES3 context; use ES2 only as a compatibility fallback.
            var config: EGLConfig? = null
            try {
                val es3Config = chooseConfig(EGL_OPENGL_ES3_BIT_KHR)
                val es3Context = createContext(es3Config, 3)
                if (es3Context != EGL14.EGL_NO_CONTEXT) {
                    config = es3Config
                    eglContext = es3Context
                    selectedClientVersion = 3
                }
            } catch (error: Exception) {
                Log.i(TAG, "ES3 config/context unavailable; trying ES2", error)
            }
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                config = chooseConfig(EGL_OPENGL_ES2_BIT)
                eglContext = createContext(config!!, 2)
                check(eglContext != EGL14.EGL_NO_CONTEXT) {
                    "Driver gagal membuat context GLES 3 dan GLES 2"
                }
                selectedClientVersion = 2
            }

            val pbufferAttributes = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(display, config!!, pbufferAttributes, 0)
            check(surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface gagal" }
            check(EGL14.eglMakeCurrent(display, surface, surface, eglContext)) {
                "eglMakeCurrent gagal"
            }

            glVendor = GLES20.glGetString(GLES20.GL_VENDOR).orEmpty()
            glRenderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
            glVersion = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
            glExtensions = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
            val limits = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, limits, 0)
            maxTextureSize = limits[0].takeIf { it > 0 }
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_IMAGE_UNITS, limits, 0)
            maxTextureUnits = limits[0].takeIf { it > 0 }
            eglReady = glRenderer.isNotBlank()
            check(eglReady) { "Driver tidak melaporkan GL_RENDERER" }
        } catch (t: Throwable) {
            failure = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "EGL capability probe failed", t)
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(
                        display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                    )
                }
                if (surface != EGL14.EGL_NO_SURFACE) {
                    runCatching { EGL14.eglDestroySurface(display, surface) }
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    runCatching { EGL14.eglDestroyContext(display, eglContext) }
                }
                runCatching { EGL14.eglTerminate(display) }
            }
        }

        return Result(
            eglReady = eglReady,
            eglVendor = eglVendor,
            eglVersion = eglVersion,
            eglExtensions = eglExtensions,
            glVendor = glVendor,
            glRenderer = glRenderer,
            glVersion = glVersion,
            glExtensions = glExtensions,
            maxTextureSize = maxTextureSize,
            maxTextureUnits = maxTextureUnits,
            contextClientVersion = selectedClientVersion,
            vulkanAdvertised = vulkan,
            vulkanLevel = vulkanLevel,
            vulkanVersion = vulkanVersion,
            error = failure
        )
    }
}
