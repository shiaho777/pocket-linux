package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RegistryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newSystem(id: String) = InstalledSystem(
        id = id,
        catalogId = "ubuntu-xfce",
        name = "Ubuntu · XFCE",
        desktop = "xfce",
        sizeBytes = 1024L * 1024 * 1024,
        installedAt = 1_000L,
        lastUsedAt = 2_000L
    )

    @Test
    fun `add and get round trip`() {
        val registry = Registry(tmp.newFolder())
        registry.add(newSystem("a"))
        assertEquals("a", registry.get("a")?.id)
        assertEquals(1, registry.systems.value.size)
    }

    @Test
    fun `state persists across instances`() {
        val dir = tmp.newFolder()
        Registry(dir).add(newSystem("a"))
        Registry(dir).add(newSystem("b"))

        val reloaded = Registry(dir)
        assertEquals(2, reloaded.systems.value.size)
        assertEquals("Ubuntu · XFCE", reloaded.get("a")?.name)
    }

    @Test
    fun `update and remove`() {
        val registry = Registry(tmp.newFolder())
        registry.add(newSystem("a"))
        registry.update(newSystem("a").copy(name = "Renamed"))
        assertEquals("Renamed", registry.get("a")?.name)

        registry.remove("a")
        assertNull(registry.get("a"))
        assertEquals(0, registry.systems.value.size)
    }

    @Test
    fun corruptFileIsKeptAndNotTreatedAsAnEmptyInstall() {
        val dir = tmp.newFolder()
        val file = File(dir, "registry.json")
        file.writeText("{ this is not json")
        val registry = Registry(dir)
        assertTrue(registry.isLoadFailed)
        assertEquals(0, registry.systems.value.size)

        registry.add(newSystem("a"))
        assertEquals("{ this is not json", file.readText())
        assertFalse(File(dir, "registry.json.tmp").exists())
    }
}
