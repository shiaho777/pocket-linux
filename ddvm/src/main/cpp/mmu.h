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
    uint64_t page_size() const { return page_size_; }
    void set_darwin_strict(bool v) { darwin_strict_ = v; }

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
    uint64_t page_size_{4096};
    uint64_t page_mask_{4095};
    uint32_t ia_bits_{48};
    bool last_hi_{false};
    bool darwin_strict_{false};
    Mem* mem_;
    Regs* reg_{};
    Walk walk(uint64_t va, Acc a, uint8_t el);
    void sync_granule();
    static bool mmu_on(const Regs* r) { return r && (r->sctlr_el1 & 1); }
};

} // namespace dd
