package dev.pocketlinux.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * 端口转发规则
 */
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

/**
 * 端口转发管理器
 * 
 * 使用 Kotlin ServerSocket 建立 relay，将宿主端口映射到容器端口（localhost）
 */
class PortForwardManager {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _forwards = MutableStateFlow<List<PortForward>>(emptyList())
    val forwards: StateFlow<List<PortForward>> = _forwards.asStateFlow()

    private val activeJobs = mutableMapOf<String, Job>()
    private val activeServers = mutableMapOf<String, ServerSocket>()

    /**
     * 添加并启动端口转发
     */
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

    /**
     * 移除端口转发
     */
    fun removeForward(id: String) {
        stopForward(id)
        _forwards.value = _forwards.value.filter { it.id != id }
    }

    /**
     * 启动指定转发
     */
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
                        // 为每个连接创建独立的 relay 协程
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

    /**
     * 停止指定转发
     */
    fun stopForward(id: String) {
        activeServers.remove(id)?.runCatching { close() }
        activeJobs.remove(id)?.cancel()
        updateForwardState(id, active = false, error = null)
    }

    /**
     * 切换转发的启用/停用状态
     */
    fun toggleForward(id: String) {
        val forward = _forwards.value.find { it.id == id } ?: return
        if (forward.active) {
            stopForward(id)
        } else {
            startForward(id)
        }
    }

    /**
     * 停止所有转发
     */
    fun stopAll() {
        val ids = activeJobs.keys.toList()
        ids.forEach { stopForward(it) }
    }

    /**
     * 销毁管理器
     */
    fun destroy() {
        stopAll()
        scope.cancel()
    }

    /**
     * Relay 单个 TCP 连接
     */
    private suspend fun relayConnection(clientSocket: Socket, containerPort: Int) {
        var targetSocket: Socket? = null
        try {
            targetSocket = Socket("127.0.0.1", containerPort)

            coroutineScope {
                // 客户端 -> 容器
                launch {
                    try {
                        clientSocket.getInputStream().copyTo(targetSocket.getOutputStream())
                    } catch (_: IOException) {
                        // 连接关闭
                    }
                }
                // 容器 -> 客户端
                launch {
                    try {
                        targetSocket.getInputStream().copyTo(clientSocket.getOutputStream())
                    } catch (_: IOException) {
                        // 连接关闭
                    }
                }
            }
        } catch (_: IOException) {
            // 连接失败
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
