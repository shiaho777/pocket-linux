#include "jit.h"
#include <cstdio>

using dd::Jit;

static int fails = 0;

static void expect(const char* name, uint32_t insn, bool want) {
    bool got = Jit::is_unsafe(insn);
    if (got != want) {
        std::fprintf(stderr, "FAIL %-28s insn=%08x want=%d got=%d\n", name, insn, (int)want, (int)got);
        fails++;
    }
}

int main() {
    expect("movz x1,#0", 0xD2800001, false);
    expect("movk x1,#0x900,lsl16", 0xF2A12001, false);
    expect("add x0,x1,x2", 0x8B020020, false);
    expect("sub x0,x1,#5", 0xD1001420, false);
    expect("asr x0,x1,x2", 0x9AC22820, false);
    expect("adr x0,", 0x10000000, true);
    expect("adrp x0,", 0x90000000, true);
    expect("b", 0x14000000, true);
    expect("b.cond", 0x54000000, true);
    expect("cbz x0,", 0x34000000, true);
    expect("tbnz x0,", 0x36000000, true);
    expect("bl", 0x94000001, true);
    expect("br x0", 0xD61F0000, true);
    expect("ret", 0xD65F03C0, true);
    expect("ldr x0,[x1]", 0xF9400020, true);
    expect("str x0,[x1]", 0xF9000020, true);
    expect("ldr w0,[x1,#4]", 0xB9400820, true);
    expect("strb w0,[x1]", 0x39000020, true);
    expect("ldur x0,[x1,#-8]", 0xF8400820, true);
    expect("ldp x0,x1,[x2]", 0xA9400840, true);
    expect("svc #0", 0xD4000001, true);
    expect("hlt", 0xD4400000, true);
    expect("wfi", 0xD503207F, true);
    expect("msr sysreg", 0xD5182001, true);
    expect("mrs sysreg", 0xD5382000, true);
    expect("tlbi", 0xD5080000, true);
    expect("eret", 0xD69F03E0, true);
    expect("fadd d0,d1,d2", 0x1E622820, true);
    expect("fadd s0,s1,s2", 0x1E222820, true);
    expect("fcvt s0,d1", 0x1E624020, true);
    expect("fmov d0,x1", 0x9E670020, true);
    expect("add v0.4s,v1.4s,v2.4s", 0x4EA28420, true);
    expect("mul v0.16b,v1.16b,v2.16b", 0x4E229C20, true);
    expect("ld1 {v0.16b},[x1]", 0x4C407020, true);
    expect("ldr q0,[x1]", 0x3DC00020, true);
    expect("str s0,[x1]", 0xBD000020, true);
    expect("ldur d0,[x1,#-8]", 0xFC5F8020, true);
    expect("ldp d0,d1,[x2]", 0x6D400440, true);
    expect("fminnm v0.4s,v1.4s,v2.4s", 0x4EA2C420, true);
    expect("scvtf d0,x1", 0x9E620020, true);
    expect("sqrdmulh v0.4s,v1.4s,v2.4s", 0x6EA2B420, true);
    expect("xtn v0.4h,v1.4s", 0x0E612820, true);
    // PAC family must never execute natively
    expect("pacia x0,x1", 0xDAC10020, true);
    expect("autia x0,x1", 0xDAC11020, true);
    expect("xpaci x0", 0xDAC143E0, true);
    expect("pacga x0,x1,x2", 0x9AC23020, true);
    expect("paciasp", 0xD503233F, false);
    expect("pacibsp", 0xD503237F, false);
    expect("autiasp", 0xD503239F, true);
    expect("autibsp", 0xD50323DF, true);
    expect("pacia1716", 0xD503211F, false);
    expect("autia1716", 0xD503219F, true);
    expect("autib1716", 0xD50321BF, true);
    expect("xpaclri", 0xD50320FF, true);
    expect("nop", 0xD503201F, false);
    expect("mov x29,x30 hint-lookalike", 0xD503201F | 0x20, false);

    if (fails) {
        std::fprintf(stderr, "jit_unsafe_test: %d FAILURES\n", fails);
        return 1;
    }
    std::printf("jit_unsafe_test: all ok\n");
    return 0;
}
