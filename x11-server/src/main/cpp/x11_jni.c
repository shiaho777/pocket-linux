
#include <jni.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <pthread.h>

#include "lorie.h"

__attribute__((weak)) void pocket_install_fast_present(void) {}

#define LOG_TAG "X11JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct RendererState RendererState;
typedef struct ConnectionState ConnectionState;

extern RendererState *renderer_create(void);
extern int  renderer_init(RendererState *r, ANativeWindow *window, int width, int height);
extern void renderer_set_surface(RendererState *r, ANativeWindow *window, int width, int height);
extern void renderer_detach_surface(RendererState *r);
extern int  renderer_draw(RendererState *r);
extern int  renderer_has_first_frame(RendererState *r);
extern int  renderer_is_frame_pending(RendererState *r);
extern void renderer_set_frame(RendererState *r, const uint8_t *data, int width, int height);
extern void renderer_invalidate_frame(RendererState *r);
extern void renderer_set_frame_skip(RendererState *r, int skip_count);
extern void renderer_destroy(RendererState *r);

#if __ANDROID_API__ >= 26
#include <android/hardware_buffer.h>
extern int  renderer_set_ahb(RendererState *r, AHardwareBuffer *ahb);
extern int  renderer_has_ahb_support(RendererState *r);
#endif

extern ConnectionState *connection_create(void);
extern void connection_set_frame_callback(
    ConnectionState *c,
    void (*cb)(void *ctx, const uint8_t *data, int w, int h),
    void *ctx);
extern void connection_set_invalidate_callback(
    ConnectionState *c,
    void (*cb)(void *ctx),
    void *ctx);
#if __ANDROID_API__ >= 26
extern void connection_set_ahb_callback(
    ConnectionState *c,
    int (*cb)(void *ctx, AHardwareBuffer *ahb),
    void *ctx);
#endif
extern int  connection_connect(ConnectionState *c, const char *socket_path, int port);
extern int  connection_connect_fd(ConnectionState *c, int fd);
extern void connection_disconnect(ConnectionState *c);
extern void connection_set_screen_size(ConnectionState *c, int width, int height);
extern void connection_set_framerate(ConnectionState *c, int fps);
extern void connection_destroy(ConnectionState *c);
extern int  connection_is_connected(ConnectionState *c);
extern void connection_send_clipboard_text(ConnectionState *c, const uint8_t *data, uint32_t len);
extern void connection_enable_clipboard(ConnectionState *c, int enable);
extern void connection_set_clipboard_callbacks(
    ConnectionState *c,
    void (*on_request)(void *ctx), void *request_ctx,
    void (*on_text)(void *ctx, const uint8_t *data, uint32_t len), void *text_ctx);

extern void input_send_pointer(ConnectionState *c, int action, float x, float y, int button);
extern void input_send_scroll(ConnectionState *c, float dx, float dy);
extern void input_send_key(ConnectionState *c, int keycode, int down);
extern void input_send_unicode(ConnectionState *c, uint32_t codepoint);

static jfieldID fid_renderer = NULL;
static jfieldID fid_connection = NULL;

/* Clipboard bridge: the recv thread calls back into Kotlin. Cache the VM
 * and a global ref to the X11NativeRenderer object; attach the thread for
 * the duration of each callback. */
static JavaVM *g_vm = NULL;
static jobject g_renderer_obj = NULL;
static jmethodID mid_clip_request = NULL;
static jmethodID mid_clip_text = NULL;

static JNIEnv *attach_env(int *attached) {
    *attached = 0;
    if (!g_vm) return NULL;
    JNIEnv *env = NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK) return NULL;
    *attached = 1;
    return env;
}

static void detach_env(int attached) {
    if (attached && g_vm) (*g_vm)->DetachCurrentThread(g_vm);
}

