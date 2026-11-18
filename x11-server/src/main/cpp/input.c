
#include <string.h>
#include <android/log.h>

#include "lorie.h"

#define LOG_TAG "X11Input"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

typedef struct ConnectionState ConnectionState;

extern int connection_send_event(ConnectionState *c, const lorieEvent *event);

void input_send_unicode(ConnectionState *c, uint32_t codepoint);

void input_send_pointer(ConnectionState *c, int action, float x, float y, int button) {
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_MOUSE;
    ev.mouse.detail = (uint8_t)button;
    ev.mouse.x = x;
    ev.mouse.y = y;

    switch (action) {
        case 0:
            ev.mouse.detail = 0;
            ev.mouse.relative = 0;
            break;
        case 1:
            ev.mouse.detail = (uint8_t)button;
            break;
        case 2:

            ev.mouse.detail = (uint8_t)(button | 0x80);
            break;
    }

    connection_send_event(c, &ev);
}

void input_send_scroll(ConnectionState *c, float dx, float dy) {
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_POINTER_SCROLL;
    ev.pointerScroll.dx = dx;
    ev.pointerScroll.dy = dy;
    ev.pointerScroll.smooth = 1;

    connection_send_event(c, &ev);
}

void input_send_key(ConnectionState *c, int keycode, int down) {
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    // X11 Unicode keysyms (0x01000000 | codepoint) don't fit the 16-bit
    // key field — route them through the dedicated unicode event.
    if ((keycode & 0x01000000) != 0) {
        if (down) input_send_unicode(c, (uint32_t)(keycode & 0xFFFFFF));
        return;
    }
    ev.type = EVENT_KEY;
    ev.key.key = (uint16_t)keycode;
    ev.key.state = down ? 1 : 0;

    connection_send_event(c, &ev);
}

void input_send_unicode(ConnectionState *c, uint32_t codepoint) {
    lorieEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = EVENT_UNICODE;
    ev.unicode.code = codepoint;

    connection_send_event(c, &ev);
}
