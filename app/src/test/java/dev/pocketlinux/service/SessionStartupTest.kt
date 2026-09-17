package dev.pocketlinux.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class SessionStartupTest {
    @Test
    fun displaySuccessStartsSessionExactlyOnce() = runBlocking {
        val calls = mutableListOf<String>()
        startAfterDisplayReady(
            startDisplay = { calls.add("display"); Result.success(Unit) },
            startSession = { calls.add("session") }
        )
        assertEquals(listOf("display", "session"), calls)
    }

    @Test
    fun displayFailurePreventsSessionAndPreservesCause() = runBlocking {
        val failure = IllegalStateException("X11 socket unavailable")
        var starts = 0
        try {
            startAfterDisplayReady(
                startDisplay = { Result.failure(failure) },
                startSession = { starts++ }
            )
            fail("Display failure must propagate")
        } catch (actual: IllegalStateException) {
            assertSame(failure, actual)
        }
        assertEquals(0, starts)
    }

    @Test
    fun cancellationPreventsSession() = runBlocking {
        val cancellation = CancellationException("Stopped")
        var starts = 0
        try {
            startAfterDisplayReady(
                startDisplay = { throw cancellation },
                startSession = { starts++ }
            )
            fail("Cancellation must propagate")
        } catch (actual: CancellationException) {
            assertSame(cancellation, actual)
        }
        assertEquals(0, starts)
    }
}
