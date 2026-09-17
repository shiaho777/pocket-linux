package dev.pocketlinux.service

internal suspend fun startAfterDisplayReady(
    startDisplay: suspend () -> Result<Unit>,
    startSession: suspend () -> Unit
) {
    startDisplay().getOrThrow()
    startSession()
}
