package dev.pocketlinux.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun `unreadable registry is left untouched`() {
        val dir = tmp.newFolder()
        val file = File(dir, "registry.json")
        file.writeText("{not json")
        val registry = Registry(dir)
        registry.add(newSystem("a"))
        assertEquals("{not json", file.readText())
        assertEquals(0, Registry(dir).systems.value.size)
    }

    @Test
    fun `corrupt primary falls back to backup`() {
        val dir = tmp.newFolder()
        val r1 = Registry(dir)
        r1.add(newSystem("a"))
        // Second mutation leaves registry.json.bak holding the prior [a] state.
        r1.add(newSystem("b"))

        File(dir, "registry.json").writeText("{not json")

        // Backup holds the previous good state ([a]) — one entry survives.
        val reloaded = Registry(dir)
        assertEquals(1, reloaded.systems.value.size)
        assertEquals("a", reloaded.get("a")?.id)
    }

    @Test
    fun `unknown keys in json are ignored`() {
        val dir = tmp.newFolder()
        File(dir, "registry.json").writeText(
            """[{"id":"x","catalogId":"ubuntu-xfce","name":"Old","desktop":"xfce",
                |"sizeBytes":1,"installedAt":1,"lastUsedAt":1,
                |"futureField":{"nested":true}}]""".trimMargin()
        )
        val reloaded = Registry(dir)
        assertEquals(1, reloaded.systems.value.size)
        assertEquals("Old", reloaded.get("x")?.name)
    }

    @Test
    fun `reconcile keeps VM instances without a rootfs dir`() {
        val dir = tmp.newFolder()
        File(dir, "registry.json").writeText(
            """[{"id":"vm1","catalogId":"macos-import","name":"macOS","desktop":"darwin",
                |"sizeBytes":1,"installedAt":1,"lastUsedAt":1,"backend":"vm"},
                |{"id":"vmDead","catalogId":"macos-import","name":"Gone","desktop":"darwin",
                |"sizeBytes":1,"installedAt":1,"lastUsedAt":1,"backend":"vm"}]""".trimMargin()
        )
        // VM layout: kernelcache + root.img, no rootfs directory.
        File(dir, "systems/vm1").mkdirs()
        File(dir, "systems/vm1/kernelcache").writeText("krnl")

        val reloaded = Registry(dir)
        assertEquals(1, reloaded.systems.value.size)
        assertEquals("vm1", reloaded.get("vm1")?.id)
        assertNull(reloaded.get("vmDead"))
    }

    @Test
    fun `reconcile drops entries whose rootfs is missing`() {
        val dir = tmp.newFolder()
        File(dir, "registry.json").writeText(
            """[{"id":"live","catalogId":"c","name":"Live","desktop":"xfce",
                |"sizeBytes":1,"installedAt":1,"lastUsedAt":1},
                |{"id":"dead","catalogId":"c","name":"Dead","desktop":"xfce",
                |"sizeBytes":1,"installedAt":1,"lastUsedAt":1}]""".trimMargin()
        )
        File(dir, "systems/live/rootfs").mkdirs()

        val reloaded = Registry(dir)
        assertEquals(1, reloaded.systems.value.size)
        assertNull(reloaded.get("dead"))
    }
}
