package dev.pocketlinux.service

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Display bring-up and the guest process start together. The guest may be
 * spawned while the X socket is still appearing — it waits for that socket —
 * but the session is committed only after [startDisplay] succeeds.
 *
 * A display failure cancels the guest job and runs [abortSession] so the
 * caller can kill a process that already spawned. [commitSession] is the
 * handoff that publishes the session as running.
 */
internal suspend fun startWhenDisplayReady(
    startDisplay: suspend () -> Result<Unit>,
    startSession: suspend () -> Unit,
    commitSession: suspend () -> Unit,
    abortSession: suspend (Throwable) -> Unit
) {
    coroutineScope {
        val display = async { startDisplay() }
        val session = async { startSession() }
        val failure = display.await().exceptionOrNull()
        if (failure != null) {
            session.cancel()
            abortSession(failure)
            throw failure
        }
        commitSession()
        session.await()
    }
}
