package com.termux.x11;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

@Keep
public class LorieView extends SurfaceView implements com.termux.x11.input.InputStub {
    private static final String TAG = "LorieView";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable firstFrameCallback;
    private Runnable surfaceReadyCallback;
    private boolean firstFrameReported;
    private boolean surfaceReadyReported;
    private int lastW;
    private int lastH;
    private int pendingW;
    private int pendingH;
    private boolean surfaceReady;
    private boolean everConnected;
    private int pendingFd = -1;
    private int consecutiveDisconnects;
    private long lastConnectAtMs;
    private long stableSinceMs;
    private Runnable reattachCallback;

    private final Runnable applySurfaceSize = new Runnable() {
        @Override
        public void run() {
            int w = pendingW;
            int h = pendingH;
            if (w <= 0 || h <= 0) {
                Log.w(TAG, "applySurfaceSize skip invalid size " + w + "x" + h);
                return;
            }
            SurfaceHolder holder = getHolder();
            if (holder == null) {
                Log.w(TAG, "applySurfaceSize skip null holder");
                return;
            }
            Surface surface = holder.getSurface();
            if (surface == null || !surface.isValid()) {
                Log.w(TAG, "applySurfaceSize surface invalid, retry");
                mainHandler.postDelayed(this, 80);
                return;
            }
            try {
                nativeSurfaceChanged(surface);
            } catch (Throwable t) {
                Log.e(TAG, "nativeSurfaceChanged failed: " + t.getMessage(), t);
                mainHandler.postDelayed(this, 120);
                return;
            }
            lastW = w;
            lastH = h;
            surfaceReady = true;
            Log.i(TAG, "surface applied " + lastW + "x" + lastH + " connected=" + connected());
            maybeReportSurfaceReady("applySurface");
            if (pendingFd >= 0 && !connected()) {
                int fd = pendingFd;
                pendingFd = -1;
                doConnect(fd, "surface-ready");
            } else if (connected()) {
                pushWindowGeometry();
                mainHandler.postDelayed(LorieView.this::pushWindowGeometry, 200);
                mainHandler.postDelayed(LorieView.this::pushWindowGeometry, 800);
                mainHandler.postDelayed(LorieView.this::pushWindowGeometry, 2000);
                maybeReportFirstFrame("applySurface");
            }
        }
    };

    private final Runnable keepAlive = new Runnable() {
        @Override
        public void run() {
            try {
                if (!everConnected) {
                    mainHandler.postDelayed(this, 2000);
                    return;
                }
                boolean ok = connected();
                if (ok) {
                    consecutiveDisconnects = 0;
                    maybeReportFirstFrame("keepalive");
                    pushWindowGeometry();
                    return;
                }
                consecutiveDisconnects++;
                if (consecutiveDisconnects >= 2 && reattachCallback != null) {
                    long now = System.currentTimeMillis();
                    if (now - lastConnectAtMs > 4000) {
                        Log.w(TAG, "stable disconnect confirmed n=" + consecutiveDisconnects);
                        consecutiveDisconnects = 0;
                        reattachCallback.run();
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "keepAlive: " + t.getMessage());
            }
            mainHandler.postDelayed(this, connected() ? 2000 : 8000);
        }
    };

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(@NonNull SurfaceHolder holder) {
            holder.setFormat(PixelFormat.RGBA_8888); // keep
            Log.i(TAG, "surfaceCreated");
        }

        @Override
        public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
            int w = getMeasuredWidth() > 0 ? getMeasuredWidth() : width;
            int h = getMeasuredHeight() > 0 ? getMeasuredHeight() : height;
            if (w <= 0) w = width;
            if (h <= 0) h = height;
            pendingW = w;
            pendingH = h;
            mainHandler.removeCallbacks(applySurfaceSize);
            mainHandler.postDelayed(applySurfaceSize, 120);
            Log.i(TAG, "surfaceChanged pending " + w + "x" + h + " connected=" + connected());
        }

