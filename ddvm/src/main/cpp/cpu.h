#pragma once
#include "dd.h"
#include "mem.h"
#include "mmu.h"

namespace dd {

class Jit;
class Gic;

class Cpu {
public:
    Cpu(int id, Mem* m, Mmu* mmu);
    void set_jit(Jit* j) { jit_ = j; }
    void set_gic(Gic* g) { gic_ = g; }
    void reset(uint64_t entry);
    ExitInfo run(uint64_t budget);
    Regs& regs() { return r_; }
    const Regs& regs() const { return r_; }
    void force_interp(bool v) { force_interp_ = v; }
    bool force_interp() const { return force_interp_; }
    uint64_t insns() const { return insns_; }
    void add_insns(uint64_t n) { insns_ += n; }
    void inject(uint32_t esr, uint64_t far, bool is_iabort);
    bool take_irq();

private:
    int id_;
    Mem* mem_;
    Mmu* mmu_;
    Jit* jit_{};
    Gic* gic_{};
    Regs r_{};
    bool force_interp_{true};
    uint64_t insns_{};
    uint64_t icc_pmr_{0xFF}, icc_sre_{7}, icc_ctlr_{}, icc_igrpen1_{}, icc_bpr1_{};
    bool excl_valid_{false};
    uint64_t excl_addr_{};
    size_t excl_size_{};
    void clrex() { excl_valid_ = false; excl_addr_ = 0; excl_size_ = 0; }
    void mark_excl(uint64_t addr, size_t n) { excl_valid_ = true; excl_addr_ = addr; excl_size_ = n ? n : 1; }
    bool excl_hit(uint64_t addr, size_t n) const {
        return excl_valid_ && addr == excl_addr_;
    }
    bool excl_overlap(uint64_t va, size_t n) const {
        if (!excl_valid_ || !n || !excl_size_) return false;
        return va < excl_addr_ + excl_size_ && excl_addr_ < va + n;
    }
    ExitInfo step();
    ExitInfo batch_interp(uint64_t budget);
    bool ld(uint64_t va, void* d, size_t n, ExitInfo& e);
    bool st(uint64_t va, const void* s, size_t n, ExitInfo& e);
    bool fetch(uint32_t& insn, ExitInfo& e);
    bool sys_r(uint32_t enc, uint64_t& v);
    bool sys_w(uint32_t enc, uint64_t v);
    void set_nzcv_add(uint64_t a, uint64_t b, uint64_t r, bool sf);
    void set_nzcv_sub(uint64_t a, uint64_t b, uint64_t r, bool sf);
    bool cond(uint32_t c) const;
    uint64_t xr(int i) const { return i == 31 ? 0 : r_.x[i]; }
    void xw(int i, uint64_t v) { if (i != 31) r_.x[i] = v; }
    uint64_t sp_r() const { return r_.p.sp && r_.p.el ? r_.sp_el1 : r_.sp_el0; }
    void sp_w(uint64_t v) {
        if (r_.p.sp && r_.p.el) r_.sp_el1 = v;
        else r_.sp_el0 = v;
        r_.sp = v;
    }
};

} // namespace dd
