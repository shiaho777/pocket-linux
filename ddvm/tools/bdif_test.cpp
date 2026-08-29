#include "dev.h"
#include "mem.h"
#include <cstdio>
#include <cstring>
#include <fstream>
#include <vector>

using namespace dd;

static constexpr uint64_t BDIF_BASE = 0x0A100000ULL;

int main() {
    Mem mem;
    if (!mem.init(16ull << 20)) return 2;
    Devices dev;
    Config cfg;
    dev.attach(&mem, cfg);

    std::vector<uint8_t> disk(512 * 4, 0);
    const char* msg = "BIDF-OK";
    std::memcpy(disk.data() + 512, msg, 7);
    {
        std::ofstream f("/tmp/dd_bdif.img", std::ios::binary | std::ios::trunc);
        f.write(reinterpret_cast<const char*>(disk.data()), disk.size());
        if (!f) return 2;
    }
    if (!dev.bdif.open_root("/tmp/dd_bdif.img")) return 3;

    auto wr64 = [&](uint64_t gpa, uint64_t v) { mem.write(gpa, &v, 8); };
    auto wr32 = [&](uint64_t gpa, uint32_t v) { mem.write(gpa, &v, 4); };

    uint64_t ram = 0x80000000ULL;
    uint64_t req = ram + 0x1000;
    uint64_t sector_cmd = ram + 0x1100;
    uint64_t data = ram + 0x1200;
    uint64_t ret = ram + 0x1300;
    wr64(req + 0, sector_cmd);
    wr32(req + 8, 16);
    wr32(req + 12, 0);
    wr64(req + 16, data);
    wr32(req + 24, 512);
    wr32(req + 28, 0x00030001);
    wr64(req + 32, ret);
    wr32(req + 40, 1);
    wr32(req + 44, 0);
    wr32(sector_cmd + 8, 1);
    uint8_t zeros[512]{};
    mem.write(data, zeros, 512);
    mem.write(ret, zeros, 1);

    uint64_t cmd = req;
    mem.write(BDIF_BASE + 0x408, &cmd, 8);

    uint8_t out[8]{};
    mem.read(data, out, 7);
    if (std::memcmp(out, "BIDF-OK", 7) != 0) {
        std::printf("FAIL read: %.7s\\n", out);
        return 1;
    }
    uint8_t rv = 0xFF;
    mem.read(ret, &rv, 1);
    if (rv != 0) { std::printf("FAIL retval=%d\\n", rv); return 1; }

    uint64_t status = 0;
    mem.read(BDIF_BASE + 0x0, &status, 8);
    if ((status & 1) != 1) { std::printf("FAIL status\\n"); return 1; }
    std::printf("bdif OK\\n");
    return 0;
}
