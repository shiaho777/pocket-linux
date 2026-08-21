package dev.pocketlinux.x11

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.util.Log
import com.termux.x11.CmdEntryPoint
import kotlinx.coroutines.runBlocking

class X11RemoteService : Service() {
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var messenger: Messenger? = null
    private var serverProcess: X11ServerProcess? = null

    override fun onCreate() {
        super.onCreate()
        CmdEntryPoint.ctx = applicationContext
        serverProcess = X11ServerProcess(applicationContext)
        val thread = HandlerThread("X11RemoteWorker").also { it.start() }
        workerThread = thread
        val handler = object : Handler(thread.looper) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    MSG_START -> handleStart(msg)
                    MSG_STOP -> handleStop(msg)
                    MSG_GET_CONNECTION -> handleGetConnection(msg)
                    MSG_IS_RUNNING -> handleIsRunning(msg)
                    else -> super.handleMessage(msg)
                }
            }
        }
        workerHandler = handler
        messenger = Messenger(handler)
        Log.i(TAG, "X11RemoteService created pid=${android.os.Process.myPid()}")
    }

    override fun onBind(intent: Intent?): IBinder? = messenger?.binder

    override fun onDestroy() {
        runCatching { serverProcess?.stop() }
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        messenger = null
        serverProcess = null
        super.onDestroy()
        Log.i(TAG, "X11RemoteService destroyed")
    }

    private fun handleStart(msg: Message) {
        val display = msg.arg1
        val replyTo = msg.replyTo
        Log.i(TAG, "handleStart display=$display")
        val result = try {
            val sp = serverProcess ?: error("server missing")
            runBlocking { sp.start(display) }
        } catch (t: Throwable) {
            Log.e(TAG, "start failed: ${t.message}", t)
            Result.failure(t)
        }
        Log.i(TAG, "handleStart done ok=${result.isSuccess} err=${result.exceptionOrNull()?.message}")
        reply(replyTo, MSG_START, if (result.isSuccess) 1 else 0, result.exceptionOrNull()?.message)
    }

    private fun handleStop(msg: Message) {
        runCatching { serverProcess?.stop() }
        reply(msg.replyTo, MSG_STOP, 1, null)
    }

    private fun handleIsRunning(msg: Message) {
        val running = serverProcess?.isRunning() == true
        reply(msg.replyTo, MSG_IS_RUNNING, if (running) 1 else 0, null)
    }

    private fun handleGetConnection(msg: Message) {
        val replyTo = msg.replyTo
        try {
            if (!CmdEntryPoint.isLoaded) {
                System.loadLibrary("Xlorie")
                CmdEntryPoint.isLoaded = true
            }
            val entry = CmdEntryPoint()
            val pfd = entry.getXConnection()
            if (pfd == null) {
                reply(replyTo, MSG_GET_CONNECTION, 0, "null connection")
                return
            }
            val replyMsg = Message.obtain(null, MSG_GET_CONNECTION, 1, 0)
            val bundle = Bundle()
            bundle.putParcelable(KEY_FD, pfd)
            replyMsg.data = bundle
            replyTo?.send(replyMsg)
            Log.i(TAG, "getXConnection delivered from pid=${android.os.Process.myPid()}")
        } catch (t: Throwable) {
            Log.e(TAG, "getXConnection failed: ${t.message}", t)
            reply(replyTo, MSG_GET_CONNECTION, 0, t.message)
        }
    }

    private fun reply(replyTo: Messenger?, what: Int, ok: Int, error: String?) {
        if (replyTo == null) return
        try {
            val msg = Message.obtain(null, what, ok, 0)
            if (error != null) {
                val b = Bundle()
                b.putString(KEY_ERROR, error)
                msg.data = b
            }
            replyTo.send(msg)
        } catch (t: Throwable) {
            Log.w(TAG, "reply failed: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "X11RemoteService"
        const val MSG_START = 1
        const val MSG_STOP = 2
        const val MSG_GET_CONNECTION = 3
        const val MSG_IS_RUNNING = 4
        const val KEY_FD = "fd"
        const val KEY_ERROR = "error"
    }
}
