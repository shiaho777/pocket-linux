package com.termux.x11

import android.content.Context
import android.os.ParcelFileDescriptor

class CmdEntryPoint {

    companion object {

        @Volatile
        var isLoaded: Boolean = false
            internal set

        @JvmField
        var ctx: Context? = null

        @JvmStatic
        @dalvik.annotation.optimization.CriticalNative
        external fun connected(): Boolean
    }

    /** Instance entry. The 2026-10-27 libXlorie registers start on the object, not the class. */
    external fun start(args: Array<String>): Boolean

    external fun getXConnection(): ParcelFileDescriptor?

    external fun getLogcatOutput(): ParcelFileDescriptor?

    /** Registered by libXlorie even when nothing in this process calls it. */
    external fun reportFatalError(message: String)

    /** The X server calls these when it wants the activity to notice a new client. */
    @Suppress("unused")
    fun sendBroadcast() {
    }

    @Suppress("unused")
    fun sendBroadcastDelayed() {
    }

    @Suppress("unused")
    fun setDocumentTag(tag: String?) {
    }
}
