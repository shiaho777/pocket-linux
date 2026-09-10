#pragma once
#include "dd.h"
#include "mem.h"
#include "mmu.h"
#include <cstdlib>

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
    void set_watch(uint64_t pc, uint64_t n = 1) { watch_pc_ = pc; watch_n_ = n; watch_cnt_ = 0; watch_hit_ = false; }
    void set_watch2(uint64_t pc, uint64_t n = 1) { watch_pc2_ = pc; watch_n2_ = n; watch_cnt2_ = 0; watch_hit2_ = false; }
    void set_trace_x29(bool v) { trace_x29_ = v; }
    bool watch_stop() const { return watch_stop_; }
    void dump_trace() const {
        for (size_t k = 0; k < kTraceN; k++) {
            size_t i = (trace_i_ + k) % kTraceN;
            if (trace_pc_[i])
                std::fprintf(stderr, "[tr] pc=%llx in=%08llx\n",
                    (unsigned long long)trace_pc_[i], (unsigned long long)trace_in_[i]);
        }
        std::fflush(stderr);
    }
    uint64_t insns() const { return insns_; }

    void add_insns(uint64_t n) { insns_ += n; }
    void dump_lr() const;
    void dump_sp() const;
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
    static constexpr size_t kTraceN = 4096;
    uint64_t trace_pc_[kTraceN]{}, trace_in_[kTraceN]{};
    size_t trace_i_{};
    uint64_t watch_pc_{0}, watch_n_{1}, watch_cnt_{0};
    uint64_t watch_pc2_{0}, watch_n2_{1}, watch_cnt2_{0};
    bool watch_hit_{false}, watch_hit2_{false}, watch_stop_{false};
    bool trace_x29_{false};
    uint32_t last_insn_{};
    void trace_rec(uint64_t pc, uint32_t insn) {
        trace_pc_[trace_i_] = pc; trace_in_[trace_i_] = insn;
        trace_i_ = (trace_i_ + 1) % kTraceN;
    }
    uint64_t icc_pmr_{0xFF}, icc_sre_{7}, icc_ctlr_{}, icc_igrpen1_{}, icc_bpr1_{};
    uint64_t cntpct_anchor_insns_{0}, cntpct_anchor_val_{0};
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
    void xw(int i, uint64_t v) {
        if (i == 31) return;
        if (i == 30) note_lr(v);
        r_.x[i] = v;
    }
    // History of the last suspicious link-register writes (tiny values are
    // never valid return addresses) plus the final writes before a stall.
    // Populated by xw() only for values below the kernel VA floor; dumped
    // alongside the execution trace on a stall via dump_trace().
    struct LrWrite { uint64_t pc, val, sp; uint32_t insn; uint64_t n; };
    static constexpr size_t kLrN = 128;
    LrWrite lr_hist_[kLrN]{};
    size_t lr_i_{}, lr_n_{};
    void note_lr(uint64_t v) {
        if (!v || v >= 0x80000000ULL || !r_.pc) return;  // only suspicious LRs
        LrWrite& w = lr_hist_[lr_i_];
        w.pc = r_.pc; w.val = v; w.sp = r_.sp; w.insn = last_insn_;
        w.n = insns_;
        lr_i_ = (lr_i_ + 1) % kLrN;
        if (lr_n_ < kLrN) lr_n_++;
    }
    uint64_t sp_r() const { return r_.p.sp && r_.p.el ? r_.sp_el1 : r_.sp_el0; }
    void sp_w(uint64_t v) {
        note_sp(v);
        if (r_.p.sp && r_.p.el) r_.sp_el1 = v;
        else r_.sp_el0 = v;
        r_.sp = v;
    }
    // History of SP writes into the kthread stack window where the M8 stall
    // showed live-frame overlap (0x83a1bc40..0x83a1bd00). Reset clears both
    // rings; dump_sp() prints them next to the trace on a stall.
    struct SpWrite { uint64_t pc, val; uint32_t insn; };
    static constexpr size_t kSpN = 128;
    SpWrite sp_hist_[kSpN]{};
    size_t sp_i_{}, sp_n_{};
    void note_sp(uint64_t v) {
        if (v < 0x83a1bc40ULL || v >= 0x83a1bd00ULL) return;
        SpWrite& w = sp_hist_[sp_i_];
        w.pc = r_.pc; w.val = v; w.insn = last_insn_;
        sp_i_ = (sp_i_ + 1) % kSpN;
        if (sp_n_ < kSpN) sp_n_++;
    }
};

} // namespace dd
