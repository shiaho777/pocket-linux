
#include <EGL/egl.h>
#include <EGL/eglext.h>

#include <GLES3/gl3.h>
#include <GLES3/gl3ext.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/api-level.h>
#include <android/log.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>

#if __ANDROID_API__ >= 26
#include <android/hardware_buffer.h>

typedef EGLClientBuffer (*PFN_eglGetNativeClientBufferANDROID_t)(const AHardwareBuffer *);
typedef EGLImageKHR     (*PFN_eglCreateImageKHR_t)(EGLDisplay, EGLContext, EGLenum,
                                                    EGLClientBuffer, const EGLint *);
typedef EGLBoolean      (*PFN_eglDestroyImageKHR_t)(EGLDisplay, EGLImageKHR);
typedef void            (*PFN_glEGLImageTargetTexture2DOES_t)(GLenum, GLeglImageOES);

#ifndef EGL_NATIVE_BUFFER_ANDROID
#define EGL_NATIVE_BUFFER_ANDROID 0x3140
#endif
#endif

#define LOG_TAG "X11Renderer"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static const char *vertex_shader_src =
    "attribute vec2 aPos;\n"
    "attribute vec2 aTexCoord;\n"
    "varying vec2 vTexCoord;\n"
    "void main() {\n"
    "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
    "    vTexCoord = aTexCoord;\n"
    "}\n";

static const char *fragment_shader_src =
    "precision mediump float;\n"
    "varying vec2 vTexCoord;\n"
    "uniform sampler2D uTexture;\n"
    "void main() {\n"
    "    gl_FragColor = texture2D(uTexture, vTexCoord);\n"
    "}\n";

static const char *fragment_shader_ext_src =
    "#extension GL_OES_EGL_image_external : require\n"
    "precision mediump float;\n"
    "varying vec2 vTexCoord;\n"
    "uniform samplerExternalOES uTexture;\n"
    "void main() {\n"
    "    gl_FragColor = texture2D(uTexture, vTexCoord);\n"
    "}\n";

static const float quad_vertices[] = {

    -1.0f, -1.0f,   0.0f, 1.0f,
     1.0f, -1.0f,   1.0f, 1.0f,
    -1.0f,  1.0f,   0.0f, 0.0f,
     1.0f,  1.0f,   1.0f, 0.0f,
};

typedef struct {
    EGLDisplay display;
    EGLSurface surface;
    EGLContext context;
    EGLConfig  config;

    GLuint program;
    GLuint texture;
    GLuint vbo;
    GLint  loc_pos;
    GLint  loc_tex;

    ANativeWindow *window;
    int width;
    int height;

    const uint8_t *frame_ptr;
    int frame_width;
    int frame_height;
    int frame_dirty;
    int has_first_frame;

    int tex_width;
    int tex_height;

#if __ANDROID_API__ >= 26

    int ahb_mode;
    EGLImageKHR egl_image;
    GLuint texture_ext;
    GLuint program_ext;

    PFN_eglGetNativeClientBufferANDROID_t pfn_eglGetNativeClientBufferANDROID;
    PFN_eglCreateImageKHR_t               pfn_eglCreateImageKHR;
    PFN_eglDestroyImageKHR_t              pfn_eglDestroyImageKHR;
    PFN_glEGLImageTargetTexture2DOES_t    pfn_glEGLImageTargetTexture2DOES;
    int has_egl_image_support;
#endif

    int render_mode_logged;

    int frame_skip_count;
    int frame_skip_counter;

    int    gles3_enabled;
    GLuint pbo[2];
    int    pbo_index;
    size_t pbo_size;

    int frame_new;

    pthread_mutex_t lock;
    int initialized;

    // Thread that owns the current EGL context (set at init). GL object
    // deletion from the recv thread is deferred to this thread's draw.
    pthread_t gl_thread;
    int gl_thread_set;
    int gl_image_destroy_pending;
} RendererState;

RendererState *renderer_create(void) {
    RendererState *r = (RendererState *)calloc(1, sizeof(RendererState));
    if (r) {
        pthread_mutex_init(&r->lock, NULL);
#if __ANDROID_API__ >= 26
        r->egl_image = EGL_NO_IMAGE_KHR;
#endif
    }
    return r;
}

