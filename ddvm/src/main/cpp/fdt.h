#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace dd {

struct FdtBuild {
    uint64_t ram_base{0x80000000ULL};
    uint64_t ram_size{512ull << 20};
    uint64_t initrd_start{0};
    uint64_t initrd_end{0};
    uint64_t reserve_base{0};
    uint64_t reserve_size{0};
    uint32_t fb_w{640};
    uint32_t fb_h{480};
    std::string bootargs{"console=ttyAMA0,115200 earlycon=pl011,mmio32,0x09000000 keep_bootcon kpti=off cma=0 swiotlb=noforce init=/init rdinit=/init"};
};

std::vector<uint8_t> build_fdt(const FdtBuild& b);

}
