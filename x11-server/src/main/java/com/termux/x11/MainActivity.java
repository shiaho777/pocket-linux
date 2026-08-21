package com.termux.x11;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

import androidx.annotation.Keep;

@Keep
public class MainActivity extends Activity {
    private static final String TAG = "LorieMainActivity";

    public static final Handler handler = new Handler(Looper.getMainLooper());

    private static MainActivity instance;
    private static LorieView lorieView;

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
        if (instance != null && instance.getBaseContext() != null) return instance;
        if (lorieView != null) return lorieView.getContext();
        return CmdEntryPoint.ctx;
    }

    public static void setLorieView(LorieView view) {
        lorieView = view;
        if (instance == null) {
            instance = new MainActivity();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;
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
}
