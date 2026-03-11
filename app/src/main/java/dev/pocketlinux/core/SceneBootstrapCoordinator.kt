package dev.pocketlinux.core

import android.content.Context
import dev.pocketlinux.R
import dev.pocketlinux.data.model.PackageManager
import dev.pocketlinux.data.model.SceneSchedulerAdaptiveConfig
import dev.pocketlinux.data.model.SceneSchedulerPreset
import dev.pocketlinux.data.model.SceneSchedulerTemplate
import dev.pocketlinux.data.model.SceneRuntimeStatus
import dev.pocketlinux.data.model.SystemSceneRuntimeState
import dev.pocketlinux.data.repository.DistroRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

enum class SceneTaskPriority(val level: Int) {
    BACKGROUND(0),
    NORMAL(50),
    INTERACTIVE(100)
}

data class SceneBootstrapTask(
    val distroId: String,
    val systemId: String,
    val scenePackId: String,
    val packageManager: PackageManager,
    val priority: SceneTaskPriority = SceneTaskPriority.NORMAL,
    val attempt: Int = 1,
    val maxAttempts: Int = 3
)

data class SceneTaskResultRecord(
    val systemId: String,
    val scenePackId: String?,
    val status: SceneRuntimeStatus,
    val message: String?,
    val attempt: Int,
    val maxAttempts: Int,
    val durationMs: Long? = null,
    val timestamp: Long
)

data class SceneCoordinatorState(
    val runningTask: SceneBootstrapTask? = null,
    val queuedTasks: List<SceneBootstrapTask> = emptyList(),
    val recentResults: List<SceneTaskResultRecord> = emptyList()
)

data class SceneSchedulerPolicy(
    val template: SceneSchedulerTemplate = SceneSchedulerTemplate.BALANCED,
    val maxAttempts: Int = 3,
    val retryDelaysMs: List<Long> = listOf(2_000L, 5_000L, 10_000L),
    val allowPreemption: Boolean = true
)

data class SceneAdaptiveSnapshot(
    val activeLoad: Int = 0,
    val terminalSampleSize: Int = 0,
    val failureRatePercent: Int = 0,
    val cooldownRemainingSeconds: Int = 0,
    val recommendedTemplate: SceneSchedulerTemplate = SceneSchedulerTemplate.BALANCED
)

