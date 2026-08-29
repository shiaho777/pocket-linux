#pragma once
#include "mem.h"

namespace dd {

inline void install_idmap(Mem* m, uint64_t tables = RAM_BASE + 0x10000) {
    if (!m) return;
    uint64_t l0 = tables;
    uint64_t l1 = tables + 0x1000;
    auto zpage = [&](uint64_t gpa) {
        uint8_t z[4096]{};
        m->write(gpa, z, sizeof(z));
    };
    zpage(l0); zpage(l1);
    auto table = [](uint64_t pa) { return (pa & 0x0000FFFFFFFFF000ULL) | 0x3ULL; };
    auto block = [](uint64_t pa) {
        return (pa & 0x0000FFFFC0000000ULL) | (1ULL << 10) | (3ULL << 8) | 0x1ULL;
    };
    uint64_t e = table(l1);
    m->write(l0, &e, 8);
    e = block(0);
    m->write(l1, &e, 8);
    e = block(0x80000000ULL);
    m->write(l1 + 2 * 8, &e, 8);
}

inline constexpr uint64_t IDMAP_TTBR = RAM_BASE + 0x10000;
inline constexpr uint64_t IDMAP_TCR = 0x00000000'80803510ULL;
inline constexpr uint64_t IDMAP_MAIR = 0x00000000'000004FFULL;

} // namespace dd