static GLuint compile_shader(GLenum type, const char *src) {
    GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &src, NULL);
    glCompileShader(shader);

    GLint ok;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char buf[512];
        glGetShaderInfoLog(shader, sizeof(buf), NULL, buf);
        LOGE("Shader compile error: %s", buf);
        glDeleteShader(shader);
        return 0;
    }
    return shader;
}

#if __ANDROID_API__ >= 26
static void probe_egl_extensions(RendererState *r) {
    if (android_get_device_api_level() < 26) return;

    const char *egl_exts = eglQueryString(r->display, EGL_EXTENSIONS);
    const char *gl_exts = (const char *)glGetString(GL_EXTENSIONS);

    int has_native_buf = egl_exts && strstr(egl_exts, "EGL_ANDROID_get_native_client_buffer");
    int has_img_native = egl_exts && (strstr(egl_exts, "EGL_ANDROID_image_native_buffer") ||
                                       strstr(egl_exts, "EGL_KHR_image_base"));
    int has_oes_ext    = gl_exts  && strstr(gl_exts,  "GL_OES_EGL_image_external");
    int has_oes_img    = gl_exts  && strstr(gl_exts,  "GL_OES_EGL_image");

    if (!has_native_buf || !has_img_native || !has_oes_ext || !has_oes_img) {
        LOGI("AHB EGLImage: not supported (buf=%d img=%d oes_ext=%d oes_img=%d)",
             has_native_buf, has_img_native, has_oes_ext, has_oes_img);
        return;
    }

    r->pfn_eglGetNativeClientBufferANDROID =
        (PFN_eglGetNativeClientBufferANDROID_t)eglGetProcAddress("eglGetNativeClientBufferANDROID");
    r->pfn_eglCreateImageKHR =
        (PFN_eglCreateImageKHR_t)eglGetProcAddress("eglCreateImageKHR");
    r->pfn_eglDestroyImageKHR =
        (PFN_eglDestroyImageKHR_t)eglGetProcAddress("eglDestroyImageKHR");
    r->pfn_glEGLImageTargetTexture2DOES =
        (PFN_glEGLImageTargetTexture2DOES_t)eglGetProcAddress("glEGLImageTargetTexture2DOES");

    if (r->pfn_eglGetNativeClientBufferANDROID && r->pfn_eglCreateImageKHR &&
        r->pfn_eglDestroyImageKHR && r->pfn_glEGLImageTargetTexture2DOES) {
        r->has_egl_image_support = 1;
        LOGI("AHB EGLImage zero-copy: SUPPORTED");
    } else {
        LOGW("AHB EGLImage: extensions found but function pointers unavailable");
    }
}
#endif

static int egl_init(RendererState *r, ANativeWindow *window) {

    r->display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (r->display == EGL_NO_DISPLAY) {
        LOGE("eglGetDisplay failed");
        return 0;
    }

    EGLint major, minor;
    if (!eglInitialize(r->display, &major, &minor)) {
        LOGE("eglInitialize failed");
        return 0;
    }
    LOGI("EGL %d.%d initialized", major, minor);

    const EGLint config_attribs[] = {
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_NONE
    };

    EGLint num_configs;
    if (!eglChooseConfig(r->display, config_attribs, &r->config, 1, &num_configs) ||
        num_configs == 0) {
        LOGE("eglChooseConfig failed");
        return 0;
    }

    r->surface = eglCreateWindowSurface(r->display, r->config, window, NULL);
    if (r->surface == EGL_NO_SURFACE) {
        LOGE("eglCreateWindowSurface failed");
        return 0;
    }

    const EGLint ctx3_attribs[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    const EGLint ctx2_attribs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };

    r->context = eglCreateContext(r->display, r->config, EGL_NO_CONTEXT, ctx3_attribs);
    if (r->context != EGL_NO_CONTEXT) {
        r->gles3_enabled = 1;
        LOGI("GLES 3.0 context created — PBO async upload enabled");
    } else {
        r->context = eglCreateContext(r->display, r->config, EGL_NO_CONTEXT, ctx2_attribs);
        if (r->context == EGL_NO_CONTEXT) {
            LOGE("eglCreateContext failed for both GLES 3.0 and 2.0");
            return 0;
        }
        LOGI("GLES 2.0 context created (GLES3 unavailable on this device)");
    }

    if (!eglMakeCurrent(r->display, r->surface, r->surface, r->context)) {
        LOGE("eglMakeCurrent failed");
        return 0;
    }

    eglSwapInterval(r->display, 0);

    return 1;
}

