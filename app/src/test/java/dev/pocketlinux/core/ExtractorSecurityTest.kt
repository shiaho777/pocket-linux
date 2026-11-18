package dev.pocketlinux.core

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Regression tests for tar extraction safety: symlink escape (tar slip),
 * lexical path traversal, and hardlink handling. Uses the plain TAR format
 * so no native compressor is needed on the JVM.
 */
class ExtractorSecurityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun tarOf(build: TarArchiveOutputStream.() -> Unit): ByteArray {
        val bos = ByteArrayOutputStream()
        TarArchiveOutputStream(bos).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.build()
        }
        return bos.toByteArray()
    }

    private fun TarArchiveOutputStream.putDir(name: String) {
        val e = TarArchiveEntry(if (name.endsWith("/")) name else "$name/")
        putArchiveEntry(e)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.putFile(name: String, content: String) {
        val bytes = content.toByteArray()
        val e = TarArchiveEntry(name)
        e.size = bytes.size.toLong()
        putArchiveEntry(e)
        write(bytes)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.putSymlink(name: String, target: String) {
        val e = TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK)
        e.linkName = target
        putArchiveEntry(e)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.putHardlink(name: String, target: String) {
        val e = TarArchiveEntry(name, TarArchiveEntry.LF_LINK)
        e.linkName = target
        putArchiveEntry(e)
        closeArchiveEntry()
    }

    private fun extract(bytes: ByteArray, dest: File) = runBlocking {
        Extractor.extract(
            ByteArrayInputStream(bytes), Extractor.Format.TAR, dest, bytes.size.toLong()
        )
    }

    @Test
    fun `symlink escaping destDir is rejected`() {
        val dest = tmp.newFolder("rootfs")
        val outside = File(dest.parentFile, "outside.txt")
        val bytes = tarOf {
            putDir("rootfs")
            // link that points outside the extraction root
            putSymlink("rootfs/evil", "../outside.txt")
            // writing through it must not land outside
            putFile("rootfs/evil", "pwned")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        assertFalse("write escaped destDir", outside.exists())
        // The escaping symlink is rejected; the later same-name entry may
        // only land as a plain file INSIDE destDir — never as a link out.
        val evil = File(dest, "evil")
        if (evil.exists()) {
            assertTrue(
                "evil resolves outside destDir",
                evil.canonicalPath.startsWith(dest.canonicalPath + File.separator)
            )
        }
    }

    @Test
    fun `absolute symlink target stays inside destDir`() {
        val dest = tmp.newFolder("rootfs")
        val bytes = tarOf {
            putDir("rootfs")
            putFile("rootfs/bin/tool", "real")
            // absolute targets are archive-root-relative, never host-root
            putSymlink("rootfs/bin/alias", "/bin/tool")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        val alias = File(dest, "bin/alias")
        val record = File(dest, "bin/alias.symlink")
        // On a real device the symlink resolves to the in-rootfs target;
        // on JVMs without Os.symlink the fallback record must point inside.
        assertTrue(alias.exists() || record.exists())
        if (alias.exists()) assertEquals("real", alias.readText())
        else assertEquals("tool", record.readText())
    }

    @Test
    fun `dot-dot entry path is skipped`() {
        val dest = tmp.newFolder("rootfs")
        val outside = File(dest.parentFile, "escape.txt")
        val bytes = tarOf {
            putDir("rootfs")
            putFile("rootfs/../escape.txt", "pwned")
            putFile("rootfs/ok.txt", "fine")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        assertFalse(outside.exists())
        assertEquals("fine", File(dest, "ok.txt").readText())
    }

    @Test
    fun `hardlink entry does not become an empty file`() {
        val dest = tmp.newFolder("rootfs")
        val bytes = tarOf {
            putDir("rootfs")
            putFile("rootfs/bin/busybox", "multicall-binary")
            putHardlink("rootfs/bin/ls", "rootfs/bin/busybox")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        val ls = File(dest, "bin/ls")
        assertTrue(ls.exists())
        // Hardlink (or copy fallback) must carry the target's content.
        assertEquals("multicall-binary", ls.readText())
    }

    @Test
    fun `write through planted symlink is blocked`() {
        val dest = tmp.newFolder("rootfs")
        val victim = File(dest, "victim")
        victim.writeText("original")
        val bytes = tarOf {
            putDir("rootfs")
            // in-bounds symlink pointing at an existing in-bounds file is
            // legal, but a link escaping the root must never be created
            putSymlink("rootfs/evil", "../../victim")
            putFile("rootfs/evil", "overwritten")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        assertEquals("original", victim.readText())
    }

    @Test
    fun `absolute symlink resolves inside rootfs`() {
        val dest = tmp.newFolder("rootfs")
        val bytes = tarOf {
            putDir("rootfs")
            putDir("rootfs/bin")
            putFile("rootfs/bin/busybox", "multicall")
            // Absolute target must be rewritten relative so bin/sh resolves
            // to the extracted busybox, not the host /bin.
            putSymlink("rootfs/bin/sh", "/bin/busybox")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        val sh = File(dest, "bin/sh")
        val record = File(dest, "bin/sh.symlink")
        assertTrue("bin/sh (or fallback record) must exist", sh.exists() || record.exists())
        if (sh.exists()) assertEquals("multicall", sh.readText())
        else assertEquals("busybox", record.readText())
    }

    @Test
    fun `chained symlink cannot escape via directory entry`() {
        val dest = tmp.newFolder("rootfs")
        val outside = File(dest.parentFile, "pwn")
        val bytes = tarOf {
            putDir("rootfs")
            // s → "." is legal; esc → "s/../pwn" normalizes lexically to
            // rootfs/pwn (in bounds) but resolves to dest's PARENT at runtime.
            putSymlink("rootfs/s", ".")
            putSymlink("rootfs/esc", "s/../pwn")
            // The directory branch used to skip the canonical-parent check
            // and mkdirs() through the chain outside destDir.
            putDir("rootfs/esc/pwn")
            putFile("rootfs/esc/pwn/marker", "pwned")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        assertFalse("directory escaped destDir via symlink chain", outside.exists())
    }

    @Test
    fun `dangling symlink does not spawn a symlink record file`() {
        val dest = tmp.newFolder("rootfs")
        val bytes = tarOf {
            putDir("rootfs")
            putDir("rootfs/bin")
            // Link arrives BEFORE its target (normal tar order) — the link
            // is dangling at creation time but must not be treated as failed.
            putSymlink("rootfs/bin/sh", "busybox")
            putFile("rootfs/bin/busybox", "multicall")
        }
        val result = extract(bytes, dest)
        assertTrue(result.isSuccess)
        val sh = File(dest, "bin/sh")
        val record = File(dest, "bin/sh.symlink")
        if (sh.exists()) {
            // Real symlink created — no bogus text record beside it.
            assertFalse("dangling link misdetected as failure", record.exists())
            assertEquals("multicall", sh.readText())
        } else {
            // JVM without Os.symlink: fallback record is expected.
            assertTrue(record.exists())
        }
    }

    @Test
    fun `gzip tar extracts correctly`() {
        val dest = tmp.newFolder("rootfs")
        val tarBytes = tarOf {
            putDir("rootfs")
            putFile("rootfs/bin/hello", "gz-content")
        }
        val gz = ByteArrayOutputStream().also { bos ->
            java.util.zip.GZIPOutputStream(bos).use { it.write(tarBytes) }
        }.toByteArray()
        val result = runBlocking {
            Extractor.extract(
                ByteArrayInputStream(gz), Extractor.Format.GZIP, dest, gz.size.toLong()
            )
        }
        assertTrue("gzip extract: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("gz-content", File(dest, "bin/hello").readText())
    }
}