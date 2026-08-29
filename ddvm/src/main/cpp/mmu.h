#pragma once
#include "dd.h"
#include "mem.h"

namespace dd {

enum class Acc : uint8_t { Load, Store, Fetch };

struct Walk {
    bool ok{};
    bool mmio{};
    bool wr{}, ex{};
    uint64_t gpa{};
    uint8_t* host{};
    uint32_t fault{};
};

class Mmu {
public:
    explicit Mmu(Mem* m) : mem_(m) {}
    void bind(Regs* r) { reg_ = r; }
    void flush() { gen_++; for (auto& e : tlb_) e.v = false; }
    void flush_page(uint64_t va);
    Walk translate(uint64_t va, Acc a, uint8_t el);
    bool access(uint64_t va, void* buf, size_t n, Acc a, uint8_t el, ExitInfo& ex);

private:
    struct E {
        bool v{};
        uint64_t tag{}, gpa{}, gen{};
        uint8_t* host{};
        bool wr{}, ex{}, mmio{};
        uint8_t el{};
    };
    static constexpr size_t N = 256;
    E tlb_[N]{};
    uint64_t gen_{1};
    Mem* mem_;
    Regs* reg_{};
    Walk walk(uint64_t va, Acc a, uint8_t el);
    static bool mmu_on(const Regs* r) { return r && (r->sctlr_el1 & 1); }
};

} // namespace dd