static void egl_destroy(RendererState *r) {
    if (r->display != EGL_NO_DISPLAY) {
        eglMakeCurrent(r->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (r->context != EGL_NO_CONTEXT) eglDestroyContext(r->display, r->context);
        if (r->surface != EGL_NO_SURFACE) eglDestroySurface(r->display, r->surface);
        eglTerminate(r->display);
    }
    r->display = EGL_NO_DISPLAY;
    r->surface = EGL_NO_SURFACE;
    r->context = EGL_NO_CONTEXT;
}

static int gl_init(RendererState *r) {

    GLuint vs = compile_shader(GL_VERTEX_SHADER, vertex_shader_src);
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fragment_shader_src);
    if (!vs || !fs) {
        if (vs) glDeleteShader(vs);
        if (fs) glDeleteShader(fs);
        return 0;
    }

    r->program = glCreateProgram();
    glAttachShader(r->program, vs);
    glAttachShader(r->program, fs);
    glBindAttribLocation(r->program, 0, "aPos");
    glBindAttribLocation(r->program, 1, "aTexCoord");
    glLinkProgram(r->program);
    glDeleteShader(fs);

    GLint ok;
    glGetProgramiv(r->program, GL_LINK_STATUS, &ok);
    if (!ok) {
        LOGE("Program link failed");
        glDeleteShader(vs);
        glDeleteProgram(r->program);
        r->program = 0;
        return 0;
    }

    r->loc_pos = 0;
    r->loc_tex = 1;

    glGenBuffers(1, &r->vbo);
    glBindBuffer(GL_ARRAY_BUFFER, r->vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(quad_vertices), quad_vertices, GL_STATIC_DRAW);

    glGenTextures(1, &r->texture);
    glBindTexture(GL_TEXTURE_2D, r->texture);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

#if __ANDROID_API__ >= 26

    {
        GLuint fs_ext = compile_shader(GL_FRAGMENT_SHADER, fragment_shader_ext_src);
        if (fs_ext) {
            r->program_ext = glCreateProgram();
            glAttachShader(r->program_ext, vs);
            glAttachShader(r->program_ext, fs_ext);
            glBindAttribLocation(r->program_ext, 0, "aPos");
            glBindAttribLocation(r->program_ext, 1, "aTexCoord");
            glLinkProgram(r->program_ext);
            glDeleteShader(fs_ext);

            GLint ext_ok;
            glGetProgramiv(r->program_ext, GL_LINK_STATUS, &ext_ok);
            if (!ext_ok) {
                LOGW("External OES program link failed — AHB path unavailable");
                glDeleteProgram(r->program_ext);
                r->program_ext = 0;
            } else {
                glGenTextures(1, &r->texture_ext);
                glBindTexture(GL_TEXTURE_EXTERNAL_OES, r->texture_ext);
                glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            }
        }
        probe_egl_extensions(r);
        if (!r->program_ext) r->has_egl_image_support = 0;
    }
#endif

    glDeleteShader(vs);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);

    if (r->gles3_enabled) {
        glGenBuffers(2, r->pbo);
        LOGI("GLES3 double-PBO allocated (async GPU upload path)");
    }

    LOGI("GL init: AHB EGLImage %s | GLES3 PBO %s",
#if __ANDROID_API__ >= 26
         r->has_egl_image_support ? "supported" : "unavailable",
#else
         "N/A (API<26)",
#endif
         r->gles3_enabled ? "active" : "unavailable"
    );

    return 1;
}

