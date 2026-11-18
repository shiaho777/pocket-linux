package dev.pocketlinux.x11

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.Executor

/**
 * Console-style adaptive quality. The guest renders through llvmpipe —
 * pure CPU — so for long sessions the real ceiling is the device's thermal
 * envelope, not peak compute. When the platform reports sustained thermal
 * pressure we step the guest render resolution down (pixel cost drops
 * quadratically) and cap the X server's frame production; we only step
 * back up after the device has stayed cool for a while, so the level
 * never flaps.
 */
class ThermalGovernor(context: Context) : PowerManager.OnThermalStatusChangedListener {

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    private var baseScale = 1f
    private var level = 0
    private var pendingTarget = -1

    private val applyRunnable = Runnable { applyLevel() }

    fun start(baseScale: Float) {
        this.baseScale = baseScale
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val executor = Executor { r -> handler.post(r) }
        runCatching {
            pm.addThermalStatusListener(executor, this)
            onThermalStatusChanged(pm.currentThermalStatus)
        }
    }

    fun stop() {
        handler.removeCallbacks(applyRunnable)
        pendingTarget = -1
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { pm.removeThermalStatusListener(this) }
        }
        level = 0
    }

    override fun onThermalStatusChanged(status: Int) {
        val target = when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 2
            status >= PowerManager.THERMAL_STATUS_MODERATE -> 1
            else -> 0
        }
        if (target == level) {
            // Back to the current level — cancel any pending transition.
            pendingTarget = -1
            handler.removeCallbacks(applyRunnable)
            return
        }
        if (target == pendingTarget) return
        pendingTarget = target
        handler.removeCallbacks(applyRunnable)
        // Downgrade quickly so the device sheds load while it can still
        // matter; upgrade only after a sustained cool period.
        val delay = if (target > level) DOWN_DELAY_MS else UP_DELAY_MS
        handler.postDelayed(applyRunnable, delay)
    }

    private fun applyLevel() {
        val target = pendingTarget
        pendingTarget = -1
        if (target < 0 || target == level) return
        level = target
        // Keep the framebuffer at the session's scale. Shrinking it and
        // upscaling is a blur; heat is handled by the frame cap below.
        X11NativeRenderer.renderScale = baseScale
        // While backgrounded the frame rate is already pinned to ~2fps —
        // stricter than anything the governor would ask for.
        if (!X11NativeRenderer.backgrounded) {
            if (X11NativeRenderer.nativeActive) {
                X11NativeRenderer.setNativeFrameRate(fpsCapFor(level))
            } else {
                X11NativeRenderer.lorieView?.setFrameRateOverride(fpsCapFor(level))
            }
        }
        Log.i(TAG, "thermal level=$level renderScale=$baseScale fpsCap=${fpsCapFor(level)}")
    }

    private fun fpsCapFor(lvl: Int): Int {
        if (lvl <= 0) return 0
        // Degrade proportionally to the panel's peak: a flat 45fps cap is a
        // gentle step-down on a 60Hz panel but a slideshow on 120Hz.
        return (peakRefreshHz() * FPS_CAP_FRACTIONS[lvl]).toInt().coerceAtLeast(24)
    }

    private fun peakRefreshHz(): Float = runCatching {
        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE)
            as? android.hardware.display.DisplayManager
        val d = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return@runCatching 60f
        var peak = d.refreshRate
        d.supportedModes?.forEach { if (it.refreshRate > peak) peak = it.refreshRate }
        peak
    }.getOrDefault(60f)

    private companion object {
        const val TAG = "ThermalGovernor"
        const val DOWN_DELAY_MS = 8_000L
        const val UP_DELAY_MS = 60_000L
        // Fraction of the panel's peak rate per level; level 0 = no cap.
        // On a 60Hz panel this resolves to the old 45/30 absolute caps.
        val FPS_CAP_FRACTIONS = floatArrayOf(0f, 0.75f, 0.5f)
    }
}
