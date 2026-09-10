#include "lzfse.h"
#include "vm.h"
#include "darwin/booter.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>
#include <string>
#include <fstream>
#include <thread>
#include <chrono>

using namespace dd;

static bool der_find_payload(const uint8_t* d, size_t n, const uint8_t** payload, size_t* plen) {
    const uint8_t* im4p = NULL;
    for (size_t i = 0; i + 4 <= n; i++) {
        if (memcmp(d + i, "IM4P", 4) == 0) { im4p = d + i; break; }
    }
    if (!im4p) return false;
    size_t q = im4p - d + 4;
    auto tlv = [&](size_t off, size_t* len, size_t* body) -> int {
        int tag = d[off];
        size_t l = d[off + 1];
        size_t hdr = 2;
        if (l & 0x80) {
            size_t nb = l & 0x7F;
            l = 0;
            for (size_t k = 0; k < nb; k++) l = (l << 8) | d[off + 2 + k];
            hdr = 2 + nb;
        }
        *len = l;
        *body = off + hdr;
        return tag;
    };
    size_t l1, b1, l2, b2, l3, b3;
    tlv(q, &l1, &b1);
    size_t after1 = b1 + l1;
    tlv(after1, &l2, &b2);
    size_t after2 = b2 + l2;
    tlv(after2, &l3, &b3);
    *payload = d + b3;
    *plen = l3;
    return true;
}

