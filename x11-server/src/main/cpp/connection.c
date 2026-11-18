
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/mman.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <arpa/inet.h>
#include <unistd.h>
#include <errno.h>
#include <string.h>
#include <stdlib.h>
#include <pthread.h>
#include <time.h>
#include <android/api-level.h>
#include <android/log.h>

#if __ANDROID_API__ >= 26
#include <android/hardware_buffer.h>
#endif

#include "lorie.h"

#define LOG_TAG "X11Connection"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static int recv_fd(int sock) {
    char buf[1];
    struct iovec iov = { .iov_base = buf, .iov_len = 1 };
    char cmsgbuf[CMSG_SPACE(sizeof(int))];

    struct msghdr msg = {
        .msg_iov = &iov,
        .msg_iovlen = 1,
        .msg_control = cmsgbuf,
        .msg_controllen = sizeof(cmsgbuf),
    };

    if (recvmsg(sock, &msg, 0) <= 0) return -1;

    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    if (cmsg && cmsg->cmsg_len >= CMSG_LEN(sizeof(int)) &&
        cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
        int fd;
        memcpy(&fd, CMSG_DATA(cmsg), sizeof(int));
        return fd;
    }
    return -1;
}

typedef struct {
    int sock_fd;
    int connected;
    pthread_t recv_thread;
    int thread_started;
    int running;
    // Guards running/sock_fd transitions and the interruptible reconnect
    // wait; send_mu serializes whole event+payload writes so concurrent
    // senders can't interleave bytes on the stream socket.
    pthread_mutex_t lock;
    pthread_cond_t  wake_cond;
    pthread_mutex_t send_mu;

    void (*on_frame)(void *ctx, const uint8_t *data, int width, int height);
    void *on_frame_ctx;

    void (*on_frame_invalidate)(void *ctx);
    void *on_frame_invalidate_ctx;

    void (*on_clipboard_request)(void *ctx);
    void *on_clipboard_request_ctx;

    void (*on_clipboard_text)(void *ctx, const uint8_t *data, uint32_t len);
    void *on_clipboard_text_ctx;

    int screen_width;
    int screen_height;
    int framerate;

    // Framebuffer geometry announced by the server with the shared state.
    // The memfd size must be derived from THIS, not from the client's own
    // screen-size request — they can differ (RandR, scaling).
    int shared_width;
    int shared_height;

    int shm_fd;
    void *shm_ptr;
    size_t shm_size;

#if __ANDROID_API__ >= 26
    AHardwareBuffer *ahb;
    int ahb_mode;

    int (*on_ahb_frame)(void *ctx, AHardwareBuffer *ahb);
    void *on_ahb_ctx;
#endif

    char reconnect_socket_path[512];
    int  reconnect_port;
} ConnectionState;

static void apply_sock_options(int fd, int is_tcp) {
    int rcvbuf = 4 * 1024 * 1024;
    int sndbuf = 512 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
    if (is_tcp) {
        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    }
}

ConnectionState *connection_create(void) {
    ConnectionState *c = (ConnectionState *)calloc(1, sizeof(ConnectionState));
    if (c) {
        c->sock_fd = -1;
        c->shm_fd = -1;
        pthread_mutex_init(&c->lock, NULL);
        pthread_cond_init(&c->wake_cond, NULL);
        pthread_mutex_init(&c->send_mu, NULL);
    }
    return c;
}

void connection_set_frame_callback(
    ConnectionState *c,
    void (*cb)(void *ctx, const uint8_t *data, int w, int h),
    void *ctx
) {
    if (!c) return;
    c->on_frame = cb;
    c->on_frame_ctx = ctx;
}

void connection_set_invalidate_callback(
    ConnectionState *c,
    void (*cb)(void *ctx),
    void *ctx
) {
    if (!c) return;
    c->on_frame_invalidate = cb;
    c->on_frame_invalidate_ctx = ctx;
}

