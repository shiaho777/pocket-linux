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
        external fun start(args: Array<String>): Boolean

        @JvmStatic
        external fun connected(): Boolean
    }

    external fun listenForConnections()

    external fun getXConnection(): ParcelFileDescriptor?

    external fun getLogcatOutput(): ParcelFileDescriptor?
}
