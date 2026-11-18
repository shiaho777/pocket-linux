#include <android/log.h>
#include <android/native_window.h>
#include <arm_neon.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#include <EGL/egl.h>
#include <GLES2/gl2.h>

#define LOG_TAG "FastPresent"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Root-draw site in the 2026-10-27 arm64 libXlorie (commit 6dfb8b4).
 * At the bl, x0/x19 is the renderer, x20 is the LorieBuffer, x28 is its
 * description. The description matches LorieBuffer_Desc. */
#define LORIE_ROOT_DRAW_BL 0xed780u
#define LORIE_DRAW_FN      0xecaf8u
#define LORIE_CAVE         0x2e0u
#define EXPECTED_BL       0x97fffcdeu

#define CURSOR_X    0x1184
#define CURSOR_Y    0x1188
#define CURSOR_XHOT 0x118c
#define CURSOR_YHOT 0x1190
#define CURSOR_W    0x1194
#define CURSOR_H    0x1198
#define CURSOR_BITS 0x119c
#define CURSOR_VIS  0x10119e
#define DAMAGE_FLAG 0x1148
#define LORIE_CLEAR_DAMAGE 0xed6f8u
#define EXPECTED_CLEAR     0x3829691fu

__attribute__((visibility("hidden"))) void *pocket_orig_draw;

__attribute__((naked, used))
void pocket_present_trampoline(void) {
    __asm__(
        "stp x29, x30, [sp, #-192]!\n"
        "stp x0, x1, [sp, #16]\n"
        "stp x2, x3, [sp, #160]\n"
        "stp q0, q1, [sp, #32]\n"
        "stp q2, q3, [sp, #64]\n"
        "stp q4, q5, [sp, #96]\n"
        "stp q6, q7, [sp, #128]\n"
        "mov x1, x20\n"
        "mov x2, x28\n"
        "bl pocket_cpu_present\n"
        "cbnz w0, 1f\n"
        "ldp x0, x1, [sp, #16]\n"
        "ldp x2, x3, [sp, #160]\n"
        "ldp q0, q1, [sp, #32]\n"
        "ldp q2, q3, [sp, #64]\n"
        "ldp q4, q5, [sp, #96]\n"
        "ldp q6, q7, [sp, #128]\n"
        "adrp x16, pocket_orig_draw\n"
        "ldr x16, [x16, :lo12:pocket_orig_draw]\n"
        "blr x16\n"
        "1:\n"
        "ldp x29, x30, [sp], #192\n"
        "ret\n"
    );
}

static volatile int g_fast;
static int g_detached;
static int g_logged;
static int g_posts;
static int g_see_damage;
static int g_full_since_damage;
static int g_nfull;
static int g_npart;
static int g_nskip;
static int g_tex_dropped;
static int g_have_sig;
static uint32_t g_sig;
typedef void (*deltex_fn)(int, const unsigned *);
static deltex_fn real_deltex;

typedef struct { int32_t left, top, right, bottom; } WinRect;
static WinRect g_trail[3];
static int g_trail_n;
static int g_geom_w;
static int g_geom_h;
static ANativeWindow *g_window;
static EGLDisplay g_dpy;
static EGLConfig g_cfg;

typedef struct AHardwareBuffer AHardwareBuffer;
typedef struct {
    uint32_t width;
    uint32_t height;
    uint32_t layers;
    uint32_t format;
    uint64_t usage;
    uint32_t stride;
    uint32_t rfu0;
    uint64_t rfu1;
} AhbDesc;

typedef int (*ahb_lock_fn)(AHardwareBuffer *, uint64_t, int32_t, const void *, void **);
typedef void (*ahb_describe_fn)(const AHardwareBuffer *, AhbDesc *);
typedef int (*ahb_unlock_fn)(AHardwareBuffer *, int32_t *);
typedef EGLSurface (*create_window_fn)(EGLDisplay, EGLConfig, void *, const int *);
typedef EGLBoolean (*swap_fn)(EGLDisplay, EGLSurface);
typedef void (*clear_fn)(unsigned);
typedef void (*draw_arrays_fn)(unsigned, int, int);
typedef void (*texsub_fn)(unsigned, int, int, int, int, int, unsigned, unsigned, const void *);
typedef void *(*sync_create_fn)(void *, unsigned, const int *);
typedef int (*sync_wait_fn)(void *, void *, int, uint64_t);
typedef unsigned (*sync_destroy_fn)(void *, void *);
typedef void (*flush_fn)(void);
typedef void (*enable_fn)(unsigned);
typedef void (*clear_color_fn)(float, float, float, float);
typedef void (*scissor_fn)(int, int, int, int);
typedef void (*bind_fn)(unsigned, unsigned);
typedef void (*texparam_fn)(unsigned, unsigned, int);
typedef void (*teximage_fn)(unsigned, int, int, int, int, int, unsigned, unsigned, const void *);
typedef void (*use_fn)(unsigned);
typedef void (*attrib_fn)(unsigned, int, unsigned, unsigned char, int, const void *);
typedef void (*blend_fn)(unsigned, unsigned);
typedef unsigned (*geterr_fn)(void);

