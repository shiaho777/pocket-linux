package dev.pocketlinux.core

import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager

private const val TAG = "DisplayConfigManager"

class DisplayConfigManager(private val context: Context) {

    enum class ResolutionMode {
        AUTO,
        NATIVE,
        CUSTOM
    }

    data class DisplayConfig(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val scaleFactor: Float = 1.0f
    ) {

        fun toResolutionString(): String = "${width}x${height}"

        fun getEffectiveDpi(): Int {
            val scaled = (dpi * scaleFactor).toInt()
            return scaled.coerceIn(Config.MIN_DISPLAY_DPI, Config.MAX_DISPLAY_DPI)
        }
    }

    fun getNativeDisplayMetrics(): DisplayConfig {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            val density = context.resources.displayMetrics.densityDpi
            return DisplayConfig(
                width = bounds.width(),
                height = bounds.height(),
                dpi = density
            )
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return DisplayConfig(
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            dpi = metrics.densityDpi
        )
    }

    fun isExternalDisplayConnected(): Boolean {

        val config = context.resources.configuration
        if (config.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_DESK) {
            Log.d(TAG, "External display: DeX desk mode detected")
            return true
        }

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val external = dm?.displays?.any { d ->
            d.displayId != Display.DEFAULT_DISPLAY &&
            d.state == Display.STATE_ON
        } ?: false
        if (external) Log.d(TAG, "External display: non-default display found")
        return external
    }

    fun getExternalDisplayConfig(): DisplayConfig? {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return null
        val ext = dm.displays.firstOrNull { d ->
            d.displayId != Display.DEFAULT_DISPLAY && d.state == Display.STATE_ON
        } ?: return null

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        ext.getRealMetrics(metrics)

        val w = (metrics.widthPixels  / 2) * 2
        val h = (metrics.heightPixels / 2) * 2
        val dpi = metrics.densityDpi.coerceIn(96, 192)
        Log.d(TAG, "External display: ${w}x${h}@${dpi}dpi")
        return DisplayConfig(width = w, height = h, dpi = dpi, scaleFactor = 1.0f)
    }

    fun getAutoDisplayConfig(): DisplayConfig {

        getExternalDisplayConfig()?.let { ext ->
            Log.d(TAG, "Using external display config: ${ext.width}x${ext.height}@${ext.dpi}dpi")
            return ext
        }

        val native = getNativeDisplayMetrics()

        val scaleFactor = when {
            native.width * native.height > 2560 * 1440 -> 0.5f
            native.width * native.height > 1920 * 1080 -> 0.6f
            native.width * native.height > 1280 * 720 -> 0.75f
            else -> 0.9f
        }

        val width = ((native.width * scaleFactor).toInt() / 2) * 2
        val height = ((native.height * scaleFactor).toInt() / 2) * 2

        val dpi = when {
            native.dpi >= 480 -> 168
            native.dpi >= 320 -> 144
            native.dpi >= 240 -> 120
            else -> 96
        }

        Log.d(TAG, "Auto display config: native=${native.width}x${native.height}@${native.dpi}dpi " +
                "→ x11=${width}x${height}@${dpi}dpi (scale=$scaleFactor)")

        return DisplayConfig(
            width = width,
            height = height,
            dpi = dpi,
            scaleFactor = scaleFactor
        )
    }

    fun isLandscape(): Boolean {
        return context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    fun adjustForOrientation(config: DisplayConfig, landscape: Boolean): DisplayConfig {
        return if (landscape && config.width < config.height) {
            config.copy(width = config.height, height = config.width)
        } else if (!landscape && config.width > config.height) {
            config.copy(width = config.height, height = config.width)
        } else {
            config
        }
    }

    fun getXrandrCommand(config: DisplayConfig): String {
        return buildString {
            appendLine("# PocketLinux auto display configuration")
            appendLine("if command -v xrandr >/dev/null 2>&1; then")
            appendLine("    xrandr --output default --mode ${config.toResolutionString()} --dpi ${config.getEffectiveDpi()} 2>/dev/null || true")
            appendLine("fi")
        }
    }

    fun getEnvironment(config: DisplayConfig): Map<String, String> = buildMap {
        put("POCKETLINUX_DISPLAY_WIDTH", config.width.toString())
        put("POCKETLINUX_DISPLAY_HEIGHT", config.height.toString())

        put("POCKETLINUX_DISPLAY_DPI", config.dpi.toString())
    }

    fun getPresetResolutions(): List<DisplayConfig> {
        return listOf(
            DisplayConfig(1280, 720, 120),
            DisplayConfig(1280, 800, 120),
            DisplayConfig(1366, 768, 120),
            DisplayConfig(1440, 900, 144),
            DisplayConfig(1600, 900, 144),
            DisplayConfig(1920, 1080, 144),
            DisplayConfig(1920, 1200, 168),
            DisplayConfig(2560, 1440, 192)
        )
    }
}
