.text
.align 4
.global _dd_jit_enter
.global dd_jit_enter
_dd_jit_enter:
dd_jit_enter:
    sub sp, sp, #160
    stp x19, x20, [sp, #0]
    stp x21, x22, [sp, #16]
    stp x23, x24, [sp, #32]
    stp x25, x26, [sp, #48]
    stp x27, x28, [sp, #64]
    stp x29, x30, [sp, #80]
    str x18, [sp, #96]
    str x0, [sp, #104]
    str x1, [sp, #112]

    mov x16, x1
    ldp x0, x1, [x16, #0]
    ldp x2, x3, [x16, #16]
    ldp x4, x5, [x16, #32]
    ldp x6, x7, [x16, #48]
    ldp x8, x9, [x16, #64]
    ldp x10, x11, [x16, #80]
    ldp x12, x13, [x16, #96]
    ldp x14, x15, [x16, #112]
    ldr x17, [x16, #136]
    ldp x19, x20, [x16, #152]
    ldp x21, x22, [x16, #168]
    ldp x23, x24, [x16, #184]
    ldp x25, x26, [x16, #200]
    ldp x27, x28, [x16, #216]
    ldr x29, [x16, #232]

    ldr x16, [sp, #104]
    adr x30, .Lepilogue
    br x16

.Lepilogue:
    ldr x16, [sp, #112]
    str x0, [x16, #0]
    str x1, [x16, #8]
    stp x2, x3, [x16, #16]
    stp x4, x5, [x16, #32]
    stp x6, x7, [x16, #48]
    stp x8, x9, [x16, #64]
    stp x10, x11, [x16, #80]
    stp x12, x13, [x16, #96]
    stp x14, x15, [x16, #112]
    str x17, [x16, #136]
    stp x19, x20, [x16, #152]
    stp x21, x22, [x16, #168]
    stp x23, x24, [x16, #184]
    stp x25, x26, [x16, #200]
    stp x27, x28, [x16, #216]
    str x29, [x16, #232]

    ldp x19, x20, [sp, #0]
    ldp x21, x22, [sp, #16]
    ldp x23, x24, [sp, #32]
    ldp x25, x26, [sp, #48]
    ldp x27, x28, [sp, #64]
    ldp x29, x30, [sp, #80]
    ldr x18, [sp, #96]
    add sp, sp, #160
    ret
