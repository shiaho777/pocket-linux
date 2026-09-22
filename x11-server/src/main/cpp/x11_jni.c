
#include <jni.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "lorie.h"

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
extern void connection_destroy(ConnectionState *c);

extern void input_send_pointer(ConnectionState *c, int action, float x, float y, int button);
extern void input_send_scroll(ConnectionState *c, float dx, float dy);
extern void input_send_key(ConnectionState *c, int keycode, int down);

static jfieldID fid_renderer = NULL;
static jfieldID fid_connection = NULL;

/* Surface may be ready before nativeInit has run (view creation races the
 * session-start path); keep it here and apply it once init completes. */
static ANativeWindow *pending_window = NULL;
static int pending_width = 0, pending_height = 0;

static void ensure_field_ids(JNIEnv *env, jobject thiz) {
    if (fid_renderer) return;
    jclass cls = (*env)->GetObjectClass(env, thiz);
    /* Kotlin `object` @JvmField members are static fields. */
    fid_renderer   = (*env)->GetStaticFieldID(env, cls, "nativeRendererHandle", "J");
    fid_connection = (*env)->GetStaticFieldID(env, cls, "nativeConnectionHandle", "J");
    if (!fid_renderer || !fid_connection) {
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionDescribe(env);
            (*env)->ExceptionClear(env);
        }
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

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeInit(
    JNIEnv *env, jobject thiz, jint connFd)
{
    ensure_field_ids(env, thiz);
    if (!fid_renderer || !fid_connection) {
        LOGE("nativeInit: handle fields unresolved");
        return JNI_FALSE;
    }

    RendererState *renderer = renderer_create();
    ConnectionState *conn = connection_create();
    if (!renderer || !conn) {
        LOGI("Failed to allocate native handles");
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

    LOGI("nativeInit: connFd=%d", connFd);

    if (!connection_connect_fd(conn, connFd)) {
        LOGE("connection_connect_fd failed");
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
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetSurface(
    JNIEnv *env, jobject thiz, jobject surface, jint width, jint height)
{
    RendererState *r = get_renderer(env, thiz);
    ConnectionState *c = get_connection(env, thiz);

    if (pending_window) {
        ANativeWindow_release(pending_window);
        pending_window = NULL;
    }

    if (!surface) return;

    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (!r || !c) {
        pending_window = window;
        pending_width = width;
        pending_height = height;
        return;
    }
    renderer_set_surface(r, window, width, height);
    connection_set_screen_size(c, width, height);

    ANativeWindow_release(window);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeDetachSurface(
    JNIEnv *env, jobject thiz)
{
    if (pending_window) {
        ANativeWindow_release(pending_window);
        pending_window = NULL;
    }
    RendererState *r = get_renderer(env, thiz);
    if (r) renderer_detach_surface(r);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeDestroy(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = get_renderer(env, thiz);
    ConnectionState *c = get_connection(env, thiz);

    if (pending_window) {
        ANativeWindow_release(pending_window);
        pending_window = NULL;
    }
    if (c) connection_destroy(c);
    if (r) renderer_destroy(r);

    if (fid_renderer && fid_connection) {
        jclass cls = (*env)->GetObjectClass(env, thiz);
        (*env)->SetStaticLongField(env, cls, fid_renderer,  0);
        (*env)->SetStaticLongField(env, cls, fid_connection, 0);
    }

    LOGI("Native resources destroyed");
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeRenderFrame(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = get_renderer(env, thiz);
    return (r && renderer_draw(r)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeHasFirstFrame(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = get_renderer(env, thiz);
    return (r && renderer_has_first_frame(r)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendPointerEvent(
    JNIEnv *env, jobject thiz, jint action, jfloat x, jfloat y, jint button)
{
    ConnectionState *c = get_connection(env, thiz);
    if (c) input_send_pointer(c, action, x, y, button);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendScrollEvent(
    JNIEnv *env, jobject thiz, jfloat deltaX, jfloat deltaY)
{
    ConnectionState *c = get_connection(env, thiz);
    if (c) input_send_scroll(c, deltaX, deltaY);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendKeyEvent(
    JNIEnv *env, jobject thiz, jint keyCode, jboolean down)
{
    ConnectionState *c = get_connection(env, thiz);
    if (c) input_send_key(c, keyCode, down ? 1 : 0);
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeIsFramePending(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = get_renderer(env, thiz);
    return (r && renderer_is_frame_pending(r)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetDpi(
    JNIEnv *env, jobject thiz, jint dpi)
{
    LOGI("DPI set to %d (forwarded to X server on next connect)", dpi);

}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetFrameSkip(
    JNIEnv *env, jobject thiz, jint skipCount)
{
    RendererState *r = get_renderer(env, thiz);
    if (r) renderer_set_frame_skip(r, skipCount);
}
