package dev.pocketlinux.core

import java.io.File

object RootfsSetup {

    fun configure(rootfsDir: File, entry: CatalogEntry) {
        val etcDir = File(rootfsDir, "etc").apply { mkdirs() }
        File(etcDir, "resolv.conf").writeText(NetDns.resolvConf(NetDns.FALLBACK))
        File(etcDir, "hosts").writeText(
            """
            127.0.0.1   localhost
            ::1         localhost
            """.trimIndent()
        )

        DesktopLaunch.installScript(rootfsDir, entry.desktop)

        File(rootfsDir, "root").mkdirs()
    }
}
