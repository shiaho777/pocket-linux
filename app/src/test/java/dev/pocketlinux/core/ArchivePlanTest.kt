package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchivePlanTest {
    @Test
    fun stripsOneTopLevelDirectory() {
        val top = ArchivePlan.topLevelPrefix("./ubuntu-xfce/bin/sh")
        assertEquals("ubuntu-xfce/", top)
        assertEquals("bin/sh", ArchivePlan.relativePath("./ubuntu-xfce/bin/sh", top))
        assertEquals("bin/dash", ArchivePlan.relativePath("ubuntu-xfce/bin/dash", top))
        assertNull(ArchivePlan.relativePath("ubuntu-xfce/", top))
    }

    @Test
    fun keepsEntriesThatHaveNoTopLevelDirectory() {
        assertNull(ArchivePlan.topLevelPrefix("bin/sh"))
        assertEquals("bin/sh", ArchivePlan.relativePath("bin/sh", null))
    }

    @Test
    fun permissionBitsIgnoreTheFileTypeAndAnEmptyMode() {
        assertEquals(0x1ED, ArchivePlan.permissionBits(0x41ED))
        assertEquals(0x1A4, ArchivePlan.permissionBits(0x81A4))
        assertNull(ArchivePlan.permissionBits(0))
    }

    @Test
    fun rejectsPathsOutsideTheDestination() {
        assertEquals(true, ArchivePlan.contained("/data/rootfs", "/data/rootfs/bin/sh", "/"))
        assertEquals(false, ArchivePlan.contained("/data/rootfs", "/data/rootfs-evil/bin/sh", "/"))
        assertEquals(false, ArchivePlan.contained("/data/rootfs", "/etc/passwd", "/"))
    }
}
