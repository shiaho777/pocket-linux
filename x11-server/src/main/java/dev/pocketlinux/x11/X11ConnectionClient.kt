package dev.pocketlinux.x11

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object X11ConnectionClient {
    private const val TAG = "X11ConnectionClient"

    @Volatile private var serviceMessenger: Messenger? = null
    private val bound = AtomicBoolean(false)
    private val ready = CountDownLatch(1)
    private var replyThread: HandlerThread? = null
    private val bindingStarted = AtomicBoolean(false)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            serviceMessenger = Messenger(service)
            bound.set(true)
            while (ready.count > 0) ready.countDown()
            Log.i(TAG, "bound to X11RemoteService")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            bound.set(false)
            bindingStarted.set(false)
            Log.w(TAG, "X11RemoteService disconnected")
        }
    }

    fun ensureBound(context: Context, timeoutMs: Long = 15000L): Boolean {
        if (bound.get() && serviceMessenger != null) return true
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "ensureBound called on main thread; scheduling async bind")
            startBindAsync(context.applicationContext)
            return bound.get() && serviceMessenger != null
        }
        startBindAsync(context.applicationContext)
        val ok = ready.await(timeoutMs, TimeUnit.MILLISECONDS) && bound.get() && serviceMessenger != null
        if (!ok) {
            Log.e(TAG, "service connect timeout bound=${bound.get()} messenger=${serviceMessenger != null}")
        }
        return ok
    }

    @Synchronized
    private fun startBindAsync(app: Context) {
        if (bound.get() && serviceMessenger != null) return
        if (!bindingStarted.compareAndSet(false, true) && bound.get()) return
        ensureReplyThread()
        val intent = Intent(app, X11RemoteService::class.java)
        try {
            app.startService(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "startService: ${t.message}")
        }
        val doBind = {
            try {
                val ok = app.bindService(
                    intent,
                    connection,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
                )
                if (!ok) {
                    Log.e(TAG, "bindService returned false")
                    bindingStarted.set(false)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "bindService error: ${t.message}", t)
                bindingStarted.set(false)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            doBind()
        } else {
            Handler(Looper.getMainLooper()).post { doBind() }
        }
    }

    fun startServer(context: Context, displayNumber: Int = 0, timeoutMs: Long = 30000L): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.e(TAG, "startServer must not run on main thread")
            return false
        }
        if (!ensureBound(context)) return false
        val result = sendSync(X11RemoteService.MSG_START, displayNumber, timeoutMs)
        val ok = result?.arg1 == 1
        if (!ok) {
            val err = result?.data?.getString(X11RemoteService.KEY_ERROR)
            Log.w(TAG, "startServer failed arg1=${result?.arg1} err=$err")
        } else {
            Log.i(TAG, "startServer ok display=$displayNumber")
        }
        return ok
    }

    fun stopServer(context: Context) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startBindAsync(context.applicationContext)
            return
        }
        if (!ensureBound(context, 5000L)) return
        sendSync(X11RemoteService.MSG_STOP, 0, 8000L)
    }

    fun isRunning(context: Context): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return bound.get()
        if (!ensureBound(context, 5000L)) return false
        val result = sendSync(X11RemoteService.MSG_IS_RUNNING, 0, 3000L)
        return result?.arg1 == 1
    }

    fun getXConnection(context: Context, timeoutMs: Long = 10000L): ParcelFileDescriptor? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!bound.get() || serviceMessenger == null) {
                startBindAsync(context.applicationContext)
                Log.w(TAG, "getXConnection on main before bind complete")
                return null
            }
        } else if (!ensureBound(context)) {
            return null
        }
        val result = sendSync(X11RemoteService.MSG_GET_CONNECTION, 0, timeoutMs) ?: return null
        if (result.arg1 != 1) {
            val err = result.data?.getString(X11RemoteService.KEY_ERROR)
            Log.w(TAG, "getXConnection failed: $err")
            return null
        }
        result.data?.classLoader = ParcelFileDescriptor::class.java.classLoader
        @Suppress("DEPRECATION")
        return result.data?.getParcelable(X11RemoteService.KEY_FD)
    }

    @Synchronized
    private fun ensureReplyThread() {
        if (replyThread?.isAlive == true) return
        replyThread = HandlerThread("X11ConnReply").also { it.start() }
    }

    private fun sendSync(what: Int, arg1: Int, timeoutMs: Long): Message? {
        val messenger = serviceMessenger ?: return null
        val looper = replyThread?.looper ?: return null
        val latch = CountDownLatch(1)
        val holder = AtomicReference<Message?>(null)
        val replyHandler = object : Handler(looper) {
            override fun handleMessage(msg: Message) {
                val copy = Message.obtain()
                copy.copyFrom(msg)
                if (msg.data != null) {
                    val b = Bundle(msg.data)
                    b.classLoader = ParcelFileDescriptor::class.java.classLoader
                    copy.data = b
                }
                holder.set(copy)
                latch.countDown()
            }
        }
        return try {
            val msg = Message.obtain(null, what, arg1, 0)
            msg.replyTo = Messenger(replyHandler)
            messenger.send(msg)
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "sync request timeout what=$what")
                null
            } else {
                holder.get()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "sendSync failed what=$what: ${t.message}", t)
            null
        }
    }
}
