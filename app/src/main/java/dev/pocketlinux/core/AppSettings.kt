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
    const val KEY_DOWNLOAD_MIRRORS = "download_mirrors"
    private const val PREFS = "pocketlinux_settings"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** "" = direct connection. Otherwise "host:port" for an HTTP proxy. */
    fun downloadProxy(context: Context): String =
        prefs(context).getString(KEY_DOWNLOAD_PROXY, "") ?: ""

    fun setDownloadProxy(context: Context, value: String) {
        prefs(context).edit().putString(KEY_DOWNLOAD_PROXY, value.trim()).apply()
    }

    /** Newline-separated base URLs tried after the canonical GitHub release
     *  when it is slow or blocked. Each must host the same asset filenames. */
    fun downloadMirrors(context: Context): List<String> =
        (prefs(context).getString(KEY_DOWNLOAD_MIRRORS, "") ?: "")
            .lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun setDownloadMirrors(context: Context, value: String) {
        prefs(context).edit().putString(KEY_DOWNLOAD_MIRRORS, value.trim()).apply()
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
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // Retry alternate routes (e.g. IPv4 when IPv6 stalls) on connect
            // failure — the download loop handles mid-transfer resume itself.
            .retryOnConnectionFailure(true)
            // Force HTTP/1.1: some networks (emulators, transparent proxies,
            // flaky mobile links) stall on HTTP/2 stream headers while plain
            // HTTP/1.1 transfers fine. Throughput for a single large asset is
            // identical; reliability matters more than multiplexing here.
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .apply { parseProxy(downloadProxy(context))?.let { proxy(it) } }
            .build()
}
