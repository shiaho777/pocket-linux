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
}