int main(int argc, char** argv) {
    const char* path = argc > 1 ? argv[1] : "/tmp/kernelcache_vma2.bin";
    std::ifstream f(path, std::ios::binary);
    if (!f) { std::printf("FAIL open %s\n", path); return 2; }
    std::vector<uint8_t> data((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
    std::printf("file %zu bytes\n", data.size());

    const uint8_t* payload = nullptr;
    size_t plen = 0;
    if (!der_find_payload(data.data(), data.size(), &payload, &plen)) {
        std::printf("FAIL no DER payload\n");
        return 2;
    }
    if (memcmp(payload, "bvx2", 4) != 0) {
        std::printf("FAIL not bvx2\n");
        return 2;
    }

    std::vector<uint8_t> out(256ull << 20);
    size_t dec = lzfse_decode_buffer(out.data(), out.size(), payload, plen, nullptr);
    std::printf("decoded %zu bytes\n", dec);
    if (dec == 0) { std::printf("FAIL lzfse decode\n"); return 2; }
    if (memcmp(out.data(), "\xcf\xfa\xed\xfe", 4) != 0) {
        std::printf("FAIL not mach-o\n");
        return 2;
    }

    dd::Config cfg;
    cfg.ram_bytes = 1024ull << 20;
    cfg.width = 128;
    cfg.height = 72;
    cfg.jit = false;
    Vm vm;
    if (!vm.create(cfg)) { std::printf("FAIL create\n"); return 3; }
    std::string uart;
    vm.on_uart([&](char c) { uart.push_back(c); });
    if (!vm.darwin_setup(out.data(), dec, "-v debug=0x14e wfe_events_sec=1000000", 128, 72, 0)) {
        std::printf("FAIL darwin_setup: %s\n", vm.last_boot_error().c_str());
        return 1;
    }
    std::printf("entry=%llx\n", (unsigned long long)vm.pc());
    {
        uint8_t adt[96] = {0};
        if (vm.peek(0x84C10000ULL, adt, 96)) {
            std::printf("ADT: ");
            for (int i = 0; i < 96; i += 4)
                std::printf("%02x%02x%02x%02x ", adt[i], adt[i+1], adt[i+2], adt[i+3]);
            std::printf("\n");
            std::fflush(stdout);
        }
    }
        if (std::getenv("DD_TRACE_X29")) vm.set_trace_x29(true);
    if (std::getenv("DD_AIC_TRACE")) vm.set_aic_trace(true);
    if (const char* wp = std::getenv("DD_WATCH")) {
        vm.set_watch(std::strtoull(wp, nullptr, 16),
                     std::getenv("DD_WATCH_N") ? std::strtoull(std::getenv("DD_WATCH_N"), nullptr, 10) : 1);
    }
    if (const char* wp = std::getenv("DD_WATCH2")) {
        vm.set_watch2(std::strtoull(wp, nullptr, 16),
                      std::getenv("DD_WATCH2_N") ? std::strtoull(std::getenv("DD_WATCH2_N"), nullptr, 10) : 1);
    }
    if (const char* mp = std::getenv("DD_MEM_WATCH")) {
        vm.set_mem_watch(std::strtoull(mp, nullptr, 16),
                         std::getenv("DD_MEM_WATCH_N") ? std::strtoull(std::getenv("DD_MEM_WATCH_N"), nullptr, 10) : 8);
    }
    std::fflush(stdout);

    bool str_dump = std::getenv("DD_WATCH_STR") != nullptr;
    uint64_t fault_pc_u = ~0ULL; static bool had_fault = false;
    int fault_reason = -1;
    uint64_t last_pc = 0; uint64_t last_block = ~0ULL; long long spin_ticks = 0; bool panic_done = false;
    for (long long i = 0; i < 2000000LL; i++) {
        auto e = vm.tick(20000);
        if (vm.pc() >= 0x82ca9430 && vm.pc() <= 0x82ca9498 && !panic_done) {
            panic_done = true;
            uint8_t buf[161] = {0};
            if (vm.reg(0) && vm.peek(vm.reg(0), buf, 160))
                std::printf("PC=%llx PANICSTR=%.160s\n", (unsigned long long)vm.pc(), (const char*)buf);
            std::printf("args:");
            for (int r = 0; r < 8; r++) std::printf(" x%d=%llx", r, (unsigned long long)vm.reg(r));
            std::printf("\n");
            /* Try reading strings from all arg registers */
            for (int r = 0; r < 8; r++) {
                uint64_t rv = vm.reg(r);
                if (rv > 0x80000000ULL && rv < 0xC0000000ULL) {
                    uint8_t sb[161] = {0};
                    if (vm.peek(rv, sb, 160)) {
                        bool printable = false;
                        for (int i = 0; i < 8; i++) if (sb[i] >= 0x20 && sb[i] < 0x7f) printable = true;
                        if (printable) std::printf("STR x%d@%llx=%.160s\n", r, (unsigned long long)rv, (const char*)sb);
                    }
                }
            }
            /* Read strings from callee-saved regs that often hold panic args */
            for (int r = 10; r < 31; r++) {
                uint64_t rv = vm.reg(r);
                if (rv > 0x80000000ULL && rv < 0xC0000000ULL) {
                    uint8_t sb[121] = {0};
                    if (vm.peek(rv, sb, 120)) {
                        bool printable = false;
                        int letters = 0;
                        for (int i = 0; i < 10; i++) if (sb[i] >= 0x20 && sb[i] < 0x7f) printable = true;
                        for (int i = 0; i < 120; i++) if (sb[i] >= 'a' && sb[i] <= 'z') letters++;
                        if (printable && letters > 10)
                            std::printf("ARGS x%d@%llx=%.120s\n", r, (unsigned long long)rv, (const char*)sb);
                    }
                }
            }
            /* Dump TTBR1 page table root to check DT mapping */
            {
                uint64_t ttbr1 = vm.dbg_sys(3);
                uint64_t tcr = vm.dbg_sys(1);
                std::printf("ttbr1=%llx tcr=%llx\n", (unsigned long long)ttbr1, (unsigned long long)tcr);
                /* Decode TCR: T0SZ[5:0], TG0[15:14], T1SZ[21:16], TG1[31:30] */
                int t0sz = tcr & 0x3F;
                int tg0 = (tcr >> 14) & 3;
                int t1sz = (tcr >> 16) & 0x3F;
                int tg1 = (tcr >> 30) & 3;
                std::printf("TCR: T0SZ=%d TG0=%d T1SZ=%d TG1=%d\n", t0sz, tg0, t1sz, tg1);
                /* Walk page table for VA 0x84c10000 (DT physical) */
                uint64_t va = 0x84c10000ULL;
                uint64_t l1_base = ttbr1 & 0xFFFFFFFFF000ULL;
                std::printf("PT walk for VA=%llx (DT):\n", (unsigned long long)va);
                /* L1 index depends on granule */
                for (int ps_idx = 0; ps_idx < 2; ps_idx++) {
                    const char* ps_name = ps_idx == 0 ? "4KB" : "16KB";
                    int l1_shift = ps_idx == 0 ? 39 : 36;
                    int l2_shift = ps_idx == 0 ? 30 : 25;
                    int l3_shift = ps_idx == 0 ? 21 : 14;
                    uint64_t l1_idx = (va >> l1_shift) & (ps_idx == 0 ? 0x1FF : 0x7FF);
                    uint64_t l1_desc = 0;
                    uint64_t l1_addr = l1_base + l1_idx * 8;
                    vm.peek(l1_addr, &l1_desc, 8);
                    std::printf("  %s L1[%llx]@%llx=%llx", ps_name, (unsigned long long)l1_idx,
                        (unsigned long long)l1_addr, (unsigned long long)l1_desc);
                    if (!(l1_desc & 1)) { std::printf(" INVALID\n"); continue; }
                    if (!(l1_desc & 2)) {
                        /* Block descriptor */
                        uint64_t pa = (l1_desc & 0xFFFFFFFFF000ULL) | (va & ((1ULL << l1_shift) - 1));
                        std::printf(" BLOCK PA=%llx\n", (unsigned long long)pa);
                        continue;
                    }
                    uint64_t l2_base = l1_desc & 0xFFFFFFFFF000ULL;
                    uint64_t l2_idx = (va >> l2_shift) & (ps_idx == 0 ? 0x1FF : 0x7FF);
                    uint64_t l2_desc = 0;
                    uint64_t l2_addr = l2_base + l2_idx * 8;
                    vm.peek(l2_addr, &l2_desc, 8);
                    std::printf(" -> L2[%llx]=%llx", (unsigned long long)l2_idx, (unsigned long long)l2_desc);
                    if (!(l2_desc & 1)) { std::printf(" INVALID\n"); continue; }
                    if (!(l2_desc & 2)) {
                        uint64_t pa = (l2_desc & 0xFFFFFFFFF000ULL) | (va & ((1ULL << l2_shift) - 1));
                        std::printf(" BLOCK PA=%llx\n", (unsigned long long)pa);
                        continue;
                    }
                    uint64_t l3_base = l2_desc & 0xFFFFFFFFF000ULL;
                    uint64_t l3_idx = (va >> l3_shift) & (ps_idx == 0 ? 0x1FF : 0x7FF);
                    uint64_t l3_desc = 0;
                    uint64_t l3_addr = l3_base + l3_idx * 8;
                    vm.peek(l3_addr, &l3_desc, 8);
                    std::printf(" -> L3[%llx]=%llx", (unsigned long long)l3_idx, (unsigned long long)l3_desc);
                    if (!(l3_desc & 1)) { std::printf(" INVALID\n"); continue; }
                    uint64_t pa = (l3_desc & 0xFFFFFFFFF000ULL) | (va & ((1ULL << l3_shift) - 1));
                    std::printf(" PAGE PA=%llx\n", (unsigned long long)pa);
                }
            }
            std::fflush(stdout);
        }
        // Latch a spin when the PC stays inside the same 16-byte block across
        // ticks — catches `wfe;b .` and tighter `b .` self-loops alike without
        // firing on ordinary 2-instruction poll loops.
        if ((vm.pc() & ~0xFULL) == last_block) {
            spin_ticks++;
            if (spin_ticks == 400) {
                std::printf("SPIN at pc=%llx insns=%llx\n", (unsigned long long)vm.pc(),
                    (unsigned long long)vm.insns());
                {
                    uint64_t base = vm.pc();
                    std::printf("code around spin:\n");
                    for (uint64_t a = base - 16; a < base + 24; a += 4) {
                        uint32_t w = 0; vm.peek(a, &w, 4);
                        std::printf("  %llx: %08x\n", (unsigned long long)a, w);
                    }
                    uint64_t lr = vm.reg(30);
                    std::printf("caller around x30=%llx:\n", (unsigned long long)lr);
                    for (uint64_t a = lr - 8; a < lr + 8; a += 4) {
                        uint32_t w = 0; vm.peek(a, &w, 4);
                        std::printf("  %llx: %08x\n", (unsigned long long)a, w);
                    }
                }
                vm.dump_trace();
                for (int r = 0; r < 31; r++)
                    std::printf("x%d=%llx\n", r, (unsigned long long)vm.reg(r == 31 ? 30 : r));
                {
                    /* Live-translate the timer struct VA through the CURRENT TTBR1 */
                    uint64_t tva = 0xfffffe000a90ed80ULL;
                    uint64_t ttbr1 = vm.dbg_sys(3) & 0xFFFFFFFFF000ULL;
                    uint64_t l1w = 0;
                    vm.peek(ttbr1 + ((tva >> 36) & 0x7FF) * 8, &l1w, 8);
                    std::printf("TSX: VA=%llx TTBR1=%llx L1=%llx\n",
                        (unsigned long long)tva, (unsigned long long)ttbr1, (unsigned long long)l1w);
                    if (l1w & 1) {
                        uint64_t l2b = l1w & 0xFFFFFFFFF000ULL;
                        uint64_t l2w = 0;
                        vm.peek(l2b + ((tva >> 25) & 0x7FF) * 8, &l2w, 8);
                        std::printf("TSX L2=%llx\n", (unsigned long long)l2w);
                        if (l2w & 1) {
                            if (l2w & 2) {
                                uint64_t l3b = l2w & 0xFFFFFFFFF000ULL;
                                uint64_t l3w = 0;
                                vm.peek(l3b + ((tva >> 14) & 0x7FF) * 8, &l3w, 8);
                                std::printf("TSX L3=%llx PA=%llx\n", (unsigned long long)l3w,
                                    (unsigned long long)((l3w & 0xFFFFFFFFF000ULL) | (tva & 0x3FFF)));
                            } else {
                                std::printf("TSX BLOCK PA=%llx\n",
                                    (unsigned long long)((l2w & 0xFFFFFFFFF000ULL) | (tva & 0x1FFFFFF)));
                            }
                        }
                    }
                }
                std::printf("timer: cntv_ctl=%llx cntv_cval=%llx cntpct=%llx cntp_ctl=%llx\n",
                    (unsigned long long)vm.dbg_sys(10), (unsigned long long)vm.dbg_sys(11),
                    (unsigned long long)vm.dbg_sys(12), (unsigned long long)vm.dbg_sys(13));
                {
                    // Walk the timer chain: cpu_data(tpidr) -> +0x198 -> timer struct
                    uint64_t cd = vm.dbg_sys(14);
                    // VA -> PA via the boot linear map (linked base <-> load base)
                    auto va2pa = [](uint64_t va) {
                        return va - 0xfffffe0007004000ULL + 0x81004000ULL;
                    };
                    uint64_t ts = 0;
                    if (vm.peek(va2pa(cd + 0x198), &ts, 8) && ts) {
                        std::printf("timer chain: cpu_data=%llx [+0x198]=%llx\n",
                            (unsigned long long)cd, (unsigned long long)ts);
                        for (int q = 0; q < 0x90; q += 8) {
                            uint64_t v = 0;
                            if (vm.peek(va2pa(ts + q), &v, 8))
                                std::printf("  TS[%x]@%llx=%llx\n", q,
                                    (unsigned long long)(ts + q), (unsigned long long)v);
                        }
                    } else {
                        std::printf("timer chain: cpu_data=%llx [+0x198] unreadable/zero\n",
                            (unsigned long long)cd);
                    }
                }
                std::printf("sysreg: sctlr=%llx tcr=%llx ttbr0=%llx ttbr1=%llx vbar=%llx esr=%llx far=%llx elr=%llx\n",
                    (unsigned long long)vm.dbg_sys(0), (unsigned long long)vm.dbg_sys(1),
                    (unsigned long long)vm.dbg_sys(2), (unsigned long long)vm.dbg_sys(3),
                    (unsigned long long)vm.dbg_sys(4), (unsigned long long)vm.dbg_sys(7),
                    (unsigned long long)vm.dbg_sys(8), (unsigned long long)vm.dbg_sys(9));
                break;
            }
        } else spin_ticks = 0;
        last_pc = vm.pc();
        last_block = vm.pc() & ~0xFULL;
        if (i % 2000 == 0) {
            std::printf("t%lld pc=%llx insns=%llx uart=%zu\n", i, (unsigned long long)vm.pc(),
                (unsigned long long)vm.insns(), uart.size());
            std::fflush(stdout);
        }
        if (e.reason == dd::Exit::Inval || e.reason == dd::Exit::Fault) {
            fault_pc_u = vm.pc();
            had_fault = true;
            fault_reason = (int)e.reason;
            std::printf("fault-imm=%llx\n", (unsigned long long)e.imm);
            break;
        }
        if (e.reason == dd::Exit::Hlt) {
            for (int r = 0; r < 12; r++) {
                uint64_t a = vm.reg(r);
                if (a > 0x80000000ULL && a < 0x88000000ULL) {
                    uint8_t sbuf[65] = {0};
                    if (vm.peek(a, sbuf, 64)) {
                        bool printable = false;
                        for (int i = 0; i < 8; i++) if (sbuf[i] >= 0x20 && sbuf[i] < 0x7f) printable = true;
                        if (printable) std::printf("STR x%d=%.64s\n", r, (const char*)sbuf);
                    }
                }
            }
            if (str_dump && vm.reg(0)) {
                uint8_t sbuf[161] = {0};
                if (vm.peek(vm.reg(0), sbuf, 160))
                    std::printf("X0STR=%.160s\n", (const char*)sbuf);
                std::fflush(stdout);
            }
            if (str_dump) {
                for (int r = 0; r < 31; r++) {
                    uint64_t rv = vm.reg(r);
                    std::printf("R[%d]=%llx\n", r, (unsigned long long)rv);
                }
                for (int k = 0; k < 16; k++) {
                    uint64_t v = 0;
                    uint64_t a = 0x83a1bd00ULL + (uint64_t)k * 8;
                    if (vm.peek(a, &v, 8))
                        std::printf("T[%d]@%llx=%llx\n", k, (unsigned long long)a, (unsigned long long)v);
                }
                for (uint64_t a = 0x80800000ULL; a < 0x81000000ULL; a += 8) {
                    uint64_t v = 0;
                    if (vm.peek(a, &v, 8)) {
                        if ((v & 0xFFFFFFFFULL) == 0x016E3600ULL)
                            std::printf("TB24@%llx = %llx\n", (unsigned long long)a, (unsigned long long)v);
                        if ((v & 0xFFFFFFFFULL) == 0xFFFFFFFEULL && a >= 0x808c5000ULL && a < 0x808c6000ULL)
                            std::printf("EVTI@%llx\n", (unsigned long long)a);
                    }
                }
                {
                    uint64_t dtp = 0, rev = 0, mtype = 0;
                    vm.peek(0x84C30000ULL + 104, &dtp, 8);
                    vm.peek(0x84C30000ULL, &rev, 8);
                    vm.peek(0x84C30000ULL + 96, &mtype, 8);
                    std::printf("BA: dtp=%llx rev=%llx m96=%llx\n",
                        (unsigned long long)dtp, (unsigned long long)rev, (unsigned long long)mtype);
                    uint8_t rb[128] = {0};
                    if (vm.peek(0x84C30000ULL, rb, 128)) {
                        std::printf("BA0: ");
                        for (int i = 0; i < 128; i += 4)
                            std::printf("%02x%02x%02x%02x ", rb[i], rb[i+1], rb[i+2], rb[i+3]);
                        std::printf("\n");
                    }
                }
                {
                    int runs = 0;
                    for (uint64_t a = 0x80000000ULL; a < 0x82000000ULL && runs < 20; a += 8) {
                        uint64_t v = 0;
                        if (vm.peek(a, &v, 8)) {
                            uint8_t b[8];
                            memcpy(b, &v, 8);
                            int printable = 0, letters = 0;
                            for (int i = 0; i < 8; i++) {
                                if (b[i] >= 0x20 && b[i] < 0x7f) printable++;
                                if ((b[i] >= 'a' && b[i] <= 'z') || (b[i] >= 'A' && b[i] <= 'Z')) letters++;
                            }
                            if (printable >= 7 && letters >= 4) {
                                char t[9] = {0};
                                memcpy(t, b, 8);
                                std::printf("RAMTXT@%llx: %.8s\n", (unsigned long long)a, t);
                                runs++;
                            }
                        }
                    }
                }
                int fb_printed = 0;
                for (uint64_t fb = 0x10000000ULL; fb < 0x10000000ULL + 0x9000ULL && fb_printed < 200; fb += 8) {
                    uint64_t fv = 0;
                    if (vm.peek(fb, &fv, 8) && fv) {
                        char txt[9] = {0};
                        bool has_text = false;
                        for (int i = 0; i < 8; i++) {
                            char c = (char)(fv >> (8*i));
                            txt[i] = (c >= 0x20 && c < 0x7f) ? c : '.';
                            if (c >= 0x20 && c < 0x7f) has_text = true;
                        }
                        if (has_text) { fb_printed++; std::printf("FB@%llx: %.8s\n", (unsigned long long)fb, txt); }
                    }
                }
                std::fflush(stdout);
            }
            if (false) {
                for (int k = 0; k < 10; k++) {
                    uint64_t v = 0;
                    if (vm.peek(vm.reg(3) + (uint64_t)k * 8, &v, 8))
                        std::printf("S3[%d]@%llx=%llx\n", k,
                            (unsigned long long)(vm.reg(3) + (uint64_t)k * 8), (unsigned long long)v);
                }
                for (int k = 0; k < 10; k++) {
                    uint64_t v = 0;
                    if (vm.peek(vm.reg(3) + 0x80 + (uint64_t)k * 8, &v, 8))
                        std::printf("S3H[%d]@%llx=%llx\n", k,
                            (unsigned long long)(vm.reg(3) + 0x80 + (uint64_t)k * 8), (unsigned long long)v);
                }
                std::fflush(stdout);
            }
            break;
        }
        if (uart.size() > 64) break;
    }
    vm.stop();
    if (had_fault) {
        std::printf("FAULT reason=%d pc=%llx\n", fault_reason, (unsigned long long)fault_pc_u);
        for (uint64_t a = (fault_pc_u & ~7ULL) - 0x10; a < fault_pc_u + 0x30; a += 4) {
            uint32_t w2 = 0;
            vm.peek(a, &w2, 4);
            std::printf("%llx: %08x\n", (unsigned long long)a, w2);
        }
    }
    std::printf("uart[%zu]=%.120s\n", uart.size(), uart.substr(0, 120).c_str());
    std::printf("state=%d\n", vm.state());
    return 0;
}
