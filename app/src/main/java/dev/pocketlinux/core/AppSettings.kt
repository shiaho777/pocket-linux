package dev.pocketlinux.core

import android.content.Context
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * App-wide preferences (the global Settings screen), as opposed to the
 * per-instance InstanceConfig. Wraps the shared prefs file so callers never
 * touch keys directly.
 */
object AppSettings {

    const val KEY_DISPLAY_DPI = "display_dpi"
    const val KEY_DOWNLOAD_PROXY = "download_proxy"
    private const val PREFS = "pocketlinux_settings"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** "" = direct connection. Otherwise "host:port" for an HTTP proxy. */
    fun downloadProxy(context: Context): String =
        prefs(context).getString(KEY_DOWNLOAD_PROXY, "") ?: ""

    fun setDownloadProxy(context: Context, value: String) {
        prefs(context).edit().putString(KEY_DOWNLOAD_PROXY, value.trim()).apply()
    }

    /** Global fallback DPI; 0 = auto. Per-instance config wins when set. */
    fun displayDpi(context: Context): Int =
        prefs(context).getInt(KEY_DISPLAY_DPI, 0)

    fun setDisplayDpi(context: Context, dpi: Int) {
        prefs(context).edit().putInt(KEY_DISPLAY_DPI, dpi).apply()
    }

    /** HTTP(S) proxy spec in "host:port" form → a Proxy, or null. */
    fun parseProxy(spec: String): Proxy? {
        val s = spec.trim()
        if (s.isEmpty()) return null
        val host = s.substringBefore(':').substringBefore("//").substringAfter("//").trim()
        val port = s.substringAfter(':', "").substringBefore('/').toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65535) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    fun okHttpClient(context: Context): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .apply { parseProxy(downloadProxy(context))?.let { proxy(it) } }
            .build()
}
