extern "C" {
#include "lzfse.h"
}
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
    std::printf("payload %zu bytes magic=%.4s\n", plen, (const char*)payload);
    if (memcmp(payload, "bvx2", 4) != 0) {
        std::printf("FAIL not bvx2\n");
        return 2;
    }

    std::vector<uint8_t> out(256ull << 20);
    size_t dec = lzfse_decode_buffer(out.data(), out.size(), payload, plen, nullptr);
    std::printf("decoded %zu bytes\n", dec);
    if (dec == 0) { std::printf("FAIL lzfse decode\n"); return 2; }
    if (memcmp(out.data(), "\xcf\xfa\xed\xfe", 4) != 0) {
        std::printf("FAIL not mach-o head=%.4s\n", (char*)out.data());
        return 2;
    }
    std::printf("mach-o OK, %zu bytes\n", dec);
    { std::ofstream o("/tmp/vma2_decoded.bin", std::ios::binary); o.write((const char*)out.data(), dec); }
    {
        uint64_t filechk = 0x1900000ULL + 0x1D64480ULL;
        (void)filechk;
    }
    {
        uint32_t ncmds = *(uint32_t*)(out.data() + 16);
        uint32_t sizeofcmds = *(uint32_t*)(out.data() + 20);
        const uint8_t* p = out.data() + 32;
        const uint8_t* end = p + sizeofcmds;
        uint64_t mina = ~0ULL, maxa = 0;
        while (p + 8 <= end) {
            uint32_t cmd = *(uint32_t*)p;
            uint32_t cs = *(uint32_t*)(p + 4);
            if (cs < 8 || p + cs > end) break;
            if (cmd == 0x19 && cs >= 72) {
                uint64_t vm = *(uint64_t*)(p + 24);
                uint64_t vs = *(uint64_t*)(p + 32);
                char seg[17] = {0};
                memcpy(seg, p + 8, 16);
                if (vm < mina) mina = vm;
                if (vm + vs > maxa) maxa = vm + vs;
                if (strncmp(seg, "__TEXT_EXEC", 11) == 0) {
                    std::printf("seg %-12s vm=%llx size=%llx\n", seg, (unsigned long long)vm, (unsigned long long)vs);
                    uint32_t nsects = *(uint32_t*)(p + 64);
                    uint32_t flags = *(uint32_t*)(p + 68);
                    std::printf("  nsects=%u flags=%x cmdsize=%u\n", nsects, flags, cs);
                    const uint8_t* sp = p + 72;
                    for (uint32_t s2 = 0; s2 < nsects && s2 < 3 && sp + 80 <= p + cs; s2++) {
                        uint64_t sa = *(uint64_t*)(sp + 32);
                        uint64_t ss = *(uint64_t*)(sp + 40);
                        uint32_t so = *(uint32_t*)(sp + 48);
                        char sn[17] = {0};
                        memcpy(sn, sp, 16);
                        std::printf("  sect %-16s addr=%llx size=%llx off=%x\n", sn,
                            (unsigned long long)sa, (unsigned long long)ss, so);
                        sp += 80;
                    }
                }
            } else if (cmd == 0x80000028 && cs >= 32) {
                uint32_t flavor = *(uint32_t*)(p + 8);
                uint32_t count = *(uint32_t*)(p + 12);
                std::printf("thread flavor=%u count=%u cmdsize=%u\n", flavor, count, cs);
                if (flavor == 6 && count >= 33) {
                    uint64_t pc = *(uint64_t*)(p + 16 + 32 * 8);
                    std::printf("arm64 pc=%llx\n", (unsigned long long)pc);
                }
            } else if (cmd == 0x5 && cs >= 16) {
                uint32_t flavor = *(uint32_t*)(p + 8);
                uint32_t count = *(uint32_t*)(p + 12);
                std::printf("unixthread flavor=%u count=%u\n", flavor, count);
                for (uint32_t k = 0; k < count && 16 + k * 8 + 8 <= cs; k++) {
                    uint64_t v = *(uint64_t*)(p + 16 + k * 8);
                    if (v) std::printf("  reg[%u]=%llx\n", k, (unsigned long long)v);
                }
            } else {
                static int shown = 0;
                if (shown < 8) { std::printf("cmd %08x size %u\n", cmd, cs); shown++; }
            }
            p += cs;
        }
        std::printf("span min=%llx max=%llx\n", (unsigned long long)mina, (unsigned long long)maxa);
    }

    dd::Config cfg;
    cfg.ram_bytes = 512ull << 20;
    cfg.width = 128;
    cfg.height = 72;
    cfg.jit = false;
    Vm vm;
    if (!vm.create(cfg)) { std::printf("FAIL create\n"); return 3; }
    std::string uart;
    vm.on_uart([&](char c) { uart.push_back(c); });
    if (!vm.darwin_setup(out.data(), dec, "debug=0x14e", 128, 72, 0)) {
        std::printf("FAIL darwin_setup: %s\n", vm.last_boot_error().c_str());
        return 1;
    }
    std::printf("entry=%llx\n", (unsigned long long)vm.pc());
    {
        uint32_t w = 0;
        vm.peek(0x80040000ULL, &w, 4);
        std::printf("insn@loadbase=%08x\n", w);
        vm.peek(0x80040100ULL, &w, 4);
        std::printf("insn@loadbase+0x100=%08x\n", w);
        vm.peek(vm.pc(), &w, 4);
        std::printf("insn@entry=%08x\n", w);
        for (uint64_t a = vm.pc() & ~7ULL; a < (vm.pc() & ~7ULL) + 0x30; a += 4) {
            uint32_t w2 = 0;
            vm.peek(a, &w2, 4);
            std::printf("%llx: %08x\n", (unsigned long long)a, w2);
        }
    }
    long long total = 0;
    for (long long i = 0; i < 200; i++) {
        auto e = vm.tick(1);
        total += 1;
        if (28 <= i && i <= 34) std::printf("s%d pc=%llx x30=%llx\n", i, (unsigned long long)vm.pc(), (unsigned long long)vm.dbg_sys(5));
        if (i == 19) {
            for (uint64_t a = 0x82c583d0ULL; a < 0x82c583e8ULL; a += 4) {
                uint32_t w2 = 0;
                vm.peek(a, &w2, 4);
                std::printf("M %llx: %08x\n", (unsigned long long)a, w2);
            }
        }
        if (false) {
            static long long last_insns = -1;
            if ((long long)vm.insns() == last_insns) {
                std::printf("STALL sctlr=%llx tcr=%llx ttbr0=%llx ttbr1=%llx vbar=%llx\n",
                    (unsigned long long)vm.dbg_sys(0), (unsigned long long)vm.dbg_sys(1),
                    (unsigned long long)vm.dbg_sys(2), (unsigned long long)vm.dbg_sys(3),
                    (unsigned long long)vm.dbg_sys(4));
                for (int k = 0; k < 6; k++) {
                    uint64_t de = 0;
                    vm.peek(vm.dbg_sys(2) + k * 8, &de, 8);
                    std::printf("L2[%d]=%llx\n", k, (unsigned long long)de);
                }
                std::fflush(stdout);
                break;
            }
            last_insns = (long long)vm.insns();
            std::printf("t%lld pc=%llx insns=%llx uart=%zu\n", i, (unsigned long long)vm.pc(),
                (unsigned long long)vm.insns(), uart.size());
            std::fflush(stdout);
        }
        (void)0;
        if (e.reason == dd::Exit::Inval || e.reason == dd::Exit::Fault) {
            std::printf("FAULT pc=%llx insns=%llx\n", (unsigned long long)vm.pc(),
                (unsigned long long)vm.insns());
            for (uint64_t a = (vm.pc() & ~7ULL) - 0x10; a < (vm.pc() & ~7ULL) + 0x30; a += 4) {
                uint32_t w2 = 0;
                vm.peek(a, &w2, 4);
                std::printf("%llx: %08x\n", (unsigned long long)a, w2);
            }
            std::printf("sctlr=%llx tcr=%llx ttbr0=%llx ttbr1=%llx x30=%llx\n",
                (unsigned long long)vm.dbg_sys(0), (unsigned long long)vm.dbg_sys(1),
                (unsigned long long)vm.dbg_sys(2), (unsigned long long)vm.dbg_sys(3),
                (unsigned long long)vm.dbg_sys(5));
            for (uint64_t a = 0x82c58070ULL; a < 0x82c580B0ULL; a += 4) {
                uint32_t w2 = 0;
                vm.peek(a, &w2, 4);
                std::printf("%llx: %08x\n", (unsigned long long)a, w2);
            }
            break;
        }
        if (e.reason == dd::Exit::Hlt) break;
        if (uart.size() > 32) break;
    }
    vm.stop();
    std::printf("uart[%zu]=%.120s\n", uart.size(), uart.substr(0, 120).c_str());
    std::printf("state=%d\n", vm.state());
    return 0;
}
