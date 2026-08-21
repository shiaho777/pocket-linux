package dev.pocketlinux.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

private const val RELAY_BUFFER_SIZE = 65536

private const val RELAY_TCP_NODELAY = true

data class PortForward(
    val id: String = UUID.randomUUID().toString(),
    val hostPort: Int,
    val containerPort: Int,
    val protocol: Protocol = Protocol.TCP,
    val active: Boolean = false,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis()
) {
    enum class Protocol { TCP, UDP }
}

class PortForwardManager {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _forwards = MutableStateFlow<List<PortForward>>(emptyList())
    val forwards: StateFlow<List<PortForward>> = _forwards.asStateFlow()

    private val activeJobs = mutableMapOf<String, Job>()
    private val activeServers = mutableMapOf<String, ServerSocket>()

    fun addForward(hostPort: Int, containerPort: Int, protocol: PortForward.Protocol = PortForward.Protocol.TCP): PortForward {
        val forward = PortForward(
            hostPort = hostPort,
            containerPort = containerPort,
            protocol = protocol
        )
        _forwards.value = _forwards.value + forward
        startForward(forward.id)
        return forward
    }

    fun removeForward(id: String) {
        stopForward(id)
        _forwards.value = _forwards.value.filter { it.id != id }
    }

    fun startForward(id: String) {
        val forward = _forwards.value.find { it.id == id } ?: return
        if (activeJobs.containsKey(id)) return

        val job = scope.launch {
            try {
                val serverSocket = ServerSocket(forward.hostPort)
                activeServers[id] = serverSocket
                updateForwardState(id, active = true, error = null)

                while (isActive) {
                    try {
                        val clientSocket = serverSocket.accept()

                        launch {
                            relayConnection(clientSocket, forward.containerPort)
                        }
                    } catch (e: IOException) {
                        if (isActive) {
                            updateForwardState(id, active = false, error = "Accept failed: ${e.message}")
                        }
                        break
                    }
                }
            } catch (e: Exception) {
                updateForwardState(id, active = false, error = e.message)
            } finally {
                activeServers.remove(id)?.runCatching { close() }
            }
        }
        activeJobs[id] = job
    }

    fun stopForward(id: String) {
        activeServers.remove(id)?.runCatching { close() }
        activeJobs.remove(id)?.cancel()
        updateForwardState(id, active = false, error = null)
    }

    fun toggleForward(id: String) {
        val forward = _forwards.value.find { it.id == id } ?: return
        if (forward.active) {
            stopForward(id)
        } else {
            startForward(id)
        }
    }

    fun stopAll() {
        val ids = activeJobs.keys.toList()
        ids.forEach { stopForward(it) }
    }

    fun destroy() {
        stopAll()
        scope.cancel()
    }

    private suspend fun relayConnection(clientSocket: Socket, containerPort: Int) {
        var targetSocket: Socket? = null
        try {

            clientSocket.tcpNoDelay = RELAY_TCP_NODELAY

            targetSocket = Socket("127.0.0.1", containerPort).also {

                it.tcpNoDelay = RELAY_TCP_NODELAY
            }

            coroutineScope {

                launch {
                    try {
                        clientSocket.getInputStream()
                            .copyTo(targetSocket.getOutputStream(), RELAY_BUFFER_SIZE)
                    } catch (_: IOException) {}
                }

                launch {
                    try {
                        targetSocket.getInputStream()
                            .copyTo(clientSocket.getOutputStream(), RELAY_BUFFER_SIZE)
                    } catch (_: IOException) {}
                }
            }
        } catch (_: IOException) {

        } finally {
            clientSocket.runCatching { close() }
            targetSocket?.runCatching { close() }
        }
    }

    private fun updateForwardState(id: String, active: Boolean, error: String?) {
        _forwards.value = _forwards.value.map { forward ->
            if (forward.id == id) forward.copy(active = active, error = error)
            else forward
        }
    }
}
