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

    std::vector<uint8_t> out(256ull << 20);
    size_t dec = 0;
    if (memcmp(data.data(), "\xcf\xfa\xed\xfe", 4) == 0) {
        // raw Mach-O input (e.g. /tmp/kc_macho.bin) — skip DER/bvx2 entirely
        dec = data.size();
        if (dec > out.size()) { std::printf("FAIL too big\n"); return 2; }
        memcpy(out.data(), data.data(), dec);
        std::printf("raw mach-o %zu bytes\n", dec);
    } else {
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
        dec = lzfse_decode_buffer(out.data(), out.size(), payload, plen, nullptr);
        std::printf("decoded %zu bytes\n", dec);
        if (dec == 0) { std::printf("FAIL lzfse decode\n"); return 2; }
        if (memcmp(out.data(), "\xcf\xfa\xed\xfe", 4) != 0) {
            std::printf("FAIL not mach-o\n");
            return 2;
        }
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
    const char* cmdline = std::getenv("DD_CMDLINE");
    if (!cmdline) cmdline = "-v debug=0x14e wfe_events_sec=1000000";
    if (!vm.darwin_setup(out.data(), dec, cmdline, 128, 72, 0)) {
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
    bool panic_entry_done = false;
    // panic() entry — the waitq timeout callsite bl's here from 0xa541660.
    // The engine watch stops the batch at this exact pc (see Cpu::batch_interp
    // watch_stop_), so regs/stack below are the live panic args, and we skip
    // the ~10B-insn console-print loop that precedes the udf.
    const uint64_t PANIC_ENT = 0xfffffe000a53ae88ULL;
    if (!std::getenv("DD_WATCH")) vm.set_watch(PANIC_ENT, 1);
    long long max_ticks = 2000000LL;
    if (const char* mt = std::getenv("DD_TICKS")) max_ticks = std::strtoll(mt, nullptr, 10);
    for (long long i = 0; i < max_ticks; i++) {
        auto e = vm.tick(20000);
        if (vm.watch_stop() && !panic_entry_done) {
            panic_entry_done = true;
            auto vpeek = [&](uint64_t va, void* v, size_t n) {
                return vm.peek(va - 0xfffffe0007004000ULL + 0x81004000ULL, v, n);
            };
            std::printf("PANIC-ENTRY insns=%llx\n", (unsigned long long)vm.insns());
            for (int r = 0; r < 31; r++)
                std::printf(" x%d=%llx", r, (unsigned long long)vm.reg(r));
            std::printf("\nsp=%llx spsr=%llx tpidr=%llx\n",
                (unsigned long long)vm.dbg_sys(17),
                (unsigned long long)vm.dbg_sys(16),
                (unsigned long long)vm.dbg_sys(14));
            // string args: dump any reg that points at printable text
            for (int r = 0; r < 8; r++) {
                uint64_t rv = vm.reg(r);
                uint8_t sb[201] = {0};
                if (rv > 0xfffffe0000000000ULL && vpeek(rv, sb, 200)) {
                    int pr = 0;
                    for (int i = 0; i < 24; i++) if (sb[i] >= 0x20 && sb[i] < 0x7f) pr++;
                    if (pr > 12) std::printf("STR x%d@%llx=%.200s\n", r,
                        (unsigned long long)rv, (const char*)sb);
                }
            }
            vm.dump_trace();
            // *address seen through the live translation + physical contents
            {
                uint64_t a1 = vm.reg(1);
                uint64_t pa1 = vm.dbg_translate(a1);
                uint64_t v = 0;
                bool ok = pa1 != ~0ULL && vm.peek(pa1, &v, 8);
                std::printf("X1VAL va=%llx pa=%llx *va=%llx\n",
                    (unsigned long long)a1, (unsigned long long)pa1,
                    (unsigned long long)v * (ok ? 1 : 0));
            }
            // zone-table scan: count u16 @0xaba4852, entries @0xaba4880
            // stride 0xc0; the wire helper wants flag 0x40 @+0x3c and a
            // nonzero size @+0x8c.  Dump so a NULL-pick is explainable.
            {
                uint64_t cnt = 0;
                if (vpeek(0xfffffe000aba4852ULL, &cnt, 2)) {
                    cnt &= 0xffff;
                    std::printf("ZONES n=%llu\n", (unsigned long long)cnt);
                    for (uint64_t i = 0; i < cnt && i < 40; i++) {
                        uint64_t zb = 0xfffffe000aba4880ULL + i * 0xc0;
                        uint64_t fl = 0, sz = 0;
                        vpeek(zb + 0x3c, &fl, 1);
                        vpeek(zb + 0x8c, &sz, 4);
                        std::printf("  z[%02d] @%llx flag=%02x sz=%x\n",
                            (int)i, (unsigned long long)zb,
                            (unsigned)fl & 0xff, (unsigned)sz & 0xffffffff);
                    }
                    // full hex of zone[1] + zone[16] — is ANY field nonzero?
                    for (int w = 0; w < 2; w++) {
                        uint64_t zb = 0xfffffe000aba4880ULL + (w ? 16 : 1) * 0xc0;
                        std::printf("  zfull[%d]:", w ? 16 : 1);
                        for (int b = 0; b < 0xc0; b += 8) {
                            uint64_t q = 0; vpeek(zb + b, &q, 8);
                            if (q) std::printf(" +%x=%llx", b,
                                (unsigned long long)q);
                        }
                        std::printf("\n");
                    }
                    // zone_info ranges around zi_meta_range (@0x7896c98):
                    //   map@-0x10 meta@+0 bits@+0x10 xtra@+0x20 ...
                    std::printf("ZINFO:");
                    for (int b = -0x20; b < 0xa0; b += 8) {
                        uint64_t q = 0;
                        if (vpeek(0xfffffe0007896c98ULL + b, &q, 8) && q)
                            std::printf(" %+x=%llx", b, (unsigned long long)q);
                    }
                    std::printf("\n");
                    // zi_bits_range @0x7896ca8 {min,max}; zba_meta at min+0x4000
                    // with zbam_left@+0 zbam_right@+4.
                    uint64_t bmin = 0, bmax = 0;
                    vpeek(0xfffffe0007896ca8ULL, &bmin, 8);
                    vpeek(0xfffffe0007896cb0ULL, &bmax, 8);
                    std::printf("ZBITS min=%llx max=%llx size=%llx\n",
                        (unsigned long long)bmin, (unsigned long long)bmax,
                        (unsigned long long)(bmax - bmin));
                    if (bmin) {
                        uint64_t bl = 0, br = 0;
                        vpeek(bmin + 0x4000, &bl, 4);
                        vpeek(bmin + 0x4004, &br, 4);
                        std::printf("ZBAM left=%u right=%u cap=%llx\n",
                            (unsigned)bl, (unsigned)br,
                            (unsigned long long)((bmax - bmin) >> 14));
                    }
                    // wide zone_info / sizing sweep — find zi_map_range,
                    // zone_map_range, zone_pages_wired_max, zone_*_size.
                    std::printf("ZWIDE:");
                    for (uint64_t a = 0xfffffe0007896c00ULL;
                         a < 0xfffffe0007896e00ULL; a += 8) {
                        uint64_t q = 0;
                        if (vpeek(a, &q, 8) && q)
                            std::printf(" %llx=%llx", a & 0xfff,
                                (unsigned long long)q);
                    }
                    std::printf("\n");
                }
            }
            // stack: varargs past x7 live here; extend through the park
            // frames (frame[3]/[4] live ~0x200-0x300 up) so saved x19/x24
            // (the lock object and the bucket) are visible.
            uint64_t sp = vm.dbg_sys(17);
            for (int k = 0; k < 96; k++) {
                uint64_t v = 0;
                if (vpeek(sp + k * 8, &v, 8))
                    std::printf("STK[%02d]@%llx=%llx\n", k,
                        (unsigned long long)(sp + k * 8), (unsigned long long)v);
            }
            // dump bootstrap page tables: TTBR0/TTBR1 roots + first entries
            // each, so an L1 hole that panics phystokv is visible directly.
            for (int t = 0; t < 2; t++) {
                uint64_t tt = vm.dbg_sys(t ? 3 : 2) & 0xFFFFFFFFF000ULL;
                int nz = 0;
                for (int k = 0; k < 2048; k++) {
                    uint64_t v = 0;
                    if (vm.peek(tt + k * 8, &v, 8) && v) nz++;
                }
                std::printf("PT ttbr%d=%llx nz=%d\n", t ? 1 : 0,
                    (unsigned long long)tt, nz);
                for (int k = 0; k < 16; k++) {
                    uint64_t v = 0;
                    if (vm.peek(tt + k * 8, &v, 8) && v)
                        std::printf("  L1[%d]=%llx\n", k, (unsigned long long)v);
                }
                for (int k = 0; k < 2048 && nz; k++) {
                    uint64_t v = 0;
                    if (vm.peek(tt + k * 8, &v, 8) && v) {
                        std::printf("  L1[%d]=%llx\n", k, (unsigned long long)v);
                        if (--nz > 24) break;
                    }
                }
            }
            // KVA L2 table (target of ttbr1 L1[2016]) — does it cover the
            // __DATA_CONST VA kvtophys choked on?  VA 0xfffffe00078a0000 →
            // L2 index (va>>25)&0x7ff = 0x3c5.
            {
                uint64_t l2 = 0x818ac000ULL;
                int nz = 0; uint64_t first = 0, last = 0;
                for (int k = 0; k < 2048; k++) {
                    uint64_t v = 0;
                    if (vm.peek(l2 + k * 8, &v, 8) && v) {
                        if (!nz) first = k; last = k; nz++;
                        if (k < 40)
                            std::printf("  KVA-L2[%x]=%llx\n", k, (unsigned long long)v);
                    }
                }
                std::printf("KVA-L2 %llx nz=%d first=%llx last=%llx\n",
                    (unsigned long long)l2, nz, (unsigned long long)first, (unsigned long long)last);
            }
            // kvtophys descriptor-walk globals (0xa068ba8):
            //   window = [0xabc5000+0x2a8), desc = [0xabc5000+0x2b8], leaf=[0xabc5000+0x298]
            {
                auto vp2 = [&](uint64_t va, uint64_t* v) {
                    return vm.peek(va - 0xfffffe0007004000ULL + 0x81004000ULL, v, 8);
                };
                uint64_t wlo = 0, whi = 0, desc = 0, leaf = 0;
                vp2(0xfffffe000abc52a8ULL, &wlo); vp2(0xfffffe000abc52b0ULL, &whi);
                vp2(0xfffffe000abc52b8ULL, &desc); vp2(0xfffffe000abc5298ULL, &leaf);
                std::printf("KVW win=[%llx,%llx) desc=%llx leaf=%llx\n",
                    (unsigned long long)wlo, (unsigned long long)whi,
                    (unsigned long long)desc, (unsigned long long)leaf);
                if (desc > 0xfffffe0000000000ULL) {
                    uint64_t idx = 0, cnt = 0, ents = 0, m70 = 0;
                    vp2(desc + 0x40, &idx); vp2(desc + 0x48, &cnt);
                    vp2(desc + 0x00, &ents); vp2(desc + 0x70, &m70);
                    std::printf("KVD idx=%llx cnt=%llx ents=%llx f70=%llx\n",
                        (unsigned long long)idx, (unsigned long long)cnt,
                        (unsigned long long)ents, (unsigned long long)m70);
                    for (uint64_t k = 0; k < cnt + 1 && k < 8; k++) {
                        std::printf("  KVD[%llu] @%llx:", (unsigned long long)k,
                            (unsigned long long)(desc + k * 0x38));
                        for (int f = 0; f < 7; f++) {
                            uint64_t v = 0; vp2(desc + k * 0x38 + f * 8, &v);
                            std::printf(" %llx", (unsigned long long)v);
                        }
                        std::printf("\n");
                    }
                }
            }
            // the waitq arg is x21 (fmt "waitq(%p)" → arg1 = orig x0 of the
            // timeout reporter = the bucket at a9f24b0): translate via the
            // LIVE TTBR1 and dump the struct + ticket lock at the real PA.
            {
                uint64_t wq = vm.reg(21);
                uint64_t pa = vm.dbg_translate(wq);
                std::printf("waitq-live: va=%llx pa=%llx\n",
                    (unsigned long long)wq, (unsigned long long)pa);
                if (pa != ~0ULL) {
                    for (int k = 0; k < 0x20; k += 4) {
                        uint32_t v = 0;
                        if (vm.peek(pa + k, &v, 4))
                            std::printf("WQ[%02x]@%llx=%08x\n", k,
                                (unsigned long long)(wq + k), v);
                    }
                }
                // also dump the ticket word the spin loop actually polls —
                // x19 in the slow-path fn = the lock ptr (bucket+4)
                uint64_t lk = vm.reg(19);
                uint64_t lpa = vm.dbg_translate(lk);
                std::printf("lock-live: va=%llx pa=%llx\n",
                    (unsigned long long)lk, (unsigned long long)lpa);
                if (lpa != ~0ULL) {
                    uint32_t v = 0;
                    if (vm.peek(lpa, &v, 4))
                        std::printf("LOCK[%llx]=%08x nticket=%x cticket=%x\n",
                            (unsigned long long)lk, v, (v >> 24) & 0xff, (v >> 16) & 0xff);
                }
                // the contended lck_mtx: a9bc508/lockdata@a9bc510 — check the
                // LIVE translation (kernel may have remapped __DATA) and the
                // live value vs boot-map value.
                for (uint64_t va = 0xfffffe000a9bc500ULL; va <= 0xfffffe000a9bc518ULL; va += 8) {
                    uint64_t pa2 = vm.dbg_translate(va);
                    uint64_t lv = 0, bv = 0;
                    if (pa2 != ~0ULL) vm.peek(pa2, &lv, 8);
                    vm.peek(va - 0xfffffe0007004000ULL + 0x81004000ULL, &bv, 8);
                    std::printf("LCK va=%llx pa=%llx live=%llx boot=%llx\n",
                        (unsigned long long)va, (unsigned long long)pa2,
                        (unsigned long long)lv, (unsigned long long)bv);
                }
                // the reported waitq (x2 of panic) — translate + dump
                {
                    uint64_t wq2 = vm.reg(2);
                    uint64_t pa3 = vm.dbg_translate(wq2);
                    std::printf("arg2-live: va=%llx pa=%llx\n",
                        (unsigned long long)wq2, (unsigned long long)pa3);
                    if (pa3 != ~0ULL)
                        for (int k = 0; k < 0x18; k += 4) {
                            uint32_t v = 0;
                            if (vm.peek(pa3 + k, &v, 4))
                                std::printf("WQ2[%02x]=%08x\n", k, v);
                        }
                }
            }
            std::fflush(stdout);
            break;
        }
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
    // Runs end here on budget exhaustion OR fault: dump the wait state so
    // the parked loop's timer/IRQ setup is visible (WFE spin diagnostics).
    {
        std::printf("END pc=%llx insns=%llx\n", (unsigned long long)vm.pc(),
            (unsigned long long)vm.insns());
        std::printf("timer: cntv_ctl=%llx cntv_cval=%llx cntpct=%llx cntp_ctl=%llx cntp_cval=%llx\n",
            (unsigned long long)vm.dbg_sys(10), (unsigned long long)vm.dbg_sys(11),
            (unsigned long long)vm.dbg_sys(12), (unsigned long long)vm.dbg_sys(13),
            (unsigned long long)vm.dbg_sys(15));
        std::printf("gic: pend0=%08x en0=%08x ctlr=%06x pmr=%x\n",
            vm.dbg_gic(0), vm.dbg_gic(1), vm.dbg_gic(2), vm.dbg_gic(3));
        {
            // waitq hash-table state: table base/size live in __DATA_CONST
            // globals; the bucket at a9f24b0 is the one our waiters fight over.
            auto vpeek = [&](uint64_t va) {
                uint64_t v = 0;
                return vm.peek(va - 0xfffffe0007004000ULL + 0x81004000ULL, &v, 8) ? v : ~0ULL;
            };
            uint64_t tbl = vpeek(0xfffffe00077f6af8ULL);
            uint64_t tsz = vpeek(0xfffffe00077f6b00ULL);
            std::printf("waitq: table=%llx size=%llx bucket[a9f24b0]=%llx next=%llx\n",
                (unsigned long long)tbl, (unsigned long long)tsz,
                (unsigned long long)vpeek(0xfffffe000a9f24b0ULL),
                (unsigned long long)vpeek(0xfffffe000a9f24b8ULL));
            if (tbl != ~0ULL && tsz != ~0ULL && tsz && tsz < 0x10000) {
                // count initialized buckets (nonzero flags word)
                uint64_t inited = 0;
                for (uint64_t i = 0; i < tsz; i++) {
                    uint64_t w = vpeek(tbl + i * 0x18ULL);
                    if (w != ~0ULL && (w & 0xFF)) inited++;
                }
                std::printf("waitq: %llu/%llu buckets have nonzero flags\n",
                    (unsigned long long)inited, (unsigned long long)tsz);
            }
        }
        {
            // The parked wait's event word (x19) and its current generation.
            uint64_t ev = vm.reg(19), w = 0;
            if (vm.peek(ev - 0xfffffe0007004000ULL + 0x81004000ULL, &w, 8))
                std::printf("event: x19=%llx word=%llx gen=%llx\n",
                    (unsigned long long)ev, (unsigned long long)w,
                    (unsigned long long)((w >> 16) & 0xFF));
        }
        {
            // Walk the frame-pointer chain: XNU keeps x29 frames; the return
            // addresses identify the whole wait call stack.
            uint64_t fp = vm.reg(29);
            for (int f = 0; f < 12 && fp; f++) {
                uint64_t v[2] = {0, 0};
                if (!vm.peek(fp - 0xfffffe0007004000ULL + 0x81004000ULL, v, 16)) break;
                std::printf("frame[%d] fp=%llx ret=%llx\n", f,
                    (unsigned long long)v[0], (unsigned long long)v[1]);
                if (v[0] <= fp || v[0] - fp > 0x10000) break;
                fp = v[0];
            }
        }
        std::printf("sysreg: sctlr=%llx tcr=%llx ttbr0=%llx ttbr1=%llx vbar=%llx esr=%llx far=%llx elr=%llx tpidr=%llx\n",
            (unsigned long long)vm.dbg_sys(0), (unsigned long long)vm.dbg_sys(1),
            (unsigned long long)vm.dbg_sys(2), (unsigned long long)vm.dbg_sys(3),
            (unsigned long long)vm.dbg_sys(4), (unsigned long long)vm.dbg_sys(7),
            (unsigned long long)vm.dbg_sys(8), (unsigned long long)vm.dbg_sys(9),
            (unsigned long long)vm.dbg_sys(14));
        std::printf("spsr=%llx (i=%llu)\n",
            (unsigned long long)vm.dbg_sys(16),
            (unsigned long long)((vm.dbg_sys(16) >> 7) & 1));
        for (int r = 0; r < 31; r++)
            std::printf("x%d=%llx\n", r, (unsigned long long)vm.reg(r));
        std::fflush(stdout);
    }
    {
        // waitq hash-table state (also on panic runs): table base/size live in
        // __DATA_CONST globals; bucket a9f24b0 is the one our waiters fight over.
        auto vpeek = [&](uint64_t va) {
            uint64_t v = 0;
            return vm.peek(va - 0xfffffe0007004000ULL + 0x81004000ULL, &v, 8) ? v : ~0ULL;
        };
        uint64_t tbl = vpeek(0xfffffe00077f6af8ULL);
        uint64_t tsz = vpeek(0xfffffe00077f6b00ULL);
        std::printf("waitq: table=%llx size=%llx bucket[a9f24b0]=%llx next=%llx\n",
            (unsigned long long)tbl, (unsigned long long)tsz,
            (unsigned long long)vpeek(0xfffffe000a9f24b0ULL),
            (unsigned long long)vpeek(0xfffffe000a9f24b8ULL));
        {
            uint32_t w4 = 0;
            if (vm.peek(0xfffffe00077f6b00ULL - 0xfffffe0007004000ULL + 0x81004000ULL, &w4, 4))
                std::printf("waitq: g_num(32)=%u thread_max=%llx memsrc[a98c8f0]=%llx tunable[a8e9bd4]=%llx\n",
                    w4,
                    (unsigned long long)vpeek(0xfffffe000a8ea9bcULL),
                    (unsigned long long)vpeek(0xfffffe000a98c8f0ULL),
                    (unsigned long long)vpeek(0xfffffe000a8e9bd4ULL));
        }
        if (tbl != ~0ULL && tsz != ~0ULL && tsz && tsz < 0x10000) {
            uint64_t inited = 0;
            for (uint64_t i = 0; i < tsz; i++) {
                uint64_t w = vpeek(tbl + i * 0x18ULL);
                if (w != ~0ULL && (w & 0xFF)) inited++;
            }
            std::printf("waitq: %llu/%llu buckets have nonzero flags\n",
                (unsigned long long)inited, (unsigned long long)tsz);
        }
        // arm_vm_init sizing globals — sane_size = mem_size - (avail_start -
        // gPhysBase). zone_bits_size=0x4000 implies sane_size ~4MB.
        for (uint64_t va = 0xfffffe000789d000ULL; va <= 0xfffffe000789d200ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  vmgl[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        for (uint64_t va = 0xfffffe0007971900ULL; va <= 0xfffffe00079719c0ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  avail[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        for (uint64_t va = 0xfffffe0007965100ULL; va <= 0xfffffe0007965200ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  phys[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        for (uint64_t va = 0xfffffe000ac83c00ULL; va <= 0xfffffe000ac83dc0ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  zsize[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        // zone_info block: zi_map_range@+0 ro@+0x10 meta@+0x20 bits@+0x30
        //   xtra@+0x40 meta_base@+0x50  (zone_info base = zi_meta_range-0x20)
        std::printf("ZINFO:\n");
        for (uint64_t va = 0xfffffe0007896c78ULL; va <= 0xfffffe0007896cd0ULL; va += 8)
            std::printf("  zi[%llx]=%llx\n", (unsigned long long)va,
                (unsigned long long)vpeek(va));
        // zba_meta() = zi_bits_range.min + 0x100 (sizeof header). zbam_left@+0
        // zbam_right@+4, then zbam_lists[order] heads {next,unused}=8B each.
        {
            uint64_t bm = vpeek(0xfffffe0007896ca8ULL);  // zi_bits_range.min
            std::printf("ZBA bits_min=%llx\n", (unsigned long long)bm);
            if (bm && bm != ~0ULL) {
                uint64_t meta = bm + 0x100;
                std::printf("  zbam left=%llx right=%llx\n",
                    (unsigned long long)vpeek(meta) & 0xffffffff,
                    (unsigned long long)(vpeek(meta) >> 32));
                for (int o = 0; o < 11; o++) {
                    uint64_t h = vpeek(meta + 8 + o*8);
                    uint64_t hx = vpeek(meta + 8 + 11*8 + o*8);
                    std::printf("    list[%d]=%llx  xlist[%d]=%llx\n", o,
                        (unsigned long long)h, o, (unsigned long long)hx);
                }
            }
        }
    }
    if (had_fault) {
        std::printf("FAULT reason=%d pc=%llx\n", fault_reason, (unsigned long long)fault_pc_u);
        for (uint64_t a = (fault_pc_u & ~7ULL) - 0x10; a < fault_pc_u + 0x30; a += 4) {
            uint32_t w2 = 0;
            vm.peek(a, &w2, 4);
            std::printf("%llx: %08x\n", (unsigned long long)a, w2);
        }
        // The panic path ends in a deliberate UDF after stashing context into a
        // per-CPU debug buffer. Registers + the console msgbuf identify what
        // panicked. peek() is physical-only: VAs go through the boot linear
        // map (linked base <-> load base).
        auto vpeek = [&](uint64_t va) {
            uint64_t v = 0;
            return vm.peek(va - 0xfffffe0007004000ULL + 0x81004000ULL, &v, 8) ? v : ~0ULL;
        };
        for (int r = 0; r < 31; r++)
            std::printf("x%d=%llx\n", r, (unsigned long long)vm.reg(r));
        {
            // Panic-varargs window: the caller's saved fp chain marks each
            // frame; dump every word between panic's fp and 2 frames up so
            // stp'd varargs (fmt args, return code, file/line) are visible.
            uint64_t fp = vm.reg(29);
            for (int f = 0; f < 4 && fp; f++) {
                uint64_t v[2] = {0, 0};
                if (!vm.peek(fp - 0xfffffe0007004000ULL + 0x81004000ULL, v, 16)) break;
                for (uint64_t a = fp; a < v[0] && a < fp + 0x200; a += 8) {
                    uint64_t w = 0;
                    vm.peek(a - 0xfffffe0007004000ULL + 0x81004000ULL, &w, 8);
                    std::printf("  stk[f%d]%llx=%llx\n", f,
                        (unsigned long long)a, (unsigned long long)w);
                }
                if (v[0] <= fp || v[0] - fp > 0x10000) break;
                fp = v[0];
            }
        }
        std::printf("sp=%llx spsr=%llx esr=%llx far=%llx elr=%llx tpidr=%llx\n",
            (unsigned long long)vm.dbg_sys(17),
            (unsigned long long)vm.dbg_sys(16), (unsigned long long)vm.dbg_sys(7),
            (unsigned long long)vm.dbg_sys(8), (unsigned long long)vm.dbg_sys(9),
            (unsigned long long)vm.dbg_sys(14));
        // zi_meta_range + zone size globals used by zone_metadata_init:
        //   x6 = [0x7896c98] (zi_meta_range.min), max = min + meta + bits + xtra
        //   zone_meta_size @0xac83d88, zone_bits_size @0xac83d90, zone_xtra @0xac83d98
        for (uint64_t va = 0xfffffe0007896c80ULL; va <= 0xfffffe0007896cb0ULL; va += 8)
            std::printf("  zi_meta[%llx]=%llx\n", (unsigned long long)va,
                (unsigned long long)vpeek(va));
        for (uint64_t va = 0xfffffe000ac83c00ULL; va <= 0xfffffe000ac83da0ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  zsize[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        // arm_vm_init sizing globals — sane_size = mem_size - (avail_start -
        // gPhysBase). zone_bits_size=0x4000 implies sane_size ~4MB. Dump the
        // region to find mem_size/avail_start/sane_size/gPhysBase by value.
        for (uint64_t va = 0xfffffe000789d100ULL; va <= 0xfffffe000789d200ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  vmgl[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        for (uint64_t va = 0xfffffe0007971900ULL; va <= 0xfffffe0007971980ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  avail[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        for (uint64_t va = 0xfffffe0007965160ULL; va <= 0xfffffe0007965180ULL; va += 8) {
            uint64_t v = vpeek(va);
            if (v && v != ~0ULL)
                std::printf("  phys[%llx]=%llx\n", (unsigned long long)va,
                    (unsigned long long)v);
        }
        // kernel_map + its bounds (min_offset/max_offset) — why did the meta
        // enter at [0xfffffe3b4e000000, 0xfffffe3b57adc000) get INVALID_ADDRESS?
        {
            uint64_t km = vpeek(0xfffffe00079b4868ULL);
            std::printf("kernel_map=%llx\n", (unsigned long long)km);
            if (km != ~0ULL) {
                for (uint64_t off = 0; off < 0x100; off += 8) {
                    uint64_t v = 0, pa = vm.dbg_translate(km + off);
                    if (pa != ~0ULL && vm.peek(pa, &v, 8) && v)
                        std::printf("  kmap[%02llx]=%llx\n",
                            (unsigned long long)off, (unsigned long long)v);
                }
            }
        }
        // cons_ops dispatch: index @77fc4d8, entries {fn, tag} @77fc4b8 step 16
        {
            uint64_t idx = vpeek(0xfffffe00077fc4d8ULL) & 0xFF;
            std::printf("cons_ops: index=%llu\n", (unsigned long long)idx);
            for (int i = 0; i < 4; i++) {
                uint64_t fn = vpeek(0xfffffe00077fc4b8ULL + i * 16);
                uint64_t tg = vpeek(0xfffffe00077fc4b8ULL + i * 16 + 8);
                std::printf("  ops[%d] fn=%llx tag=%llx\n", i,
                    (unsigned long long)fn, (unsigned long long)tg);
            }
        }
        // msgbuf/console ring: struct @a9bd358 — [+0] base VA, [+8] 32-bit
        // size, [+0xc] write index, [+0x18] current write pointer.
        {
            uint64_t ring = vpeek(0xfffffe000a9bd358ULL);
            uint64_t rsz = vpeek(0xfffffe000a9bd358ULL + 8) & 0xFFFFFFFFULL;
            uint64_t wptr = vpeek(0xfffffe000a9bd358ULL + 0x18);
            std::printf("ring: base=%llx size=%llx wptr=%llx widx=%llx\n",
                (unsigned long long)ring, (unsigned long long)rsz,
                (unsigned long long)wptr,
                (unsigned long long)(vpeek(0xfffffe000a9bd358ULL + 0xc) & 0xFFFFFFFFULL));
            if (ring != ~0ULL && rsz && rsz <= (1u << 20)) {
                uint64_t pa = ring - 0xfffffe0007004000ULL + 0x81004000ULL;
                std::vector<uint8_t> buf(rsz);
                if (vm.peek(pa, buf.data(), rsz)) {
                    std::printf("---- ring dump ----\n");
                    for (uint64_t i = 0; i < rsz; i++) {
                        char c = (char)buf[i];
                        std::putchar((c >= 0x20 && c < 0x7f) || c == '\n' || c == '\t' ? c : '.');
                    }
                    std::printf("\n---- end ring ----\n");
                }
            }
        }
        // Panic-context per-cpu stash: [tpidr+0x190] is the cpu slot selector,
        // record base is a90c140 + (slot>>16)*0x50.
        {
            uint64_t cd = vm.dbg_sys(14);
            uint64_t slot = vpeek(cd + 0x190);
            uint64_t rec = 0xfffffe000a90c140ULL + (int64_t(slot) >> 16);
            std::printf("panicrec: cd=%llx slot=%llx rec=%llx\n",
                (unsigned long long)cd, (unsigned long long)slot,
                (unsigned long long)rec);
            for (int q = 0; q < 0x50; q += 8)
                std::printf("  rec[%02x]=%llx\n", q,
                    (unsigned long long)vpeek(rec + q));
        }
    }
    std::printf("uart[%zu]=%.120s\n", uart.size(), uart.substr(0, 120).c_str());
    std::printf("state=%d\n", vm.state());
    return 0;
}