class SceneBootstrapCoordinator private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val repository = DistroRepository(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueMutex = Mutex()
    private val pendingTasks = ArrayDeque<SceneBootstrapTask>()
    private val recentResults = ArrayDeque<SceneTaskResultRecord>()
    private var runningTask: RunningTask? = null
    private val _state = MutableStateFlow(SceneCoordinatorState())
    val state: StateFlow<SceneCoordinatorState> = _state.asStateFlow()
    private val _policyState = MutableStateFlow(policyForTemplate(SceneSchedulerTemplate.BALANCED))
    val policyState: StateFlow<SceneSchedulerPolicy> = _policyState.asStateFlow()
    private val _adaptiveEnabled = MutableStateFlow(false)
    val adaptiveEnabled: StateFlow<Boolean> = _adaptiveEnabled.asStateFlow()
    private val _adaptiveConfigState = MutableStateFlow(SceneSchedulerAdaptiveConfig())
    val adaptiveConfigState: StateFlow<SceneSchedulerAdaptiveConfig> = _adaptiveConfigState.asStateFlow()
    private val _adaptiveSnapshotState = MutableStateFlow(SceneAdaptiveSnapshot())
    val adaptiveSnapshotState: StateFlow<SceneAdaptiveSnapshot> = _adaptiveSnapshotState.asStateFlow()
    private var lastAdaptiveSwitchAt: Long? = null

    init {
        scope.launch {
            val template = repository.getSceneSchedulerTemplateOnce()
            val adaptiveEnabled = repository.getSceneSchedulerAdaptiveEnabledOnce()
            val adaptiveConfig = repository.getSceneSchedulerAdaptiveConfigOnce().normalized()
            _adaptiveEnabled.value = adaptiveEnabled
            _adaptiveConfigState.value = adaptiveConfig
            applyPolicyTemplate(template, persist = false)
        }
    }

    suspend fun enqueue(task: SceneBootstrapTask) {
        queueMutex.withLock {
            val policy = _policyState.value
            val effectiveTask = normalizeTaskForPolicy(task, policy)
            pendingTasks.removeAll { it.systemId == effectiveTask.systemId }
            var requeuePreemptedTask: SceneBootstrapTask? = null
            val active = runningTask
            if (active != null) {
                when {
                    active.task.systemId == effectiveTask.systemId -> {
                        if (effectiveTask.priority.level <= active.task.priority.level) {
                            return
                        }
                        preemptRunningTaskLocked(requeueActive = false)
                    }
                    policy.allowPreemption &&
                        effectiveTask.priority.level > active.task.priority.level -> {
                        requeuePreemptedTask = preemptRunningTaskLocked(requeueActive = true)
                    }
                }
            }
            insertTaskByPriorityLocked(effectiveTask)
            requeuePreemptedTask?.let { preempted ->
                insertTaskByPriorityLocked(preempted)
            }
            updateQueuedStatesLocked()
            maybeStartNextLocked()
            evaluateAdaptivePolicyLocked()
            publishStateLocked()
        }
    }

    suspend fun cancel(systemId: String): Boolean {
        var cancelled = false
        queueMutex.withLock {
            val active = runningTask
            if (active?.task?.systemId == systemId) {
                cancelled = true
                active.executor.cancel()
                active.job.cancel(CancellationException("Cancelled by user"))
                val cancelledMessage = appContext.getString(R.string.scene_status_cancelled)
                repository.saveSystemSceneRuntimeState(
                    SystemSceneRuntimeState(
                        systemId = systemId,
                        scenePackId = active.task.scenePackId,
                        status = SceneRuntimeStatus.CANCELLED,
                        progress = 0,
                        message = cancelledMessage,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                appendResultLocked(
                    systemId = active.task.systemId,
                    scenePackId = active.task.scenePackId,
                    status = SceneRuntimeStatus.CANCELLED,
                    message = cancelledMessage,
                    attempt = active.task.attempt,
                    maxAttempts = active.task.maxAttempts,
                    durationMs = runningTaskDurationMsLocked(active.task.systemId)
                )
            } else {
                val queuedTask = pendingTasks.firstOrNull { it.systemId == systemId }
                val removed = pendingTasks.removeAll { it.systemId == systemId }
                if (removed) {
                    cancelled = true
                    val cancelledMessage = appContext.getString(R.string.scene_status_cancelled)
                    repository.saveSystemSceneRuntimeState(
                        SystemSceneRuntimeState(
                            systemId = systemId,
                            scenePackId = queuedTask?.scenePackId,
                            status = SceneRuntimeStatus.CANCELLED,
                            progress = 0,
                            message = cancelledMessage,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    appendResultLocked(
                        systemId = systemId,
                        scenePackId = queuedTask?.scenePackId,
                        status = SceneRuntimeStatus.CANCELLED,
                        message = cancelledMessage,
                        attempt = queuedTask?.attempt ?: 1,
                        maxAttempts = queuedTask?.maxAttempts ?: 1,
                        durationMs = null
                    )
                    updateQueuedStatesLocked()
                }
            }
            if (cancelled) {
                evaluateAdaptivePolicyLocked()
                publishStateLocked()
            }
        }
        return cancelled
    }

    suspend fun applyPolicyTemplate(
        template: SceneSchedulerTemplate,
        persist: Boolean = true
    ): SceneSchedulerPolicy {
        val policy = policyForTemplate(template)
        queueMutex.withLock {
            _policyState.value = policy
            when (template) {
                SceneSchedulerTemplate.PEAK -> alignQueuedPriorityLocked(SceneTaskPriority.INTERACTIVE)
                SceneSchedulerTemplate.POWERSAVE -> alignQueuedPriorityLocked(SceneTaskPriority.BACKGROUND)
                SceneSchedulerTemplate.BALANCED -> Unit
            }
            lastAdaptiveSwitchAt = System.currentTimeMillis()
            updateQueuedStatesLocked()
            maybeStartNextLocked()
            publishStateLocked()
        }
        if (persist) {
            repository.setSceneSchedulerTemplate(template)
        }
        return policy
    }

    suspend fun setAdaptiveSchedulingEnabled(enabled: Boolean): Boolean {
        var changed = false
        queueMutex.withLock {
            changed = _adaptiveEnabled.value != enabled
            _adaptiveEnabled.value = enabled
            if (enabled) {
                evaluateAdaptivePolicyLocked(force = true)
            }
            publishStateLocked()
        }
        if (changed) {
            repository.setSceneSchedulerAdaptiveEnabled(enabled)
        }
        return changed
    }

    suspend fun updateAdaptiveConfig(config: SceneSchedulerAdaptiveConfig): SceneSchedulerAdaptiveConfig {
        val normalized = config.normalized()
        var changed = false
        queueMutex.withLock {
            changed = _adaptiveConfigState.value != normalized
            _adaptiveConfigState.value = normalized
            evaluateAdaptivePolicyLocked(force = true)
            publishStateLocked()
        }
        if (changed) {
            repository.setSceneSchedulerAdaptiveConfig(normalized)
        }
        return normalized
    }

    suspend fun applyPreset(preset: SceneSchedulerPreset): SceneSchedulerPolicy {
        val normalizedConfig = preset.adaptiveConfig.normalized()
        val policy = policyForTemplate(preset.template)
        queueMutex.withLock {
            _adaptiveConfigState.value = normalizedConfig
            _adaptiveEnabled.value = preset.adaptiveEnabled
            _policyState.value = policy
            when (preset.template) {
                SceneSchedulerTemplate.PEAK -> alignQueuedPriorityLocked(SceneTaskPriority.INTERACTIVE)
                SceneSchedulerTemplate.POWERSAVE -> alignQueuedPriorityLocked(SceneTaskPriority.BACKGROUND)
                SceneSchedulerTemplate.BALANCED -> Unit
            }
            lastAdaptiveSwitchAt = System.currentTimeMillis()
            updateQueuedStatesLocked()
            maybeStartNextLocked()
            publishStateLocked()
        }
        repository.setSceneSchedulerTemplate(preset.template)
        repository.setSceneSchedulerAdaptiveEnabled(preset.adaptiveEnabled)
        repository.setSceneSchedulerAdaptiveConfig(normalizedConfig)
        return policy
    }

    suspend fun updateQueuedTaskPriority(systemId: String, priority: SceneTaskPriority): Boolean {
        var updated = false
        queueMutex.withLock {
            val index = pendingTasks.indexOfFirst { it.systemId == systemId }
            if (index >= 0) {
                val task = pendingTasks.removeAt(index)
                val finalTask = if (task.priority != priority) {
                    updated = true
                    task.copy(priority = priority)
                } else {
                    task
                }
                insertTaskByPriorityLocked(finalTask)
                updateQueuedStatesLocked()
                maybeStartNextLocked()
                publishStateLocked()
            }
        }
        return updated
    }

    suspend fun reprioritizeAllQueued(priority: SceneTaskPriority): Int {
        var updated = 0
        queueMutex.withLock {
            if (pendingTasks.isEmpty()) return@withLock
            updated = pendingTasks.count { it.priority != priority }
            if (updated > 0) {
                alignQueuedPriorityLocked(priority)
            }
            updateQueuedStatesLocked()
            maybeStartNextLocked()
            publishStateLocked()
        }
        return updated
    }

    suspend fun cancelAllQueued(): Int {
        var cancelledCount = 0
        queueMutex.withLock {
            if (pendingTasks.isEmpty()) return@withLock
            val queuedSnapshot = pendingTasks.toList()
            pendingTasks.clear()
            queuedSnapshot.forEach { task ->
                val cancelledMessage = appContext.getString(R.string.scene_status_cancelled)
                repository.saveSystemSceneRuntimeState(
                    SystemSceneRuntimeState(
                        systemId = task.systemId,
                        scenePackId = task.scenePackId,
                        status = SceneRuntimeStatus.CANCELLED,
                        progress = 0,
                        message = cancelledMessage,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                appendResultLocked(
                    systemId = task.systemId,
                    scenePackId = task.scenePackId,
                    status = SceneRuntimeStatus.CANCELLED,
                    message = cancelledMessage,
                    attempt = task.attempt,
                    maxAttempts = task.maxAttempts,
                    durationMs = null
                )
                cancelledCount += 1
            }
            evaluateAdaptivePolicyLocked()
            publishStateLocked()
        }
        return cancelledCount
    }

    suspend fun forceRunNow(systemId: String): Boolean {
        var forced = false
        queueMutex.withLock {
            val index = pendingTasks.indexOfFirst { it.systemId == systemId }
            if (index < 0) {
                return@withLock
            }
            val targetTask = pendingTasks.removeAt(index).copy(priority = SceneTaskPriority.INTERACTIVE)
            var requeuePreemptedTask: SceneBootstrapTask? = null
            val active = runningTask
            if (active != null && active.task.systemId != targetTask.systemId) {
                requeuePreemptedTask = preemptRunningTaskLocked(requeueActive = true)
            }
            insertTaskAtHeadLocked(targetTask)
            requeuePreemptedTask?.let { preempted ->
                insertTaskByPriorityLocked(preempted)
            }
            updateQueuedStatesLocked()
            maybeStartNextLocked()
            publishStateLocked()
            forced = true
        }
        return forced
    }

    suspend fun retryNow(
        systemId: String,
        priority: SceneTaskPriority = SceneTaskPriority.INTERACTIVE
    ): Boolean {
        val system = repository.getInstalledSystemOnce(systemId) ?: return false
        val sceneConfig = repository.getSystemSceneConfigOnce(systemId) ?: return false
        val packageManager = system.getDistro()?.packageManager ?: return false
        enqueue(
            SceneBootstrapTask(
                distroId = system.distroId,
                systemId = systemId,
                scenePackId = sceneConfig.scenePackId,
                packageManager = packageManager,
                priority = priority
            )
        )
        return true
    }

    suspend fun clearResultHistory(statuses: Set<SceneRuntimeStatus>): Int {
        if (statuses.isEmpty()) return 0
        var removedCount = 0
        queueMutex.withLock {
            val retained = recentResults.filterNot { it.status in statuses }
            removedCount = recentResults.size - retained.size
            if (removedCount > 0) {
                recentResults.clear()
                retained.forEach { recentResults.addLast(it) }
                evaluateAdaptivePolicyLocked()
                publishStateLocked()
            }
        }
        return removedCount
    }

    private suspend fun maybeStartNextLocked() {
        if (runningTask != null) return
        val nextTask = pendingTasks.removeFirstOrNull() ?: return
        updateQueuedStatesLocked()

        val executor = SceneBootstrapExecutor(appContext)
        val job = scope.launch {
            runTask(nextTask, executor)
        }
        runningTask = RunningTask(
            task = nextTask,
            executor = executor,
            job = job,
            startedAt = System.currentTimeMillis()
        )
    }

    private suspend fun runTask(task: SceneBootstrapTask, executor: SceneBootstrapExecutor) {
        var terminalStatus: SceneRuntimeStatus? = null
        var terminalMessage: String? = null
        try {
            repository.saveSystemSceneRuntimeState(
                SystemSceneRuntimeState(
                    systemId = task.systemId,
                    scenePackId = task.scenePackId,
                    status = SceneRuntimeStatus.INITIALIZING,
                    progress = 0,
                    message = appContext.getString(R.string.scene_status_initializing),
                    updatedAt = System.currentTimeMillis()
                )
            )

            val result = executor.bootstrap(
                distroId = task.distroId,
                systemId = task.systemId,
                scenePackId = task.scenePackId,
                packageManager = task.packageManager
            ) { progress ->
                repository.saveSystemSceneRuntimeState(
                    SystemSceneRuntimeState(
                        systemId = task.systemId,
                        scenePackId = task.scenePackId,
                        status = SceneRuntimeStatus.INITIALIZING,
                        progress = progress.progress,
                        message = progress.message,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }

            if (result.isSuccess) {
                val readyMessage = appContext.getString(R.string.scene_status_ready)
                repository.saveSystemSceneRuntimeState(
                    SystemSceneRuntimeState(
                        systemId = task.systemId,
                        scenePackId = task.scenePackId,
                        status = SceneRuntimeStatus.READY,
                        progress = 100,
                        message = readyMessage,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                terminalStatus = SceneRuntimeStatus.READY
                terminalMessage = readyMessage
            } else {
                val errorMessage = result.exceptionOrNull()?.message
                    ?: appContext.getString(R.string.scene_status_failed)
                val policy = _policyState.value
                val maxAttempts = task.maxAttempts.coerceAtMost(policy.maxAttempts).coerceAtLeast(1)
                val shouldRetry = task.attempt < maxAttempts &&
                    isRetryableFailure(errorMessage)
                if (shouldRetry) {
                    val nextAttempt = task.attempt + 1
                    val retryDelayMs = retryDelayMillis(task.attempt, policy)
                    repository.saveSystemSceneRuntimeState(
                        SystemSceneRuntimeState(
                            systemId = task.systemId,
                            scenePackId = task.scenePackId,
                            status = SceneRuntimeStatus.QUEUED,
                            progress = 0,
                            message = appContext.getString(
                                R.string.scene_status_retry_scheduled,
                                retryDelayMs / 1000,
                                nextAttempt,
                                maxAttempts
                            ),
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    scheduleRetry(
                        task.copy(
                            attempt = nextAttempt,
                            maxAttempts = maxAttempts
                        ),
                        retryDelayMs
                    )
                } else {
                    repository.saveSystemSceneRuntimeState(
                        SystemSceneRuntimeState(
                            systemId = task.systemId,
                            scenePackId = task.scenePackId,
                            status = SceneRuntimeStatus.FAILED,
                            progress = 0,
                            message = errorMessage,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                    terminalStatus = SceneRuntimeStatus.FAILED
                    terminalMessage = errorMessage
                }
            }
        } catch (_: CancellationException) {
            // cancel() already writes cancelled status
        } catch (e: Exception) {
            val fallbackMessage = e.message ?: appContext.getString(R.string.scene_status_failed)
            repository.saveSystemSceneRuntimeState(
                SystemSceneRuntimeState(
                    systemId = task.systemId,
                    scenePackId = task.scenePackId,
                    status = SceneRuntimeStatus.FAILED,
                    progress = 0,
                    message = fallbackMessage,
                    updatedAt = System.currentTimeMillis()
                )
            )
            terminalStatus = SceneRuntimeStatus.FAILED
            terminalMessage = fallbackMessage
        } finally {
            queueMutex.withLock {
                terminalStatus?.let { status ->
                    appendResultLocked(
                        systemId = task.systemId,
                        scenePackId = task.scenePackId,
                        status = status,
                        message = terminalMessage,
                        attempt = task.attempt,
                        maxAttempts = task.maxAttempts,
                        durationMs = runningTaskDurationMsLocked(task.systemId)
                    )
                }
                if (runningTask?.task?.systemId == task.systemId) {
                    runningTask = null
                }
                updateQueuedStatesLocked()
                maybeStartNextLocked()
                evaluateAdaptivePolicyLocked()
                publishStateLocked()
            }
        }
    }

    private suspend fun updateQueuedStatesLocked() {
        pendingTasks.forEachIndexed { index, task ->
            val message = if (task.attempt > 1) {
                appContext.getString(
                    R.string.scene_status_retry_queued_position,
                    task.attempt,
                    task.maxAttempts,
                    index + 1
                )
            } else {
                appContext.getString(
                    R.string.scene_status_queued_position,
                    index + 1
                )
            }
            repository.saveSystemSceneRuntimeState(
                SystemSceneRuntimeState(
                    systemId = task.systemId,
                    scenePackId = task.scenePackId,
                    status = SceneRuntimeStatus.QUEUED,
                    progress = 0,
                    message = message,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    private fun scheduleRetry(task: SceneBootstrapTask, delayMs: Long) {
        scope.launch {
            delay(delayMs)
            enqueue(task)
        }
    }

    private fun retryDelayMillis(attempt: Int, policy: SceneSchedulerPolicy): Long {
        val index = (attempt - 1).coerceAtLeast(0)
        return policy.retryDelaysMs.getOrElse(index) {
            policy.retryDelaysMs.lastOrNull() ?: 2_000L
        }
    }

    private fun isRetryableFailure(message: String): Boolean {
        return !message.contains("Unknown scene pack", ignoreCase = true)
    }

    private fun normalizeTaskForPolicy(
        task: SceneBootstrapTask,
        policy: SceneSchedulerPolicy
    ): SceneBootstrapTask {
        val boundedMaxAttempts = task.maxAttempts.coerceAtMost(policy.maxAttempts).coerceAtLeast(1)
        return task.copy(maxAttempts = boundedMaxAttempts)
    }

    private suspend fun evaluateAdaptivePolicyLocked(force: Boolean = false) {
        if (!_adaptiveEnabled.value) return
        val config = _adaptiveConfigState.value.normalized()
        val targetTemplate = computeAdaptiveTemplateLocked()
        val currentTemplate = _policyState.value.template
        if (targetTemplate == currentTemplate) return

        val now = System.currentTimeMillis()
        val lastSwitchAt = lastAdaptiveSwitchAt ?: 0L
        val cooldownMs = config.cooldownSeconds * 1000L
        val cooldownReady = now - lastSwitchAt >= cooldownMs
        if (!force && !cooldownReady) return

        _policyState.value = policyForTemplate(targetTemplate)
        when (targetTemplate) {
            SceneSchedulerTemplate.PEAK -> alignQueuedPriorityLocked(SceneTaskPriority.INTERACTIVE)
            SceneSchedulerTemplate.POWERSAVE -> alignQueuedPriorityLocked(SceneTaskPriority.BACKGROUND)
            SceneSchedulerTemplate.BALANCED -> Unit
        }
        updateQueuedStatesLocked()
        maybeStartNextLocked()
        lastAdaptiveSwitchAt = now
        scope.launch {
            repository.setSceneSchedulerTemplate(targetTemplate)
        }
    }

    private fun computeAdaptiveTemplateLocked(): SceneSchedulerTemplate {
        val config = _adaptiveConfigState.value.normalized()
        val activeLoad = pendingTasks.size + if (runningTask != null) 1 else 0
        val terminalResults = recentResults
            .filter {
                it.status == SceneRuntimeStatus.READY ||
                    it.status == SceneRuntimeStatus.FAILED ||
                    it.status == SceneRuntimeStatus.CANCELLED
            }
            .take(10)
        val failedCount = terminalResults.count { it.status == SceneRuntimeStatus.FAILED }
        val failureRate = if (terminalResults.isEmpty()) {
            0.0
        } else {
            failedCount.toDouble() / terminalResults.size.toDouble()
        }
        val peakFailureRateThreshold = config.peakFailureRateThresholdPercent.toDouble() / 100.0
        val powersaveFailureRateThreshold =
            config.powersaveFailureRateThresholdPercent.toDouble() / 100.0

        return when {
            activeLoad >= config.peakLoadThreshold || failureRate >= peakFailureRateThreshold ->
                SceneSchedulerTemplate.PEAK
            activeLoad == 0 &&
                terminalResults.size >= config.powersaveMinTerminalSamples &&
                failureRate <= powersaveFailureRateThreshold ->
                SceneSchedulerTemplate.POWERSAVE
            else -> SceneSchedulerTemplate.BALANCED
        }
    }

    private fun publishAdaptiveSnapshotLocked() {
        val config = _adaptiveConfigState.value.normalized()
        val activeLoad = pendingTasks.size + if (runningTask != null) 1 else 0
        val terminalResults = recentResults
            .filter {
                it.status == SceneRuntimeStatus.READY ||
                    it.status == SceneRuntimeStatus.FAILED ||
                    it.status == SceneRuntimeStatus.CANCELLED
            }
            .take(10)
        val failedCount = terminalResults.count { it.status == SceneRuntimeStatus.FAILED }
        val failureRatePercent = if (terminalResults.isEmpty()) {
            0
        } else {
            ((failedCount.toDouble() / terminalResults.size.toDouble()) * 100.0).roundToInt()
        }

        val cooldownRemainingSeconds = run {
            val switchedAt = lastAdaptiveSwitchAt ?: return@run 0
            val elapsed = System.currentTimeMillis() - switchedAt
            val remainingMs = (config.cooldownSeconds * 1000L - elapsed).coerceAtLeast(0L)
            (remainingMs / 1000L).toInt()
        }

        _adaptiveSnapshotState.value = SceneAdaptiveSnapshot(
            activeLoad = activeLoad,
            terminalSampleSize = terminalResults.size,
            failureRatePercent = failureRatePercent,
            cooldownRemainingSeconds = cooldownRemainingSeconds,
            recommendedTemplate = computeAdaptiveTemplateLocked()
        )
    }

    private fun alignQueuedPriorityLocked(priority: SceneTaskPriority) {
        if (pendingTasks.isEmpty()) return
        val reordered = pendingTasks.map { it.copy(priority = priority) }
        pendingTasks.clear()
        reordered.forEach { insertTaskByPriorityLocked(it) }
    }

    private fun policyForTemplate(template: SceneSchedulerTemplate): SceneSchedulerPolicy {
        return when (template) {
            SceneSchedulerTemplate.BALANCED -> SceneSchedulerPolicy(
                template = template,
                maxAttempts = 3,
                retryDelaysMs = listOf(2_000L, 5_000L, 10_000L),
                allowPreemption = true
            )
            SceneSchedulerTemplate.PEAK -> SceneSchedulerPolicy(
                template = template,
                maxAttempts = 4,
                retryDelaysMs = listOf(1_000L, 3_000L, 6_000L, 10_000L),
                allowPreemption = true
            )
            SceneSchedulerTemplate.POWERSAVE -> SceneSchedulerPolicy(
                template = template,
                maxAttempts = 2,
                retryDelaysMs = listOf(8_000L, 20_000L),
                allowPreemption = false
            )
        }
    }

    private fun insertTaskByPriorityLocked(task: SceneBootstrapTask) {
        if (pendingTasks.isEmpty()) {
            pendingTasks.addLast(task)
            return
        }
        val ordered = pendingTasks.toMutableList()
        val insertIndex = ordered.indexOfFirst { it.priority.level < task.priority.level }
        if (insertIndex < 0) {
            ordered.add(task)
        } else {
            ordered.add(insertIndex, task)
        }
        pendingTasks.clear()
        ordered.forEach { pendingTasks.addLast(it) }
    }

    private fun insertTaskAtHeadLocked(task: SceneBootstrapTask) {
        pendingTasks.addFirst(task)
    }

    private suspend fun preemptRunningTaskLocked(requeueActive: Boolean): SceneBootstrapTask? {
        val active = runningTask ?: return null
        active.executor.cancel()
        active.job.cancel(CancellationException("Preempted by higher-priority task"))
        runningTask = null
        if (!requeueActive) {
            return null
        }
        repository.saveSystemSceneRuntimeState(
            SystemSceneRuntimeState(
                systemId = active.task.systemId,
                scenePackId = active.task.scenePackId,
                status = SceneRuntimeStatus.QUEUED,
                progress = 0,
                message = appContext.getString(R.string.scene_status_preempted),
                updatedAt = System.currentTimeMillis()
            )
        )
        return active.task
    }

    private fun appendResultLocked(
        systemId: String,
        scenePackId: String?,
        status: SceneRuntimeStatus,
        message: String?,
        attempt: Int,
        maxAttempts: Int,
        durationMs: Long?
    ) {
        recentResults.addFirst(
            SceneTaskResultRecord(
                systemId = systemId,
                scenePackId = scenePackId,
                status = status,
                message = message,
                attempt = attempt,
                maxAttempts = maxAttempts,
                durationMs = durationMs,
                timestamp = System.currentTimeMillis()
            )
        )
        while (recentResults.size > 30) {
            recentResults.removeLast()
        }
    }

    private fun runningTaskDurationMsLocked(systemId: String): Long? {
        val active = runningTask ?: return null
        if (active.task.systemId != systemId) return null
        return (System.currentTimeMillis() - active.startedAt).coerceAtLeast(0L)
    }

    private fun publishStateLocked() {
        _state.value = SceneCoordinatorState(
            runningTask = runningTask?.task,
            queuedTasks = pendingTasks.toList(),
            recentResults = recentResults.toList()
        )
        publishAdaptiveSnapshotLocked()
    }

    private data class RunningTask(
        val task: SceneBootstrapTask,
        val executor: SceneBootstrapExecutor,
        val job: Job,
        val startedAt: Long
    )

    companion object {
        @Volatile
        private var instance: SceneBootstrapCoordinator? = null

        fun getInstance(context: Context): SceneBootstrapCoordinator {
            return instance ?: synchronized(this) {
                instance ?: SceneBootstrapCoordinator(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