static ahb_lock_fn p_ahb_lock;
static ahb_describe_fn p_ahb_describe;
static ahb_unlock_fn p_ahb_unlock;
static create_window_fn real_create_window;
static swap_fn real_swap;
static clear_fn real_clear;
static draw_arrays_fn real_draw_arrays;
static texsub_fn real_texsub;
static sync_create_fn real_sync_create;
static sync_wait_fn real_sync_wait;
static sync_destroy_fn real_sync_destroy;
static flush_fn real_flush;
static enable_fn real_enable;
static enable_fn real_disable;
static clear_color_fn real_clear_color;
static scissor_fn real_scissor;
static scissor_fn real_viewport;
static bind_fn real_bind;
static texparam_fn real_texparam;
static teximage_fn real_teximage;
static use_fn real_active;
static use_fn real_use;
static use_fn real_enable_attrib;
static attrib_fn real_attrib;
static blend_fn real_blend;
static geterr_fn real_geterr;

static void *lorie_base(void) {
    FILE *f = fopen("/proc/self/maps", "r");
    if (!f) return NULL;
    char line[512];
    void *base = NULL;
    while (fgets(line, sizeof line, f)) {
        unsigned long start, end, off;
        char perm[8];
        if (sscanf(line, "%lx-%lx %7s %lx", &start, &end, perm, &off) != 4)
            continue;
        if (off == 0 && strstr(line, "libXlorie.so")) {
            base = (void *) start;
            break;
        }
    }
    fclose(f);
    return base;
}

static int protect(void *addr, size_t len, int prot) {
    long page = sysconf(_SC_PAGESIZE);
    uintptr_t p = (uintptr_t) addr & ~(uintptr_t) (page - 1);
    uintptr_t e = ((uintptr_t) addr + len + page - 1) & ~(uintptr_t) (page - 1);
    if (mprotect((void *) p, e - p, prot) != 0) {
        LOGE("mprotect %p %d failed: %s", addr, prot, strerror(errno));
        return 0;
    }
    return 1;
}

static int poke(void *addr, const void *src, size_t len) {
    if (protect(addr, len, PROT_READ | PROT_WRITE | PROT_EXEC)) {
        memcpy(addr, src, len);
        __builtin___clear_cache((char *) addr, (char *) addr + len);
        return 1;
    }
    int fd = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        LOGE("open /proc/self/mem: %s", strerror(errno));
        return 0;
    }
    ssize_t n = pwrite(fd, src, len, (off_t) (uintptr_t) addr);
    close(fd);
    if (n != (ssize_t) len) {
        LOGE("pwrite code %p: %s", addr, n < 0 ? strerror(errno) : "short");
        return 0;
    }
    __builtin___clear_cache((char *) addr, (char *) addr + len);
    return 1;
}

