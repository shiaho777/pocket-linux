package dev.pocketlinux.core

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

private const val TAG = "ProcessSupervisor"

data class ProcessHealth(
    val name: String,
    val state: ProcessState,
    val consecutiveFailures: Int = 0,
    val lastError: String? = null
)

enum class ProcessState {
    STOPPED,
    STARTING,
    RUNNING,
    RESTARTING,
    FAILED
}

class ProcessSupervisor {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private data class Registration(
        val name: String,
        val startFn: suspend () -> Result<Unit>,
        val stopFn: () -> Unit,
        val isRunningFn: () -> Boolean,
        val healthFlow: MutableStateFlow<ProcessHealth>,
        var monitorJob: Job? = null
    )

    private val registrations = mutableMapOf<String, Registration>()

    private val _processStates = MutableStateFlow<Map<String, ProcessHealth>>(emptyMap())
    val processStates: StateFlow<Map<String, ProcessHealth>> = _processStates.asStateFlow()

    fun register(
        name: String,
        startFn: suspend () -> Result<Unit>,
        stopFn: () -> Unit,
        isRunningFn: () -> Boolean
    ) {
        val health = MutableStateFlow(ProcessHealth(name, ProcessState.STOPPED))
        registrations[name] = Registration(
            name = name,
            startFn = startFn,
            stopFn = stopFn,
            isRunningFn = isRunningFn,
            healthFlow = health
        )
        publishStates()
    }

    fun startProcess(name: String) {
        val reg = registrations[name] ?: return
        reg.monitorJob?.cancel()
        reg.monitorJob = scope.launch {
            startAndMonitor(reg)
        }
    }

    fun startAll() {
        registrations.keys.forEach { startProcess(it) }
    }

    fun stopProcess(name: String) {
        val reg = registrations[name] ?: return
        reg.monitorJob?.cancel()
        reg.monitorJob = null
        reg.stopFn()
        reg.healthFlow.value = ProcessHealth(name, ProcessState.STOPPED)
        publishStates()
    }

    fun stopAll() {
        registrations.keys.toList().forEach { stopProcess(it) }
    }

    fun destroy() {
        stopAll()
        scope.cancel()
    }

    private suspend fun startAndMonitor(reg: Registration) {
        var consecutiveFailures = 0
        var backoffMs = INITIAL_BACKOFF_MS

        while (true) {

            reg.healthFlow.value = ProcessHealth(
                reg.name,
                if (consecutiveFailures > 0) ProcessState.RESTARTING else ProcessState.STARTING,
                consecutiveFailures
            )
            publishStates()

            val result = try {
                reg.startFn()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }

            if (result.isFailure) {
                consecutiveFailures++
                val errMsg = result.exceptionOrNull()?.message ?: "Start failed"
                Log.e(TAG, "${reg.name} start failed ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES): $errMsg")
                reg.healthFlow.value = ProcessHealth(
                    reg.name, ProcessState.FAILED, consecutiveFailures, errMsg
                )
                publishStates()

                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    Log.e(TAG, "${reg.name} exceeded max failures, giving up")
                    return
                }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                continue
            }

            consecutiveFailures = 0
            backoffMs = INITIAL_BACKOFF_MS
            reg.healthFlow.value = ProcessHealth(reg.name, ProcessState.RUNNING)
            publishStates()
            Log.i(TAG, "${reg.name} started successfully")

            while (currentCoroutineContext().isActive && reg.isRunningFn()) {
                delay(POLL_INTERVAL_MS)
            }
            if (!currentCoroutineContext().isActive) return

            consecutiveFailures++
            Log.w(TAG, "${reg.name} exited unexpectedly ($consecutiveFailures/$MAX_CONSECUTIVE_FAILURES)")
            reg.healthFlow.value = ProcessHealth(
                reg.name, ProcessState.RESTARTING, consecutiveFailures, "Unexpected exit"
            )
            publishStates()

            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                reg.healthFlow.value = ProcessHealth(
                    reg.name, ProcessState.FAILED, consecutiveFailures, "Too many crashes"
                )
                publishStates()
                Log.e(TAG, "${reg.name} exceeded max failures, giving up")
                return
            }

            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private fun publishStates() {
        _processStates.value = registrations.mapValues { (_, reg) ->
            reg.healthFlow.value
        }
    }

    fun getHealthSnapshot(): Map<String, ProcessHealth> {
        return registrations.mapValues { (_, reg) -> reg.healthFlow.value }
    }

    fun resetFailureCount(name: String) {
        val reg = registrations[name] ?: return
        val current = reg.healthFlow.value
        if (current.consecutiveFailures > 0) {
            reg.healthFlow.value = current.copy(consecutiveFailures = 0, lastError = null)
            publishStates()
            Log.i(TAG, "$name failure count reset")
        }
    }

    companion object {

        private const val POLL_INTERVAL_MS = 1500L
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val MAX_CONSECUTIVE_FAILURES = 5
    }
}
