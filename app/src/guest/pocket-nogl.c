/* Guest-side LD_PRELOAD for the arm64 rootfs.
 *
 * The desktop shell paints with Cairo on X11. Two startup loads dominate
 * otherwise: Mesa's libLLVM (because software GL answers the probe) and
 * GIO's GnuTLS module (a TLS stack the shell never uses). This library
 * fails those dlopens for the shell programs only. Any other program
 * keeps the session environment and loads llvmpipe and TLS normally.
 */
typedef unsigned long size_t;
typedef long ssize_t;

#define RTLD_NEXT ((void *)-1)
#define ENOENT 2

int open(const char *pathname, int flags, ...);
ssize_t read(int fd, void *buf, size_t count);
int close(int fd);
int strcmp(const char *a, const char *b);
char *strstr(const char *haystack, const char *needle);

void *dlsym(void *handle, const char *symbol);
void *dlopen(const char *filename, int flags);
char *dlerror(void);

static const char *blocked_msg;

static int is_shell(void) {
    static int cached = -1;
    static const char *const names[] = {
        "xfdesktop",
        "xfwm4",
        "xfce4-panel",
        "xfsettingsd",
        "thunar",
        "xfce4-notifyd",
        "xfconfd",
        "xfce4-terminal",
        "xfce4-appfinder",
        "xfce4-session",
        0,
    };
    char buf[64];
    ssize_t n;
    int fd;
    unsigned i;

    if (cached >= 0) {
        return cached;
    }
    cached = 0;
    fd = open("/proc/self/comm", 0);
    if (fd < 0) {
        return 0;
    }
    n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) {
        return 0;
    }
    buf[n] = '\0';
    for (i = 0; buf[i] != '\0'; i++) {
        if (buf[i] == '\n') {
            buf[i] = '\0';
            break;
        }
    }
    for (i = 0; names[i] != 0; i++) {
        if (strcmp(buf, names[i]) == 0) {
            cached = 1;
            return 1;
        }
    }
    return 0;
}

/* libGLX_mesa NEEDs libgallium, which NEEDs libLLVM, so the dlopen that
 * has to fail is the one epoxy makes for libGL. GIO also dlopens
 * libgiognutls at gtk_init; that init was 476ms versus 66ms with only
 * the dconf backend. dconf itself stays available. Other programs are
 * not in the shell list, so they still load GL and TLS. */
static int blocks(const char *name) {
    return name != 0 &&
        (strstr(name, "libGL.so") != 0 ||
         strstr(name, "libGLX") != 0 ||
         strstr(name, "libGLESv2") != 0 ||
         strstr(name, "libEGL.so") != 0 ||
         strstr(name, "libgallium") != 0 ||
         strstr(name, "libLLVM") != 0 ||
         strstr(name, "swrast") != 0 ||
         strstr(name, "kms_swrast") != 0 ||
         strstr(name, "libgiognutls") != 0 ||
         strstr(name, "libgiognomeproxy") != 0 ||
         strstr(name, "libgiolibproxy") != 0 ||
         strstr(name, "libgnutls.so") != 0);
}

void *dlopen(const char *filename, int flags) {
    static void *(*real_dlopen)(const char *, int) = 0;
    int *(*errno_location)(void);
    if (real_dlopen == 0) {
        real_dlopen = dlsym(RTLD_NEXT, "dlopen");
    }
    if (is_shell() && blocks(filename)) {
        blocked_msg = "pocket-nogl: software GL is not loaded in the desktop shell";
        errno_location = dlsym(RTLD_NEXT, "__errno_location");
        if (errno_location != 0) {
            *errno_location() = ENOENT;
        }
        return 0;
    }
    blocked_msg = 0;
    if (real_dlopen == 0) {
        return 0;
    }
    return real_dlopen(filename, flags);
}

char *dlerror(void) {
    static char *(*real_dlerror)(void) = 0;
    char *message;
    if (blocked_msg != 0) {
        message = (char *)blocked_msg;
        blocked_msg = 0;
        return message;
    }
    if (real_dlerror == 0) {
        real_dlerror = dlsym(RTLD_NEXT, "dlerror");
    }
    if (real_dlerror == 0) {
        return 0;
    }
    return real_dlerror();
}
