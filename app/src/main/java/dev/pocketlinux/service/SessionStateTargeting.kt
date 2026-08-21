package dev.pocketlinux.service

data class SessionTarget(
    val distroId: String,
    val systemId: String?,
    val appCommand: String? = null
) {

    val isAppMode: Boolean get() = !appCommand.isNullOrBlank()
}

fun SessionState.targetOrNull(): SessionTarget? = when (this) {
    is SessionState.Starting -> target
    is SessionState.Running -> target
    is SessionState.Stopping -> target
    is SessionState.Error -> target
    SessionState.Stopped -> null
}

fun SessionState.matchesExactTarget(target: SessionTarget): Boolean {
    return targetOrNull() == target
}

fun SessionState.matchesExactTarget(targetDistroId: String, targetSystemId: String?): Boolean {
    return matchesExactTarget(SessionTarget(targetDistroId, targetSystemId))
}

fun SessionState.isStartingOrRunningForTarget(target: SessionTarget): Boolean =
    when (this) {
        is SessionState.Starting -> this.target == target
        is SessionState.Running -> this.target == target
        else -> false
    }

fun SessionState.isStartingOrRunningForTarget(targetDistroId: String, targetSystemId: String?): Boolean {
    return isStartingOrRunningForTarget(SessionTarget(targetDistroId, targetSystemId))
}

fun SessionState.filterByExactTarget(target: SessionTarget): SessionState =
    when {
        this == SessionState.Stopped -> SessionState.Stopped
        matchesExactTarget(target) -> this
        else -> SessionState.Stopped
    }

fun SessionState.filterByExactTarget(targetDistroId: String, targetSystemId: String?): SessionState {
    return filterByExactTarget(SessionTarget(targetDistroId, targetSystemId))
}
