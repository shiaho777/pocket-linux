package dev.pocketlinux.core

import android.content.Context
import android.net.ConnectivityManager

/**
 * Guest resolver configuration. The phone's active network is the source.
 * Public resolvers are only used when the platform reports none.
 */
internal object NetDns {

    val FALLBACK: List<String> = listOf("1.1.1.1", "8.8.8.8")

    fun choose(addresses: List<String>): List<String> {
        val found = addresses.map { it.trim() }.filter { it.isNotEmpty() }
        return found.ifEmpty { FALLBACK }
    }

    fun resolvConf(servers: List<String>): String {
        return choose(servers).joinToString("\n") { "nameserver $it" } +
            "\noptions timeout:2 attempts:2\n"
    }

    fun serversFrom(context: Context): List<String> {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return FALLBACK
        val network = manager.activeNetwork ?: return FALLBACK
        val found = manager.getLinkProperties(network)
            ?.dnsServers
            .orEmpty()
            .mapNotNull { address -> address.hostAddress?.substringBefore('%') }
        return choose(found)
    }
}
