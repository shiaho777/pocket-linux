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

import dalvik.annotation.optimization.CriticalNative;

@Keep
public class LorieView extends SurfaceView implements com.termux.x11.input.InputStub {
    private static final String TAG = "LorieView";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Runnable firstFrameCallback;
    private Runnable surfaceReadyCallback;
    private boolean firstFrameReported;
    private static volatile boolean viewportNativeMissing;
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
    private volatile int fpsOverride;
    private int sentW;
    private int sentH;
    private int sentFps = -1;
    /** Handle returned by nativeInit. Every libXlorie call after 2026-10-27 takes it. */
    private long nativePtr;
    private static volatile long sNativePtr;
    /** libXlorie reads this field by name during nativeInit. */
    @Keep
    public MainActivity activity;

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
                    // No early return: the postDelayed below must re-arm the
                    // heartbeat, or disconnect detection and geometry refresh
                    // stop forever after the first successful check.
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
        activity = MainActivity.getInstance();
        try {
            try {
                System.loadLibrary("Xlorie");
            } catch (Throwable ignored) {
            }
            try {
                dev.pocketlinux.x11.X11NativeRenderer.INSTANCE.nativeInstallFastPresent();
            } catch (Throwable t) {
                Log.w(TAG, "fast present not installed: " + t.getMessage());
            }
            nativePtr = nativeInit();
            sNativePtr = nativePtr;
            if (nativePtr == 0) Log.e(TAG, "nativeInit returned 0");
            else setFiltering(nativePtr, 0x2600);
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
        // The server's initial 1280x1024 framebuffer + RandR setup is still
        // settling right after connect — a resize pushed too early has been
        // observed to leave the desktop unmapped. Defer the first push.
        long sinceConnect = System.currentTimeMillis() - lastConnectAtMs;
        if (sinceConnect < 400) {
            mainHandler.postDelayed(this::pushWindowGeometry, 400 - sinceConnect);
            return;
        }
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
        // The guest renders at renderScale of the view size (set from
        // DisplayConfigManager); llvmpipe pixel cost scales quadratically.
        // The EGL blit upscales the frame to fill the surface, and input
        // coords are mapped back in X11NativeRenderer.nativeSendPointerEvent.
        float rs = dev.pocketlinux.x11.X11NativeRenderer.renderScale;
        if (rs > 0f && rs < 1f) {
            w = (int) (w * rs);
            h = (int) (h * rs);
        }
        w = w & ~1;
        h = h & ~1;
        // Clamp to a sane minimum instead of substituting a fixed 1280x720:
        // a scaled-down narrow view must keep its aspect ratio, or the input
        // mapping (view px * renderScale) no longer matches the X screen.
        if (w < 320) w = 320;
        if (h < 240) h = 240;
        int fps = 60;
        try {
            // This view is created on the application context and never
            // attached to a window — getDisplay()/Activity both come back
            // null. DisplayManager is the only reliable way to see the
            // panel's real modes from here.
            android.hardware.display.DisplayManager dm =
                (android.hardware.display.DisplayManager) getContext()
                    .getSystemService(android.content.Context.DISPLAY_SERVICE);
            android.view.Display display = dm != null
                ? dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
            if (display == null) display = getDisplay();
            if (display != null) {
                float peak = display.getRefreshRate();
                android.view.Display.Mode[] modes = display.getSupportedModes();
                if (modes != null) {
                    for (android.view.Display.Mode mode : modes) {
                        if (mode.getRefreshRate() > peak) peak = mode.getRefreshRate();
                    }
                }
                if (peak >= 150f) fps = 165;
                else if (peak >= 130f) fps = 144;
                else if (peak >= 100f) fps = 120;
                else if (peak >= 75f) fps = 90;
                else if (peak >= 45f) fps = 60;
                else fps = 30;
                if (fps > (int) (peak + 0.5f)) fps = Math.max(30, (int) (peak + 0.5f));
                // The framerate field is the server's production ceiling,
                // not a target: small damage (cursor motion, typing,
                // menu highlights) rasterizes cheaply and genuinely pushes
                // at 90-165Hz on high-refresh panels; heavy full-screen
                // redraws land wherever the CPU allows. Capping at 60 made
                // every interaction feel 60Hz on a 120Hz panel.
                if (fpsOverride > 0) fps = fpsOverride;
            }
        } catch (Throwable ignored) {
        }
        if (!viewportNativeMissing) {
            try {
                setViewport(0, 0, w, h, w, h);
            } catch (Throwable t) {
                viewportNativeMissing = true;
            }
        }
        // keepAlive re-runs this every 2s — skip the server round-trip
        // (RandR resize evaluation + possible frame push) when nothing
        // actually changed.
        if (w == sentW && h == sentH && fps == sentFps) return;
        try {
            sendWindowChange(w, h, fps, "builtin");
            sentW = w;
            sentH = h;
            sentFps = fps;
            Log.i(TAG, "pushWindowGeometry " + w + "x" + h + " fps=" + fps + " surface=" + lastW + "x" + lastH);
        } catch (Throwable t) {
            Log.w(TAG, "sendWindowChange failed: " + t.getMessage());
        }
    }

