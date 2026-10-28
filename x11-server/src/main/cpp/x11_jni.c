
#include <jni.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "lorie.h"

#define LOG_TAG "X11JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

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
extern void renderer_set_viewport(RendererState *r, int x, int top, int w, int h);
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
extern int  connection_is_connected(ConnectionState *c);
extern void connection_disconnect(ConnectionState *c);
extern void connection_set_screen_size(ConnectionState *c, int width, int height);
extern void connection_destroy(ConnectionState *c);

extern void input_send_pointer(ConnectionState *c, int action, float x, float y, int button);
extern void input_send_scroll(ConnectionState *c, float dx, float dy);
extern void input_send_key(ConnectionState *c, int keycode, int down);
extern void input_send_unicode(ConnectionState *c, uint32_t codepoint);

static jfieldID fid_renderer = NULL;
static jfieldID fid_connection = NULL;

static void ensure_field_ids(JNIEnv *env, jobject thiz) {
    if (fid_renderer) return;
    jclass cls = (*env)->GetObjectClass(env, thiz);
    fid_renderer   = (*env)->GetFieldID(env, cls, "nativeRendererHandle", "J");
    fid_connection = (*env)->GetFieldID(env, cls, "nativeConnectionHandle", "J");
}

static RendererState *get_renderer(JNIEnv *env, jobject thiz) {
    return (RendererState *)(intptr_t)(*env)->GetLongField(env, thiz, fid_renderer);
}

static ConnectionState *get_connection(JNIEnv *env, jobject thiz) {
    return (ConnectionState *)(intptr_t)(*env)->GetLongField(env, thiz, fid_connection);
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
    JNIEnv *env, jobject thiz, jstring socketDir, jint display)
{
    ensure_field_ids(env, thiz);

    RendererState *renderer = renderer_create();
    ConnectionState *conn = connection_create();
    if (!renderer || !conn) {
        LOGI("Failed to allocate native handles");
        return JNI_FALSE;
    }

    (*env)->SetLongField(env, thiz, fid_renderer,   (jlong)(intptr_t)renderer);
    (*env)->SetLongField(env, thiz, fid_connection,  (jlong)(intptr_t)conn);

    connection_set_frame_callback(conn, frame_callback_adapter, renderer);

    connection_set_invalidate_callback(conn, frame_invalidate_adapter, renderer);
#if __ANDROID_API__ >= 26
    connection_set_ahb_callback(conn, ahb_frame_adapter, renderer);
#endif

    const char *dir = (*env)->GetStringUTFChars(env, socketDir, NULL);
    LOGI("nativeInit: socketDir=%s, display=%d", dir, display);

    char socket_path[512];
    snprintf(socket_path, sizeof(socket_path), "%s/.X11-unix/X%d", dir, display);

    (*env)->ReleaseStringUTFChars(env, socketDir, dir);

    int ok = 0;
    for (int attempt = 0; attempt < 10; attempt++) {
        ok = connection_connect(conn, socket_path, LORIE_DEFAULT_PORT);
        if (ok) break;
        LOGI("X server not ready (attempt %d/10), retrying in 500ms...", attempt + 1);
        usleep(500 * 1000);
    }
    if (!ok || !connection_is_connected(conn)) {
        LOGI("Could not connect to X server after 10 attempts");
        return JNI_FALSE;
    }

    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetSurface(
    JNIEnv *env, jobject thiz, jobject surface, jint width, jint height)
{
    RendererState *r = get_renderer(env, thiz);
    if (surface && r) {
        ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
        renderer_set_surface(r, window, width, height);
        ANativeWindow_release(window);
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeDetachSurface(
    JNIEnv *env, jobject thiz)
{
    renderer_detach_surface(get_renderer(env, thiz));
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeRequestServerStop(
    JNIEnv *env, jobject thiz)
{
    (void)env;
    (void)thiz;
    // This build of GiveUp sets the server terminate flag and returns.
    // It does not call exit(), so the hosting process stays alive.
    void (*give_up)(int) = (void (*)(int))dlsym(RTLD_DEFAULT, "GiveUp");
    if (give_up) {
        give_up(0);
        LOGI("Requested X server shutdown");
    } else {
        LOGI("GiveUp is not available; the X server thread may keep running");
    }
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeDestroy(
    JNIEnv *env, jobject thiz)
{
    RendererState *r = get_renderer(env, thiz);
    ConnectionState *c = get_connection(env, thiz);

    connection_destroy(c);
    renderer_destroy(r);

    (*env)->SetLongField(env, thiz, fid_renderer,  0);
    (*env)->SetLongField(env, thiz, fid_connection, 0);

    LOGI("Native resources destroyed");
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeRenderFrame(
    JNIEnv *env, jobject thiz)
{
    return renderer_draw(get_renderer(env, thiz)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeHasFirstFrame(
    JNIEnv *env, jobject thiz)
{
    return renderer_has_first_frame(get_renderer(env, thiz)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendPointerEvent(
    JNIEnv *env, jobject thiz, jint action, jfloat x, jfloat y, jint button)
{
    input_send_pointer(get_connection(env, thiz), action, x, y, button);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendScrollEvent(
    JNIEnv *env, jobject thiz, jfloat deltaX, jfloat deltaY)
{
    input_send_scroll(get_connection(env, thiz), deltaX, deltaY);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendKeyEvent(
    JNIEnv *env, jobject thiz, jint keyCode, jboolean down)
{
    input_send_key(get_connection(env, thiz), keyCode, down ? 1 : 0);
}

JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeIsFramePending(
    JNIEnv *env, jobject thiz)
{
    return renderer_is_frame_pending(get_renderer(env, thiz))
           ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetScreenSize(
    JNIEnv *env, jobject thiz, jint width, jint height)
{
    ConnectionState *c = get_connection(env, thiz);
    if (!c || width <= 0 || height <= 0) return;
    connection_set_screen_size(c, width, height);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSetViewport(
    JNIEnv *env, jobject thiz, jint x, jint top, jint width, jint height)
{
    renderer_set_viewport(get_renderer(env, thiz), x, top, width, height);
}

JNIEXPORT void JNICALL
Java_dev_pocketlinux_x11_X11NativeRenderer_nativeSendUnicode(
    JNIEnv *env, jobject thiz, jint codepoint)
{
    if (codepoint <= 0) return;
    input_send_unicode(get_connection(env, thiz), (uint32_t)codepoint);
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
    renderer_set_frame_skip(get_renderer(env, thiz), skipCount);
}