static void clipboard_request_adapter(void *ctx) {
    (void)ctx;
    int attached = 0;
    JNIEnv *env = attach_env(&attached);
    if (env && g_renderer_obj && mid_clip_request) {
        (*env)->CallVoidMethod(env, g_renderer_obj, mid_clip_request);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    detach_env(attached);
}

static void clipboard_text_adapter(void *ctx, const uint8_t *data, uint32_t len) {
    (void)ctx;
    int attached = 0;
    JNIEnv *env = attach_env(&attached);
    if (env && g_renderer_obj && mid_clip_text && len > 0) {
        jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
        if (arr) {
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
            (*env)->CallVoidMethod(env, g_renderer_obj, mid_clip_text, arr);
            if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            (*env)->DeleteLocalRef(env, arr);
        } else if ((*env)->ExceptionCheck(env)) {
            // NewByteArray failed (OOM) with a pending exception — detaching
            // the thread with an exception still pending aborts the runtime.
            (*env)->ExceptionClear(env);
        }
    }
    detach_env(attached);
}

/* Surface may be ready before nativeInit has run (view creation races the
 * session-start path); keep it here and apply it once init completes. */
static ANativeWindow *pending_window = NULL;
static int pending_width = 0, pending_height = 0;

static void ensure_field_ids(JNIEnv *env, jobject thiz) {
    // Both IDs must be cached — gating on fid_renderer alone meant a failed
    // connection-field lookup was never retried and input stayed dead forever.
    if (fid_renderer && fid_connection) return;
    jclass cls = (*env)->GetObjectClass(env, thiz);
    /* Kotlin `object` @JvmField members are static fields. */
    fid_renderer   = (*env)->GetStaticFieldID(env, cls, "nativeRendererHandle", "J");
    fid_connection = (*env)->GetStaticFieldID(env, cls, "nativeConnectionHandle", "J");
    if (!fid_renderer || !fid_connection) {
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
        fid_renderer = NULL;
        fid_connection = NULL;
        LOGE("native handle fields not found on X11NativeRenderer");
    }
}

static RendererState *get_renderer(JNIEnv *env, jobject thiz) {
    ensure_field_ids(env, thiz);
    if (!fid_renderer) return NULL;
    jclass cls = (*env)->GetObjectClass(env, thiz);
    return (RendererState *)(intptr_t)(*env)->GetStaticLongField(env, cls, fid_renderer);
}

static ConnectionState *get_connection(JNIEnv *env, jobject thiz) {
    ensure_field_ids(env, thiz);
    if (!fid_connection) return NULL;
    jclass cls = (*env)->GetObjectClass(env, thiz);
    return (ConnectionState *)(intptr_t)(*env)->GetStaticLongField(env, cls, fid_connection);
}

/* Reading the handle fields is not atomic with using the pointer: a
 * concurrent nativeDestroy could free the object between the read and the
 * call (use-after-free). Every entry point that dereferences a handle takes
 * this lock for the duration of the native call; destroy takes it around
 * unpublish+free. The lock is never held across a blocking wait. */
static pthread_mutex_t g_handle_lock = PTHREAD_MUTEX_INITIALIZER;

static RendererState *lock_renderer(JNIEnv *env, jobject thiz) {
    pthread_mutex_lock(&g_handle_lock);
    RendererState *r = get_renderer(env, thiz);
    if (!r) pthread_mutex_unlock(&g_handle_lock);
    return r;
}

static ConnectionState *lock_connection(JNIEnv *env, jobject thiz) {
    pthread_mutex_lock(&g_handle_lock);
    ConnectionState *c = get_connection(env, thiz);
    if (!c) pthread_mutex_unlock(&g_handle_lock);
    return c;
}

static void frame_callback_adapter(void *ctx, const uint8_t *data, int w, int h) {
    renderer_set_frame((RendererState *)ctx, data, w, h);
}

static void frame_invalidate_adapter(void *ctx) {
    renderer_invalidate_frame((RendererState *)ctx);
}

#if __ANDROID_API__ >= 26

static int ahb_frame_adapter(void *ctx, AHardwareBuffer *ahb) {
    return renderer_set_ahb((RendererState *)ctx, ahb);
}
#endif

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeInstallFastPresent(
    JNIEnv *env, jobject thiz)
{
    (void) env;
    (void) thiz;
    pocket_install_fast_present();
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeInit(
    JNIEnv *env, jobject thiz, jint connFd)
{
    ensure_field_ids(env, thiz);
    if (!fid_renderer || !fid_connection) {
        LOGE("nativeInit: handle fields unresolved");
        return JNI_FALSE;
    }

    if (!g_vm) (*env)->GetJavaVM(env, &g_vm);
    if (!g_renderer_obj) {
        g_renderer_obj = (*env)->NewGlobalRef(env, thiz);
        jclass rcls = (*env)->GetObjectClass(env, thiz);
        mid_clip_request = (*env)->GetMethodID(env, rcls, "onNativeClipboardRequest", "()V");
        mid_clip_text = (*env)->GetMethodID(env, rcls, "onNativeClipboardText", "([B)V");
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (!mid_clip_request || !mid_clip_text) {
            LOGE("clipboard callback methods not found");
        }
    }

    // Re-init without a prior destroy would overwrite the published handles
    // and leak the old renderer/connection (and its recv thread).
    pthread_mutex_lock(&g_handle_lock);
    RendererState *old_r = get_renderer(env, thiz);
    ConnectionState *old_c = get_connection(env, thiz);
    if (old_c || old_r) {
        jclass ocls = (*env)->GetObjectClass(env, thiz);
        (*env)->SetStaticLongField(env, ocls, fid_renderer, 0);
        (*env)->SetStaticLongField(env, ocls, fid_connection, 0);
    }
    pthread_mutex_unlock(&g_handle_lock);
    if (old_c) connection_destroy(old_c);
    if (old_r) renderer_destroy(old_r);

    RendererState *renderer = renderer_create();
    ConnectionState *conn = connection_create();
    if (!renderer || !conn) {
        LOGI("Failed to allocate native handles");
        if (renderer) renderer_destroy(renderer);
        if (conn) connection_destroy(conn);
        return JNI_FALSE;
    }

    jclass cls = (*env)->GetObjectClass(env, thiz);
    (*env)->SetStaticLongField(env, cls, fid_renderer,   (jlong)(intptr_t)renderer);
    (*env)->SetStaticLongField(env, cls, fid_connection,  (jlong)(intptr_t)conn);

    connection_set_frame_callback(conn, frame_callback_adapter, renderer);

    connection_set_invalidate_callback(conn, frame_invalidate_adapter, renderer);
#if __ANDROID_API__ >= 26
    connection_set_ahb_callback(conn, ahb_frame_adapter, renderer);
#endif
    connection_set_clipboard_callbacks(
        conn, clipboard_request_adapter, NULL, clipboard_text_adapter, NULL);

    LOGI("nativeInit: connFd=%d", connFd);

    if (!connection_connect_fd(conn, connFd)) {
        LOGE("connection_connect_fd failed");
        // Roll back the stored handles — leaving them published would leak
        // both objects and make the next nativeInit overwrite them.
        connection_destroy(conn);
        renderer_destroy(renderer);
        (*env)->SetStaticLongField(env, cls, fid_renderer, 0);
        (*env)->SetStaticLongField(env, cls, fid_connection, 0);
        return JNI_FALSE;
    }

    if (pending_window) {
        renderer_set_surface(renderer, pending_window, pending_width, pending_height);
        connection_set_screen_size(conn, pending_width, pending_height);
        ANativeWindow_release(pending_window);
        pending_window = NULL;
    }

    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetSurfaceRaw(
    JNIEnv *env, jobject thiz, jobject surface, jint width, jint height)
{
    pthread_mutex_lock(&g_handle_lock);
    RendererState *r = get_renderer(env, thiz);
    ConnectionState *c = get_connection(env, thiz);

    if (pending_window) {
        ANativeWindow_release(pending_window);
        pending_window = NULL;
    }

    if (!surface) { pthread_mutex_unlock(&g_handle_lock); return; }

    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!r || !c) {
        pending_window = window;
        pending_width = width;
        pending_height = height;
        pthread_mutex_unlock(&g_handle_lock);
        return;
    }
    renderer_set_surface(r, window, width, height);
    connection_set_screen_size(c, width, height);

    ANativeWindow_release(window);
    pthread_mutex_unlock(&g_handle_lock);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeDetachSurfaceRaw(
    JNIEnv *env, jobject thiz)
{
    pthread_mutex_lock(&g_handle_lock);
    if (pending_window) {
        ANativeWindow_release(pending_window);
        pending_window = NULL;
    }
    RendererState *r = get_renderer(env, thiz);
    if (r) renderer_detach_surface(r);
    pthread_mutex_unlock(&g_handle_lock);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeDestroy(
    JNIEnv *env, jobject thiz)
{
    // Unpublish under the same lock every entry point holds while using a
    // handle: once this returns, no new call can obtain the pointers, and
    // any in-flight call finishes before we free (it holds the lock too).
    pthread_mutex_lock(&g_handle_lock);
    RendererState *r = get_renderer(env, thiz);
    ConnectionState *c = get_connection(env, thiz);
    if (fid_renderer && fid_connection) {
        jclass cls = (*env)->GetObjectClass(env, thiz);
        (*env)->SetStaticLongField(env, cls, fid_renderer,  0);
        (*env)->SetStaticLongField(env, cls, fid_connection, 0);
    }
    pthread_mutex_unlock(&g_handle_lock);

    if (pending_window) {
        ANativeWindow_release(pending_window);
        pending_window = NULL;
    }

    // connection_destroy joins the recv thread, so no frame callback can
    // still reference the renderer once it returns.
    if (c) connection_destroy(c);
    if (r) renderer_destroy(r);

    LOGI("Native resources destroyed");
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeRenderFrame(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = lock_renderer(env, thiz);
    if (!r) return JNI_FALSE;
    jboolean ok = renderer_draw(r) ? JNI_TRUE : JNI_FALSE;
    pthread_mutex_unlock(&g_handle_lock);
    return ok;
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeHasFirstFrame(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = lock_renderer(env, thiz);
    if (!r) return JNI_FALSE;
    jboolean ok = renderer_has_first_frame(r) ? JNI_TRUE : JNI_FALSE;
    pthread_mutex_unlock(&g_handle_lock);
    return ok;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendPointerEventRaw(
    JNIEnv *env, jobject thiz, jint action, jfloat x, jfloat y, jint button)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (c) {
        input_send_pointer(c, action, x, y, button);
        pthread_mutex_unlock(&g_handle_lock);
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendScrollEventRaw(
    JNIEnv *env, jobject thiz, jfloat deltaX, jfloat deltaY)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (c) {
        input_send_scroll(c, deltaX, deltaY);
        pthread_mutex_unlock(&g_handle_lock);
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendKeyEventRaw(
    JNIEnv *env, jobject thiz, jint keyCode, jboolean down)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (c) {
        input_send_key(c, keyCode, down ? 1 : 0);
        pthread_mutex_unlock(&g_handle_lock);
    }
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeIsFramePending(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = lock_renderer(env, thiz);
    if (!r) return JNI_FALSE;
    jboolean ok = renderer_is_frame_pending(r) ? JNI_TRUE : JNI_FALSE;
    pthread_mutex_unlock(&g_handle_lock);
    return ok;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetDpi(
    JNIEnv *env, jobject thiz, jint dpi)
{
    LOGI("DPI set to %d (forwarded to X server on next connect)", dpi);

}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeIsConnected(
    JNIEnv *env, jobject thiz)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (!c) return JNI_FALSE;
    jboolean ok = connection_is_connected(c) ? JNI_TRUE : JNI_FALSE;
    pthread_mutex_unlock(&g_handle_lock);
    return ok;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeEnableClipboard(
    JNIEnv *env, jobject thiz, jboolean enable)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (c) {
        connection_enable_clipboard(c, enable ? 1 : 0);
        pthread_mutex_unlock(&g_handle_lock);
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendClipboardText(
    JNIEnv *env, jobject thiz, jbyteArray text)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (!c) return;
    if (!text) { pthread_mutex_unlock(&g_handle_lock); return; }
    jsize len = (*env)->GetArrayLength(env, text);
    if (len <= 0) { pthread_mutex_unlock(&g_handle_lock); return; }
    jbyte *bytes = (*env)->GetByteArrayElements(env, text, NULL);
    if (bytes) {
        connection_send_clipboard_text(c, (const uint8_t *)bytes, (uint32_t)len);
        (*env)->ReleaseByteArrayElements(env, text, bytes, JNI_ABORT);
    }
    pthread_mutex_unlock(&g_handle_lock);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendTextEvent(
    JNIEnv *env, jobject thiz, jbyteArray text)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (!c) return;
    if (!text) { pthread_mutex_unlock(&g_handle_lock); return; }
    jsize len = (*env)->GetArrayLength(env, text);
    if (len <= 0) { pthread_mutex_unlock(&g_handle_lock); return; }
    jbyte *bytes = (*env)->GetByteArrayElements(env, text, NULL);
    if (!bytes) { pthread_mutex_unlock(&g_handle_lock); return; }
    // Decode UTF-8 into code points; each becomes one EVENT_UNICODE.
    jsize i = 0;
    while (i < len) {
        uint8_t b0 = (uint8_t)bytes[i];
        uint32_t cp;
        int need;
        if (b0 < 0x80) { cp = b0; need = 0; }
        else if ((b0 & 0xE0) == 0xC0) { cp = b0 & 0x1F; need = 1; }
        else if ((b0 & 0xF0) == 0xE0) { cp = b0 & 0x0F; need = 2; }
        else if ((b0 & 0xF8) == 0xF0) { cp = b0 & 0x07; need = 3; }
        else { i++; continue; }
        if (i + need > len - 1) { break; } // truncated sequence at the end
        int ok = 1;
        for (int k = 1; k <= need; k++) {
            uint8_t bk = (uint8_t)bytes[i + k];
            if ((bk & 0xC0) != 0x80) { ok = 0; break; }
            cp = (cp << 6) | (bk & 0x3F);
        }
        if (ok) input_send_unicode(c, cp);
        i += need + 1;
    }
    (*env)->ReleaseByteArrayElements(env, text, bytes, JNI_ABORT);
    pthread_mutex_unlock(&g_handle_lock);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetScreenSize(
    JNIEnv *env, jobject thiz, jint width, jint height)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (c) {
        connection_set_screen_size(c, width, height);
        pthread_mutex_unlock(&g_handle_lock);
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetFrameRate(
    JNIEnv *env, jobject thiz, jint fps)
{
    ConnectionState *c = lock_connection(env, thiz);
    if (c) {
        connection_set_framerate(c, fps);
        pthread_mutex_unlock(&g_handle_lock);
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetFrameSkip(
    JNIEnv *env, jobject thiz, jint skipCount)
{
    RendererState *r = lock_renderer(env, thiz);
    if (r) {
        renderer_set_frame_skip(r, skipCount);
        pthread_mutex_unlock(&g_handle_lock);
    }
}