static void gl_destroy(RendererState *r) {
    if (r->program) { glDeleteProgram(r->program); r->program = 0; }
    if (r->texture) { glDeleteTextures(1, &r->texture); r->texture = 0; }
    if (r->vbo) { glDeleteBuffers(1, &r->vbo); r->vbo = 0; }
    if (r->gles3_enabled && (r->pbo[0] || r->pbo[1])) {
        glDeleteBuffers(2, r->pbo);
        r->pbo[0] = r->pbo[1] = 0;
        r->pbo_size = 0;
    }
#if __ANDROID_API__ >= 26
    if (r->egl_image != EGL_NO_IMAGE_KHR && r->pfn_eglDestroyImageKHR) {
        r->pfn_eglDestroyImageKHR(r->display, r->egl_image);
        r->egl_image = EGL_NO_IMAGE_KHR;
    }
    if (r->texture_ext) { glDeleteTextures(1, &r->texture_ext); r->texture_ext = 0; }
    if (r->program_ext) { glDeleteProgram(r->program_ext); r->program_ext = 0; }
    r->ahb_mode = 0;
#endif
}

int renderer_init(RendererState *r, ANativeWindow *window, int width, int height) {
    if (!r) return 0;

    r->window = window;
    if (window) ANativeWindow_acquire(window);
    r->width = width;
    r->height = height;

    if (!egl_init(r, window)) {
        LOGE("EGL initialization failed");
        // egl_init may have created the surface/context before failing —
        // tear them down or they leak on every failed (re)attach.
        egl_destroy(r);
        if (r->window) { ANativeWindow_release(r->window); r->window = NULL; }
        return 0;
    }

    if (!gl_init(r)) {
        LOGE("GL initialization failed");
        egl_destroy(r);
        if (r->window) { ANativeWindow_release(r->window); r->window = NULL; }
        return 0;
    }

    r->initialized = 1;
    r->gl_thread = pthread_self();
    r->gl_thread_set = 1;
    LOGI("Renderer initialized %dx%d", width, height);
    return 1;
}

