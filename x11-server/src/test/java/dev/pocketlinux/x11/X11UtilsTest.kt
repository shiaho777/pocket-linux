package dev.pocketlinux.x11

import org.junit.Assert.assertTrue
import org.junit.Test

class X11UtilsTest {
    @Test
    fun `recommended desktop env list not empty`() {
        val list = X11Utils.getRecommendedDesktopEnvironments()
        assertTrue(list.isNotEmpty())
    }
}
