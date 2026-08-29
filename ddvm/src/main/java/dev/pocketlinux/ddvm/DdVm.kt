package dev.pocketlinux.ddvm

import android.view.Surface

class DdVm {
    interface Callback {
        fun onUart(b: Byte)
        fun onState(state: Int)
    }

    companion object {
        init { System.loadLibrary("pocketddvm") }
        const val IDLE = 0
        const val RUNNING = 1
        const val PAUSED = 2
        const val HALTED = 3
        const val ERROR = 4
    }

    fun create(ram: Long = 512L shl 20, w: Int = 1280, h: Int = 720, jit: Boolean = false) =
        nativeCreate(ram, w, h, jit)

    fun destroy() = nativeDestroy()
    fun loadKernelFile(path: String) = nativeLoadKernelFile(path)
    fun start() = nativeStart()
    fun pause() = nativePause()
    fun resume() = nativeResume()
    fun stop() = nativeStop()
    fun setCallback(cb: Callback?) = nativeSetCallback(cb)
    fun uartIn(s: String) = nativeUartIn(s)
    fun uartTake(): String = nativeUartTake()
    fun setSurface(surface: Surface?) = nativeSetSurface(surface)
    fun pumpFrame() = nativePumpFrame()
    fun state(): Int = nativeState()
    fun insns(): Long = nativeInsns()
    fun attachDisk(path: String) = nativeAttachDisk(path)
    fun attachBdif(root: String, aux: String) = nativeAttachBdif(root, aux)
    fun setJit(on: Boolean) = nativeSetJit(on)
    fun pointer(x: Int, y: Int, buttons: Int) = nativePointer(x, y, buttons)
    fun linuxSetup(initrd: ByteArray? = null) = nativeLinuxSetup(initrd)
    fun darwinSetup(kernelcache: ByteArray, cmdline: String? = null) = nativeDarwinSetup(kernelcache, cmdline)
    fun bootError(): String = nativeBootError()

    private external fun nativeCreate(ram: Long, w: Int, h: Int, jit: Boolean): Boolean
    private external fun nativeDestroy()
    private external fun nativeLoadKernelFile(path: String): Boolean
    private external fun nativeStart(): Boolean
    private external fun nativePause()
    private external fun nativeResume()
    private external fun nativeStop()
    private external fun nativeSetCallback(cb: Callback?)
    private external fun nativeUartIn(s: String)
    private external fun nativeUartTake(): String
    private external fun nativeSetSurface(surface: Surface?)
    private external fun nativePumpFrame()
    private external fun nativeState(): Int
    private external fun nativeInsns(): Long
    private external fun nativeAttachDisk(path: String): Boolean
    private external fun nativeAttachBdif(root: String, aux: String): Boolean
    private external fun nativeSetJit(on: Boolean)
    private external fun nativePointer(x: Int, y: Int, buttons: Int)
    private external fun nativeLinuxSetup(initrd: ByteArray?): Boolean
    private external fun nativeDarwinSetup(kernelcache: ByteArray, cmdline: String?): Boolean
    private external fun nativeBootError(): String
}
