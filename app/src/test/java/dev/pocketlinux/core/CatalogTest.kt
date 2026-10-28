package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogTest {

    @Test
    fun `catalog ids are unique`() {
        val ids = Catalog.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `every entry points at an arm64 zst archive under the release base`() {
        Catalog.ALL.forEach { entry ->
            assertTrue(entry.archive.endsWith("-arm64.tar.zst"))
            assertEquals(
                "${CatalogEntry.RELEASE_BASE}/${entry.archive}",
                entry.downloadUrl
            )
            assertTrue(entry.downloadUrl.startsWith("https://"))
            assertEquals("${entry.downloadUrl}.sha256", entry.sha256Url)
        }
    }

    @Test
    fun `downloads use the public image repository`() {
        assertEquals(
            "https://github.com/shiaho777/pocket-linux-images/releases/download/images-v1/debian-xfce-arm64.tar.zst",
            Catalog.byId("debian-xfce")!!.downloadUrl
        )
    }

    @Test
    fun `ubuntu-xfce is the only reference image`() {
        val references = Catalog.ALL.filter { it.support == ImageSupport.REFERENCE }
        assertEquals(listOf("ubuntu-xfce"), references.map { it.id })
        assertTrue(Catalog.ALL.any { it.support == ImageSupport.UNVERIFIED })
    }

    @Test
    fun `byId resolves entries`() {
        assertNotNull(Catalog.byId("ubuntu-xfce"))
        assertEquals(null, Catalog.byId("nope"))
    }

    @Test
    fun `sha256 text parser takes the first token and validates format`() {
        val valid = "a".repeat(64)
        assertEquals(
            valid,
            Downloader.parseSha256Text("${valid.uppercase()}  ubuntu-xfce-arm64.tar.zst\n")
        )
        assertEquals(null, Downloader.parseSha256Text("not-a-hash file.tar.zst"))
        assertEquals(null, Downloader.parseSha256Text("abc123 file.tar.zst"))
    }
}
