package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class NetDnsTest {
    @Test
    fun usesTheNetworkResolvers() {
        val text = NetDns.resolvConf(listOf("192.168.1.1", "10.0.0.1"))
        assertEquals(
            "nameserver 192.168.1.1\nnameserver 10.0.0.1\noptions timeout:2 attempts:2\n",
            text
        )
        assertFalse(text.contains("223.5.5.5"))
        assertFalse(text.contains("119.29.29.29"))
    }

    @Test
    fun fallsBackWhenTheNetworkReportsNoResolvers() {
        assertEquals(NetDns.FALLBACK, NetDns.choose(emptyList()))
        assertEquals(NetDns.FALLBACK, NetDns.choose(listOf(" ", "")))
    }
}