void renderer_set_surface(RendererState *r, ANativeWindow *window, int width, int height) {
    if (!r) return;
    pthread_mutex_lock(&r->lock);

    // First surface attach: EGL/GL were never brought up (nativeInit only
    // creates the state). Initialize now on the caller (render) thread.
    if (!r->initialized && window) {
        if (!renderer_init(r, window, width, height)) {
            pthread_mutex_unlock(&r->lock);
            return;
        }
        // renderer_init acquired its own reference; the swap below releases
        // r->window (the same pointer) and re-acquires — net balance kept.
    }

    if (r->surface != EGL_NO_SURFACE && r->display != EGL_NO_DISPLAY) {
        eglMakeCurrent(r->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(r->display, r->surface);
        r->surface = EGL_NO_SURFACE;
    }

    if (r->window) {
        ANativeWindow_release(r->window);
    }
    r->window = window;
    r->width = width;
    r->height = height;

    if (window && r->initialized) {
        ANativeWindow_acquire(window);
        r->surface = eglCreateWindowSurface(r->display, r->config, window, NULL);
        if (r->surface != EGL_NO_SURFACE) {
            eglMakeCurrent(r->display, r->surface, r->surface, r->context);
            glViewport(0, 0, width, height);
        } else {
            LOGE("eglCreateWindowSurface failed on surface change");
        }
    }

    pthread_mutex_unlock(&r->lock);
}

void renderer_detach_surface(RendererState *r) {
    if (!r) return;
    pthread_mutex_lock(&r->lock);

    if (r->surface != EGL_NO_SURFACE && r->display != EGL_NO_DISPLAY) {
        eglMakeCurrent(r->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(r->display, r->surface);
        r->surface = EGL_NO_SURFACE;
    }

    if (r->window) {
        ANativeWindow_release(r->window);
        r->window = NULL;
    }

    pthread_mutex_unlock(&r->lock);
}

int renderer_draw(RendererState *r) {
    if (!r) return 0;

    // Hold the lock across the WHOLE draw incl. eglSwapBuffers: surface
    // teardown (renderer_detach_surface) runs under the same lock, so the
    // surface can no longer be destroyed between the check and the swap.
    pthread_mutex_lock(&r->lock);

    if (!r->initialized || r->surface == EGL_NO_SURFACE || !r->frame_new) {
        pthread_mutex_unlock(&r->lock);
        return 0;
    }

    // Another thread may have released our context (legacy cleanup paths);
    // GL calls without a current context silently no-op → black frames.
    if (eglGetCurrentContext() != r->context) {
        if (!eglMakeCurrent(r->display, r->surface, r->surface, r->context)) {
            pthread_mutex_unlock(&r->lock);
            return 0;
        }
    }

#if __ANDROID_API__ >= 26
    // Deferred EGLImage teardown from the recv thread — we are the context
    // owner here, so the delete actually takes effect.
    if (r->gl_image_destroy_pending) {
        r->gl_image_destroy_pending = 0;
        if (r->egl_image != EGL_NO_IMAGE_KHR && r->pfn_eglDestroyImageKHR) {
            r->pfn_eglDestroyImageKHR(r->display, r->egl_image);
            r->egl_image = EGL_NO_IMAGE_KHR;
        }
    }
#endif

    if (r->frame_skip_count > 0) {
        if (r->frame_skip_counter < r->frame_skip_count) {
            r->frame_skip_counter++;
            pthread_mutex_unlock(&r->lock);
            return 0;
        }
        r->frame_skip_counter = 0;
    }

    GLuint active_program;
    GLenum active_target;
    GLuint active_texture;

    r->frame_new = 0;

#if __ANDROID_API__ >= 26
    if (r->ahb_mode) {

        r->frame_dirty = 0;
        active_program = r->program_ext;
        active_target  = GL_TEXTURE_EXTERNAL_OES;
        active_texture = r->texture_ext;
    } else
#endif
    {
        if (r->frame_dirty && r->frame_ptr) {
            if (r->gles3_enabled) {

                GLuint cur_pbo = r->pbo[r->pbo_index];
                size_t size    = (size_t)r->frame_width * r->frame_height * 4;

                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, cur_pbo);
                if (size != r->pbo_size) {

                    glBufferData(GL_PIXEL_UNPACK_BUFFER, (GLsizeiptr)size,
                                 NULL, GL_STREAM_DRAW);
                    r->pbo_size = size;
                }
                void *pbo_ptr = glMapBufferRange(
                    GL_PIXEL_UNPACK_BUFFER, 0, (GLsizeiptr)size,
                    GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT |
                    GL_MAP_UNSYNCHRONIZED_BIT);
                int uploaded = 0;
                if (pbo_ptr) {
                    memcpy(pbo_ptr, r->frame_ptr, size);
                    if (glUnmapBuffer(GL_PIXEL_UNPACK_BUFFER)) {
                        glBindTexture(GL_TEXTURE_2D, r->texture);
                        if (r->frame_width == r->tex_width &&
                            r->frame_height == r->tex_height) {
                            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0,
                                            r->frame_width, r->frame_height,
                                            GL_RGBA, GL_UNSIGNED_BYTE, NULL);
                        } else {
                            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA,
                                         r->frame_width, r->frame_height, 0,
                                         GL_RGBA, GL_UNSIGNED_BYTE, NULL);
                            r->tex_width  = r->frame_width;
                            r->tex_height = r->frame_height;
                        }
                        uploaded = 1;
                    }
                }
                glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
                if (!uploaded) {
                    // Map failed (or buffer contents lost) — uploading from
                    // the PBO would draw undefined pixels. Direct upload.
                    glBindTexture(GL_TEXTURE_2D, r->texture);
                    if (r->frame_width == r->tex_width &&
                        r->frame_height == r->tex_height) {
                        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0,
                                        r->frame_width, r->frame_height,
                                        GL_RGBA, GL_UNSIGNED_BYTE, r->frame_ptr);
                    } else {
                        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA,
                                     r->frame_width, r->frame_height, 0,
                                     GL_RGBA, GL_UNSIGNED_BYTE, r->frame_ptr);
                        r->tex_width  = r->frame_width;
                        r->tex_height = r->frame_height;
                    }
                }
                r->pbo_index = 1 - r->pbo_index;
            } else {

                glBindTexture(GL_TEXTURE_2D, r->texture);
                if (r->frame_width == r->tex_width &&
                    r->frame_height == r->tex_height) {
                    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0,
                                    r->frame_width, r->frame_height,
                                    GL_RGBA, GL_UNSIGNED_BYTE, r->frame_ptr);
                } else {
                    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA,
                                 r->frame_width, r->frame_height, 0,
                                 GL_RGBA, GL_UNSIGNED_BYTE, r->frame_ptr);
                    r->tex_width  = r->frame_width;
                    r->tex_height = r->frame_height;
                }
            }
            r->frame_dirty = 0;
        }
        active_program = r->program;
        active_target  = GL_TEXTURE_2D;
        active_texture = r->texture;
    }

    if (!r->has_first_frame) {
        pthread_mutex_unlock(&r->lock);
        return 0;
    }

    if (!r->render_mode_logged) {
        r->render_mode_logged = 1;
#if __ANDROID_API__ >= 26
        if (r->ahb_mode)
            LOGI("Render path: AHB_EGLIMAGE (zero-copy)");
        else if (r->gles3_enabled)
            LOGI("Render path: PBO_ASYNC (GLES3 double-PBO, async GPU DMA)");
        else
#endif
            LOGI("Render path: DIRECT_SHM (GLES2, glTexSubImage2D sync)");
    }

    glClear(GL_COLOR_BUFFER_BIT);
    glUseProgram(active_program);

    glBindBuffer(GL_ARRAY_BUFFER, r->vbo);
    glEnableVertexAttribArray(r->loc_pos);
    glVertexAttribPointer(r->loc_pos, 2, GL_FLOAT, GL_FALSE, 16, (void*)0);
    glEnableVertexAttribArray(r->loc_tex);
    glVertexAttribPointer(r->loc_tex, 2, GL_FLOAT, GL_FALSE, 16, (void*)8);

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(active_target, active_texture);

    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

    eglSwapBuffers(r->display, r->surface);

    pthread_mutex_unlock(&r->lock);
    return 1;
}

