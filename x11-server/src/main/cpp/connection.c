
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
    if (cmsg && cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS) {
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
    int running;

    void (*on_frame)(void *ctx, const uint8_t *data, int width, int height);
    void *on_frame_ctx;

    void (*on_frame_invalidate)(void *ctx);
    void *on_frame_invalidate_ctx;

    int screen_width;
    int screen_height;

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
}

static void handle_shared_state(ConnectionState *c) {

    shm_cleanup(c);

    int fd = recv_fd(c->sock_fd);
    if (fd < 0) {
        LOGW("Failed to receive shared memory fd");
        return;
    }

    int w = c->screen_width  > 0 ? c->screen_width  : 1280;
    int h = c->screen_height > 0 ? c->screen_height : 720;

#if __ANDROID_API__ >= 26

    if (android_get_device_api_level() >= 26) {
        AHardwareBuffer *ahb = NULL;
        int ahb_result = AHardwareBuffer_recvHandleFromUnixSocket(c->sock_fd, &ahb);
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
                LOGI("AHardwareBuffer CPU-locked: %ux%u stride=%u",
                     desc.width, desc.height, desc.stride);
                return;
            }
            AHardwareBuffer_release(ahb);
        }

    }
#endif

    size_t size = (size_t)w * h * 4;
    void *ptr = mmap(NULL, size, PROT_READ, MAP_SHARED, fd, 0);
    if (ptr == MAP_FAILED) {
        LOGE("mmap failed: %s (fd=%d, size=%zu)", strerror(errno), fd, size);
        close(fd);
        return;
    }

    c->shm_fd = fd;
    c->shm_ptr = ptr;
    c->shm_size = size;
    LOGI("Shared memory mapped via memfd: %dx%d (%zu bytes)", w, h, size);
}

static void *recv_thread_func(void *arg) {
    ConnectionState *c = (ConnectionState *)arg;
    lorieEvent event;
    int reconnect_delay_ms = 1000;

    LOGI("Receive thread started");

    while (c->running) {

        while (c->running && c->sock_fd >= 0) {
            ssize_t n = recv(c->sock_fd, &event, sizeof(event), 0);
            if (n <= 0) {
                if (n == 0)
                    LOGI("X server disconnected");
                else if (errno != EAGAIN)
                    LOGE("recv error: %s", strerror(errno));
                break;
            }

            reconnect_delay_ms = 1000;

            switch (event.type) {
                case EVENT_SHARED_SERVER_STATE:
                    handle_shared_state(c);
                    break;

                case EVENT_CYCLIC_BARRIER:
                    if (c->on_frame) {
                        int w = c->screen_width  > 0 ? c->screen_width  : 1280;
                        int h = c->screen_height > 0 ? c->screen_height : 720;
#if __ANDROID_API__ >= 26
                        if (c->ahb_mode) {
                            c->on_frame(c->on_frame_ctx, NULL, w, h);
                        } else
#endif
                        if (c->shm_ptr) {
                            c->on_frame(c->on_frame_ctx,
                                        (const uint8_t *)c->shm_ptr, w, h);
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

                case EVENT_CURSOR:
                case EVENT_CLIPBOARD_ANNOUNCE:
                default:
                    break;
            }
        }

        if (!c->running) break;

        c->connected = 0;
        if (c->sock_fd >= 0) { close(c->sock_fd); c->sock_fd = -1; }
        shm_cleanup(c);

        if (!c->reconnect_socket_path[0] && c->reconnect_port <= 0) break;

        LOGI("X server gone — reconnecting in %d ms", reconnect_delay_ms);
        usleep((useconds_t)reconnect_delay_ms * 1000);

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
    LOGI("Receive thread exited");
    return NULL;
}

static int connection_start_recv(ConnectionState *c) {
    c->running = 1;

    pthread_create(&c->recv_thread, NULL, recv_thread_func, c);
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

int connection_send_event(ConnectionState *c, const lorieEvent *event) {
    if (!c || !c->connected || c->sock_fd < 0) return 0;

    ssize_t n = send(c->sock_fd, event, sizeof(*event), MSG_NOSIGNAL);
    return n > 0 ? 1 : 0;
}

void connection_set_screen_size(ConnectionState *c, int width, int height) {
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_SCREEN_SIZE;
    ev.screenSize.width = width;
    ev.screenSize.height = height;
    ev.screenSize.framerate = 60;
    connection_send_event(c, &ev);
}

void connection_disconnect(ConnectionState *c) {
    if (!c) return;

    c->running = 0;

    if (c->sock_fd >= 0) {
        shutdown(c->sock_fd, SHUT_RDWR);
        close(c->sock_fd);
        c->sock_fd = -1;
    }

    if (c->connected) {
        pthread_join(c->recv_thread, NULL);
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

void connection_destroy(ConnectionState *c) {
    if (!c) return;
    connection_disconnect(c);
    free(c);
}
