package dev.pocketlinux.core

import android.content.Context
import android.content.res.Configuration
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager

private const val TAG = "DisplayConfigManager"

/**
 * 显示配置管理器
 * 
 * 负责读取 Android 设备的屏幕参数，并提供给 X11 显示服务和 Linux 桌面使用。
 * 支持自动检测、手动设置和横竖屏动态调整。
 */
class DisplayConfigManager(private val context: Context) {

    /**
     * 分辨率模式
     */
    enum class ResolutionMode {
        AUTO,           // 自动匹配设备屏幕
        NATIVE,         // 设备原生分辨率
        CUSTOM          // 用户自定义
    }

    /**
     * 显示配置
     */
    data class DisplayConfig(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val scaleFactor: Float = 1.0f
    ) {
        /**
         * 获取用于 xrandr 的分辨率字符串
         */
        fun toResolutionString(): String = "${width}x${height}"

        /**
         * 获取适合 PRoot/X11 环境的 DPI 值
         * Android 设备 DPI 通常很高 (400+)，对 X11 桌面来说太大
         * 需要缩放到合理范围
         */
        fun getEffectiveDpi(): Int {
            val scaled = (dpi * scaleFactor).toInt()
            return scaled.coerceIn(Config.MIN_DISPLAY_DPI, Config.MAX_DISPLAY_DPI)
        }
    }

    /**
     * 获取设备原生显示参数
     */
    fun getNativeDisplayMetrics(): DisplayConfig {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        return DisplayConfig(
            width = metrics.widthPixels,
            height = metrics.heightPixels,
            dpi = metrics.densityDpi
        )
    }

    /**
     * 获取自动优化后的显示配置
     * 
     * 策略:
     * - 分辨率取设备原生分辨率的 60%~80%（取决于设备性能级别）
     * - DPI 映射到 X11 友好的范围 (96-192)
     * - 确保宽高都是偶数（某些 X11 驱动需要）
     */
    fun getAutoDisplayConfig(): DisplayConfig {
        val native = getNativeDisplayMetrics()
        
        // 基于设备原生分辨率推算合理的 X11 分辨率
        // 高分辨率设备(>2K)缩放更多，低分辨率设备缩放较少
        val scaleFactor = when {
            native.width * native.height > 2560 * 1440 -> 0.5f  // 4K 设备
            native.width * native.height > 1920 * 1080 -> 0.6f  // 2K 设备
            native.width * native.height > 1280 * 720 -> 0.75f  // 1080p 设备
            else -> 0.9f  // 低分辨率设备
        }

        val width = ((native.width * scaleFactor).toInt() / 2) * 2  // 确保偶数
        val height = ((native.height * scaleFactor).toInt() / 2) * 2

        // DPI 映射: Android DPI (240-640) → X11 DPI (96-192)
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

    /**
     * 获取当前设备方向
     */
    fun isLandscape(): Boolean {
        return context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    /**
     * 根据方向调整配置（交换宽高）
     */
    fun adjustForOrientation(config: DisplayConfig, landscape: Boolean): DisplayConfig {
        return if (landscape && config.width < config.height) {
            config.copy(width = config.height, height = config.width)
        } else if (!landscape && config.width > config.height) {
            config.copy(width = config.height, height = config.width)
        } else {
            config
        }
    }

    /**
     * 获取适合写入 .xinitrc 的 xrandr 命令
     */
    fun getXrandrCommand(config: DisplayConfig): String {
        return buildString {
            appendLine("# PocketLinux auto display configuration")
            appendLine("if command -v xrandr >/dev/null 2>&1; then")
            appendLine("    xrandr --output default --mode ${config.toResolutionString()} --dpi ${config.getEffectiveDpi()} 2>/dev/null || true")
            appendLine("fi")
        }
    }

    /**
     * 获取显示相关的环境变量
     */
    fun getEnvironment(config: DisplayConfig): Map<String, String> = buildMap {
        put("POCKETLINUX_DISPLAY_WIDTH", config.width.toString())
        put("POCKETLINUX_DISPLAY_HEIGHT", config.height.toString())
        put("POCKETLINUX_DISPLAY_DPI", config.getEffectiveDpi().toString())
        // GDK (GTK) 缩放
        put("GDK_SCALE", "1")
        put("GDK_DPI_SCALE", "1.0")
        // Qt 缩放
        put("QT_AUTO_SCREEN_SCALE_FACTOR", "0")
        put("QT_SCALE_FACTOR", "1.0")
    }

    /**
     * 获取预设分辨率列表
     */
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
