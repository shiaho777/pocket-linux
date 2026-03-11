package dev.pocketlinux.x11

import android.content.Context
import java.io.File

/**
 * X11 工具类
 */
object X11Utils {
    
    /**
     * 生成 X11 启动脚本
     * 
     * @param distroRootfs 发行版 rootfs 路径
     * @param displayNumber X11 display 编号
     * @return 脚本路径
     */
    fun generateStartScript(
        context: Context,
        distroRootfs: String,
        displayNumber: Int = 0
    ): File {
        val scriptsDir = File(context.filesDir, "scripts")
        scriptsDir.mkdirs()
        
        val scriptFile = File(scriptsDir, "start-x11.sh")
        
        val scriptContent = """
            #!/bin/sh
            
            # 设置环境变量
            export DISPLAY=:$displayNumber
            export PULSE_SERVER=tcp:127.0.0.1:4713
            export XDG_RUNTIME_DIR=/tmp/runtime-root
            
            # 创建必要的目录
            mkdir -p /tmp/runtime-root
            mkdir -p /tmp/.X11-unix
            
            # 检查 dbus
            if ! pgrep -x dbus-daemon > /dev/null; then
                dbus-daemon --session --fork
            fi
            
            # 启动桌面环境（根据安装的 DE 选择）
            if command -v startxfce4 > /dev/null; then
                startxfce4
            elif command -v startlxde > /dev/null; then
                startlxde
            elif command -v mate-session > /dev/null; then
                mate-session
            elif command -v startplasma-x11 > /dev/null; then
                startplasma-x11
            elif command -v gnome-session > /dev/null; then
                gnome-session
            else
                # fallback - 启动简单的窗口管理器
                if command -v openbox > /dev/null; then
                    openbox-session
                elif command -v i3 > /dev/null; then
                    i3
                else
                    echo "No desktop environment or window manager found"
                    echo "Please install one: apt install xfce4 or apt install lxde"
                fi
            fi
        """.trimIndent()
        
        scriptFile.writeText(scriptContent)
        scriptFile.setExecutable(true)
        
        return scriptFile
    }
    
    /**
     * 生成 .xsession 配置
     */
    fun generateXSession(homeDir: File, desktopEnvironment: String = "xfce") {
        val xsessionFile = File(homeDir, ".xsession")
        
        val content = when (desktopEnvironment.lowercase()) {
            "xfce" -> "exec startxfce4"
            "lxde" -> "exec startlxde"
            "mate" -> "exec mate-session"
            "kde" -> "exec startplasma-x11"
            "gnome" -> "exec gnome-session"
            else -> "exec startxfce4"
        }
        
        xsessionFile.writeText(content + "\n")
        xsessionFile.setExecutable(true)
    }
    
    /**
     * 检查 X11 显示是否可用
     */
    fun isDisplayAvailable(displayNumber: Int = 0): Boolean {
        val socketFile = File("/tmp/.X11-unix/X$displayNumber")
        return socketFile.exists()
    }
    
    /**
     * 获取推荐的桌面环境列表
     */
    fun getRecommendedDesktopEnvironments(): List<DesktopEnvironment> {
        return listOf(
            DesktopEnvironment(
                id = "xfce",
                name = "XFCE",
                description = "轻量级，资源占用低",
                installCommand = "apt install -y xfce4 xfce4-terminal",
                startCommand = "startxfce4"
            ),
            DesktopEnvironment(
                id = "lxde",
                name = "LXDE",
                description = "极简轻量，适合低端设备",
                installCommand = "apt install -y lxde",
                startCommand = "startlxde"
            ),
            DesktopEnvironment(
                id = "mate",
                name = "MATE",
                description = "传统桌面体验",
                installCommand = "apt install -y mate-desktop-environment",
                startCommand = "mate-session"
            ),
            DesktopEnvironment(
                id = "openbox",
                name = "Openbox",
                description = "窗口管理器，最轻量",
                installCommand = "apt install -y openbox tint2",
                startCommand = "openbox-session"
            )
        )
    }
}

/**
 * 桌面环境信息
 */
data class DesktopEnvironment(
    val id: String,
    val name: String,
    val description: String,
    val installCommand: String,
    val startCommand: String
)
