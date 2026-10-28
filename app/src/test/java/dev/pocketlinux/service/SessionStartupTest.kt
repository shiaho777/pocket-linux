package dev.pocketlinux.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SessionStartupTest {
    @Test
    fun displaySuccessCommitsOnceAfterBothHaveStarted() = runBlocking {
        val events = mutableListOf<String>()
        startWhenDisplayReady(
            startDisplay = {
                events.add("display-enter")
                delay(30)
                events.add("display-ok")
                Result.success(Unit)
            },
            startSession = {
                events.add("session-enter")
                delay(80)
                events.add("session-exit")
            },
            commitSession = { events.add("commit") },
            abortSession = { events.add("abort") }
        )
        assertTrue(events.indexOf("session-enter") < events.indexOf("display-ok"))
        assertEquals(events.indexOf("commit"), events.indexOf("display-ok") + 1)
        assertEquals("session-exit", events.last())
        assertFalse(events.contains("abort"))
        assertEquals(1, events.count { it == "commit" })
    }

    @Test
    fun displayFailureAbortsAndDoesNotCommit() = runBlocking {
        val failure = IllegalStateException("X11 socket unavailable")
        var committed = false
        var aborted: Throwable? = null
        var sessionRanToEnd = false
        val sessionEntered = CompletableDeferred<Unit>()
        try {
            startWhenDisplayReady(
                startDisplay = {
                    sessionEntered.await()
                    Result.failure(failure)
                },
                startSession = {
                    sessionEntered.complete(Unit)
                    delay(Long.MAX_VALUE)
                    sessionRanToEnd = true
                },
                commitSession = { committed = true },
                abortSession = { aborted = it }
            )
            fail("Display failure must propagate")
        } catch (actual: IllegalStateException) {
            assertEquals(failure.message, actual.message)
        }
        assertFalse(committed)
        assertFalse(sessionRanToEnd)
        assertEquals(failure.message, aborted?.message)
    }

    @Test
    fun displayCancellationSkipsCommit() = runBlocking {
        val cancellation = kotlinx.coroutines.CancellationException("Stopped")
        var committed = false
        var aborted = false
        try {
            startWhenDisplayReady(
                startDisplay = { throw cancellation },
                startSession = { delay(Long.MAX_VALUE) },
                commitSession = { committed = true },
                abortSession = { aborted = true }
            )
            fail("Cancellation must propagate")
        } catch (actual: kotlinx.coroutines.CancellationException) {
            assertEquals(cancellation.message, actual.message)
        }
        assertFalse(committed)
        assertFalse(aborted)
    }
}