static void *got_slot(void *base, const char *name) {
    Elf64_Ehdr *eh = base;
    Elf64_Phdr *ph = (Elf64_Phdr *) ((char *) base + eh->e_phoff);
    Elf64_Dyn *dyn = NULL;
    for (int i = 0; i < eh->e_phnum; i++) {
        if (ph[i].p_type == PT_DYNAMIC) {
            dyn = (Elf64_Dyn *) ((char *) base + ph[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return NULL;
    Elf64_Sym *sym = NULL;
    const char *str = NULL;
    Elf64_Rela *rela = NULL;
    size_t rela_sz = 0;
    for (Elf64_Dyn *d = dyn; d->d_tag != DT_NULL; d++) {
        if (d->d_tag == DT_SYMTAB) sym = (Elf64_Sym *) ((char *) base + d->d_un.d_ptr);
        else if (d->d_tag == DT_STRTAB) str = (char *) base + d->d_un.d_ptr;
        else if (d->d_tag == DT_JMPREL) rela = (Elf64_Rela *) ((char *) base + d->d_un.d_ptr);
        else if (d->d_tag == DT_PLTRELSZ) rela_sz = d->d_un.d_val;
    }
    if (!sym || !str || !rela) return NULL;
    size_t n = rela_sz / sizeof(Elf64_Rela);
    for (size_t i = 0; i < n; i++) {
        uint32_t idx = ELF64_R_SYM(rela[i].r_info);
        const char *s = str + sym[idx].st_name;
        if (strcmp(s, name) == 0)
            return (char *) base + rela[i].r_offset;
    }
    return NULL;
}

static int hook_got(void *base, const char *name, void *fn) {
    void **slot = got_slot(base, name);
    if (!slot) {
        LOGE("missing symbol %s", name);
        return 0;
    }
    if (!protect(slot, sizeof(void *), PROT_READ | PROT_WRITE))
        return 0;
    *slot = fn;
    return 1;
}

static EGLSurface hook_create_window(EGLDisplay dpy, EGLConfig config, void *win, const int *attr) {
    g_dpy = dpy;
    g_cfg = config;
    if (win && win != g_window) {
        if (g_window) ANativeWindow_release(g_window);
        g_window = win;
        ANativeWindow_acquire(g_window);
    }
    return real_create_window(dpy, config, win, attr);
}

static void hook_clear(unsigned mask) {
    if (g_fast) return;
    real_clear(mask);
}

static void hook_draw_arrays(unsigned mode, int first, int count) {
    if (g_fast) return;
    real_draw_arrays(mode, first, count);
}

static void hook_texsub(unsigned target, int level, int x, int y, int w, int h,
                        unsigned fmt, unsigned type, const void *pixels) {
    if (g_fast) return;
    real_texsub(target, level, x, y, w, h, fmt, type, pixels);
}

static EGLBoolean hook_swap(EGLDisplay dpy, EGLSurface sfc) {
    if (g_fast) return EGL_TRUE;
    return real_swap(dpy, sfc);
}

/* After the window is taken over, the rest of redraw still waits on a GPU
 * fence. That wait never finishes once the window surface is gone, and it
 * holds the server lock, so the guest never paints. Skip it. */
static void *hook_sync_create(void *dpy, unsigned type, const int *attr) {
    if (g_fast) return NULL;
    return real_sync_create(dpy, type, attr);
}

static int hook_sync_wait(void *dpy, void *sync, int flags, uint64_t timeout) {
    if (g_fast || !sync) return 0x30F6;
    return real_sync_wait(dpy, sync, flags, timeout);
}

static unsigned hook_sync_destroy(void *dpy, void *sync) {
    if (g_fast || !sync) return 1;
    return real_sync_destroy(dpy, sync);
}

static void hook_flush(void) {
    if (g_fast) return;
    real_flush();
}

static void hook_enable(unsigned cap) {
    if (g_fast) return;
    real_enable(cap);
}

static void hook_disable(unsigned cap) {
    if (g_fast) return;
    real_disable(cap);
}

static void hook_clear_color(float r, float g, float b, float a) {
    if (g_fast) return;
    real_clear_color(r, g, b, a);
}

static void hook_scissor(int x, int y, int w, int h) {
    if (g_fast) return;
    real_scissor(x, y, w, h);
}

static void hook_viewport(int x, int y, int w, int h) {
    if (g_fast) return;
    real_viewport(x, y, w, h);
}

static void hook_bind(unsigned target, unsigned id) {
    if (g_fast) return;
    real_bind(target, id);
}

static void hook_texparam(unsigned target, unsigned name, int param) {
    if (g_fast) return;
    real_texparam(target, name, param);
}

static void hook_teximage(unsigned target, int level, int internal, int w, int h, int border,
                          unsigned fmt, unsigned type, const void *pixels) {
    if (g_fast) return;
    real_teximage(target, level, internal, w, h, border, fmt, type, pixels);
}

static void hook_active(unsigned unit) {
    if (g_fast) return;
    real_active(unit);
}

static void hook_use(unsigned program) {
    if (g_fast) return;
    real_use(program);
}

static void hook_enable_attrib(unsigned index) {
    if (g_fast) return;
    real_enable_attrib(index);
}

static void hook_attrib(unsigned index, int size, unsigned type, unsigned char norm, int stride, const void *ptr) {
    if (g_fast) return;
    real_attrib(index, size, type, norm, stride, ptr);
}

static void hook_blend(unsigned sfactor, unsigned dfactor) {
    if (g_fast) return;
    real_blend(sfactor, dfactor);
}

static unsigned hook_geterr(void) {
    if (g_fast) return 0;
    return real_geterr();
}

static void copy_row_rgba(uint8_t *d, const uint8_t *s, int n) {
    int i = 0;
    for (; i + 16 <= n; i += 16) {
        uint8x16x4_t p = vld4q_u8(s + (size_t) i * 4);
        p.val[3] = vdupq_n_u8(255);
        vst4q_u8(d + (size_t) i * 4, p);
    }
    for (; i < n; i++) {
        d[i * 4 + 0] = s[i * 4 + 0];
        d[i * 4 + 1] = s[i * 4 + 1];
        d[i * 4 + 2] = s[i * 4 + 2];
        d[i * 4 + 3] = 255;
    }
}

static void copy_row_bgra(uint8_t *d, const uint8_t *s, int n) {
    int i = 0;
    for (; i + 16 <= n; i += 16) {
        uint8x16x4_t p = vld4q_u8(s + (size_t) i * 4);
        uint8x16x4_t o;
        o.val[0] = p.val[2];
        o.val[1] = p.val[1];
        o.val[2] = p.val[0];
        o.val[3] = vdupq_n_u8(255);
        vst4q_u8(d + (size_t) i * 4, o);
    }
    for (; i < n; i++) {
        d[i * 4 + 0] = s[i * 4 + 2];
        d[i * 4 + 1] = s[i * 4 + 1];
        d[i * 4 + 2] = s[i * 4 + 0];
        d[i * 4 + 3] = 255;
    }
}

static void blit_cursor(uint8_t *dst, int dstStride, int fw, int fh, void *state) {
    int32_t cw = *(int32_t *) ((char *) state + CURSOR_W);
    int32_t ch = *(int32_t *) ((char *) state + CURSOR_H);
    if (cw < 1 || ch < 1 || cw > 512 || ch > 512) return;
    if (*((uint8_t *) state + CURSOR_VIS) == 0) return;
    int32_t x = *(int32_t *) ((char *) state + CURSOR_X) - *(int32_t *) ((char *) state + CURSOR_XHOT);
    int32_t y = *(int32_t *) ((char *) state + CURSOR_Y) - *(int32_t *) ((char *) state + CURSOR_YHOT);
    if (x < -cw || y < -ch || x >= fw || y >= fh) return;
    const uint8_t *src = (const uint8_t *) state + CURSOR_BITS;
    for (int row = 0; row < ch; row++) {
        int dy = y + row;
        if (dy < 0 || dy >= fh) continue;
        uint8_t *d = dst + (size_t) dy * dstStride;
        const uint8_t *s = src + (size_t) row * cw * 4;
        for (int col = 0; col < cw; col++) {
            int dx = x + col;
            if (dx < 0 || dx >= fw) continue;
            uint8_t a = s[col * 4 + 3];
            if (a == 0) continue;
            uint8_t *p = d + dx * 4;
            if (a == 255) {
                p[0] = s[col * 4 + 0];
                p[1] = s[col * 4 + 1];
                p[2] = s[col * 4 + 2];
                p[3] = 255;
            } else {
                p[0] = (uint8_t) ((s[col * 4 + 0] * a + p[0] * (255 - a)) / 255);
                p[1] = (uint8_t) ((s[col * 4 + 1] * a + p[1] * (255 - a)) / 255);
                p[2] = (uint8_t) ((s[col * 4 + 2] * a + p[2] * (255 - a)) / 255);
                p[3] = 255;
            }
        }
    }
}

static void cursor_rect(void *state, int fw, int fh, WinRect *out) {
    out->left = out->top = out->right = out->bottom = 0;
    if (!state) return;
    int32_t cw = *(int32_t *) ((char *) state + CURSOR_W);
    int32_t ch = *(int32_t *) ((char *) state + CURSOR_H);
    if (cw < 1 || ch < 1 || cw > 512 || ch > 512) return;
    if (*((uint8_t *) state + CURSOR_VIS) == 0) return;
    int32_t x = *(int32_t *) ((char *) state + CURSOR_X) - *(int32_t *) ((char *) state + CURSOR_XHOT);
    int32_t y = *(int32_t *) ((char *) state + CURSOR_Y) - *(int32_t *) ((char *) state + CURSOR_YHOT);
    if (x >= fw || y >= fh || x + cw <= 0 || y + ch <= 0) return;
    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if (x + cw > fw) cw = fw - x;
    if (y + ch > fh) ch = fh - y;
    out->left = x;
    out->top = y;
    out->right = x + cw;
    out->bottom = y + ch;
}

static uint32_t cursor_sum(void *state) {
    int32_t cw = *(int32_t *) ((char *) state + CURSOR_W);
    int32_t ch = *(int32_t *) ((char *) state + CURSOR_H);
    if (cw < 1 || ch < 1 || cw > 512 || ch > 512) return 0;
    const uint32_t *p = (const uint32_t *) ((char *) state + CURSOR_BITS);
    uint32_t s = ((uint32_t) cw << 16) ^ (uint32_t) ch;
    int n = cw * ch;
    for (int i = 0; i < n; i++) s = s * 16777619u ^ p[i];
    s ^= *((uint8_t *) state + CURSOR_VIS);
    return s;
}

static WinRect rect_union(WinRect a, WinRect b) {
    if (a.right <= a.left || a.bottom <= a.top) return b;
    if (b.right <= b.left || b.bottom <= b.top) return a;
    WinRect u;
    u.left = a.left < b.left ? a.left : b.left;
    u.top = a.top < b.top ? a.top : b.top;
    u.right = a.right > b.right ? a.right : b.right;
    u.bottom = a.bottom > b.bottom ? a.bottom : b.bottom;
    return u;
}

static void remember_cursor(WinRect r) {
    g_trail[g_trail_n % 3] = r;
    g_trail_n++;
}

static void drop_gl_backing(void *buffer) {
    if (g_tex_dropped || !buffer) return;
    unsigned id = *(unsigned *) ((char *) buffer + 0x58);
    void *image = *(void **) ((char *) buffer + 0x60);
    if (!id && !image) return;
    if (id && real_deltex) {
        real_deltex(1, &id);
        *(unsigned *) ((char *) buffer + 0x58) = 0;
        if (real_flush) real_flush();
    }
    if (image) {
        unsigned (*destroy_image)(void *, void *) = dlsym(RTLD_DEFAULT, "eglDestroyImageKHR");
        if (destroy_image) destroy_image(eglGetCurrentDisplay(), image);
        *(void **) ((char *) buffer + 0x60) = NULL;
    }
    g_tex_dropped = 1;
    LOGI("released root texture id %u", id);
}

static uint32_t frame_sig(const uint8_t *src, int h, int stride) {
    uint64_t c = 0;
    for (int y = 0; y < h; y++) {
        const uint64_t *row = (const uint64_t *) (src + (size_t) y * stride);
        int n = stride >> 3;
        for (int i = 0; i < n; i++) {
            c ^= row[i];
            c = (c << 1) | (c >> 63);
        }
    }
    return (uint32_t) c ^ (uint32_t) (c >> 32);
}

static void copy_rect(uint8_t *dst, int dstStride, const uint8_t *src, int srcStride,
                      int swap_rb, WinRect r) {
    for (int y = r.top; y < r.bottom; y++) {
        uint8_t *d = dst + (size_t) y * dstStride + (size_t) r.left * 4;
        const uint8_t *s = src + (size_t) y * srcStride + (size_t) r.left * 4;
        int n = r.right - r.left;
        if (swap_rb) copy_row_bgra(d, s, n);
        else copy_row_rgba(d, s, n);
    }
}

static int copy_to_window(void *renderer, const uint8_t *src, int w, int h, int srcStride, int swap_rb, void *state, const WinRect *partial) {
    ANativeWindow *win = *(ANativeWindow **) ((char *) renderer + 0x30);
    if (!win) win = g_window;
    if (!win || !src || w < 16 || h < 16) return 0;
    if (g_geom_w != w || g_geom_h != h) {
        ANativeWindow_setBuffersGeometry(win, w, h, WINDOW_FORMAT_RGBA_8888);
        g_geom_w = w;
        g_geom_h = h;
    }
    ANativeWindow_Buffer buf;
    WinRect wanted;
    WinRect *dirty = NULL;
    if (partial && partial->right > partial->left && partial->bottom > partial->top) {
        wanted = *partial;
        dirty = &wanted;
    }
    int rc = ANativeWindow_lock(win, &buf, (ARect *) dirty);
    if (rc != 0 && !g_detached) {
        EGLDisplay dpy = eglGetCurrentDisplay();
        EGLContext ctx = eglGetCurrentContext();
        void *sfc = *(void **) ((char *) renderer + 0x18);
        void *fallback = *(void **) ((char *) renderer + 0x10);
        if (fallback && fallback != sfc && ctx &&
            eglMakeCurrent(dpy, fallback, fallback, ctx) == EGL_TRUE) {
            if (sfc) eglDestroySurface(dpy, sfc);
            *(void **) ((char *) renderer + 0x18) = fallback;
            g_detached = 1;
            rc = ANativeWindow_lock(win, &buf, (ARect *) dirty);
            LOGI("moved egl to fallback, window lock %d", rc);
        }
        if (rc != 0) {
            if (g_detached && real_create_window && g_dpy && g_cfg && g_window) {
                eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                EGLSurface restored = real_create_window(g_dpy, g_cfg, g_window, NULL);
                *(void **) ((char *) renderer + 0x18) = restored;
                if (restored && ctx)
                    eglMakeCurrent(dpy, restored, restored, ctx);
                g_detached = 0;
                g_geom_w = 0;
                LOGE("window lock stayed %d, restored GLES", rc);
            }
            return 0;
        }
    }
    if (rc != 0 || !buf.bits) {
        if (!g_logged) LOGE("ANativeWindow_lock %d", rc);
        return 0;
    }
    int dw = w < buf.width ? w : buf.width;
    int dh = h < buf.height ? h : buf.height;
    int dstStride = buf.stride * 4;
    int whole = !dirty || wanted.left <= 0 && wanted.top <= 0 &&
                            wanted.right >= dw && wanted.bottom >= dh;
    if (whole) {
        WinRect all = {0, 0, dw, dh};
        copy_rect((uint8_t *) buf.bits, dstStride, src, srcStride, swap_rb, all);
        g_nfull++;
    } else {
        if (wanted.left < 0) wanted.left = 0;
        if (wanted.top < 0) wanted.top = 0;
        if (wanted.right > dw) wanted.right = dw;
        if (wanted.bottom > dh) wanted.bottom = dh;
        copy_rect((uint8_t *) buf.bits, dstStride, src, srcStride, swap_rb, wanted);
        g_npart++;
    }
    if (state) blit_cursor((uint8_t *) buf.bits, dstStride, dw, dh, state);
    ANativeWindow_unlockAndPost(win);
    return whole ? 2 : 3;
}

int pocket_cpu_present(void *renderer, void *buffer, void *desc) {
    if (!renderer || !buffer) return 0;
    uint8_t type = *((uint8_t *) buffer + 0x15);
    uint8_t format = *((uint8_t *) buffer + 0x14);
    int w = desc ? *(int *) desc : 0;
    int h = desc ? *(int *) ((char *) desc + 4) : 0;
    int stridePx = desc ? *(int *) ((char *) desc + 8) : 0;
    const uint8_t *pixels = NULL;
    int locked = 0;
    AHardwareBuffer *ahb = NULL;
    if (type == 1 || type == 2) {
        pixels = *(const uint8_t **) ((char *) buffer + 0x28);
    } else if (type == 3) {
        ahb = *(AHardwareBuffer **) ((char *) buffer + 0x20);
        void *already = *(void **) ((char *) buffer + 0x38);
        if (already) {
            pixels = already;
        } else if (ahb && p_ahb_lock) {
            void *ptr = NULL;
            if (p_ahb_lock(ahb, 3, -1, NULL, &ptr) == 0 && ptr) {
                pixels = ptr;
                locked = 1;
                if (p_ahb_describe) {
                    AhbDesc d;
                    p_ahb_describe(ahb, &d);
                    if (d.stride > 0) stridePx = (int) d.stride;
                    if (w <= 0) w = (int) d.width;
                    if (h <= 0) h = (int) d.height;
                }
            }
        }
        if (!pixels)
            pixels = *(const uint8_t **) ((char *) buffer + 0x28);
    }
    if (!g_logged) {
        LOGI("buffer type %u format %u %dx%d stride %d pixels %p lock %d",
             type, format, w, h, stridePx, pixels, locked);
    }
    if (!pixels || w <= 0 || h <= 0 || stridePx <= 0) {
        if (locked && p_ahb_unlock) p_ahb_unlock(ahb, NULL);
        g_logged = 1;
        return 0;
    }
    void *state = *(void **) ((char *) renderer + 0x190);
    int damage = 1;
    if (g_see_damage && state) {
        damage = *((uint8_t *) state + DAMAGE_FLAG) != 0;
        *((uint8_t *) state + DAMAGE_FLAG) = 0;
    }
    int strideBytes = stridePx * 4;
    uint32_t sig = 0;
    int sig_known = 0;
    if (g_have_sig && (strideBytes & 7) == 0) {
        sig = frame_sig(pixels, h, strideBytes);
        sig_known = 1;
        if (sig == g_sig) damage = 0;
    }
    if (damage) {
        g_full_since_damage = 0;
        g_trail_n = 0;
    }
    WinRect now = {0, 0, 0, 0};
    uint32_t sum = 0;
    if (state) {
        cursor_rect(state, w, h, &now);
        sum = cursor_sum(state);
    }
    static uint32_t last_sum;
    static WinRect last_rect;
    int cursor_same = g_posts > 0 && sum == last_sum &&
                      now.left == last_rect.left && now.top == last_rect.top &&
                      now.right == last_rect.right && now.bottom == last_rect.bottom;
    if (!damage && cursor_same && g_full_since_damage >= 3) {
        g_nskip++;
        g_fast = 1;
        g_logged = 1;
        if (g_nskip == 1 || g_nskip == 40)
            LOGI("unchanged frame skipped, full %d partial %d skip %d", g_nfull, g_npart, g_nskip);
        if (locked && p_ahb_unlock) p_ahb_unlock(ahb, NULL);
        return 1;
    }
    WinRect box = now;
    int partial = !damage && g_see_damage && g_full_since_damage >= 3;
    if (partial) {
        int n = g_trail_n < 3 ? g_trail_n : 3;
        for (int i = 0; i < n; i++) box = rect_union(box, g_trail[i]);
        int area = (box.right - box.left) * (box.bottom - box.top);
        if (area <= 0 || area > w * h / 4) partial = 0;
    }
    struct timespec t0, t1;
    clock_gettime(CLOCK_MONOTONIC, &t0);
    /* X writes little-endian 0xAARRGGBB, so format 2 and 5 are both B,G,R in memory. */
    int kind = copy_to_window(renderer, pixels, w, h, strideBytes, format == 5 || format == 2,
                              state, partial ? &box : NULL);
    if (kind == 2 && (strideBytes & 7) == 0) {
        if (!sig_known) sig = frame_sig(pixels, h, strideBytes);
        g_sig = sig;
        g_have_sig = 1;
    }
    clock_gettime(CLOCK_MONOTONIC, &t1);
    if (locked && p_ahb_unlock) p_ahb_unlock(ahb, NULL);
    if (!kind) {
        g_logged = 1;
        return 0;
    }
    g_fast = 1;
    g_posts++;
    g_full_since_damage++;
    last_sum = sum;
    last_rect = now;
    remember_cursor(now);
    drop_gl_backing(buffer);
    if (g_posts == 1 || g_posts == 8 || g_posts == 40) {
        long us = (t1.tv_sec - t0.tv_sec) * 1000000L + (t1.tv_nsec - t0.tv_nsec) / 1000L;
        LOGI("posted #%d %s %dx%d in %ld us full %d partial %d skip %d",
             g_posts, kind == 3 ? "cursor" : "frame", w, h, us, g_nfull, g_npart, g_nskip);
    }
    g_logged = 1;
    return 1;
}

static int write_cave(void *base) {
    uint8_t cave[16];
    uint32_t ldr = 0x58000050u;
    uint32_t br = 0xD61F0200u;
    uint64_t dest = (uint64_t) (uintptr_t) pocket_present_trampoline;
    memcpy(cave, &ldr, 4);
    memcpy(cave + 4, &br, 4);
    memcpy(cave + 8, &dest, 8);
    void *cave_at = (char *) base + LORIE_CAVE;
    void *site = (char *) base + LORIE_ROOT_DRAW_BL;
    /* BL, not B: the tail of redraw (unlock, frame counter) has to run
     * after we return. A plain branch leaves x30 pointing at the previous call. */
    intptr_t delta = (intptr_t) cave_at - (intptr_t) site;
    uint32_t branch = 0x94000000u | ((uint32_t) (delta >> 2) & 0x03ffffffu);
    if (!poke(cave_at, cave, sizeof cave)) return 0;
    if (!poke(site, &branch, sizeof branch)) return 0;
    return 1;
}

void pocket_install_fast_present(void) {
    void *base = lorie_base();
    if (!base) {
        LOGE("libXlorie not mapped");
        return;
    }
    uint32_t bl = *(uint32_t *) ((char *) base + LORIE_ROOT_DRAW_BL);
    if (bl != EXPECTED_BL) {
        LOGE("root draw site is %08x, leaving GLES present", bl);
        return;
    }
    void *android = dlopen("libandroid.so", RTLD_NOW);
    p_ahb_lock = dlsym(android ? android : RTLD_DEFAULT, "AHardwareBuffer_lock");
    p_ahb_describe = dlsym(android ? android : RTLD_DEFAULT, "AHardwareBuffer_describe");
    p_ahb_unlock = dlsym(android ? android : RTLD_DEFAULT, "AHardwareBuffer_unlock");
    real_create_window = dlsym(RTLD_DEFAULT, "eglCreateWindowSurface");
    real_swap = dlsym(RTLD_DEFAULT, "eglSwapBuffers");
    real_clear = dlsym(RTLD_DEFAULT, "glClear");
    real_draw_arrays = dlsym(RTLD_DEFAULT, "glDrawArrays");
    real_texsub = dlsym(RTLD_DEFAULT, "glTexSubImage2D");
    real_sync_create = dlsym(RTLD_DEFAULT, "eglCreateSyncKHR");
    real_sync_wait = dlsym(RTLD_DEFAULT, "eglClientWaitSyncKHR");
    real_sync_destroy = dlsym(RTLD_DEFAULT, "eglDestroySyncKHR");
    real_flush = dlsym(RTLD_DEFAULT, "glFlush");
    real_enable = dlsym(RTLD_DEFAULT, "glEnable");
    real_disable = dlsym(RTLD_DEFAULT, "glDisable");
    real_clear_color = dlsym(RTLD_DEFAULT, "glClearColor");
    real_scissor = dlsym(RTLD_DEFAULT, "glScissor");
    real_viewport = dlsym(RTLD_DEFAULT, "glViewport");
    real_bind = dlsym(RTLD_DEFAULT, "glBindTexture");
    real_texparam = dlsym(RTLD_DEFAULT, "glTexParameteri");
    real_teximage = dlsym(RTLD_DEFAULT, "glTexImage2D");
    real_active = dlsym(RTLD_DEFAULT, "glActiveTexture");
    real_use = dlsym(RTLD_DEFAULT, "glUseProgram");
    real_enable_attrib = dlsym(RTLD_DEFAULT, "glEnableVertexAttribArray");
    real_attrib = dlsym(RTLD_DEFAULT, "glVertexAttribPointer");
    real_blend = dlsym(RTLD_DEFAULT, "glBlendFunc");
    real_geterr = dlsym(RTLD_DEFAULT, "glGetError");
    if (!real_create_window || !real_swap || !real_clear || !real_draw_arrays || !real_texsub ||
        !real_sync_create || !real_sync_wait || !real_sync_destroy || !real_flush ||
        !real_enable || !real_disable || !real_clear_color || !real_scissor || !real_viewport ||
        !real_bind || !real_texparam || !real_teximage || !real_active || !real_use ||
        !real_enable_attrib || !real_attrib || !real_blend || !real_geterr) {
        LOGE("dlsym present entry failed");
        return;
    }
    if (!hook_got(base, "eglCreateWindowSurface", hook_create_window) ||
        !hook_got(base, "eglSwapBuffers", hook_swap) ||
        !hook_got(base, "glClear", hook_clear) ||
        !hook_got(base, "glDrawArrays", hook_draw_arrays) ||
        !hook_got(base, "glTexSubImage2D", hook_texsub) ||
        !hook_got(base, "eglCreateSyncKHR", hook_sync_create) ||
        !hook_got(base, "eglClientWaitSyncKHR", hook_sync_wait) ||
        !hook_got(base, "eglDestroySyncKHR", hook_sync_destroy) ||
        !hook_got(base, "glFlush", hook_flush) ||
        !hook_got(base, "glEnable", hook_enable) ||
        !hook_got(base, "glDisable", hook_disable) ||
        !hook_got(base, "glClearColor", hook_clear_color) ||
        !hook_got(base, "glScissor", hook_scissor) ||
        !hook_got(base, "glViewport", hook_viewport) ||
        !hook_got(base, "glBindTexture", hook_bind) ||
        !hook_got(base, "glTexParameteri", hook_texparam) ||
        !hook_got(base, "glTexImage2D", hook_teximage) ||
        !hook_got(base, "glActiveTexture", hook_active) ||
        !hook_got(base, "glUseProgram", hook_use) ||
        !hook_got(base, "glEnableVertexAttribArray", hook_enable_attrib) ||
        !hook_got(base, "glVertexAttribPointer", hook_attrib) ||
        !hook_got(base, "glBlendFunc", hook_blend) ||
        !hook_got(base, "glGetError", hook_geterr)) {
        LOGE("symbol hook failed, leaving GLES present");
        return;
    }
    real_deltex = dlsym(RTLD_DEFAULT, "glDeleteTextures");
    *(void **) &pocket_orig_draw = (char *) base + LORIE_DRAW_FN;
    if (!write_cave(base)) {
        LOGE("code patch failed, leaving GLES present");
        return;
    }
    uint32_t clear = *(uint32_t *) ((char *) base + LORIE_CLEAR_DAMAGE);
    uint32_t nop = 0xd503201fu;
    if (clear == EXPECTED_CLEAR && poke((char *) base + LORIE_CLEAR_DAMAGE, &nop, sizeof nop)) {
        g_see_damage = 1;
        LOGI("native present installed, damage watch on");
    } else {
        LOGE("damage flag site is %08x, full copy only", clear);
        LOGI("native present installed");
    }
}