void connection_set_clipboard_callbacks(
    ConnectionState *c,
    void (*on_request)(void *ctx), void *request_ctx,
    void (*on_text)(void *ctx, const uint8_t *data, uint32_t len), void *text_ctx
) {
    if (!c) return;
    c->on_clipboard_request = on_request;
    c->on_clipboard_request_ctx = request_ctx;
    c->on_clipboard_text = on_text;
    c->on_clipboard_text_ctx = text_ctx;
}

#if __ANDROID_API__ >= 26
void connection_set_ahb_callback(
    ConnectionState *c,
    int (*cb)(void *ctx, AHardwareBuffer *ahb),
    void *ctx
) {
    if (!c) return;
    c->on_ahb_frame = cb;
    c->on_ahb_ctx = ctx;
}
#endif

static void shm_cleanup(ConnectionState *c) {

    if (c->on_frame_invalidate) {
        c->on_frame_invalidate(c->on_frame_invalidate_ctx);
    }

#if __ANDROID_API__ >= 26
    if (c->ahb) {

        if (c->shm_ptr) {
            AHardwareBuffer_unlock(c->ahb, NULL);
            c->shm_ptr = NULL;
            c->shm_size = 0;
        }
        AHardwareBuffer_release(c->ahb);
        c->ahb = NULL;
        c->ahb_mode = 0;
    } else
#endif
    if (c->shm_ptr && c->shm_ptr != MAP_FAILED) {

        munmap(c->shm_ptr, c->shm_size);
        c->shm_ptr = NULL;
        c->shm_size = 0;
    }
    if (c->shm_fd >= 0) {
        close(c->shm_fd);
        c->shm_fd = -1;
    }
    c->shared_width = 0;
    c->shared_height = 0;
}

