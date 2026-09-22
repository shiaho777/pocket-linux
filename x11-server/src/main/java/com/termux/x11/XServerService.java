package com.termux.x11;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.Os;
import android.util.Log;

import java.io.File;

/**
 * Hosts the Lorie X server in a dedicated process (:xserver).
 *
 * libXlorie keeps the lorie channel in a single process-global `conn_fd`
 * that is shared between the server and the embedded client (LorieView).
 * Running both ends in one process makes connect() stomp the server's end
 * of the socketpair. Upstream termux-x11 solves this by running the server
 * in a separate process; this service mirrors that architecture. The
 * socketpair PFDs are handed back to the app process over Binder.
 */
public class XServerService extends Service {

    private static final String TAG = "XServerService";

    public static final int TXN_START = 1;
    public static final int TXN_GET_X_CONNECTION = 2;
    public static final int TXN_GET_LOGCAT = 3;
    public static final int TXN_STOP = 4;

    private HandlerThread serverThread;
    private final CmdEntryPoint entryPoint = new CmdEntryPoint();

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            System.loadLibrary("Xlorie");
            CmdEntryPoint.ctx = getApplicationContext();
        } catch (Throwable t) {
            Log.e(TAG, "failed to load libXlorie", t);
        }

        try {
            Os.setenv("TMPDIR", getCacheDir().getAbsolutePath(), true);
            Os.setenv("HOME", getFilesDir().getAbsolutePath(), true);
            Os.setenv("X11_UNIX_SOCKET", getCacheDir().getAbsolutePath(), true);
            File xkbDir = new File(getFilesDir(), "xkb");
            Os.setenv("XKB_CONFIG_ROOT", xkbDir.getAbsolutePath(), true);
        } catch (Throwable t) {
            Log.w(TAG, "setenv failed: " + t.getMessage());
        }
        Log.i(TAG, "X server process ready");
    }

    private void startServer(String[] args) {
        if (serverThread != null && serverThread.isAlive()) {
            Log.d(TAG, "server already running");
            return;
        }
        // libXlorie calls AChoreographer_getInstance() inside start(); it needs
        // a Looper-prepared thread.
        serverThread = new HandlerThread("X11Server-lorie");
        serverThread.setDaemon(true);
        serverThread.start();
        new Handler(serverThread.getLooper()).post(() -> {
            try {
                Log.i(TAG, "starting X server: " + java.util.Arrays.toString(args));
                boolean ok = CmdEntryPoint.start(args);
                Log.i(TAG, "Lorie X server exited (ok=" + ok + ")");
            } catch (Throwable t) {
                Log.e(TAG, "Lorie X server crashed: " + t.getMessage(), t);
            }
        });
    }

    private void writePfd(Parcel reply, ParcelFileDescriptor pfd) throws java.io.IOException {
        if (reply == null) {
            if (pfd != null) pfd.close();
            return;
        }
        if (pfd != null) {
            reply.writeInt(1);
            reply.writeFileDescriptor(pfd.getFileDescriptor());
            pfd.close();
        } else {
            reply.writeInt(0);
        }
    }

    private final Binder binder = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                switch (code) {
                    case TXN_START: {
                        data.enforceInterface("dev.pocketlinux.xserver");
                        String[] args = data.createStringArray();
                        startServer(args);
                        if (reply != null) reply.writeInt(1);
                        return true;
                    }
                    case TXN_GET_X_CONNECTION: {
                        data.enforceInterface("dev.pocketlinux.xserver");
                        ParcelFileDescriptor pfd = entryPoint.getXConnection();
                        writePfd(reply, pfd);
                        return true;
                    }
                    case TXN_GET_LOGCAT: {
                        data.enforceInterface("dev.pocketlinux.xserver");
                        ParcelFileDescriptor pfd = entryPoint.getLogcatOutput();
                        writePfd(reply, pfd);
                        return true;
                    }
                    case TXN_STOP: {
                        data.enforceInterface("dev.pocketlinux.xserver");
                        Process.killProcess(Process.myPid());
                        return true;
                    }
                    default:
                        return super.onTransact(code, data, reply, flags);
                }
            } catch (Throwable t) {
                Log.e(TAG, "onTransact failed: " + t.getMessage(), t);
                return false;
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }
}