    /** Re-push window geometry — e.g. after renderScale changed at runtime
     *  (thermal governor). pushWindowGeometry reads the current scale. */
    public void refreshGeometry() {
        mainHandler.post(this::pushWindowGeometry);
    }

    /** Forces the X server's frame-production cap (the framerate field of
     *  sendWindowChange). Pass 0 to restore the auto-computed rate. Used to
     *  idle-throttle the guest when the app is backgrounded — the server
     *  keeps pushing frames nobody can see otherwise. */
    public void setFrameRateOverride(int fps) {
        fpsOverride = fps;
        if (!connected() || lastW <= 0 || lastH <= 0) return;
        if (fps > 0) {
            try {
                int sw = sentW > 0 ? sentW : lastW;
                int sh = sentH > 0 ? sentH : lastH;
                sendWindowChange(sw, sh, fps, "builtin");
                sentW = sw;
                sentH = sh;
                sentFps = fps;
                Log.i(TAG, "frame rate override -> " + fps);
            } catch (Throwable ignored) {
            }
        } else {
            mainHandler.post(this::pushWindowGeometry);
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
                enableClipboardSync();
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
    private void setRendererViewport(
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
        release();
    }

    /** Explicit teardown for the headless usage: this view is never attached
     *  to a window, so onDetachedFromWindow never runs. Without this, every
     *  session leaks the keepAlive timer, the native client and the view.
     *  Must be called on the main thread. */
    public void release() {
        mainHandler.removeCallbacks(keepAlive);
        mainHandler.removeCallbacks(applySurfaceSize);
        mainHandler.removeCallbacksAndMessages(null);
        disableClipboardSync();
        closeFd(pendingFd);
        pendingFd = -1;
        long ptr = nativePtr;
        if (ptr == 0) return;
        nativePtr = 0;
        if (sNativePtr == ptr) sNativePtr = 0;
        try {
            connect(ptr, -1);
        } catch (Throwable t) {
            Log.w(TAG, "disconnect on release: " + t.getMessage());
        }
        try {
            nativeDestroy(ptr);
        } catch (Throwable t) {
            Log.w(TAG, "nativeDestroy: " + t.getMessage());
        }
    }

    // ---- Clipboard sync ----
    // The native client calls requestClipboard() when an X11 client pastes
    // (it wants the Android clipboard) and setClipboardText() when an X11
    // client copies (it wants us to own the Android clipboard).
    // lastPushedClipboard suppresses the echo loop: our own setPrimaryClip
    // would otherwise re-fire the listener and bounce the text back to X.

    private boolean clipboardHookInstalled;
    private volatile String lastPushedClipboard;
    private volatile long clipboardSuppressUntilMs;
    private android.content.ClipboardManager clipboardManager;
    private android.content.ClipboardManager.OnPrimaryClipChangedListener clipboardListener;

    private String readClipboardText() {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return null;
            android.content.ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            CharSequence t = clip.getItemAt(0).coerceToText(getContext());
            return t != null ? t.toString() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // Called from native (activity.c) when an X11 client converts the
    // clipboard we announced — must be ()V, the native side looks up
    // exactly that signature on the LorieView instance.
    @Keep
    @SuppressWarnings("unused")
    private void onSyncReply(int seq) {
    }

    @Keep
    public void requestClipboard() {
        String t = readClipboardText();
        Log.i(TAG, "requestClipboard: " + (t == null ? "null" : t.length() + " chars"));
        if (t != null) {
            try {
                sendClipboardEvent(t.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable ignored) {
            }
        }
    }

    @Keep
    public void setClipboardText(String text) {
        try {
            Log.i(TAG, "setClipboardText: " + (text == null ? "null" : text.length() + " chars"));
            lastPushedClipboard = text;
            clipboardSuppressUntilMs = System.currentTimeMillis() + 500;
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("x11", text));
            }
        } catch (Throwable ignored) {
        }
    }

    /** Enable X11↔Android clipboard sync. Call after connect() succeeds;
     *  X11DisplayManager connects via the static native connect() so it must
     *  invoke this explicitly. Safe to call more than once. */
    public void enableClipboardSync() {
        try {
            setClipboardSyncEnabled(true, true);
            Log.i(TAG, "clipboard sync enabled");
            if (clipboardHookInstalled) return;
            clipboardHookInstalled = true;
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                getContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            clipboardManager = cm;
            clipboardListener = () -> {
                try {
                    if (!connected()) return;
                    if (System.currentTimeMillis() < clipboardSuppressUntilMs) {
                        // This is the echo of our own setPrimaryClip. Consume
                        // the suppression record here — otherwise the NEXT
                        // external copy of the same text gets swallowed by
                        // the lastPushedClipboard check below.
                        lastPushedClipboard = null;
                        return;
                    }
                    String t = readClipboardText();
                    if (t == null || t.isEmpty()) return;
                    if (t.equals(lastPushedClipboard)) {
                        lastPushedClipboard = null;
                        return;
                    }
                    // Announce ownership only — the actual bytes are pulled
                    // lazily via requestClipboard() when an X client pastes.
                    sendClipboardAnnounce();
                } catch (Throwable ignored) {
                }
            };
            cm.addPrimaryClipChangedListener(clipboardListener);
            // Push an existing Android clip into X now so the first paste
            // inside the guest already sees it.
            String t = readClipboardText();
            if (t != null && !t.isEmpty()) {
                sendClipboardEvent(t.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "clipboard sync unavailable: " + t.getMessage());
        }
    }

    /** Detach the clipboard listener — a new LorieView is created per
     *  session, so without this each session leaks one listener on the
     *  shared ClipboardManager. */
    public void disableClipboardSync() {
        try {
            if (clipboardManager != null && clipboardListener != null) {
                clipboardManager.removePrimaryClipChangedListener(clipboardListener);
            }
        } catch (Throwable ignored) {
        }
        clipboardManager = null;
        clipboardListener = null;
        clipboardHookInstalled = false;
    }

    private native long nativeInit();
    private native void nativeDestroy(long ptr);
    private native void surfaceChanged(long ptr, Surface surface);
    private void nativeSurfaceChanged(Surface surface) {
        if (nativePtr == 0) return;
        surfaceChanged(nativePtr, surface);
    }

    // PocketLinux renders into X11SurfaceView's Surface instead of this view's
    // own SurfaceHolder, so expose the attach point publicly.
    public void attachSurface(Surface surface) { attachSurface(surface, 0, 0); }

    public void attachSurface(Surface surface, int w, int h) {
        if (w > 0 && h > 0) {
            lastW = w;
            lastH = h;
        }
        if (surface != null) {
            surfaceReady = true;
            nativeSurfaceChanged(surface);
            maybeReportSurfaceReady("attachSurface");
            if (pendingFd >= 0 && !connected()) {
                int fd = pendingFd;
                pendingFd = -1;
                doConnect(fd, "surface-ready");
            } else if (connected()) {
                pushWindowGeometry();
                mainHandler.postDelayed(LorieView.this::pushWindowGeometry, 250);
                mainHandler.postDelayed(LorieView.this::pushWindowGeometry, 1500);
                maybeReportFirstFrame("attachSurface");
            }
        } else {
            detachSurface();
        }
    }

    public void detachSurface() {
        surfaceReady = false;
        nativeSurfaceChanged(null);
    }
    private native void setFiltering(long ptr, int filtering);
    private static native void connect(long ptr, int fd);
    @CriticalNative
    private static native boolean connected(long ptr);
    private static native void startLogcat(long ptr, int fd);
    private native void setClipboardSyncEnabled(long ptr, boolean enabled, boolean ignored);
    private native void sendClipboardAnnounce(long ptr);
    private native void sendClipboardEvent(long ptr, byte[] text);
    private native void sendWindowChange(long ptr, int width, int height, int framerate, String name);
    private native void setViewport(long ptr, int x, int y, int width, int height, int expectedWidth, int expectedHeight, int hiddenBottom);
    private native void setRendererZoom(long ptr, int percent);
    private native void sendMouseEvent(long ptr, float x, float y, int whichButton, boolean buttonDown, boolean relative);
    private native void sendTouchEvent(long ptr, int action, int id, int x, int y);
    private native void sendStylusEvent(long ptr, float x, float y, int pressure, int tiltX, int tiltY, int orientation, int buttons, boolean eraser, boolean mouseMode);
    private native void requestStylusEnabled(long ptr, boolean enabled);
    private native boolean sendKeyEvent(long ptr, int scanCode, int keyCode, boolean keyDown);
    private native void sendTextEvent(long ptr, byte[] text);
    @CriticalNative
    private static native boolean requestConnection(long ptr);
    private native void clearZoomAnchor(long ptr);
    private native long getCursorPosition(long ptr);
    @CriticalNative
    private static native long getLastInputTimestamp();
    @CriticalNative
    private static native void markUserActivity();
    private native void sendLockKeysState(long ptr, int state);
    private native void sendSync(long ptr, int seq);
    private native void setFollowCursorPan(long ptr, boolean enabled);
    private native void setZoomAnchor(long ptr, float x, float y, float fx, float fy);

    public static void connect(int fd) {
        long ptr = sNativePtr;
        if (ptr == 0) return;
        connect(ptr, fd);
    }

    public static boolean connected() {
        long ptr = sNativePtr;
        return ptr != 0 && connected(ptr);
    }

    public static boolean requestConnection() {
        long ptr = sNativePtr;
        return ptr != 0 && requestConnection(ptr);
    }

    public static void requestStylusEnabled(boolean enabled) {
        MainActivity act = MainActivity.getInstance();
        LorieView v = act != null ? act.getLorieView() : null;
        if (v == null || v.nativePtr == 0) return;
        v.requestStylusEnabled(v.nativePtr, enabled);
    }

    private void setClipboardSyncEnabled(boolean enabled, boolean ignored) {
        if (nativePtr == 0) return;
        setClipboardSyncEnabled(nativePtr, enabled, ignored);
    }

    public void sendClipboardAnnounce() {
        if (nativePtr == 0) return;
        sendClipboardAnnounce(nativePtr);
    }

    public void sendClipboardEvent(byte[] text) {
        if (nativePtr == 0) return;
        sendClipboardEvent(nativePtr, text);
    }

    private void sendWindowChange(int width, int height, int framerate, String name) {
        if (nativePtr == 0) return;
        sendWindowChange(nativePtr, width, height, framerate, name);
    }

    private void setViewport(int x, int y, int width, int height, int expectedWidth, int expectedHeight) {
        if (nativePtr == 0) return;
        setViewport(nativePtr, x, y, width, height, expectedWidth, expectedHeight, 0);
    }

    public void sendMouseEvent(float x, float y, int whichButton, boolean buttonDown, boolean relative) {
        if (nativePtr == 0) return;
        sendMouseEvent(nativePtr, x, y, whichButton, buttonDown, relative);
    }

    public void sendTouchEvent(int action, int id, int x, int y) {
        if (nativePtr == 0) return;
        sendTouchEvent(nativePtr, action, id, x, y);
    }

    public void sendStylusEvent(float x, float y, int pressure, int tiltX, int tiltY, int orientation, int buttons, boolean eraser, boolean mouseMode) {
        if (nativePtr == 0) return;
        sendStylusEvent(nativePtr, x, y, pressure, tiltX, tiltY, orientation, buttons, eraser, mouseMode);
    }

    public boolean sendKeyEvent(int scanCode, int keyCode, boolean keyDown, int ignored) {
        if (nativePtr == 0) return false;
        return sendKeyEvent(nativePtr, scanCode, keyCode, keyDown);
    }

    public void sendTextEvent(byte[] text) {
        if (nativePtr == 0) return;
        sendTextEvent(nativePtr, text);
    }

    public boolean sendKeyEvent(int scanCode, int keyCode, boolean keyDown) {
        return sendKeyEvent(scanCode, keyCode, keyDown, 0);
    }
}

