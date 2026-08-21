#pragma once

#include <stdint.h>
#include <stdbool.h>

enum lorieEventType {
    EVENT_CYCLIC_BARRIER = 0,
    EVENT_SHARED_SERVER_STATE = 1,
    EVENT_TOUCH = 2,
    EVENT_STYLUS = 3,
    EVENT_MOUSE = 4,
    EVENT_KEY = 5,
    EVENT_UNICODE = 6,
    EVENT_CLIPBOARD_SEND = 7,
    EVENT_CLIPBOARD_ENABLE = 8,
    EVENT_SCREEN_SIZE = 9,
    EVENT_WINDOW_FOCUS = 10,
    EVENT_CURSOR = 11,
    EVENT_CLIPBOARD_ANNOUNCE = 12,
    EVENT_POINTER_SCROLL = 13,
    EVENT_STYLUS_ENABLE = 14,
};

typedef union {
    uint8_t type;

    struct { uint8_t t; uint8_t __[7]; } cyclic_barrier;

    struct {
        uint8_t t;
        uint8_t __[3];
        uint32_t width, height;
        uint32_t framerate;
    } screenSize;

    struct {
        uint8_t t;
        uint8_t type;
        uint16_t id;
        float x, y;
    } touch;

    struct {
        uint8_t t;
        uint8_t type;
        uint8_t __[2];
        float x, y;
        float pressure, tilt, orientation;
        int32_t buttons;
    } stylus;

    struct {
        uint8_t t;
        uint8_t detail;
        uint8_t __[2];
        float x, y;
        uint8_t relative;
        uint8_t __2[3];
    } mouse;

    struct {
        uint8_t t;
        uint16_t key;
        uint8_t state;
    } key;

    struct {
        uint8_t t;
        uint32_t code;
    } unicode;

    struct {
        uint8_t t;
        uint8_t enable;
    } clipboardEnable;

    struct {
        uint8_t t;
        uint8_t __[3];
        uint32_t count;
    } clipboardSend;

    struct {
        uint8_t t;
    } clipboardAnnounce;

    struct {
        uint8_t t;
        uint8_t hasFocus;
    } windowFocus;

    struct {
        uint8_t t;
        uint8_t __[3];
        uint32_t width, height;
        uint32_t xhot, yhot;

    } cursor;

    struct {
        uint8_t t;
        uint8_t __[3];
        float dx, dy;
        uint8_t smooth;
        uint8_t __2[3];
    } pointerScroll;

    struct {
        uint8_t t;
        uint8_t enable;
    } stylusEnable;

    uint8_t data[64];
} lorieEvent;

typedef struct {
    uint32_t cursor_width;
    uint32_t cursor_height;
    uint32_t cursor_xhot;
    uint32_t cursor_yhot;

} lorie_shared_server_state;

#define LORIE_DEFAULT_PORT 7892
