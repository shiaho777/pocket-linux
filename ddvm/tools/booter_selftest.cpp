#include "darwin/booter.h"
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

int main() {
    uint64_t ram_bytes = 32ull << 20;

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
    size_t code_off = 0x294;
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
    std::memcpy(&dt_p, ram + (out.boot_args_pa - 0x80000000ULL) + 72, 8);
    std::memcpy(&dt_len, ram + (out.boot_args_pa - 0x80000000ULL) + 80, 4);
    if (ba_virt != 0x80000000ULL || ba_phys != 0x80000000ULL || ba_mem != 32ull << 20) {
        std::printf("FAIL boot_args memory fields\n");
        return 1;
    }
    if (dt_p != out.dt_pa || dt_len != out.dt_size) {
        std::printf("FAIL boot_args devtree pointer\n");
        return 1;
    }
    uint32_t adt_magic = 0;
    std::memcpy(&adt_magic, ram + (out.dt_pa - 0x80000000ULL), 4);
    if (adt_magic != 0xedfe0dd0) {
        std::printf("FAIL adt magic %08x\n", adt_magic);
        return 1;
    }
    std::printf("booter OK\n");
    return 0;
}
