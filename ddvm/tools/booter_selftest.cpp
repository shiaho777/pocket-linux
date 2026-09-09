#include "darwin/booter.h"
#include "vm.h"
#include <thread>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <cstring>


static void put_u32be(std::vector<uint8_t>& v, uint32_t x) {
    v.push_back((x >> 24) & 0xFF);
    v.push_back((x >> 16) & 0xFF);
    v.push_back((x >> 8) & 0xFF);
    v.push_back(x & 0xFF);
}

static void put_u64be(std::vector<uint8_t>& v, uint64_t x) {
    for (int i = 7; i >= 0; i--) v.push_back((x >> (8 * i)) & 0xFF);
}

static void put_u32le(std::vector<uint8_t>& v, uint32_t x) {
    v.push_back(x & 0xFF);
    v.push_back((x >> 8) & 0xFF);
    v.push_back((x >> 16) & 0xFF);
    v.push_back((x >> 24) & 0xFF);
}

static void put_u64le(std::vector<uint8_t>& v, uint64_t x) {
    for (int i = 0; i < 8; i++) v.push_back((x >> (8 * i)) & 0xFF);
}

static void e2e_boot_test() {
    dd::Config cfg;
    cfg.ram_bytes = 64ull << 20;
    cfg.width = 64;
    cfg.height = 64;
    cfg.jit = false;
    dd::Vm vm;
    if (!vm.create(cfg)) { std::printf("E2E FAIL create\n"); std::exit(1); }

    std::vector<uint8_t> macho;
    auto p32 = [&](uint32_t x) { for (int i = 0; i < 4; i++) macho.push_back((x >> (8 * i)) & 0xFF); };
    auto p64 = [&](uint64_t x) { for (int i = 0; i < 8; i++) macho.push_back((x >> (8 * i)) & 0xFF); };
    p32(0xFEEDFACF); p32(0x0100000C); p32(0); p32(0x2); p32(0x2);
    uint32_t sc = 0x48 + 0x50 + 0x20;
    p32(sc); p32(0); p32(0);
    p32(0x19); p32(0x48 + 0x50); p64(0x5F5F504D5F5F); p64(0);
    p64(0x1000); p64(0x1000); p64(0); p64(0x1000);
    p32(0x7); p32(0x5); p32(1); p32(0);
    p64(0x5F5F74786574); p64(0); p64(0); p64(0);
    p64(0x1120); p64(0x40);
    p32(0x120); p32(0); p32(0); p32(0); p32(0); p32(0); p32(0); p32(0);
    p32(0x80000028); p32(0x20); p32(6); p32(4);
    p64(0x1120); p64(0); p32(0); p32(0x98);
    while (macho.size() < 0x2A8) macho.push_back(0);
    (void)sc;
    uint32_t code2[] = {
        0xD2800001, 0xF2A12001,
        0xD2800880, 0xB9000020,
        0xD2800A80, 0xB9000020,
        0xD4400000,
    };
    size_t code_off = 0x120;
    for (size_t i = 0; i < sizeof(code2) / 4; i++) {
        macho[code_off + i * 4] = code2[i] & 0xFF;
        macho[code_off + i * 4 + 1] = (code2[i] >> 8) & 0xFF;
        macho[code_off + i * 4 + 2] = (code2[i] >> 16) & 0xFF;
        macho[code_off + i * 4 + 3] = (code2[i] >> 24) & 0xFF;
    }

    std::vector<uint8_t> im4p;
    auto pb32 = [&](uint32_t x) { for (int i = 3; i >= 0; i--) im4p.push_back((x >> (8 * i)) & 0xFF); };
    auto pb64 = [&](uint64_t x) { for (int i = 7; i >= 0; i--) im4p.push_back((x >> (8 * i)) & 0xFF); };
    pb32(0x494D3450); pb32(0x6B726E6C); pb32(0); pb32(0);
    pb64(macho.size());
    for (auto b : macho) im4p.push_back(b);

    std::string uart;
    vm.on_uart([&](char c) { uart.push_back(c); });
    if (!vm.darwin_setup(im4p.data(), im4p.size(), "debug=0x14e", 64, 64, 0)) {
        std::printf("E2E FAIL darwin_setup: %s\n", vm.last_boot_error().c_str());
        std::exit(1);
    }

    vm.start();
    for (int i = 0; i < 3000 && vm.state() != dd::State::Halted; i++) {
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    for (int i = 0; i < 100000 && vm.state() != dd::State::Halted; i++) {
        auto e = vm.tick(64);
        if (getenv("DD_E2E_TRACE") && i < 3) {
            std::printf("tick %d exit=%d pc=%llx\n", i, int(e.reason), (unsigned long long)vm.pc());
        }
        if (e.reason == dd::Exit::Hlt || e.reason == dd::Exit::Shutdown) break;
        if (e.reason == dd::Exit::Inval || e.reason == dd::Exit::Fault) {
            std::printf("E2E FAIL exit=%d pc=%llx uart=%s\n", int(e.reason),
                (unsigned long long)vm.pc(), uart.c_str());
            std::exit(1);
        }
    }
    vm.stop();
    if (uart.find("DT") == std::string::npos) {
        std::printf("E2E FAIL uart=%s\n", uart.c_str());
        std::exit(1);
    }
    std::printf("e2e OK uart=%s\n", uart.c_str());
}

int main() {
    uint64_t ram_bytes = 32ull << 20;
    if (getenv("DD_SKIP_E2E") == nullptr) e2e_boot_test();

    std::vector<uint8_t> macho;
    put_u32le(macho, 0xFEEDFACF);
    put_u32le(macho, 0x0100000C);
    put_u32le(macho, 0x0);
    put_u32le(macho, 0x2);
    put_u32le(macho, 0x2);
    put_u32le(macho, 0x68);
    put_u32le(macho, 0x0);
    put_u32le(macho, 0x0);
    put_u32le(macho, 0x19);
    put_u32le(macho, 0x48);
    put_u64le(macho, 0x5F5F504D5F5F);
    put_u64le(macho, 0);
    put_u64le(macho, 0x1000);
    put_u64le(macho, 0x1000);
    put_u64le(macho, 0);
    put_u64le(macho, 0x1000);
    put_u32le(macho, 0x7);
    put_u32le(macho, 0x5);
    put_u32le(macho, 0x2);
    put_u32le(macho, 0);
    put_u32le(macho, 0x80000028);
    put_u32le(macho, 0x20);
    put_u32le(macho, 6);
    put_u32le(macho, 4);
    put_u64le(macho, 0x2A4);
    put_u64le(macho, 0);
    put_u32le(macho, 0x0);
    put_u32le(macho, 0x48);
    while (macho.size() < 0x2A8) macho.push_back(0);
    uint32_t code[] = {
        0xD2800021, 0xF2A12001, 0xD2800900, 0xB9000020, 0xD4000001,
    };
    size_t code_off = 0x120;
    for (size_t i = 0; i < sizeof(code) / 4; i++) {
        macho[code_off + i * 4] = code[i] & 0xFF;
        macho[code_off + i * 4 + 1] = (code[i] >> 8) & 0xFF;
        macho[code_off + i * 4 + 2] = (code[i] >> 16) & 0xFF;
        macho[code_off + i * 4 + 3] = (code[i] >> 24) & 0xFF;
    }

    std::vector<uint8_t> im4p;
    put_u32be(im4p, 0x494D3450);
    put_u32be(im4p, 0x6B726E6C);
    put_u32be(im4p, 0);
    put_u32be(im4p, 0);
    put_u64be(im4p, macho.size() + 16);
    for (size_t i = 0; i < macho.size(); i++) im4p.push_back(macho[i]);

    std::string err;
    darwin_boot_in in{};
    darwin_boot_out out{};
    in.cache = im4p.data();
    in.cache_len = im4p.size();
    in.ram_base = 0x80000000ULL;
    in.ram_size = ram_bytes;
    in.width = 64;
    in.height = 64;
    in.depth_bpp = 32;
    in.stride = 256;
    in.fb_addr = 0x10000000ULL;
    in.cmdline = "debug=0x14e kcsuffix=development";
    static uint8_t ram[32u << 20];
    memset(ram, 0, sizeof(ram));
    in.ram_host = ram;
    if (darwin_boot(&in, &out) != 0) {
        std::printf("FAIL boot: %s\n", out.error);
        return 1;
    }
    std::printf("entry=%llx ba=%llx dt=%llx size=%u\n",
        (unsigned long long)out.kernel_entry,
        (unsigned long long)out.boot_args_pa,
        (unsigned long long)out.dt_pa,
        out.dt_size);
    if (out.kernel_entry == 0) { std::printf("FAIL entry=0\n"); return 1; }
    if (out.dt_size < 64) { std::printf("FAIL dt too small\n"); return 1; }
    uint64_t ba_virt = 0, ba_phys = 0, ba_mem = 0, dt_p = 0;
    uint32_t dt_len = 0;
    std::memcpy(&ba_virt, ram + (out.boot_args_pa - 0x80000000ULL) + 8, 8);
    std::memcpy(&ba_phys, ram + (out.boot_args_pa - 0x80000000ULL) + 16, 8);
    std::memcpy(&ba_mem, ram + (out.boot_args_pa - 0x80000000ULL) + 24, 8);
    // Offsets match XNU arm64/boot.h boot_args: deviceTreeP @96, deviceTreeLength @104.
    std::memcpy(&dt_p, ram + (out.boot_args_pa - 0x80000000ULL) + 96, 8);
    std::memcpy(&dt_len, ram + (out.boot_args_pa - 0x80000000ULL) + 104, 4);
    // High-half boot (M10): virtBase = linked base (synthetic macho min_addr
    // 0x1000), physBase = block-symmetric load_base (min_addr mod 32MB = 0x1000
    // → load_base = 0x80001000), mem_size measured from load_base.
    uint64_t load_base = 0x80001000ULL;
    if (ba_virt != 0x1000ULL || ba_phys != load_base ||
        ba_mem != (0x80000000ULL + (32ull << 20)) - load_base) {
        std::printf("FAIL boot_args memory fields v=%llx p=%llx m=%llx\n",
            (unsigned long long)ba_virt, (unsigned long long)ba_phys,
            (unsigned long long)ba_mem);
        return 1;
    }
    if (dt_p != out.dt_pa - load_base + 0x1000ULL || dt_len != out.dt_size) {
        std::printf("FAIL boot_args devtree pointer\n");
        return 1;
    }
    // Apple ADT (not FDT): root node starts with nprops/nchildren, then a
    // 32-byte name field holding "device-tree". XNU reads these as native
    // (little-endian) struct fields on arm64 — device_tree.c has no swapping.
    uint32_t adt_nprops = 0, adt_nchildren = 0;
    char adt_name[33] = {0};
    std::memcpy(&adt_nprops, ram + (out.dt_pa - 0x80000000ULL), 4);
    std::memcpy(&adt_nchildren, ram + (out.dt_pa - 0x80000000ULL) + 4, 4);
    std::memcpy(adt_name, ram + (out.dt_pa - 0x80000000ULL) + 44, 32);
    if (adt_nprops != 4 || adt_nchildren != 11 || strncmp(adt_name, "device-tree", 32) != 0) {
        std::printf("FAIL adt root header nprops=%u nchildren=%u name=%.32s\n",
            adt_nprops, adt_nchildren, adt_name);
        return 1;
    }
    // Walk the whole tree the way XNU does (native-endian fields, value at
    // prop+36, next prop at align4(prop+36+length)) and verify it stays in
    // [dt_p, dt_p+dt_len) with every node's children immediately following
    // its properties.
    {
        // dt_p is now a linked VA (M10 high-half boot); the walk needs the
        // physical address. Convert back: PA = VA - virtBase + physBase.
        uint64_t dt = dt_p - 0x1000ULL + 0x80040000ULL;
        uint64_t end = dt + dt_len;
        struct Frame { uint64_t e; int next_child; int nchildren; };
        Frame st[64];
        int sp = 0;
        uint32_t hdr[2] = {0, 0};
        std::memcpy(hdr, ram + (dt - 0x80000000ULL), 8);
        st[0] = {dt, 0, (int)hdr[1]};
        sp = 1;
        bool ok = true;
        while (sp > 0 && ok) {
            Frame& f = st[sp - 1];
            if (f.next_child >= f.nchildren) { sp--; continue; }
            f.next_child++;
            uint64_t e = f.e;
            uint32_t np = 0;
            std::memcpy(&np, ram + (e - 0x80000000ULL), 4);
            uint64_t p = e + 8;
            for (uint32_t k = 0; k < np && ok; k++) {
                if (p + 36 > end) { ok = false; break; }
                uint32_t len = 0;
                std::memcpy(&len, ram + (p - 0x80000000ULL) + 32, 4);
                if (len > 0x10000 || p + 36 + len > end) { ok = false; break; }
                p = (p + 36 + len + 3) & ~3ULL;
                if (p > end) { ok = false; break; }
            }
            if (!ok) break;
            if (p + 8 > end) { ok = false; break; }
            uint32_t ch[2] = {0, 0};
            std::memcpy(ch, ram + (p - 0x80000000ULL), 8);
            if (sp < 63) { st[sp] = {p, 0, (int)ch[1]}; sp++; }
        }
        if (!ok || sp != 0) {
            std::printf("FAIL adt walk leaves region or unbalanced (sp=%d)\n", sp);
            return 1;
        }
    }
    std::printf("booter OK\n");
    return 0;
}
