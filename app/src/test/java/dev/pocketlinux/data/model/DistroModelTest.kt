package dev.pocketlinux.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DistroModelTest {

    @Test
    fun `cli uses portable shell`() {
        assertEquals("/bin/sh", DesktopEnvironment.CLI.startCommand)
    }

    @Test
    fun `cli package installation command is no-op for every package manager`() {
        PackageManager.values().forEach { packageManager ->
            assertEquals("true", packageManager.getInstallCommand(""))
            assertEquals("true", packageManager.getInstallCommand("   "))
        }
    }

    @Test
    fun `cli package list is empty for every package manager`() {
        PackageManager.values().forEach { packageManager ->
            assertTrue(DesktopEnvironment.CLI.getPackages(packageManager).isBlank())
        }
    }
}