static void handle_shared_state(ConnectionState *c) {

    shm_cleanup(c);

    int fd = recv_fd(c->sock_fd);
    if (fd < 0) {
        LOGW("Failed to receive shared memory fd");
        return;
    }

    // The authoritative framebuffer size is the memfd's own length — the
    // client's screen-size request may not match what the server allocated.
    off_t fd_size = lseek(fd, 0, SEEK_END);
    int w = c->screen_width  > 0 ? c->screen_width  : 1280;
    int h = c->screen_height > 0 ? c->screen_height : 720;
    if (fd_size > 0 && (size_t)fd_size >= 4) {
        size_t pixels = (size_t)fd_size / 4;
        if (c->screen_width > 0 && pixels % (size_t)c->screen_width == 0) {
            w = c->screen_width;
            h = (int)(pixels / (size_t)w);
        } else {
            // No trustworthy width — keep the mapping but derive a square-ish
            // fallback only for logging; frames use shm_size bounds anyway.
            w = 0;
            h = 0;
        }
    }

#if __ANDROID_API__ >= 26

    if (android_get_device_api_level() >= 26) {
        AHardwareBuffer *ahb = NULL;
        int ahb_result = -1;
        // The server may be running -legacy-drawing and never send an AHB
        // handle. A blocking recv would hang the thread forever (or eat the
        // next frame event) — wait briefly, then fall back to the memfd.
        struct timeval tv = { .tv_sec = 0, .tv_usec = 200 * 1000 };
        setsockopt(c->sock_fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        ahb_result = AHardwareBuffer_recvHandleFromUnixSocket(c->sock_fd, &ahb);
        struct timeval tv0 = { .tv_sec = 0, .tv_usec = 0 };
        setsockopt(c->sock_fd, SOL_SOCKET, SO_RCVTIMEO, &tv0, sizeof(tv0));
        if (ahb_result == 0 && ahb != NULL) {
            AHardwareBuffer_Desc desc;
            AHardwareBuffer_describe(ahb, &desc);

            if (c->on_ahb_frame) {
                int accepted = c->on_ahb_frame(c->on_ahb_ctx, ahb);
                if (accepted) {
                    c->ahb = ahb;
                    c->ahb_mode = 1;
                    c->shm_fd = fd;
                    LOGI("AHB zero-copy via EGLImage: %ux%u", desc.width, desc.height);
                    return;
                }
            }

            void *ptr = NULL;
            if (AHardwareBuffer_lock(ahb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
                                     -1, NULL, &ptr) == 0 && ptr) {
                c->ahb = ahb;
                c->ahb_mode = 0;
                c->shm_ptr = ptr;
                c->shm_size = desc.stride * desc.height * 4;
                c->shm_fd = fd;
                // The frame callback reads shm_ptr using shared_width/height;
                // leaving them stale (0 or a previous memfd's geometry) makes
                // the renderer memcpy a wrong-sized region → out-of-bounds read.
                c->shared_width  = (int)desc.width;
                c->shared_height = (int)desc.height;
                LOGI("AHardwareBuffer CPU-locked: %ux%u stride=%u",
                     desc.width, desc.height, desc.stride);
                return;
            }
            AHardwareBuffer_release(ahb);
        }

    }
#endif

    size_t size = (w > 0 && h > 0) ? (size_t)w * h * 4 : 0;
    if (fd_size > 0 && (size == 0 || size > (size_t)fd_size)) {
        size = (size_t)fd_size;
    }
    if (size == 0) {
        LOGE("shared memory fd has no usable size");
        close(fd);
        return;
    }
    void *ptr = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
    if (ptr == MAP_FAILED) {
        LOGE("mmap failed: %s (fd=%d, size=%zu)", strerror(errno), fd, size);
        close(fd);
        return;
    }

    c->shm_fd = fd;
    c->shm_ptr = ptr;
    c->shm_size = size;
    c->shared_width = w;
    c->shared_height = h;
    LOGI("Shared memory mapped via memfd: %dx%d (%zu bytes)", w, h, size);
}

static void *recv_thread_func(void *arg) {
    ConnectionState *c = (ConnectionState *)arg;
    lorieEvent event;
    int reconnect_delay_ms = 1000;

    LOGI("Receive thread started");

    while (c->running) {

        while (c->running && c->sock_fd >= 0) {
            // Stream socket: a single recv may return a partial event and
            // desync the fixed-size protocol — read the whole record.
            ssize_t n = recv(c->sock_fd, &event, sizeof(event), MSG_WAITALL);
            if (n <= 0) {
                if (n == 0)
                    LOGI("X server disconnected");
                else if (errno != EAGAIN && errno != EINTR)
                    LOGE("recv error: %s", strerror(errno));
                break;
            }
            if (n < (ssize_t)sizeof(event)) {
                LOGW("Short event read (%zd/%zu) — stream desynced, dropping connection",
                     n, sizeof(event));
                break;
            }

            reconnect_delay_ms = 1000;

            switch (event.type) {
                case EVENT_SHARED_SERVER_STATE:
                    handle_shared_state(c);
                    break;

                case EVENT_CYCLIC_BARRIER:
                    if (c->on_frame) {
#if __ANDROID_API__ >= 26
                        if (c->ahb_mode) {
                            int w = c->screen_width  > 0 ? c->screen_width  : 1280;
                            int h = c->screen_height > 0 ? c->screen_height : 720;
                            c->on_frame(c->on_frame_ctx, NULL, w, h);
                        } else
#endif
                        if (c->shm_ptr && c->shared_width > 0 && c->shared_height > 0) {
                            // Use the geometry derived from the memfd itself,
                            // never the client's requested screen size.
                            c->on_frame(c->on_frame_ctx,
                                        (const uint8_t *)c->shm_ptr,
                                        c->shared_width, c->shared_height);
                        }
                    }
                    break;

                case EVENT_SCREEN_SIZE:
                    c->screen_width  = event.screenSize.width;
                    c->screen_height = event.screenSize.height;
                    LOGI("Screen size: %dx%d @ %d fps",
                         event.screenSize.width, event.screenSize.height,
                         event.screenSize.framerate);
                    break;

                case EVENT_CLIPBOARD_ANNOUNCE:
                    // The server asks for the Android clipboard (an X client
                    // pastes and we announced ownership). Push our text.
                    if (c->on_clipboard_request) {
                        c->on_clipboard_request(c->on_clipboard_request_ctx);
                    }
                    break;

                case EVENT_CLIPBOARD_SEND: {
                    // An X client copied: count bytes follow the event.
                    uint32_t count = event.clipboardSend.count;
                    int desynced = 0;
                    if (count > 0 && count <= 16 * 1024 * 1024) {
                        uint8_t *buf = (uint8_t *)malloc(count);
                        if (buf) {
                            ssize_t got = recv(c->sock_fd, buf, count, MSG_WAITALL);
                            if (got == (ssize_t)count && c->on_clipboard_text) {
                                c->on_clipboard_text(c->on_clipboard_text_ctx, buf, count);
                            }
                            free(buf);
                            desynced = (got != (ssize_t)count);
                        } else {
                            desynced = 1; // can't drain the payload safely
                        }
                    } else if (count > 16 * 1024 * 1024) {
                        desynced = 1; // absurd length — treat as corruption
                    }
                    if (desynced) {
                        LOGW("Clipboard payload read failed — dropping connection");
                        goto drop_connection;
                    }
                    break;
                }

                case EVENT_CURSOR:
                default:
                    break;
            }
        }

drop_connection:
        if (!c->running) break;

        c->connected = 0;
        if (c->sock_fd >= 0) { close(c->sock_fd); c->sock_fd = -1; }
        shm_cleanup(c);

        if (!c->reconnect_socket_path[0] && c->reconnect_port <= 0) break;

        LOGI("X server gone — reconnecting in %d ms", reconnect_delay_ms);
        // Interruptible backoff: a plain usleep here made pthread_join in
        // connection_disconnect (called on the UI thread) block for up to
        // 8s — an ANR. Woken immediately by the disconnect broadcast.
        {
            struct timespec ts;
            clock_gettime(CLOCK_REALTIME, &ts);
            ts.tv_sec  += reconnect_delay_ms / 1000;
            ts.tv_nsec += (long)(reconnect_delay_ms % 1000) * 1000000L;
            if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
            pthread_mutex_lock(&c->lock);
            while (c->running) {
                if (pthread_cond_timedwait(&c->wake_cond, &c->lock, &ts) == ETIMEDOUT)
                    break;
            }
            pthread_mutex_unlock(&c->lock);
        }

        reconnect_delay_ms = reconnect_delay_ms < 8000
                             ? reconnect_delay_ms * 2 : 8000;

        if (!c->running) break;

        int reconnected = 0;
        if (c->reconnect_socket_path[0]) {
            int fd = socket(AF_UNIX, SOCK_STREAM, 0);
            if (fd >= 0) {
                struct sockaddr_un uaddr;
                memset(&uaddr, 0, sizeof(uaddr));
                uaddr.sun_family = AF_UNIX;
                strncpy(uaddr.sun_path, c->reconnect_socket_path,
                        sizeof(uaddr.sun_path) - 1);
                if (connect(fd, (struct sockaddr *)&uaddr, sizeof(uaddr)) == 0) {
                    apply_sock_options(fd, 0);
                    c->sock_fd    = fd;
                    c->connected  = 1;
                    reconnected   = 1;
                    reconnect_delay_ms = 1000;
                    LOGI("Reconnected via Unix socket");
                } else {
                    close(fd);
                }
            }
        }

        if (!reconnected && c->reconnect_port > 0) {
            int fd = socket(AF_INET, SOCK_STREAM, 0);
            if (fd >= 0) {
                struct sockaddr_in iaddr;
                memset(&iaddr, 0, sizeof(iaddr));
                iaddr.sin_family      = AF_INET;
                iaddr.sin_port        = htons(c->reconnect_port);
                iaddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
                if (connect(fd, (struct sockaddr *)&iaddr, sizeof(iaddr)) == 0) {
                    apply_sock_options(fd, 1);
                    c->sock_fd    = fd;
                    c->connected  = 1;
                    reconnected   = 1;
                    reconnect_delay_ms = 1000;
                    LOGI("Reconnected via TCP port %d", c->reconnect_port);
                } else {
                    close(fd);
                }
            }
        }

        if (!reconnected) {
            LOGW("Reconnect attempt failed — will retry");
            continue;
        }

        lorieEvent focus_ev;
        memset(&focus_ev, 0, sizeof(focus_ev));
        focus_ev.type = EVENT_WINDOW_FOCUS;
        focus_ev.windowFocus.hasFocus = 1;
        send(c->sock_fd, &focus_ev, sizeof(focus_ev), MSG_NOSIGNAL);
    }

    c->connected = 0;
    if (c->sock_fd >= 0) { close(c->sock_fd); c->sock_fd = -1; }
    LOGI("Receive thread exited");
    return NULL;
}

static int connection_start_recv(ConnectionState *c) {
    c->running = 1;

    if (pthread_create(&c->recv_thread, NULL, recv_thread_func, c) != 0) {
        LOGE("pthread_create(recv) failed: %s", strerror(errno));
        c->running = 0;
        c->connected = 0;
        return 0;
    }
    c->thread_started = 1;
    pthread_setname_np(c->recv_thread, "X11-recv");

    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_WINDOW_FOCUS;
    ev.windowFocus.hasFocus = 1;
    send(c->sock_fd, &ev, sizeof(ev), MSG_NOSIGNAL);

    return 1;
}

int connection_connect_fd(ConnectionState *c, int fd) {
    if (!c || fd < 0) return 0;

    if (c->connected) {
        LOGW("Already connected");
        return 1;
    }

    c->sock_fd = fd;
    apply_sock_options(fd, 0);
    c->connected = 1;
    LOGI("Connected via provided fd %d", fd);
    return connection_start_recv(c);
}

int connection_connect(ConnectionState *c, const char *socket_path, int port) {
    if (!c) return 0;

    if (c->connected) {
        LOGW("Already connected");
        return 1;
    }

    if (socket_path) {
        strncpy(c->reconnect_socket_path, socket_path,
                sizeof(c->reconnect_socket_path) - 1);
        c->reconnect_socket_path[sizeof(c->reconnect_socket_path) - 1] = '\0';
    }
    c->reconnect_port = port;

    if (socket_path && socket_path[0]) {
        c->sock_fd = socket(AF_UNIX, SOCK_STREAM, 0);
        if (c->sock_fd >= 0) {
            struct sockaddr_un addr;
            memset(&addr, 0, sizeof(addr));
            addr.sun_family = AF_UNIX;
            strncpy(addr.sun_path, socket_path, sizeof(addr.sun_path) - 1);

            if (connect(c->sock_fd, (struct sockaddr *)&addr, sizeof(addr)) == 0) {
                LOGI("Connected via Unix socket: %s", socket_path);
                apply_sock_options(c->sock_fd, 0);
                c->connected = 1;
                goto start_recv;
            }
            close(c->sock_fd);
            c->sock_fd = -1;
        }
    }

    c->sock_fd = socket(AF_INET, SOCK_STREAM, 0);
    if (c->sock_fd < 0) {
        LOGE("socket() failed: %s", strerror(errno));
        return 0;
    }

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(port > 0 ? port : LORIE_DEFAULT_PORT);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (connect(c->sock_fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        LOGE("connect() to 127.0.0.1:%d failed: %s",
             port > 0 ? port : LORIE_DEFAULT_PORT, strerror(errno));
        close(c->sock_fd);
        c->sock_fd = -1;
        return 0;
    }

    LOGI("Connected via TCP port %d", port > 0 ? port : LORIE_DEFAULT_PORT);
    apply_sock_options(c->sock_fd, 1);
    c->connected = 1;

start_recv:
    return connection_start_recv(c);
}

/* Caller must hold c->send_mu. */
static int send_event_locked(ConnectionState *c, const lorieEvent *event) {
    if (!c->connected || c->sock_fd < 0) return 0;
    ssize_t n = send(c->sock_fd, event, sizeof(*event), MSG_NOSIGNAL);
    return n > 0 ? 1 : 0;
}

int connection_send_event(ConnectionState *c, const lorieEvent *event) {
    if (!c || !c->connected || c->sock_fd < 0) return 0;

    pthread_mutex_lock(&c->send_mu);
    int ok = send_event_locked(c, event);
    pthread_mutex_unlock(&c->send_mu);
    return ok;
}

void connection_set_screen_size(ConnectionState *c, int width, int height) {
    if (!c) return;
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_SCREEN_SIZE;
    ev.screenSize.width = width;
    ev.screenSize.height = height;
    ev.screenSize.framerate = c->framerate > 0 ? c->framerate : 60;
    connection_send_event(c, &ev);
}

void connection_set_framerate(ConnectionState *c, int fps) {
    if (!c) return;
    c->framerate = fps;
    // Re-push geometry so the server picks up the new production cap.
    if (c->screen_width > 0 && c->screen_height > 0) {
        connection_set_screen_size(c, c->screen_width, c->screen_height);
    }
}

void connection_disconnect(ConnectionState *c) {
    if (!c) return;

    pthread_mutex_lock(&c->lock);
    c->running = 0;
    pthread_cond_broadcast(&c->wake_cond);
    pthread_mutex_unlock(&c->lock);

    // Wake a blocked recv; the thread closes the fd itself on exit.
    if (c->sock_fd >= 0) {
        shutdown(c->sock_fd, SHUT_RDWR);
    }

    // Join whenever the thread was started — `connected` is cleared by the
    // thread itself before it exits, so gating on it skipped the join and
    // connection_destroy freed the state under the still-running thread.
    if (c->thread_started) {
        pthread_join(c->recv_thread, NULL);
        c->thread_started = 0;
    }

    if (c->sock_fd >= 0) {
        close(c->sock_fd);
        c->sock_fd = -1;
    }

    shm_cleanup(c);

    c->connected = 0;
    c->screen_width = 0;
    c->screen_height = 0;
    LOGI("Disconnected from X server");
}

int connection_is_connected(ConnectionState *c) {
    return c ? c->connected : 0;
}

void connection_send_clipboard_text(ConnectionState *c, const uint8_t *data, uint32_t len) {
    if (!c || !c->connected || c->sock_fd < 0 || !data || len == 0) return;
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_CLIPBOARD_SEND;
    ev.clipboardSend.count = len;
    // Event + payload must go out as one unit: another thread's event landing
    // between them desyncs the server's fixed-size reader.
    pthread_mutex_lock(&c->send_mu);
    if (!send_event_locked(c, &ev)) {
        pthread_mutex_unlock(&c->send_mu);
        return;
    }
    // Payload follows the event; send fully or the peer desyncs.
    uint32_t off = 0;
    while (off < len) {
        ssize_t n = send(c->sock_fd, data + off, len - off, MSG_NOSIGNAL);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            LOGW("clipboard payload send failed at %u/%u", off, len);
            pthread_mutex_unlock(&c->send_mu);
            return;
        }
        off += (uint32_t)n;
    }
    pthread_mutex_unlock(&c->send_mu);
}

void connection_enable_clipboard(ConnectionState *c, int enable) {
    if (!c) return;
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_CLIPBOARD_ENABLE;
    ev.clipboardEnable.enable = (uint8_t)(enable ? 1 : 0);
    connection_send_event(c, &ev);
}

void connection_destroy(ConnectionState *c) {
    if (!c) return;
    connection_disconnect(c);
    pthread_mutex_destroy(&c->lock);
    pthread_cond_destroy(&c->wake_cond);
    pthread_mutex_destroy(&c->send_mu);
    free(c);
}