int renderer_has_first_frame(RendererState *r) {
    return r ? r->has_first_frame : 0;
}

void renderer_set_frame_skip(RendererState *r, int skip_count) {
    if (!r) return;
    r->frame_skip_count = skip_count;
    r->frame_skip_counter = 0;
    LOGI("Frame skip set to %d (effective fps: ~%d)",
         skip_count, skip_count > 0 ? 60 / (skip_count + 1) : 60);
}

void renderer_set_frame(RendererState *r, const uint8_t *data, int width, int height) {
    if (!r) return;
    pthread_mutex_lock(&r->lock);

    r->frame_ptr    = data;
    r->frame_width  = width;
    r->frame_height = height;
    r->frame_dirty  = 1;
    r->has_first_frame = 1;
    r->frame_new    = 1;

    pthread_mutex_unlock(&r->lock);
}

void renderer_invalidate_frame(RendererState *r) {
    if (!r) return;
    pthread_mutex_lock(&r->lock);
    r->frame_ptr = NULL;
    r->frame_dirty = 0;
#if __ANDROID_API__ >= 26
    r->ahb_mode = 0;

    // This runs on the recv thread. Making the context current HERE would
    // steal it from the render thread (an EGL context is current on at most
    // one thread) and silently break every subsequent draw. Defer the
    // EGLImage delete to the GL thread's next draw instead.
    if (r->egl_image != EGL_NO_IMAGE_KHR) {
        if (r->gl_thread_set && pthread_equal(pthread_self(), r->gl_thread) &&
            r->pfn_eglDestroyImageKHR) {
            r->pfn_eglDestroyImageKHR(r->display, r->egl_image);
            r->egl_image = EGL_NO_IMAGE_KHR;
        } else {
            r->gl_image_destroy_pending = 1;
        }
    }
#endif
    pthread_mutex_unlock(&r->lock);
}

