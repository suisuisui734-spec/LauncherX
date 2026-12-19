package com.suisuisui.launcherx

import android.content.Context
import android.content.pm.PackageManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.util.Log

/**
 * Host-side graphics diagnostics.
 *
 * EGL is initialized and a real GLES context is created before reporting the
 * renderer. Vulkan is deliberately reported as an Android-advertised feature
 * only; this is not a guest Vulkan/DXVK compatibility test.
 */
object GraphicsCapabilityProbe {
    private const val TAG = "LauncherX.GraphicsProbe"

    data class Result(
        val eglReady: Boolean,
        val eglVendor: String,
        val eglVersion: String,
        val glVendor: String,
        val glRenderer: String,
        val glVersion: String,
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
                appendLine("OpenGL ES: ${glVersion.ifBlank { eglVersion }}")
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
        var glVendor = ""
        var glRenderer = ""
        var glVersion = ""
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

            val configAttributes = intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, 4, // EGL_OPENGL_ES2_BIT
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val configCount = IntArray(1)
            check(EGL14.eglChooseConfig(
                display, configAttributes, 0, configs, 0, configs.size,
                configCount, 0
            ) && configCount[0] > 0) { "Tidak ada EGL config ES2/pbuffer" }

            val contextAttributes = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                contextAttributes, 0
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext gagal" }

            val surfaceAttributes = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(
                display, configs[0], surfaceAttributes, 0
            )
            check(surface != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface gagal" }
            check(EGL14.eglMakeCurrent(display, surface, surface, eglContext)) {
                "eglMakeCurrent gagal"
            }

            glVendor = GLES20.glGetString(GLES20.GL_VENDOR).orEmpty()
            glRenderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
            glVersion = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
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
            glVendor = glVendor,
            glRenderer = glRenderer,
            glVersion = glVersion,
            vulkanAdvertised = vulkan,
            vulkanLevel = vulkanLevel,
            vulkanVersion = vulkanVersion,
            error = failure
        )
    }
}
