package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream

class ExtractorSniffTest {

    private fun sniff(bytes: ByteArray): Extractor.Format =
        Extractor.sniffFormat(BufferedInputStream(ByteArrayInputStream(bytes)))

    @Test
    fun `zstd magic detected`() {
        val bytes = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 0x20, 0x00)
        assertEquals(Extractor.Format.ZSTD, sniff(bytes))
    }

    @Test
    fun `xz magic detected`() {
        val bytes = byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00)
        assertEquals(Extractor.Format.XZ, sniff(bytes))
    }

    @Test
    fun `gzip magic detected`() {
        val bytes = byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00, 0x00, 0x00)
        assertEquals(Extractor.Format.GZIP, sniff(bytes))
    }

    @Test
    fun `plain tar falls through`() {
        val bytes = ByteArray(512) { 0 }
        assertEquals(Extractor.Format.TAR, sniff(bytes))
    }

    @Test
    fun `stream position preserved after sniff`() {
        val bytes = byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte(), 1, 2, 3)
        val input = BufferedInputStream(ByteArrayInputStream(bytes))
        Extractor.sniffFormat(input)
        assertEquals(0x28, input.read())
    }

    @Test
    fun `sanitizeName strips unsafe chars`() {
        assertEquals("Ubuntu_XFCE", InstanceArchive.sanitizeName("Ubuntu/XFCE"))
        assertEquals("a_b", InstanceArchive.sanitizeName("a:b"))
        assertEquals("system", InstanceArchive.sanitizeName("///"))
        assertEquals("system", InstanceArchive.sanitizeName(""))
    }

    @Test
    fun `uniqueSnapshotName dedups`() {
        val existing = setOf("snap.tar.zst", "snap-2.tar.zst")
        assertEquals("snap-3", InstanceArchive.uniqueSnapshotName(existing, "snap"))
        assertEquals("fresh", InstanceArchive.uniqueSnapshotName(existing, "fresh"))
        assertEquals("weird_name", InstanceArchive.uniqueSnapshotName(existing, "weird/name"))
    }
}
