package dev.pocketlinux

import android.net.Uri
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pocketlinux.core.Config
import dev.pocketlinux.core.InstanceArchive
import dev.pocketlinux.core.InstanceConfig
import dev.pocketlinux.core.Registry
import dev.pocketlinux.core.Vm
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On-device core-chain smoke test (debug only): import a real rootfs archive,
 * register it, then boot a proot session and confirm a guest command runs.
 * Bypasses the flaky emulator UI by exercising the app logic in-process.
 *
 * Requires /sdcard/Download/alpine-aarch64.tar.gz to be pushed beforehand.
 */
@RunWith(AndroidJUnit4::class)
class CoreChainSmokeTest {

    private val tag = "CoreChain"

    @Test
    fun importOnly() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val src = File(ctx.getExternalFilesDir(null), "alpine.tar.gz")
        assertTrue("push alpine.tar.gz first", src.exists())
        val imported = InstanceArchive.importInstance(ctx, Uri.fromFile(src), "alpine-import-only")
        Log.i(tag, "importOnly result=$imported")
        assertTrue("gzip import must succeed: ${imported.exceptionOrNull()}", imported.isSuccess)
        val rootfs = Config.getSystemRootfs(ctx, imported.getOrThrow().id)
        assertTrue(File(rootfs, "bin/sh").exists())
    }

    @Test
    fun importAndBootProot() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        // App-private external dir: readable without shared-storage permission.
        val src = File(ctx.getExternalFilesDir(null), "alpine.tar.gz")
        assertTrue("push alpine.tar.gz to app external files dir first", src.exists())

        // 1. Import (extract + register) through the real pipeline.
        val imported = InstanceArchive.importInstance(ctx, Uri.fromFile(src), "alpine-smoke")
        Log.i(tag, "import result=$imported")
        assertTrue("import must succeed: ${imported.exceptionOrNull()}", imported.isSuccess)
        val system = imported.getOrThrow()
        val rootfs = Config.getSystemRootfs(ctx, system.id)
        assertTrue("rootfs extracted", File(rootfs, "bin/sh").exists())
        assertTrue("registered", Registry.get(ctx).get(system.id) != null)
        Log.i(tag, "imported id=${system.id} desktop=${system.desktop} size=${system.sizeBytes}")

        // 2. Boot a proot session running a trivial guest command.
        val vm = Vm(ctx)
        val cfg = InstanceConfig()
        val code = withTimeoutOrNull(30_000) {
            vm.start(
                system, cfg,
                displayConfig = null,
                extraBinds = emptyList(),
                gpuActive = false,
                commandOverride = listOf("/bin/sh", "-c", "echo POCKET_OK; exit 0")
            )
        }
        Log.i(tag, "proot exit code=$code")
        vm.kill()
        assertTrue("guest command must run and exit 0 (got $code)", code == 0)
    }
}