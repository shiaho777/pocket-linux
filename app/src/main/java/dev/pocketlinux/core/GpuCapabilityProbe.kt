package dev.pocketlinux.core

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.util.Log

private const val TAG = "GpuCapabilityProbe"

data class GpuCapability(

    val supported: Boolean,

    val vendor: String,

    val renderer: String,

    val eglVersion: String,

    val glesVersion: String,

    val hasSurfacelessContext: Boolean,

    val reason: String,

    val isKnownGood: Boolean = false
)

object GpuCapabilityProbe {

    @Volatile
    private var cached: GpuCapability? = null

    fun probe(): GpuCapability {
        cached?.let { return it }
        val result = doProbe()
        cached = result
        return result
    }

    fun invalidateCache() {
        cached = null
    }

    private fun doProbe(): GpuCapability {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE

        try {

            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                return unsupported("EGL display 不可用")
            }

            val majorMinor = IntArray(2)
            if (!EGL14.eglInitialize(display, majorMinor, 0, majorMinor, 1)) {
                return unsupported("EGL 初始化失败")
            }
            val eglVersion = "${majorMinor[0]}.${majorMinor[1]}"

            if (majorMinor[0] < 1 || (majorMinor[0] == 1 && majorMinor[1] < 4)) {
                EGL14.eglTerminate(display)
                return unsupported("EGL 版本 $eglVersion < 1.4", eglVersion = eglVersion)
            }

            val eglExtensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS) ?: ""
            val hasSurfaceless = eglExtensions.contains("EGL_KHR_surfaceless_context")

            val configAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] == 0 || configs[0] == null
            ) {
                EGL14.eglTerminate(display)
                return unsupported("无法选择 EGL 配置", eglVersion = eglVersion)
            }

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            context = EGL14.eglCreateContext(
                display, configs[0]!!, EGL14.EGL_NO_CONTEXT, contextAttribs, 0
            )
            if (context == EGL14.EGL_NO_CONTEXT) {
                EGL14.eglTerminate(display)
                return unsupported("无法创建 GLES2 上下文", eglVersion = eglVersion)
            }

            val surfaceAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            surface = EGL14.eglCreatePbufferSurface(display, configs[0]!!, surfaceAttribs, 0)
            EGL14.eglMakeCurrent(display, surface, surface, context)

            val vendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "unknown"
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown"
            val glesVersion = GLES20.glGetString(GLES20.GL_VERSION) ?: "unknown"

            Log.i(TAG, "GPU: vendor=$vendor, renderer=$renderer, gles=$glesVersion")
            Log.i(TAG, "EGL: version=$eglVersion, surfaceless=$hasSurfaceless")

            if (!hasSurfaceless) {
                return GpuCapability(
                    supported = false,
                    vendor = vendor,
                    renderer = renderer,
                    eglVersion = eglVersion,
                    glesVersion = glesVersion,
                    hasSurfacelessContext = false,
                    reason = "设备不支持 EGL_KHR_surfaceless_context 扩展"
                )
            }

            val rendererLower = renderer.lowercase()
            val knownBroken = listOf(

                "videocore",

                "gc200", "gc300", "gc400", "gc500", "gc600",

                "powervr", "sgx543", "sgx544", "sgx554",

                "mali-t",

                "tegra"
            )
            for (pattern in knownBroken) {
                if (rendererLower.contains(pattern)) {
                    return GpuCapability(
                        supported = false,
                        vendor = vendor,
                        renderer = renderer,
                        eglVersion = eglVersion,
                        glesVersion = glesVersion,
                        hasSurfacelessContext = hasSurfaceless,
                        reason = "GPU ($renderer) 不兼容 virgl"
                    )
                }
            }

            val knownGood = listOf(

                "adreno (tm) 5", "adreno (tm) 6", "adreno (tm) 7", "adreno (tm) 8",

                "mali-g5", "mali-g7", "mali-g8", "mali-g9", "mali-g10"
            )
            val isKnownGood = knownGood.any { rendererLower.contains(it) }

            return GpuCapability(
                supported = true,
                vendor = vendor,
                renderer = renderer,
                eglVersion = eglVersion,
                glesVersion = glesVersion,
                hasSurfacelessContext = true,
                reason = "",
                isKnownGood = isKnownGood
            )

        } catch (e: Exception) {
            Log.e(TAG, "GPU capability probe failed", e)
            return unsupported("探测异常: ${e.message}")
        } finally {

            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (surface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, surface)
                }
                if (context != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(display, context)
                }
                EGL14.eglTerminate(display)
            }
        }
    }

    private fun unsupported(
        reason: String,
        eglVersion: String = "unknown"
    ) = GpuCapability(
        supported = false,
        vendor = "unknown",
        renderer = "unknown",
        eglVersion = eglVersion,
        glesVersion = "unknown",
        hasSurfacelessContext = false,
        reason = reason
    )
}
