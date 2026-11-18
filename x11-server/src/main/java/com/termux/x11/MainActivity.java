package com.termux.x11;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import androidx.annotation.Keep;

/**
 * libXlorie looks up MainActivity.getInstance() and calls back into it for
 * clipboard/connection notifications. PocketLinux never instantiates it as a
 * real Activity, so keep this a plain class — Activity's constructor requires
 * a Looper and a running ActivityThread.
 */
@Keep
public class MainActivity {
    private static final String TAG = "LorieMainActivity";

    public static final Handler handler = new Handler(Looper.getMainLooper());

    private static MainActivity instance;
    private static LorieView lorieView;

    /** libXlorie writes this from the server thread. The field has to exist even though we do not read it. */
    @Keep
    @SuppressWarnings("unused")
    public long lastServerHeartbeat;

    public MainActivity() {
        instance = this;
    }

    public static MainActivity getInstance() {
        if (instance == null) {
            instance = new MainActivity();
        }
        return instance;
    }

    public static Context getContext() {
        if (lorieView != null) return lorieView.getContext();
        return CmdEntryPoint.ctx;
    }

    public static void setLorieView(LorieView view) {
        lorieView = view;
        if (instance == null) {
            instance = new MainActivity();
        }
    }

    public LorieView getLorieView() {
        return lorieView;
    }

    @Keep
    @SuppressWarnings("unused")
    void clientConnectedStateChanged() {
        final boolean connected;
        try {
            connected = LorieView.connected();
        } catch (Throwable t) {
            Log.w(TAG, "connected() check failed: " + t.getMessage());
            return;
        }
        Runnable apply = () -> {
            Log.i(TAG, "clientConnectedStateChanged connected=" + connected);
            if (lorieView != null) {
                lorieView.setVisibility(View.VISIBLE);
                try {
                    lorieView.onClientConnectedStateChanged(connected);
                } catch (Throwable ignored) {
                }
                if (connected) {
                    try {
                        lorieView.triggerCallback();
                    } catch (Throwable ignored) {
                    }
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run();
        } else {
            handler.post(apply);
        }
    }

    public static boolean isConnected() {
        try {
            return LorieView.connected();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Bound by libXlorie. PocketLinux is already fullscreen, so this stays unused. */
    @Keep
    @SuppressWarnings("unused")
    private static native void nativeSetLaunchWindowingModeFreeform(Object options);
}