#if __ANDROID_API__ >= 26
int renderer_set_ahb(RendererState *r, AHardwareBuffer *ahb) {
    if (!r || !ahb) return 0;

    // Runs on the recv thread. Hold the draw lock across the whole bind so
    // it can't race renderer_draw, and release the context afterwards so
    // the render thread can make it current again.
    pthread_mutex_lock(&r->lock);
    if (!r->initialized || !r->has_egl_image_support ||
        r->surface == EGL_NO_SURFACE || r->context == EGL_NO_CONTEXT) {
        pthread_mutex_unlock(&r->lock);
        return 0;
    }

    int made_current = 0;
    if (eglGetCurrentContext() != r->context) {
        if (!eglMakeCurrent(r->display, r->surface, r->surface, r->context)) {
            LOGW("renderer_set_ahb: cannot make context current");
            pthread_mutex_unlock(&r->lock);
            return 0;
        }
        made_current = 1;
    }

    int ok = 0;
    if (r->egl_image != EGL_NO_IMAGE_KHR) {
        r->pfn_eglDestroyImageKHR(r->display, r->egl_image);
        r->egl_image = EGL_NO_IMAGE_KHR;
    }

    EGLClientBuffer client_buf = r->pfn_eglGetNativeClientBufferANDROID(ahb);
    if (!client_buf) {
        LOGW("eglGetNativeClientBufferANDROID failed");
        goto out;
    }

    const EGLint attrs[] = { EGL_NONE };
    EGLImageKHR image = r->pfn_eglCreateImageKHR(
        r->display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client_buf, attrs);
    if (image == EGL_NO_IMAGE_KHR) {
        LOGW("eglCreateImageKHR failed for AHB");
        goto out;
    }

    glBindTexture(GL_TEXTURE_EXTERNAL_OES, r->texture_ext);
    r->pfn_glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES, (GLeglImageOES)image);

    GLenum err = glGetError();
    if (err != GL_NO_ERROR) {
        LOGW("glEGLImageTargetTexture2DOES failed: 0x%x", err);
        r->pfn_eglDestroyImageKHR(r->display, image);
        goto out;
    }

    r->egl_image = image;
    r->ahb_mode        = 1;
    r->frame_ptr       = NULL;
    r->has_first_frame = 1;
    r->frame_dirty     = 1;
    r->frame_new       = 1;
    r->render_mode_logged = 0;
    ok = 1;

out:
    if (made_current) {
        eglMakeCurrent(r->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }
    pthread_mutex_unlock(&r->lock);

    if (ok) {
        AHardwareBuffer_Desc desc;
        AHardwareBuffer_describe(ahb, &desc);
        LOGI("AHB EGLImage bound: %ux%u (zero-copy active)", desc.width, desc.height);
    }
    return ok;
}

int renderer_has_ahb_support(RendererState *r) {
    return r ? r->has_egl_image_support : 0;
}
#endif

int renderer_is_frame_pending(RendererState *r) {
    return r ? r->frame_new : 0;
}

void renderer_destroy(RendererState *r) {
    if (!r) return;

    // Stop new draws first, then take the lock so an in-flight draw (which
    // holds the lock through eglSwapBuffers) finishes before teardown.
    pthread_mutex_lock(&r->lock);
    r->initialized = 0;
    r->frame_ptr = NULL;
    r->has_first_frame = 0;
    r->frame_new = 0;

    // GL/EGL objects must be deleted on the thread whose context is
    // current. If this thread has no current context (teardown called from
    // a different thread), make ours current for the cleanup — otherwise
    // every glDelete*/eglDestroy* silently fails and leaks GPU resources.
    if (r->display != EGL_NO_DISPLAY &&
        eglGetCurrentContext() != r->context &&
        r->context != EGL_NO_CONTEXT) {
        eglMakeCurrent(r->display, r->surface, r->surface, r->context);
    }
    if (eglGetCurrentContext() == r->context && r->context != EGL_NO_CONTEXT) {
        gl_destroy(r);
    } else {
        LOGW("renderer_destroy: context not current on this thread — GL objects left to context teardown");
    }
    egl_destroy(r);

    if (r->window) {
        ANativeWindow_release(r->window);
        r->window = NULL;
    }

    pthread_mutex_unlock(&r->lock);
    pthread_mutex_destroy(&r->lock);

    free(r);
    LOGI("Renderer destroyed");
}