        @Override
        public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
            mainHandler.removeCallbacks(applySurfaceSize);
            surfaceReady = false;
            nativeSurfaceChanged(null);
            Log.i(TAG, "surfaceDestroyed");
        }
    };

    public LorieView(Context context) {
        super(context);
        init();
    }

    public LorieView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public LorieView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        getHolder().setFormat(PixelFormat.RGBA_8888);
        getHolder().addCallback(surfaceCallback);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setZOrderOnTop(false);
        try {
            try {
                System.loadLibrary("Xlorie");
            } catch (Throwable ignored) {
            }
            nativeInit();
        } catch (Throwable t) {
            Log.e(TAG, "nativeInit failed: " + t.getMessage());
        }
        MainActivity.setLorieView(this);
        mainHandler.postDelayed(keepAlive, 5000);
    }

    public void setReattachCallback(Runnable callback) {
        reattachCallback = callback;
    }

    public void setSurfaceReadyCallback(Runnable callback) {
        surfaceReadyCallback = callback;
        surfaceReadyReported = false;
        maybeReportSurfaceReady("setCallback");
    }

    private void maybeReportSurfaceReady(String reason) {
        if (surfaceReadyReported || surfaceReadyCallback == null) return;
        if (!surfaceReady || lastW <= 0 || lastH <= 0) return;
        surfaceReadyReported = true;
        Log.i(TAG, "surfaceReady scheduled reason=" + reason + " size=" + lastW + "x" + lastH);
        mainHandler.post(() -> {
            try {
                if (surfaceReadyCallback != null) surfaceReadyCallback.run();
            } catch (Throwable t) {
                Log.e(TAG, "surfaceReady callback error: " + t.getMessage(), t);
            }
        });
    }

    public void setFirstFrameCallback(Runnable callback) {
        firstFrameCallback = callback;
        firstFrameReported = false;
        maybeReportFirstFrame("setCallback");
    }

    private void closeFd(int fd) {
        if (fd < 0) return;
        try {
            ParcelFileDescriptor.adoptFd(fd).close();
        } catch (Throwable ignored) {
        }
    }

    private void pushWindowGeometry() {
        if (!connected()) return;
        int w = lastW > 0 ? lastW : getWidth();
        int h = lastH > 0 ? lastH : getHeight();
        if (w <= 1 || h <= 1) {
            try {
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                w = Math.max(dm.widthPixels, dm.heightPixels);
                h = Math.min(dm.widthPixels, dm.heightPixels);
            } catch (Throwable ignored) {
            }
        }
        w = w & ~1;
        h = h & ~1;
        if (w < 320) w = 1280;
        if (h < 240) h = 720;
        int fps = 60;
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                android.view.Display display = getDisplay();
                if (display == null && getContext() instanceof android.app.Activity) {
                    display = ((android.app.Activity) getContext()).getWindowManager().getDefaultDisplay();
                }
                if (display != null) {
                    float peak = display.getRefreshRate();
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                        android.view.Display.Mode[] modes = display.getSupportedModes();
                        if (modes != null) {
                            for (android.view.Display.Mode mode : modes) {
                                if (mode.getRefreshRate() > peak) peak = mode.getRefreshRate();
                            }
                        }
                    }
                    if (peak >= 150f) fps = 165;
                    else if (peak >= 130f) fps = 144;
                    else if (peak >= 100f) fps = 120;
                    else if (peak >= 75f) fps = 90;
                    else if (peak >= 45f) fps = 60;
                    else fps = 30;
                    if (fps > (int) (peak + 0.5f)) fps = Math.max(30, (int) (peak + 0.5f));
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            setViewport(0, 0, w, h, w, h);
        } catch (Throwable ignored) {
        }
        try {
            sendWindowChange(w, h, fps, "builtin");
            Log.i(TAG, "pushWindowGeometry " + w + "x" + h + " fps=" + fps + " surface=" + lastW + "x" + lastH);
        } catch (Throwable t) {
            Log.w(TAG, "sendWindowChange failed: " + t.getMessage());
        }
    }

    private void maybeReportFirstFrame(String reason) {
        if (firstFrameReported || firstFrameCallback == null) return;
        if (!connected() || !surfaceReady) return;
        firstFrameReported = true;
        Log.i(TAG, "firstFrame scheduled reason=" + reason);
        mainHandler.post(() -> {
            try {
                if (firstFrameCallback != null) firstFrameCallback.run();
            } catch (Throwable t) {
                Log.e(TAG, "firstFrame callback error: " + t.getMessage(), t);
            }
            Log.i(TAG, "firstFrame callback fired reason=" + reason);
        });
    }

    public void attachControlConnection(int fd) {
        if (fd < 0) return;
        if (connected()) {
            Log.i(TAG, "already connected, drop extra fd=" + fd);
            closeFd(fd);
            pushWindowGeometry();
            maybeReportFirstFrame("already-connected");
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastConnectAtMs < 1500) {
            Log.i(TAG, "debounce attach fd=" + fd);
            closeFd(pendingFd);
            pendingFd = fd;
            return;
        }
        if (!surfaceReady) {
            Log.i(TAG, "surface not ready, defer attach fd=" + fd);
            closeFd(pendingFd);
            pendingFd = fd;
            return;
        }
        doConnect(fd, "attach");
    }

    private void doConnect(int fd, String reason) {
        lastConnectAtMs = System.currentTimeMillis();
        try {
            connect(fd);
            boolean ok = connected();
            Log.i(TAG, "LorieView.connect fd=" + fd + " connected=" + ok + " surfaceReady=" + surfaceReady + " reason=" + reason);
            if (ok) {
                everConnected = true;
                consecutiveDisconnects = 0;
                stableSinceMs = System.currentTimeMillis();
                pushWindowGeometry();
                mainHandler.postDelayed(this::pushWindowGeometry, 250);
                mainHandler.postDelayed(this::pushWindowGeometry, 1500);
                MainActivity act = MainActivity.getInstance();
                if (act != null) {
                    act.clientConnectedStateChanged();
                }
                triggerCallback();
                maybeReportFirstFrame("connect-" + reason);
            }
        } catch (Throwable t) {
            Log.e(TAG, "connect failed: " + t.getMessage(), t);
        }
    }

    @Keep
    public void onClientConnectedStateChanged(boolean connected) {
        Log.i(TAG, "onClientConnectedStateChanged connected=" + connected);
        if (connected) {
            consecutiveDisconnects = 0;
            everConnected = true;
            pushWindowGeometry();
            maybeReportFirstFrame("clientState");
        }
    }

    @Keep
    public void triggerCallback() {
        requestFocus();
        pushWindowGeometry();
        maybeReportFirstFrame("trigger");
    }

    @Keep
    void resetIme() {
    }

    @Keep
    @SuppressWarnings("unused")
    private static void setRendererViewport(
            int viewportLeft,
            int viewportTop,
            int viewportWidth,
            int viewportHeight,
            float sourceLeft,
            float sourceTop,
            float sourceWidth,
            float sourceHeight
    ) {
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        int w = getMeasuredWidth();
        int h = getMeasuredHeight();
        if (w > 0 && h > 0) {
            pendingW = w;
            pendingH = h;
            if (w != lastW || h != lastH) {
                lastW = w;
                lastH = h;
            }
            surfaceReady = true;
            maybeReportSurfaceReady("onMeasure");
            mainHandler.removeCallbacks(applySurfaceSize);
            mainHandler.postDelayed(applySurfaceSize, 120);
            if (connected()) {
                pushWindowGeometry();
            }
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        mainHandler.removeCallbacks(keepAlive);
        mainHandler.removeCallbacks(applySurfaceSize);
    }

    private native void nativeInit();
    private native void surfaceChanged(Surface surface);
    private void nativeSurfaceChanged(Surface surface) { surfaceChanged(surface); }
    private native void setFiltering(int filtering);
    public static native void connect(int fd);
    public static native boolean connected();
    static native void startLogcat(int fd);
    public static native void setClipboardSyncEnabled(boolean enabled, boolean ignored);
    public native void sendClipboardAnnounce();
    public native void sendClipboardEvent(byte[] text);
    public static native void sendWindowChange(int width, int height, int framerate, String name);
    public static native void setViewport(int x, int y, int width, int height, int expectedWidth, int expectedHeight);
    private static native void setRendererZoom(int percent);
    public native void sendMouseEvent(float x, float y, int whichButton, boolean buttonDown, boolean relative);
    public native void sendTouchEvent(int action, int id, int x, int y);
    public native void sendStylusEvent(float x, float y, int pressure, int tiltX, int tiltY, int orientation, int buttons, boolean eraser, boolean mouseMode);
    public static native void requestStylusEnabled(boolean enabled);
    public native boolean sendKeyEvent(int scanCode, int keyCode, boolean keyDown, int a);
    public native void sendTextEvent(byte[] text);
    public static native boolean requestConnection();

    public boolean sendKeyEvent(int scanCode, int keyCode, boolean keyDown) {
        return sendKeyEvent(scanCode, keyCode, keyDown, 0);
    }
}

