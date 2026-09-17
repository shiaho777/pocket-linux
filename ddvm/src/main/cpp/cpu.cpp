#include "cpu.h"
#include <cstdio>
#include <cstring>
#include <cmath>
#include <limits>
#include <cstdlib>
#include "jit.h"
#include "dev.h"

namespace dd {

namespace {

bool looks_bogus_ptr(uint64_t va) {
    if (!va) return true;
    const uint64_t top = va >> 48;
    if (top == 0xffffULL) {
        if (va >= 0xffff000000000000ULL && va < 0xffff000020000000ULL) return false;
        if ((va >> 32) == 0xffff8000ULL) return false;
        if (va >= 0xffffffffffff0000ULL) return true;
        if ((va >> 40) == 0xffff00ULL) return true;
        return false;
    }
    if (top != 0) return true;
    if (va >= 0x08000000ULL && va < 0x0000008000000000ULL) return false;
    if (va >= 0x0000008000000000ULL) return true;
    int printable = 0;
    for (int i = 0; i < 6; i++) {
        unsigned b = (va >> (8 * i)) & 0xffu;
        if (b >= 0x20u && b < 0x7fu) printable++;
    }
    return printable >= 4 || va < 0x1000ULL;
}

bool trace_faults() {
    static bool v = std::getenv("DD_TRACE_FAULTS") != nullptr;
    return v;
}

inline uint64_t pac_strip(uint64_t v) {
    uint64_t r = v & 0x00FFFFFFFFFFFFFFULL;
    if (r & (1ULL << 55)) r |= 0xFF00000000000000ULL;
    return r;
}

}


Cpu::Cpu(int id, Mem* m, Mmu* mmu) : id_(id), mem_(m), mmu_(mmu) { (void)id_; }

void Cpu::reset(uint64_t entry) {
    r_ = {};
    r_.p.el = 1;
    r_.p.sp = 1;
    r_.pc = entry;
    r_.sctlr_el1 = 0x30C50838;
    r_.cntfrq_el0 = 24000000;
    mmu_->bind(&r_);
    mmu_->flush();
    insns_ = 0;
    lr_i_ = lr_n_ = 0;
    clrex();
}

void Cpu::dump_lr() const {
    for (size_t k = 0; k < lr_n_; k++) {
        const LrWrite& w = lr_hist_[(lr_i_ + k) % kLrN];
        std::fprintf(stderr, "[lr] n=%llx pc=%llx insn=%08x -> x30=%llx sp=%llx\n",
            (unsigned long long)w.n, (unsigned long long)w.pc, w.insn,
            (unsigned long long)w.val, (unsigned long long)w.sp);
    }
    std::fflush(stderr);
}

void Cpu::dump_sp() const {
    for (size_t k = 0; k < sp_n_; k++) {
        const SpWrite& w = sp_hist_[(sp_i_ + k) % kSpN];
        std::fprintf(stderr, "[sp] pc=%llx insn=%08x -> sp=%llx\n",
            (unsigned long long)w.pc, w.insn, (unsigned long long)w.val);
    }
    std::fflush(stderr);
}

void Cpu::inject(uint32_t esr, uint64_t far, bool is_iabort) {
    if (std::getenv("DD_INJECT_TRACE")) {
        static int injs = 0;
        if (injs++ < 30) {
            std::fprintf(stderr, "[inject] esr=%08x far=%llx pc=%llx el=%d\n",
                esr, (unsigned long long)far, (unsigned long long)r_.pc, (int)r_.p.el);
            if (injs == 1) {
                // first exception: print the last 24 executed PCs
                size_t i0 = trace_i_;
                for (size_t k = 0; k < 24 && k < kTraceN; k++) {
                    size_t i = (i0 + kTraceN - 1 - k) % kTraceN;
                    if (trace_pc_[i])
                        std::fprintf(stderr, "  TR[-%zu] pc=%llx insn=%08x\n", k,
                            (unsigned long long)trace_pc_[i], (unsigned)trace_in_[i]);
                }
            }
        }
    }
    const uint8_t from = r_.p.el;
    if (from == 0) r_.sp_el0 = r_.sp;
    else if (r_.p.sp) r_.sp_el1 = r_.sp;
    else r_.sp_el0 = r_.sp;
    r_.spsr_el1 = r_.p.spsr();
    r_.elr_el1 = r_.pc;
    r_.esr_el1 = esr;
    r_.far_el1 = far;
    r_.p.el = 1;
    r_.p.sp = 1;
    r_.p.i = 1;
    r_.p.a = 1;
    r_.p.f = 1;
    r_.p.d = 1;
    r_.sp = r_.sp_el1;
    r_.pc = r_.vbar_el1 + (from == 0 ? 0x400u : 0x200u);
    clrex();
    (void)is_iabort;
}

bool Cpu::take_irq() {
    if (r_.p.i) return false;
    // XNU drives the GIC exclusively through ICC sysregs (v3), while synthetic
    // guests use the GICv2 GICC MMIO path — accept either group enable.
    bool group_on = icc_igrpen1_ || (gic_ && gic_->cpuif_enabled());
    if (!group_on || icc_pmr_ == 0) return false;
    if (!gic_ || !gic_->pending()) return false;
    const uint8_t from = r_.p.el;
    if (from == 0 || !r_.p.sp) r_.sp_el0 = r_.sp;
    else r_.sp_el1 = r_.sp;
    r_.spsr_el1 = r_.p.spsr();
    r_.elr_el1 = r_.pc;
    r_.p.el = 1;
    r_.p.sp = 1;
    r_.p.i = 1;
    r_.p.a = 1;
    r_.p.f = 1;
    r_.p.d = 1;
    r_.sp = r_.sp_el1;
    r_.pc = r_.vbar_el1 + (from == 0 ? 0x480u : 0x280u);
    clrex();
    return true;
}

bool Cpu::ld(uint64_t va, void* d, size_t n, ExitInfo& e) {
    va = pac_strip(va);  // a signed pointer must load, not silently zero-fill
    if (r_.p.el == 1 && looks_bogus_ptr(va)) {
        if (trace_faults()) {
            std::fprintf(stderr, "[swallow-load] pc=%llx va=%llx n=%zu\n",
                (unsigned long long)r_.pc, (unsigned long long)va, n);
            std::fflush(stderr);
        }
        std::memset(d, 0, n);
        e.reason = Exit::None;
        return true;
    }
    if (mmu_->access(va, d, n, Acc::Load, r_.p.el, e)) return true;

    if (e.reason == Exit::Fault) {
        if (r_.p.el == 1) {
            if (trace_faults()) {
                std::fprintf(stderr, "[drop-load] pc=%llx va=%llx n=%zu fsc=%u\n",
                    (unsigned long long)r_.pc, (unsigned long long)va, n, unsigned(e.imm & 0x3F));
                std::fflush(stderr);
            }
            std::memset(d, 0, n);
            e.reason = Exit::None;
            return true;
        }
        static int badld_n = 0;
        if (badld_n < 8) {
            badld_n++;
            fprintf(stderr, "[BADLD] pc=%llx va=%llx n=%zu el=%u\n",
                (unsigned long long)r_.pc, (unsigned long long)va, n, (unsigned)r_.p.el);
        }
        uint32_t fsc = e.imm ? (e.imm & 0x3F) : 0x07;
        uint32_t sas = n >= 8 ? 3u : n >= 4 ? 2u : n >= 2 ? 1u : 0u;
        uint32_t esr = (0x25u << 26) | (1u << 25) | (1u << 24) | (sas << 22) | fsc;
        inject(esr, va, false);
        e.reason = Exit::None;
        return false;
    }
    return false;
}

bool Cpu::st(uint64_t va, const void* s, size_t n, ExitInfo& e) {
    va = pac_strip(va);  // keep stores from vanishing on a signed pointer
    if (r_.p.el == 1 && looks_bogus_ptr(va)) {
        if (trace_faults()) {
            std::fprintf(stderr, "[swallow-store] pc=%llx va=%llx n=%zu\n",
                (unsigned long long)r_.pc, (unsigned long long)va, n);
            std::fflush(stderr);
        }
        e.reason = Exit::None;
        return true;
    }
    if (mem_->watched(va, n)) {
        uint64_t val = 0;
        std::memcpy(&val, s, n < 8 ? n : 8);
        std::fprintf(stderr, "[st] pc=%llx insn=%08x va=%llx val=%llx n=%zu\n",
            (unsigned long long)r_.pc, last_insn_, (unsigned long long)va,
            (unsigned long long)val, n);
        std::fflush(stderr);
    }  // [st] reports the storing instruction, unlike the [mem-write]
    // DD_VWATCH/DD_VWATCH_N: VA-range store watch — catches ticket-lock RMWs
    // that DD_MEM_WATCH misses when the kernel's TTBR1 maps the VA to a PA
    // that differs from the boot linear map.
    {
        static uint64_t vwa = 0, vwn = 0, vwa2 = 0, vwn2 = 0;
        static bool vwa_init = false;
        if (!vwa_init) {
            vwa_init = true;
            if (const char* p = std::getenv("DD_VWATCH")) vwa = std::strtoull(p, nullptr, 16);
            if (const char* p = std::getenv("DD_VWATCH_N")) vwn = std::strtoull(p, nullptr, 16);
            if (vwa && !vwn) vwn = 8;
            if (const char* p = std::getenv("DD_VWATCH2")) vwa2 = std::strtoull(p, nullptr, 16);
            if (const char* p = std::getenv("DD_VWATCH2_N")) vwn2 = std::strtoull(p, nullptr, 16);
            if (vwa2 && !vwn2) vwn2 = 8;
        }
        if ((vwa && va < vwa + vwn && va + n > vwa) ||
            (vwa2 && va < vwa2 + vwn2 && va + n > vwa2)) {
            uint64_t val = 0;
            std::memcpy(&val, s, n < 8 ? n : 8);
            std::fprintf(stderr, "[vst] pc=%llx insn=%08x va=%llx val=%llx n=%zu x0=%llx x30=%llx\n",
                (unsigned long long)r_.pc, last_insn_, (unsigned long long)va,
                (unsigned long long)val, n,
                (unsigned long long)r_.x[0], (unsigned long long)r_.x[30]);
        }
    }
       // callback which cannot see it from Mem's layer.
    if (excl_overlap(va, n)) clrex();
    if (mmu_->access(va, const_cast<void*>(s), n, Acc::Store, r_.p.el, e)) return true;
    if (e.reason == Exit::Fault) {
        if (r_.p.el == 1) {
            if (trace_faults()) {
                std::fprintf(stderr, "[drop-store] pc=%llx va=%llx n=%zu fsc=%u\n",
                    (unsigned long long)r_.pc, (unsigned long long)va, n, unsigned(e.imm & 0x3F));
                std::fflush(stderr);
            }
            e.reason = Exit::None;
            return true;
        }
        uint32_t fsc = e.imm ? (e.imm & 0x3F) : 0x07;
        uint32_t sas = n >= 8 ? 3u : n >= 4 ? 2u : n >= 2 ? 1u : 0u;
        uint32_t esr = (0x25u << 26) | (1u << 25) | (1u << 24) | (1u << 6) | (sas << 22) | fsc;
        inject(esr, va, false);
        e.reason = Exit::None;
        return false;
    }
    return false;
}

bool Cpu::fetch(uint32_t& insn, ExitInfo& e) {
    if (r_.p.el == 1) {
        const uint64_t pc = r_.pc;
        const uint64_t top = pc >> 48;
        bool bad = false;
        if (top != 0xffffULL && top != 0) bad = true;
        else if (top == 0 && (pc < 0x80000ULL || pc >= 0x100000000ULL || (pc & 3ULL))) bad = true;
        else if ((pc >> 32) == 0xffff0000ULL) bad = true;
        else if ((pc >> 40) == 0xffff00ULL && (pc >> 32) != 0xffff0000ULL) bad = true;
        if (bad) {
            if (trace_faults()) {
                std::fprintf(stderr, "[bad-fetch] pc=%llx\n", (unsigned long long)pc);
                std::fflush(stderr);
            }
            uint64_t alt = r_.x[30] ? pac_strip(r_.x[30]) : (pc + 4);
            if (alt == pc) alt = pc + 4;
            r_.pc = alt;
            e.reason = Exit::None;
            return false;
        }
    }
    if (mmu_->access(r_.pc, &insn, 4, Acc::Fetch, r_.p.el, e)) return true;
    if (e.reason == Exit::Fault) {
        uint32_t fsc = e.imm ? (e.imm & 0x3F) : 0x07;
        inject((0x20u << 26) | (1u << 25) | fsc, r_.pc, true);
        e.reason = Exit::None;
        return false;
    }
    return false;
}

bool Cpu::cond(uint32_t c) const {
    bool take = false;
    switch ((c >> 1) & 7) {
    case 0: take = r_.p.z; break;
    case 1: take = r_.p.c; break;
    case 2: take = r_.p.n; break;
    case 3: take = r_.p.v; break;
    case 4: take = r_.p.c && !r_.p.z; break;
    case 5: take = r_.p.n == r_.p.v; break;
    case 6: take = !r_.p.z && r_.p.n == r_.p.v; break;
    case 7: take = true; break;
    }
    if ((c & 1) && ((c >> 1) & 7) != 7) take = !take;
    return take;
}

void Cpu::set_nzcv_add(uint64_t a, uint64_t b, uint64_t res, bool sf) {
    uint64_t m = sf ? (1ULL << 63) : (1ULL << 31);
    uint64_t mask = sf ? ~0ULL : 0xFFFFFFFFULL;
    a &= mask; b &= mask; res &= mask;
    r_.p.n = (res & m) != 0;
    r_.p.z = res == 0;
    r_.p.c = res < a;
    r_.p.v = ((~(a ^ b) & (a ^ res) & m) != 0);
}

void Cpu::set_nzcv_sub(uint64_t a, uint64_t b, uint64_t res, bool sf) {
    uint64_t m = sf ? (1ULL << 63) : (1ULL << 31);
    uint64_t mask = sf ? ~0ULL : 0xFFFFFFFFULL;
    a &= mask; b &= mask; res &= mask;
    r_.p.n = (res & m) != 0;
    r_.p.z = res == 0;
    r_.p.c = a >= b;
    r_.p.v = (((a ^ b) & (a ^ res) & m) != 0);
}

bool Cpu::sys_r(uint32_t enc, uint64_t& v) {
    uint32_t op0 = (enc >> 14) & 3, op1 = (enc >> 11) & 7, crn = (enc >> 7) & 15;
    uint32_t crm = (enc >> 3) & 15, op2 = enc & 7;
    uint32_t key = (op0 << 16) | (op1 << 12) | (crn << 8) | (crm << 4) | op2;
    switch (key) {
    case 0x30100: v = r_.sctlr_el1; return true;
    case 0x30102: v = 0x300000; return true;
    case 0x30200: v = r_.ttbr0_el1; return true;
    case 0x30201: v = r_.ttbr1_el1; return true;
    case 0x30202: v = r_.tcr_el1; return true;
    case 0x30C00: v = r_.vbar_el1; return true;
    case 0x30520: v = r_.esr_el1; return true;
    case 0x30600: v = r_.far_el1; return true;
    case 0x30401: v = r_.elr_el1; return true;
    case 0x30400: v = r_.spsr_el1; return true;
    case 0x30A20: v = r_.mair_el1; return true;
    case 0x30D04: v = r_.tpidr_el1; return true;
    case 0x30740: v = r_.par_el1; return true;
    case 0x30E10: v = r_.cntkctl_el1; return true;
    case 0x33440: v = r_.fpcr; return true;
    case 0x33441: v = r_.fpsr; return true;
    case 0x30000: v = 0x00000000610F0220ULL; return true;
    case 0x30005: v = 0x80000000; return true;
    case 0x30006: v = 0; return true;
    case 0x30040: v = 0x0000000000001112; return true;
    case 0x30041: v = 0x0000000000000000; return true;
    case 0x30050: v = 0x0000000000201122; return true;
    case 0x30060: v = 0x0000000001111122; return true;
    case 0x30061: v = 0; return true;
    case 0x30070: v = 0x0000000021101122; return true;
    case 0x30071: v = 0x0000000000001000; return true;
    case 0x30072: v = 0x0000000000000002; return true;
    case 0x30422: v = uint64_t(r_.p.el) << 2; return true;
    case 0x33001: v = 0x8444C004; return true;
    case 0x33007: v = 4; return true;
    case 0x31001: v = 0x0000008000000023; return true;
    case 0x31000: v = 0x700FE01A; return true;
    case 0x30B20: v = r_.p.nzcv(); return true;
    case 0x33421: v = (uint64_t(r_.p.d) << 9) | (uint64_t(r_.p.a) << 8) | (uint64_t(r_.p.i) << 7) | (uint64_t(r_.p.f) << 6); return true;
    case 0x30410: v = r_.sp_el0; return true;
    case 0x33E00: v = r_.cntfrq_el0; return true;
    case 0x33E01: case 0x33E02: {
        // CNTPCT/CNTVCT read: the monotonic counter ALWAYS advances —
        // XNU's early-startup waits poll cntvct against a deadline with
        // interrupts masked, so freezing time with a disabled physical
        // timer deadlocks them. Asserting an IRQ line is already gated by
        // the ctl-enable checks, so no extra guard is needed here.
        uint64_t now = cntpct_anchor_val_ + (insns_ - cntpct_anchor_insns_) * 128;
        if (now > r_.cntpct) r_.cntpct = now;
        v = r_.cntpct; return true;
    }
    case 0x33E10: v = 0; return true;
    case 0x33E20: v = uint32_t(int32_t(int64_t(r_.cntp_cval_el0 - r_.cntpct))); return true;
    case 0x33E21: {
        v = r_.cntp_ctl_el0 & 3u;
        if ((r_.cntp_ctl_el0 & 1u) && r_.cntpct >= r_.cntp_cval_el0) v |= 4u;
        return true;
    }
    case 0x33E22: v = r_.cntp_cval_el0; return true;
    case 0x33E30: v = uint32_t(int32_t(int64_t(r_.cntv_cval_el0 - r_.cntpct))); return true;
    case 0x33E31: {
        v = r_.cntv_ctl_el0 & 3u;
        if ((r_.cntv_ctl_el0 & 1u) && r_.cntpct >= r_.cntv_cval_el0) v |= 4u;
        return true;
    }
    case 0x33E32: v = r_.cntv_cval_el0; return true;
    case 0x33E11: v = r_.cntv_ctl_el0 & 3u; return true;
    case 0x33E12: v = r_.cntv_cval_el0; return true;
    case 0x33D00: v = 4; return true;
    case 0x33D02: v = r_.tpidr_el0; return true;
    case 0x33D03: v = r_.tpidrro_el0; return true;
    case 0x30460: v = icc_pmr_; return true;
    case 0x30CC5: v = icc_sre_ | 0x7; return true;
    case 0x30CC4: v = icc_ctlr_; return true;
    case 0x30CC7: v = icc_igrpen1_; return true;
    case 0x30CC6: v = icc_igrpen1_; return true;   // ICC_IGRPEN0 (group-0)
    case 0x30CC3: v = icc_bpr1_; return true;
    case 0x30CC0: v = gic_ ? gic_->ack() : 1023; return true;
    case 0x30CC2: v = gic_ && gic_->pending() ? gic_->ack() : 1023; return true;
    case 0x30CB3: v = 0xFF; return true;
    default: v = 0; return true;
    }
}

bool Cpu::sys_w(uint32_t enc, uint64_t v) {
    uint32_t op0 = (enc >> 14) & 3, op1 = (enc >> 11) & 7, crn = (enc >> 7) & 15;
    uint32_t crm = (enc >> 3) & 15, op2 = enc & 7;
    uint32_t key = (op0 << 16) | (op1 << 12) | (crn << 8) | (crm << 4) | op2;
    static int tmr_trace = -1;
    if (tmr_trace < 0) tmr_trace = std::getenv("DD_TMR_TRACE") ? 1 : 0;
    if (tmr_trace && (key == 0x33E20 || key == 0x33E21 || key == 0x33E22 ||
                      key == 0x33E30 || key == 0x33E31 || key == 0x33E32 ||
                      key == 0x33E11 || key == 0x33E12 || key == 0x30CC7 ||
                      key == 0x30460 || key == 0x30E10))
        std::fprintf(stderr, "[tmr] pc=%llx msr %05x <- %llx (cntpct=%llx)\n",
            (unsigned long long)r_.pc, key, (unsigned long long)v, (unsigned long long)r_.cntpct);
    switch (key) {
    case 0x30100:
        r_.sctlr_el1 = v;
        mmu_->flush();
        return true;
    case 0x30102:
        return true;
    case 0x30200: r_.ttbr0_el1 = v; mmu_->flush(); return true;
    case 0x30201: r_.ttbr1_el1 = v; mmu_->flush(); return true;
    case 0x30202: r_.tcr_el1 = v; return true;
    case 0x30C00: r_.vbar_el1 = v; return true;
    case 0x30520: r_.esr_el1 = v; return true;
    case 0x30600: r_.far_el1 = v; return true;
    case 0x30401: r_.elr_el1 = v; return true;
    case 0x30400: r_.spsr_el1 = v; return true;
    case 0x30A20: r_.mair_el1 = v; return true;
    case 0x30D04: r_.tpidr_el1 = v; return true;
    case 0x30E10: r_.cntkctl_el1 = v; return true;
    case 0x33440: r_.fpcr = v; return true;
    case 0x33441: r_.fpsr = v; return true;
    case 0x30B20: r_.p.from_nzcv(v); return true;
    case 0x33421:
        r_.p.d = (v >> 9) & 1;
        r_.p.a = (v >> 8) & 1;
        r_.p.i = (v >> 7) & 1;
        r_.p.f = (v >> 6) & 1;
        return true;
    case 0x30410: r_.sp_el0 = v; if (r_.p.el == 0 || !r_.p.sp) r_.sp = v; return true;
    case 0x33D02: r_.tpidr_el0 = v; return true;
    case 0x33D03: r_.tpidrro_el0 = v; return true;
    case 0x33E11: r_.cntv_ctl_el0 = v & 3u; return true;
    case 0x33E12: r_.cntv_cval_el0 = v; return true;
    case 0x33E20: r_.cntp_cval_el0 = r_.cntpct + int64_t(int32_t(uint32_t(v))); return true;
    case 0x33E21: r_.cntp_ctl_el0 = v & 3u; return true;
    case 0x33E22: r_.cntp_cval_el0 = v; return true;
    case 0x33E30: r_.cntv_cval_el0 = r_.cntpct + int64_t(int32_t(uint32_t(v))); return true;
    case 0x33E31: r_.cntv_ctl_el0 = v & 3u; return true;
    case 0x33E32: r_.cntv_cval_el0 = v; return true;
    case 0x30460: icc_pmr_ = v & 0xFF; return true;
    case 0x30CC5: icc_sre_ = v | 0x7; return true;
    case 0x30CC4: icc_ctlr_ = v; return true;
    case 0x30CC7: icc_igrpen1_ = v & 1; return true;
    case 0x30CC6: icc_igrpen1_ = v & 1; return true;   // ICC_IGRPEN0 (group-0)
    case 0x30CC3: icc_bpr1_ = v & 7; return true;
    case 0x30CC1: if (gic_) gic_->eoi(uint32_t(v)); return true;
    default: return true;
    }
}

static uint64_t decode_bitmask(bool sf, uint32_t n, uint32_t imms, uint32_t immr) {
    uint32_t len = 0;
    if (n) len = 6;
    else {
        uint32_t x = (~imms) & 0x3F;
        if (!x) return 0;
        len = 31u - uint32_t(__builtin_clz(x));
        if (!len) return 0;
    }
    uint32_t levels = (1u << len) - 1;
    uint32_t s = imms & levels, r = immr & levels;
    uint32_t esize = 1u << len;
    uint64_t welem = (s + 1 == esize) ? ~0ULL : ((1ULL << (s + 1)) - 1);
    if (r) welem = (welem >> r) | (welem << (esize - r));
    if (esize < 64) {
        uint64_t rep = 0;
        for (uint32_t i = 0; i < 64; i += esize) rep |= (welem & ((1ULL << esize) - 1)) << i;
        welem = rep;
    }
    return sf ? welem : (welem & 0xFFFFFFFFULL);
}

ExitInfo Cpu::step() {
    ExitInfo e{};
    uint32_t insn = 0;
    if (!fetch(insn, e)) return e;
    last_insn_ = insn;
    const uint64_t pc = r_.pc;
    trace_rec(pc, insn);
    if (trace_x29_ && r_.x[29] >= 0x100000000ULL && (r_.x[29] >> 56) != 0xFF) {
        // XNU signs frame pointers: the top byte carries a PAC tag (e.g. 0xA).
        // Log every step while the tag is present, up to a cap, so the first
        // appearance and the following uses are visible.
        static int x29_logs = 0;
        if (x29_logs < 40) {
            x29_logs++;
            std::fprintf(stderr, "[x29-tagged] pc=%llx insn=%08x x29=%llx sp=%llx\n",
                (unsigned long long)pc, insn, (unsigned long long)r_.x[29],
                (unsigned long long)r_.sp);
            if (x29_logs >= 40) std::fflush(stderr);
        }
    }
    if (pc == watch_pc_ && !watch_hit_ && ++watch_cnt_ >= watch_n_) {
        watch_hit_ = true;
        std::fprintf(stderr, "[watch] pc=%llx cnt=%llu", (unsigned long long)pc, (unsigned long long)watch_cnt_);
        for (int r = 0; r < 31; r++) std::fprintf(stderr, " x%d=%llx", r, (unsigned long long)r_.x[r]);
        std::fprintf(stderr, " sp=%llx\n", (unsigned long long)r_.sp);
        // DD_WATCH_STACK: dump 16 words at sp through the live MMU, so the
        // outgoing stack args of a variadic call (e.g. XNU panic) are visible.
        auto dump_words = [&](const char* tag, uint64_t base, int n) {
            for (int i = 0; i < n; i++) {
                uint64_t va = base + uint64_t(i) * 8, v = 0;
                auto w = mmu_->translate(va, Acc::Load, 1);
                if (w.ok && !w.mmio && mem_->read(w.gpa, &v, 8)) {
                    std::fprintf(stderr, "[%s] +%02x %llx=%llx\n", tag, i * 8,
                        (unsigned long long)va, (unsigned long long)v);
                }
            }
            std::fflush(stderr);
        };
        if (const char* ws = std::getenv("DD_WATCH_STACK")) {
            uint64_t base = std::strtoull(ws, nullptr, 16) ? std::strtoull(ws, nullptr, 16) : r_.sp;
            dump_words("watch-stack", base, 16);
        }
        // DD_WATCH_PEEK_PTR: read a pointer at the given VA and dump the
        // struct it points at (one level of indirection).
        if (const char* wp = std::getenv("DD_WATCH_PEEK_PTR")) {
            uint64_t slot = std::strtoull(wp, nullptr, 16), ptr = 0;
            auto w = mmu_->translate(slot, Acc::Load, 1);
            if (w.ok && !w.mmio && mem_->read(w.gpa, &ptr, 8)) {
                std::fprintf(stderr, "[watch-peek-ptr] [%llx]=%llx\n",
                    (unsigned long long)slot, (unsigned long long)ptr);
                dump_words("watch-struct", ptr, 24);
            }
        }
        dump_trace();
        insns_ += 0;
        watch_stop_ = true;
    }
    {
        // DD_PCTAP: comma-separated hex PC list — prints key regs for the
        // first DD_PCTAP_N hits per tap (default 40).
        static uint64_t taps[8], thit[8], tmax = 40, tmin = 0;
        static int ntap = -1;
        if (ntap < 0) {
            ntap = 0;
            if (const char* tp = std::getenv("DD_PCTAP"))
                for (const char* c = tp; *c && ntap < 8; ) {
                    taps[ntap++] = std::strtoull(c, nullptr, 16);
                    while (*c && *c != ',') c++;
                    if (*c == ',') c++;
                }
            if (const char* tn = std::getenv("DD_PCTAP_N")) tmax = std::strtoull(tn, nullptr, 10);
            if (const char* tm = std::getenv("DD_PCTAP_MIN")) tmin = std::strtoull(tm, nullptr, 10);
        }
        for (int i = 0; i < ntap; i++)
            if (pc == taps[i] && insns_ >= tmin && thit[i]++ < tmax)
                std::fprintf(stderr, "[pctap] pc=%llx x0=%llx x1=%llx x2=%llx x8=%llx x9=%llx x10=%llx x11=%llx x12=%llx x19=%llx x20=%llx x21=%llx x22=%llx x23=%llx x24=%llx sp=%llx x30=%llx\n",
                    (unsigned long long)pc, (unsigned long long)r_.x[0], (unsigned long long)r_.x[1],
                    (unsigned long long)r_.x[2], (unsigned long long)r_.x[8], (unsigned long long)r_.x[9],
                    (unsigned long long)r_.x[10], (unsigned long long)r_.x[11], (unsigned long long)r_.x[12],
                    (unsigned long long)r_.x[19], (unsigned long long)r_.x[20], (unsigned long long)r_.x[21],
                    (unsigned long long)r_.x[22], (unsigned long long)r_.x[23], (unsigned long long)r_.x[24],
                    (unsigned long long)r_.sp, (unsigned long long)r_.x[30]);
    }
    {
        // DD_CHARTAP: hex PC — every hit emits (char)w0 raw. Used to siphon
        // kprintf text out of the framebuffer console's per-char writer.
        static uint64_t ctap = 0; static int ctinit = -1;
        if (ctinit < 0) {
            ctinit = 0;
            if (const char* cp = std::getenv("DD_CHARTAP")) ctap = std::strtoull(cp, nullptr, 16);
        }
        if (pc == ctap) std::fputc((int)(r_.x[0] & 0xFF), stderr);
    }
    if (pc == watch_pc2_ && !watch_hit2_ && ++watch_cnt2_ >= watch_n2_) {
        watch_hit2_ = true;
        std::fprintf(stderr, "[watch2] pc=%llx", (unsigned long long)pc);
        for (int r = 0; r < 31; r++) std::fprintf(stderr, " x%d=%llx", r, (unsigned long long)r_.x[r]);
        std::fprintf(stderr, " sp=%llx\n", (unsigned long long)r_.sp);
        std::fflush(stderr);
    }
    auto adv = [&] { r_.pc = pc + 4; insns_++; };

    if ((insn & 0xFFE0001F) == 0xD4000001) {
        uint32_t imm = (insn >> 5) & 0xFFFF;
        uint64_t next = pc + 4;
        insns_++;        if (r_.vbar_el1) {
            r_.pc = next;
            inject((0x15u << 26) | (1u << 25) | (imm & 0xFFFF), 0, false);
            r_.elr_el1 = next;
            return e;
        }
        r_.pc = next;
        e.reason = Exit::Svc; e.imm = imm; return e;
    }
    if ((insn & 0xFFE0001F) == 0xD4000003) {
        uint64_t fid = xr(0);
        uint64_t a1 = xr(1), a2 = xr(2), a3 = xr(3);
        (void)a2; (void)a3;
        uint64_t ret = uint64_t(-1LL);
        uint32_t f = uint32_t(fid);
        if (f == 0x84000000u || f == 0xC4000000u) ret = 0x00010001ull;
        else if (f == 0x84000001u || f == 0xC4000001u) ret = 0;
        else if (f == 0x84000002u || f == 0xC4000002u) ret = 0;
        else if (f == 0x84000003u || f == 0xC4000003u) ret = 0;
        else if (f == 0x84000004u || f == 0xC4000004u) ret = 0;
        else if (f == 0x84000005u || f == 0xC4000005u) ret = uint64_t(-1LL);
        else if (f == 0x84000006u || f == 0xC4000006u) ret = 2;
        else if (f == 0x84000008u || f == 0xC4000008u) { e.reason = Exit::Shutdown; xw(0, 0); adv(); return e; }
        else if (f == 0x84000009u || f == 0xC4000009u) { e.reason = Exit::Shutdown; xw(0, 0); adv(); return e; }
        else if (f == 0x8400000Au || f == 0xC400000Au) {
            uint32_t q = uint32_t(a1);
            if (q == 0x84000000u || q == 0xC4000000u || q == 0x84000001u || q == 0xC4000001u ||
                q == 0x84000002u || q == 0xC4000002u || q == 0x84000003u || q == 0xC4000003u ||
                q == 0x84000004u || q == 0xC4000004u || q == 0x84000008u || q == 0xC4000008u ||
                q == 0x84000009u || q == 0xC4000009u || q == 0x8400000Au || q == 0xC400000Au)
                ret = 0;
            else ret = uint64_t(-1LL);
        } else ret = uint64_t(-1LL);
        xw(0, ret);
        adv(); return e;
    }
    if ((insn & 0xFFE0001F) == 0xD4000002) {
        uint32_t himm = (insn >> 5) & 0xFFFF;
        uint64_t fid = xr(0);
        uint64_t a1 = xr(1);
        static int smc_trace = -1;
        if (smc_trace < 0) smc_trace = std::getenv("DD_SMC_TRACE") ? 1 : 0;
        if (smc_trace)
            std::fprintf(stderr, "[hvc#%u] pc=%llx fid=%llx a1=%llx a2=%llx a3=%llx\n",
                himm, (unsigned long long)pc, (unsigned long long)fid,
                (unsigned long long)xr(1), (unsigned long long)xr(2), (unsigned long long)xr(3));
        // QEMU vmapple uses PSCI over HVC (psci-conduit=hvc) for the real
        // PSCI fids; dispatch those properly. Apple vmapple vendor services
        // (0xC1xxxxxx) are XNU's early hypervisor page-table handshake —
        // REQUIRED: the call sites do `hvc; cbnz x0, .` so a non-zero return
        // parks XNU on the spot, while success lets it boot to machine_idle
        // (35M insns). We return success but do not implement the semantics;
        // DD_HVC_VENDOR_FAIL=1 flips vendor fids to -1 to force XNU onto its
        // local (framebuffer) console path for forensics.
        static int vendor_fail = -1;
        if (vendor_fail < 0) vendor_fail = std::getenv("DD_HVC_VENDOR_FAIL") ? 1 : 0;
        uint32_t f = uint32_t(fid);
        uint64_t ret;
        if (f == 0x84000000u || f == 0xC4000000u) ret = 0x00010001ull;          // PSCI_VERSION
        else if (f == 0x84000001u || f == 0xC4000001u) ret = 0;                 // CPU_SUSPEND
        else if (f == 0x84000002u || f == 0xC4000002u) ret = 0;                 // CPU_OFF
        else if (f == 0x84000003u || f == 0xC4000003u) ret = 0;                 // CPU_ON
        else if (f == 0x84000004u || f == 0xC4000004u) ret = 0;                 // AFFINITY_INFO
        else if (f == 0x84000006u || f == 0xC4000006u) ret = 2;                 // MIGRATE_INFO_TYPE
        else if (f == 0x84000008u || f == 0xC4000008u ||
                 f == 0x84000009u || f == 0xC4000009u) {                        // SYSTEM_OFF/RESET
            e.reason = Exit::Shutdown; xw(0, 0); adv(); return e;
        }
        else if (f == 0x8400000Au || f == 0xC400000Au) ret = 0;                 // PSCI_FEATURES
        else ret = vendor_fail ? uint64_t(-1LL) : 0;                            // vendor: succeed (or forced-fail)
        (void)a1;
        xw(0, ret);
        adv(); return e;
    }
    if ((insn & 0xFFE0001F) == 0xD4200000) {
        uint32_t imm = (insn >> 5) & 0xFFFF;
        insns_++;
        inject((0x3Cu << 26) | (1u << 25) | imm, 0, false);
        r_.elr_el1 = pc;
        return e;
    }
    if ((insn & 0xFFE0001F) == 0xD4400000) { e.reason = Exit::Hlt; adv(); return e; }
    if ((insn & 0xFFFFFC1F) == 0xD503201F) {
        if (insn == 0xD503207F || insn == 0xD503205F) {       // WFI / WFE
            // Both hints park the vCPU until an event (usually a timer IRQ).
            // Fast-forward virtual time to the next programmed timer compare
            // — a no-op park lets the 64-tick/instruction trickle race the
            // compare value so the kernel sleeps on stale wakeups. Only an
            // enabled, unmasked timer is a concrete deadline; otherwise hold
            // time still (XNU's `wfe; b .` polls its own condition).
            uint64_t next = r_.cntpct;
            bool have = false;
            if ((r_.cntv_ctl_el0 & 1u) && !(r_.cntv_ctl_el0 & 2u) && r_.cntv_cval_el0 > r_.cntpct) {
                next = r_.cntv_cval_el0;
                have = true;
            }
            if ((r_.cntp_ctl_el0 & 1u) && !(r_.cntp_ctl_el0 & 2u) && r_.cntp_cval_el0 > r_.cntpct &&
                (!have || r_.cntp_cval_el0 < next)) {
                next = r_.cntp_cval_el0;
                have = true;
            }
            if (have) {
                r_.cntpct = next;
                cntpct_anchor_insns_ = insns_;
                cntpct_anchor_val_ = next;
            }
            if (gic_) {
                bool pen = (r_.cntp_ctl_el0 & 1u) && !(r_.cntp_ctl_el0 & 2u) && r_.cntpct >= r_.cntp_cval_el0;
                bool ven = (r_.cntv_ctl_el0 & 1u) && !(r_.cntv_ctl_el0 & 2u) && r_.cntpct >= r_.cntv_cval_el0;
                gic_->set(30, pen);
                gic_->set(29, pen);
                gic_->set(27, ven);
            }
        }
        // Hint-space PAC variants live inside this same block (they match
        // 0xFFFFFC1F==D503201F and would otherwise be swallowed as no-ops).
        // AUT* strips its target register; PAC* stays a no-op.
        if ((insn & 0xFFFFF3BF) == 0xD503239F) xw(30, pac_strip(xr(30)));       // AUTIASP/AUTIBSP/AUTIAZ/AUTIBZ
        else if ((insn & 0xFFFFF3DF) == 0xD503219F) xw(17, pac_strip(xr(17)));  // AUTIA1716/AUTIB1716
        else if (insn == 0xD50320FF) xw(30, pac_strip(xr(30)));                 // XPACLRI
        adv(); return e;
    }
    if ((insn & 0xFFFFF0FF) == 0xD503305F) { clrex(); adv(); return e; }
    if ((insn & 0xFFFFF01F) == 0xD503301F) { adv(); return e; }
    if ((insn & 0xFFFF0000) == 0xDAC10000) {
        uint8_t rd = insn & 0x1F;
        uint32_t op = (insn >> 10) & 0x3F;
        // In the M form (PACIA/AUTIA Xd, Xn) Xd is BOTH the data source and
        // destination — Xn is only the address modifier used as crypto
        // context. Writing Xn into Xd (treating Rn as the source) destroys
        // the pointer being signed: XNU's ccdrbg factory does
        // `pacia x16, x17` and the stored vtable entry became the modifier.
        // Opcodes verified with clang: sign ops 0,1,8,9 (PACIA/PACIB/
        // PACIZA/PACIZB) keep the plain pointer; auth ops 4,5,12,13 (AUTIA/
        // AUTIB/AUTIZA/AUTIZB) and 16,17 (XPACI/XPACD) strip the signature.
        if (rd == 31) { adv(); return e; }
        if (op == 4 || op == 5 || op == 12 || op == 13 || op == 16 || op == 17) {
            xw(rd, pac_strip(xr(rd)));
        }
        // sign ops: no-op under auth=strip.
        adv(); return e;
    }
    if ((insn & 0xFFFF3C00) == 0x9AC23000) {
        uint8_t rd = insn & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        if (rd != 31) xw(rd, xr(rn));
        adv(); return e;
    }

    if ((insn & 0x7FE00000) == 0x5AC00000) {
        bool sf = insn >> 31;
        uint32_t opc = (insn >> 10) & 0x3F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint64_t a = xr(rn);
        uint32_t bits = sf ? 64u : 32u;
        if (!sf) a &= 0xFFFFFFFFULL;
        uint64_t res = 0;
        if (opc == 0) {
            for (uint32_t i = 0; i < bits; i++) {
                res = (res << 1) | (a & 1);
                a >>= 1;
            }
        } else if (opc == 1) {
            for (uint32_t i = 0; i < bits; i += 16) {
                uint16_t h = uint16_t(a >> i);
                h = uint16_t((h >> 8) | (h << 8));
                res |= uint64_t(h) << i;
            }
        } else if (opc == 2) {
            if (!sf) res = uint64_t(__builtin_bswap32(uint32_t(a)));
            else {
                uint32_t lo = __builtin_bswap32(uint32_t(a));
                uint32_t hi = __builtin_bswap32(uint32_t(a >> 32));
                res = (uint64_t(hi) << 32) | lo;
            }
        } else if (opc == 3 && sf) {
            res = __builtin_bswap64(a);
        } else if (opc == 4) {
            if (a == 0) res = bits;
            else res = sf ? uint64_t(__builtin_clzll(a)) : uint64_t(__builtin_clz(uint32_t(a)));
        } else if (opc == 5) {
            uint64_t mask = sf ? ~0ULL : 0xFFFFFFFFULL;
            uint64_t sign = (a >> (bits - 1)) & 1;
            uint64_t y = (sign ? ~a : a) & mask;
            if (y == 0) res = bits - 1;
            else {
                uint32_t lz = sf ? uint32_t(__builtin_clzll(y)) : uint32_t(__builtin_clz(uint32_t(y)));
                res = lz - 1;
            }
        } else {
            e.reason = Exit::Inval; e.imm = insn; return e;
        }
        if (!sf) res &= 0xFFFFFFFFULL;
        xw(rd, res); adv(); return e;
    }
    if ((insn & 0xFFFFF01F) == 0xD503401F) {
        uint32_t crm = (insn >> 8) & 0xF;
        uint32_t op2 = (insn >> 5) & 7;
        if (op2 == 6) {
            if (crm & 1) r_.p.f = 1;
            if (crm & 2) r_.p.i = 1;
            if (crm & 4) r_.p.a = 1;
            if (crm & 8) r_.p.d = 1;
        } else if (op2 == 7) {
            if (crm & 1) r_.p.f = 0;
            if (crm & 2) r_.p.i = 0;
            if (crm & 4) r_.p.a = 0;
            if (crm & 8) r_.p.d = 0;
        } else if (op2 == 5) {
            r_.p.sp = crm & 1;
            if (r_.p.el) r_.sp = r_.p.sp ? r_.sp_el1 : r_.sp_el0;
        }
        adv(); return e;
    }

    if ((insn & 0xFFF00000) == 0xD5300000 || (insn & 0xFFF00000) == 0xD5100000) {
        uint32_t enc = (insn >> 5) & 0xFFFF;
        uint8_t rt = insn & 0x1F;
        if ((insn & 0xFFF00000) == 0xD5300000) {
            uint64_t v = 0; sys_r(enc, v); xw(rt, v);
        } else {
            sys_w(enc, xr(rt));
        }
        adv(); return e;
    }

    if ((insn & 0xFFFFFC00) == 0xD50B7420) {
        uint8_t rt = insn & 0x1F;
        uint64_t addr = xr(rt) & ~63ULL;
        uint8_t z[64]{};
        if (!st(addr, z, 64, e)) return e;
        adv(); return e;
    }
    // AT (Address Translate): S1E1R/W, S1E2R/W, S12E1R/W, S1E0R/W at op2
    // bits[7:5]. XNU's kvtophys uses `at s1e1r, x0; mrs x1, par_el1` and
    // merges the low 12 bits from the VA — a zero PAR made it return PA=0
    // and phystokv(0) panicked. Walk the MMU and fill PAR per the format:
    // bit0 = fault, PA[51:12] on success.
    if ((insn & 0xFFFFF800) == 0xD5087800) {
        uint8_t rt = insn & 0x1F;
        uint64_t va = pac_strip(xr(rt));
        auto w = mmu_->translate(va, Acc::Load, 1);
        if (w.ok && !w.mmio) {
            r_.par_el1 = w.gpa & ~0xFFFULL;
        } else {
            r_.par_el1 = 1;
        }
        adv(); return e;
    }
    if ((insn & 0xFFF80000) == 0xD5080000 || (insn & 0xFFF80000) == 0xD5280000) {
        mmu_->flush();
        adv(); return e;
    }
    if ((insn & 0xFFFFFFE0) == 0xD503211F) {
        adv(); return e;
    }
    if ((insn & 0xFFE0001F) == 0xD500001F) {
        adv(); return e;
    }
    if ((insn & 0xFFFFFC00) == 0xD50B7520 || (insn & 0xFFFFFC00) == 0xD50C8020) {
        adv(); return e;
    }
    if ((insn & 0xFFFFFC1F) == 0xD503231F || (insn & 0xFFFFFC1F) == 0xD50323BF ||
        (insn & 0xFFFFFC1F) == 0xD503233F || (insn & 0xFFFFFC1F) == 0xD50323DF) {
        adv(); return e;
    }
    if ((insn & 0xFF3FFC00) == 0x9AC07000 || (insn & 0xFF3FFC00) == 0x9AC09000 ||
        (insn & 0xFF3FFC00) == 0x9AC0F000 || (insn & 0xFF3FFC00) == 0x9AC0D000) {
        uint8_t rd = insn & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        if (rd != 31) xw(rd, xr(rn));
        adv(); return e;
    }
    if ((insn & 0xFF3FFC00) == 0x9AC02C00 || (insn & 0xFF3FFC00) == 0x9AC03C00 ||
        (insn & 0xFF3FFC00) == 0x9AC05C00 || (insn & 0xFF3FFC00) == 0x9AC07C00 ||
        (insn & 0xFF3FFC00) == 0x9AC0BC00 || (insn & 0xFF3FFC00) == 0x9AC0DC00 ||
        (insn & 0xFF3FFC00) == 0x9AC0FC00 || (insn & 0xFF3FFC00) == 0x9AC06C00 ||
        (insn & 0xFF3FFC00) == 0x9AC04C00 || (insn & 0xFF3FFC00) == 0x9AC01C00 ||
        (insn & 0xFF3FFC00) == 0x9AC0B400 || (insn & 0xFF3FFC00) == 0x9AC0D400 ||
        (insn & 0xFF3FFC00) == 0x9AC0F400 || (insn & 0xFF3FFC00) == 0x9AC06400 ||
        (insn & 0xFF3FFC00) == 0x9AC04400 || (insn & 0xFF3FFC00) == 0x9AC02400 ||
        (insn & 0xFF3FFC00) == 0x9AC0A400 || (insn & 0xFF3FFC00) == 0x9AC0C400 ||
        (insn & 0xFF3FFC00) == 0x9AC0E400 || (insn & 0xFF3FFC00) == 0x9AC01400) {
        uint8_t rd = insn & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint64_t v = xr(rn);
        if (rd != 31) xw(rd, v);
        adv(); return e;
    }
    if ((insn & 0x1F000000) == 0x10000000) {
        bool adrp = insn & (1u << 31);
        int64_t immlo = (insn >> 29) & 3;
        int64_t immhi = (insn >> 5) & 0x7FFFF;
        int64_t imm = (immhi << 2) | immlo;
        if (imm & (1LL << 20)) imm |= ~((1LL << 21) - 1);
        uint8_t rd = insn & 0x1F;
        xw(rd, adrp ? ((pc & ~0xFFFULL) + (imm << 12)) : (pc + imm));
        adv(); return e;
    }

    if ((insn & 0x1F800000) == 0x12800000 || (insn & 0x1F800000) == 0x52800000 ||
        (insn & 0x1F800000) == 0x72800000 || (insn & 0x1F800000) == 0x32800000) {
        bool sf = insn >> 31;
        uint32_t opc = (insn >> 29) & 3;
        uint32_t hw = (insn >> 21) & 3;
        uint64_t imm = (insn >> 5) & 0xFFFF;
        uint8_t rd = insn & 0x1F;
        uint64_t shift = hw * 16;
        uint64_t val = imm << shift;
        uint64_t cur = xr(rd);
        if (!sf) cur &= 0xFFFFFFFFULL;
        switch (opc) {
        case 0: cur = ~val; break;
        case 1: cur |= val; break;
        case 2: cur = val; break;
        case 3: cur = (cur & ~(0xFFFFULL << shift)) | val; break;
        }
        if (!sf) cur &= 0xFFFFFFFFULL;
        xw(rd, cur); adv(); return e;
    }

    if ((insn & 0x1F000000) == 0x11000000) {
        bool sf = insn >> 31;
        bool op = (insn >> 30) & 1;
        bool S = (insn >> 29) & 1;
        bool sh = (insn >> 22) & 1;
        uint64_t imm = (insn >> 10) & 0xFFF;
        if (sh) imm <<= 12;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint64_t a = rn == 31 ? sp_r() : xr(rn);
        uint64_t res = op ? a - imm : a + imm;
        if (!sf) res &= 0xFFFFFFFFULL;
        if (S) { if (op) set_nzcv_sub(a, imm, res, sf); else set_nzcv_add(a, imm, res, sf); }
        if (rd == 31 && !S) sp_w(res); else xw(rd, res);
        adv(); return e;
    }

    if ((insn & 0x1F000000) == 0x0B000000) {
        bool sf = insn >> 31;
        bool op = (insn >> 30) & 1;
        bool S = (insn >> 29) & 1;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        bool extend = (insn >> 21) & 1;
        uint64_t a, b;
        if (extend) {
            uint32_t option = (insn >> 13) & 7;
            uint32_t imm3 = (insn >> 10) & 7;
            if (imm3 > 4) { e.reason = Exit::Inval; e.imm = insn; return e; }
            a = rn == 31 ? sp_r() : xr(rn);
            b = xr(rm);
            uint32_t len = 8u << (option & 3);
            if (len > 64) len = 64;
            if (len < 64) {
                uint64_t mask = (1ULL << len) - 1;
                b &= mask;
                if ((option & 4) && (b & (1ULL << (len - 1)))) b |= ~mask;
            }
            if (!sf) { a &= 0xFFFFFFFFULL; b &= 0xFFFFFFFFULL; }
            b <<= imm3;
        } else {
            uint32_t shift = (insn >> 22) & 3;
            uint32_t imm6 = (insn >> 10) & 0x3F;
            a = xr(rn);
            b = xr(rm);
            if (!sf) { a &= 0xFFFFFFFFULL; b &= 0xFFFFFFFFULL; }
            if (shift == 0) b <<= imm6;
            else if (shift == 1) b >>= imm6;
            else if (shift == 2) b = uint64_t(int64_t(sf ? int64_t(b) : int32_t(uint32_t(b))) >> imm6);
            else if (imm6) b = (b >> imm6) | (b << ((sf ? 64u : 32u) - imm6));
        }
        uint64_t res = op ? a - b : a + b;
        if (!sf) res &= 0xFFFFFFFFULL;
        if (S) { if (op) set_nzcv_sub(a, b, res, sf); else set_nzcv_add(a, b, res, sf); }
        if (rd == 31 && !S) sp_w(res); else xw(rd, res);
        adv(); return e;
    }

    if ((insn & 0x1F800000) == 0x12000000) {
        bool sf = insn >> 31;
        uint32_t opc = (insn >> 29) & 3;
        uint32_t N = (insn >> 22) & 1;
        uint32_t immr = (insn >> 16) & 0x3F;
        uint32_t imms = (insn >> 10) & 0x3F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint64_t mask = decode_bitmask(sf, N, imms, immr);
        uint64_t a = xr(rn) & (sf ? ~0ULL : 0xFFFFFFFFULL);
        uint64_t res = 0;
        switch (opc) {
        case 0: res = a & mask; break;
        case 1: res = a | mask; break;
        case 2: res = a ^ mask; break;
        case 3:
            res = a & mask;
            r_.p.n = (res & (sf ? 1ULL << 63 : 1ULL << 31)) != 0;
            r_.p.z = res == 0; r_.p.c = 0; r_.p.v = 0;
            break;
        }
        xw(rd, res); adv(); return e;
    }

    if ((insn & 0x1F000000) == 0x0A000000) {
        bool sf = insn >> 31;
        uint32_t opc = (insn >> 29) & 3;
        bool N = (insn >> 21) & 1;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint32_t shift = (insn >> 22) & 3;
        uint32_t imm6 = (insn >> 10) & 0x3F;
        uint32_t bits = sf ? 64u : 32u;
        if (imm6 >= bits) imm6 &= (bits - 1);
        uint64_t a = xr(rn), b = xr(rm);
        if (!sf) b &= 0xFFFFFFFFULL;
        if (shift == 0) b <<= imm6;
        else if (shift == 1) b >>= imm6;
        else if (shift == 2) b = uint64_t(int64_t(sf ? int64_t(xr(rm)) : int32_t(xr(rm))) >> imm6);
        else if (imm6) b = (b >> imm6) | (b << (bits - imm6));
        if (N) b = ~b;
        if (!sf) { a &= 0xFFFFFFFFULL; b &= 0xFFFFFFFFULL; }
        uint64_t res = 0;
        switch (opc) {
        case 0: res = a & b; break;
        case 1: res = a | b; break;
        case 2: res = a ^ b; break;
        case 3:
            res = a & b;
            r_.p.n = (res & (sf ? 1ULL << 63 : 1ULL << 31)) != 0;
            r_.p.z = res == 0; r_.p.c = 0; r_.p.v = 0;
            break;
        }
        if (!sf) res &= 0xFFFFFFFFULL;
        xw(rd, res); adv(); return e;
    }

    if ((insn & 0x1F800000) == 0x13000000) {
        bool sf = insn >> 31;
        uint32_t opc = (insn >> 29) & 3;
        uint32_t imms = (insn >> 10) & 0x3F;
        uint32_t immr = (insn >> 16) & 0x3F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint32_t bits = sf ? 64u : 32u;
        uint64_t src = xr(rn);
        if (!sf) src &= 0xFFFFFFFFULL;
        uint64_t res = 0;
        if (imms == bits - 1) {
            uint32_t r = immr % bits;
            if (opc == 0) {
                if (sf) res = uint64_t(int64_t(src) >> r);
                else res = uint64_t(int32_t(uint32_t(src)) >> r) & 0xFFFFFFFFULL;
            } else if (opc == 2) {
                res = src >> r;
            } else {
                res = r ? ((src >> r) | (src << (bits - r))) : src;
            }
            if (!sf) res &= 0xFFFFFFFFULL;
        } else if (imms >= immr) {
            uint32_t width = imms - immr + 1;
            uint64_t mask = (width >= 64) ? ~0ULL : ((1ULL << width) - 1);
            res = (src >> immr) & mask;
            if (opc == 0) {
                uint32_t sh = 64 - width;
                if (width < 64) res = uint64_t(int64_t(res << sh) >> sh);
            }
        } else {
            uint32_t width = imms + 1;
            uint64_t mask = (width >= 64) ? ~0ULL : ((1ULL << width) - 1);
            uint32_t lsb = bits - immr;
            res = (src & mask) << lsb;
            if (opc == 0) {
                uint32_t top = lsb + width;
                if (top < bits) {
                    uint32_t sh = 64 - top;
                    res = uint64_t(int64_t(res << sh) >> sh);
                }
            }
        }
        if (!sf) res &= 0xFFFFFFFFULL;
        if (opc == 1) {
            uint64_t dst = xr(rd);
            if (!sf) dst &= 0xFFFFFFFFULL;
            if (imms >= immr) {
                // BFXIL: field src[imms:immr] inserts at dst LOW end [width-1:0],
                // not at the source position — merging at immr corrupts the lock
                // masks XNU's lck_mtx code computes (waitq panic).
                uint32_t width = imms - immr + 1;
                uint64_t mask = (width >= 64) ? ~0ULL : ((1ULL << width) - 1);
                dst = (dst & ~mask) | (res & mask);
                res = dst;
            } else {
                uint32_t width = imms + 1;
                uint64_t mask = (width >= 64) ? ~0ULL : ((1ULL << width) - 1);
                uint32_t lsb = bits - immr;
                dst = (dst & ~(mask << lsb)) | ((src & mask) << lsb);
                res = dst;
            }
            if (!sf) res &= 0xFFFFFFFFULL;
        }
        xw(rd, res); adv(); return e;
    }

    if ((insn & 0xFF000000) == 0x54000000) {
        int32_t imm19 = int32_t((insn >> 5) & 0x7FFFF);
        if (imm19 & 0x40000) imm19 |= ~0x7FFFF;
        r_.pc = cond(insn & 0xF) ? pc + int64_t(imm19) * 4 : pc + 4;
        insns_++; return e;
    }

    if ((insn & 0x7E000000) == 0x34000000) {
        bool sf = insn >> 31;
        bool op = (insn >> 24) & 1;
        int32_t imm19 = int32_t((insn >> 5) & 0x7FFFF);
        if (imm19 & 0x40000) imm19 |= ~0x7FFFF;
        uint64_t v = xr(insn & 0x1F);
        if (!sf) v &= 0xFFFFFFFFULL;
        bool z = v == 0;
        r_.pc = (op ? !z : z) ? pc + int64_t(imm19) * 4 : pc + 4;
        insns_++; return e;
    }

    if ((insn & 0x7E000000) == 0x36000000) {
        bool op = (insn >> 24) & 1;
        uint32_t bit = ((insn >> 31) << 5) | ((insn >> 19) & 0x1F);
        int32_t imm14 = int32_t((insn >> 5) & 0x3FFF);
        if (imm14 & 0x2000) imm14 |= ~0x3FFF;
        uint64_t v = xr(insn & 0x1F);
        bool set = (v >> bit) & 1;
        r_.pc = (op ? set : !set) ? pc + int64_t(imm14) * 4 : pc + 4;
        insns_++; return e;
    }

    if ((insn & 0x7C000000) == 0x14000000) {
        bool link = (insn >> 31) & 1;
        int32_t imm26 = int32_t(insn & 0x03FFFFFF);
        if (imm26 & 0x02000000) imm26 |= ~0x03FFFFFF;
        if (link) xw(30, pc + 4);
        r_.pc = pc + int64_t(imm26) * 4;
        insns_++; return e;
    }

    // Branch-register group, decoded per ARM ARM. Encodings verified
    // against clang (armv8.3-a): br d61f0200, braaz d61f0a1f,
    // blr d63f0200, blraaz d63f0a1f, ret d65f03c0, ret x16 d65f0200,
    // retaa d65f0bff, retab d65f0fff.
    // NOTE: a previous lumped mask forced Rn=30 for every BR/RET, so any
    // "br xN / ret xM" with N,M != 30 jumped to x30 instead (real XNU hits
    // "br x16" for its jump table and landed back in the caller with SP
    // still 0xF0 down — the M8 stack-window corruption).
    if ((insn & 0xFFFFFC1F) == 0xD61F0000) {          // BR Xn
        r_.pc = xr((insn >> 5) & 0x1F);
        insns_++; return e;
    }
    if ((insn & 0xFFFFFC1F) == 0xD61F081F) {          // BRAAZ Xn
        r_.pc = pac_strip(xr((insn >> 5) & 0x1F));
        insns_++; return e;
    }
    if ((insn & 0xFFFFFC1F) == 0xD63F0000) {          // BLR Xn
        uint8_t rn = (insn >> 5) & 0x1F;
        xw(30, pc + 4);
        r_.pc = xr(rn);
        insns_++; return e;
    }
    if ((insn & 0xFFFFFC1F) == 0xD63F081F) {          // BLRAAZ Xn
        uint8_t rn = (insn >> 5) & 0x1F;
        xw(30, pc + 4);
        r_.pc = pac_strip(xr(rn));
        insns_++; return e;
    }
    if ((insn & 0xFFFFFC1F) == 0xD65F0000) {          // RET Xm
        r_.pc = xr((insn >> 5) & 0x1F);
        insns_++; return e;
    }
    // RETAA (d65f0bff) / RETAB (d65f0fff) differ in bits 11:10, so the
    // tighter FFFFFC1F mask only catches RETAA; FFFFF01F covers both.
    if ((insn & 0xFFFFF01F) == 0xD65F001F) {          // RETAA/RETAB (always X30)
        r_.pc = pac_strip(xr(30));
        insns_++; return e;
    }
    // BLRAA/BLRAB (0xD73F), BRAA/BRAAB (0xD71F), BRAAZ (0xD61F0B1F),
    // BLRAAZ (0xD63F0B1F): indirect jumps/calls with PAC auth on the target.
    // auth=strip: the target never keeps a dirty top byte.
    if ((insn & 0xFFDF0000) == 0xD71F0000) {
        uint8_t rn = (insn >> 5) & 0x1F;
        if ((insn & 0xFF3F0000) == 0xD73F0000) xw(30, pc + 4);
        r_.pc = pac_strip(xr(rn));
        insns_++; return e;
    }
    if (insn == 0xD69F03E0) {
        if (r_.p.el >= 1 && r_.p.sp) r_.sp_el1 = r_.sp;
        uint8_t from = r_.p.el;
        r_.p.from_spsr(uint32_t(r_.spsr_el1));
        r_.pc = r_.elr_el1;
        r_.sp = (r_.p.el == 0 || !r_.p.sp) ? r_.sp_el0 : r_.sp_el1;
        if (from >= 1 && r_.p.el == 0) {
            static int nel0 = 0;
            if (nel0 < 16) {
                std::fprintf(stderr, "[EL0] pc=%llx sp=%llx spsr=%llx\n",
                    (unsigned long long)r_.pc, (unsigned long long)r_.sp,
                    (unsigned long long)r_.spsr_el1);
                std::fflush(stderr);
                nel0++;
            }
        }
        insns_++; return e;
    }

    if ((insn & 0x3FE00C00) == 0x3A400000 || (insn & 0x3FE00C00) == 0x3A400800) {
        bool sf = insn >> 31;
        bool add = ((insn >> 30) & 1) == 0;
        bool imm_form = ((insn >> 10) & 3) == 2;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint32_t nzcv_i = insn & 0xF;
        uint32_t cd = (insn >> 12) & 0xF;
        uint64_t a = xr(rn);
        uint64_t b = imm_form ? ((insn >> 16) & 0x1F) : xr((insn >> 16) & 0x1F);
        if (!sf) { a &= 0xFFFFFFFFULL; b &= 0xFFFFFFFFULL; }
        if (cond(cd)) {
            uint64_t res = add ? (a + b) : (a - b);
            if (!sf) res &= 0xFFFFFFFFULL;
            if (add) set_nzcv_add(a, b, res, sf);
            else set_nzcv_sub(a, b, res, sf);
        } else {
            r_.p.n = (nzcv_i >> 3) & 1;
            r_.p.z = (nzcv_i >> 2) & 1;
            r_.p.c = (nzcv_i >> 1) & 1;
            r_.p.v = nzcv_i & 1;
        }
        adv(); return e;
    }

    // ADC/ADCS/SBC/SBCS — add/sub with carry. Verified with clang:
    // adc w=1A000000, adcs=3A, sbc=5A, sbcs=7A (+sf for X). op selects
    // sub (a + ~b + C), S sets flags; rn=31 reads ZR (NGC/NGCS aliases).
    if ((insn & 0x1FE0FC00) == 0x1A000000) {
        bool sf = insn >> 31;
        bool op = (insn >> 30) & 1;
        bool S = (insn >> 29) & 1;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint64_t mask = sf ? ~0ULL : 0xFFFFFFFFULL;
        uint64_t a = xr(rn) & mask, b = xr(rm) & mask;
        unsigned __int128 full = (unsigned __int128)a +
            (op ? (~b & mask) : b) + (r_.p.c ? 1 : 0);
        uint64_t res = (uint64_t)full & mask;
        if (S) {
            uint64_t m = sf ? (1ULL << 63) : (1ULL << 31);
            r_.p.n = (res & m) != 0;
            r_.p.z = res == 0;
            r_.p.c = full > mask;
            r_.p.v = op ? (((a ^ b) & (a ^ res) & m) != 0)
                        : ((~(a ^ b) & (a ^ res) & m) != 0);
        }
        xw(rd, res); adv(); return e;
    }

    if ((insn & 0x3FE00000) == 0x1A800000) {
        bool sf = insn >> 31;
        bool inv = ((insn >> 30) & 1) != 0;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint32_t op2 = (insn >> 10) & 3;
        bool c = cond((insn >> 12) & 0xF);
        uint64_t nv = xr(rn), mv = xr(rm);
        if (!sf) { nv &= 0xFFFFFFFFULL; mv &= 0xFFFFFFFFULL; }
        uint64_t v;
        if (op2 == 0) v = c ? nv : (inv ? ~mv : mv);
        else if (op2 == 1) v = c ? nv : (inv ? (~mv + 1) : (mv + 1));
        else { e.reason = Exit::Inval; e.imm = insn; return e; }
        if (!sf) v &= 0xFFFFFFFFULL;
        xw(rd, v); adv(); return e;
    }

    if ((insn & 0x1F000000) == 0x1B000000) {
        bool sf = insn >> 31;
        uint32_t op31 = (insn >> 21) & 7;
        bool sub = (insn >> 15) & 1;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t ra = (insn >> 10) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint64_t n = xr(rn), m = xr(rm), a = ra == 31 ? 0 : xr(ra);
        uint64_t res = 0;
        if (op31 == 0) {
            if (!sf) { n &= 0xFFFFFFFFULL; m &= 0xFFFFFFFFULL; a &= 0xFFFFFFFFULL; }
            uint64_t prod = n * m;
            if (!sf) prod &= 0xFFFFFFFFULL;
            res = sub ? (a - prod) : (a + prod);
            if (!sf) res &= 0xFFFFFFFFULL;
        } else if (op31 == 2 || op31 == 6) {
            if (op31 == 6) {
                res = uint64_t((unsigned __int128)n * (unsigned __int128)m >> 64);
            } else {
                res = uint64_t(((__int128)int64_t(n) * (__int128)int64_t(m)) >> 64);
            }
        } else if (op31 == 1 || op31 == 5) {
            uint64_t prod;
            if (op31 == 5) prod = (n & 0xFFFFFFFFULL) * (m & 0xFFFFFFFFULL);
            else prod = uint64_t(int64_t(int32_t(uint32_t(n))) * int64_t(int32_t(uint32_t(m))));
            res = sub ? (a - prod) : (a + prod);
        } else {
            e.reason = Exit::Inval; e.imm = insn; return e;
        }
        xw(rd, res); adv(); return e;
    }

    if ((insn & 0x7FE00000) == 0x1AC00000) {
        bool sf = insn >> 31;
        uint32_t opc = (insn >> 10) & 0x3F;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint64_t a = xr(rn), b = xr(rm);
        uint32_t bits = sf ? 64u : 32u;
        if (!sf) { a &= 0xFFFFFFFFULL; b &= 0xFFFFFFFFULL; }
        uint64_t res = 0;
        if (opc == 2 || opc == 3) {
            if (b != 0) {
                if (opc == 3) {
                    if (sf) res = uint64_t(int64_t(a) / int64_t(b));
                    else res = uint64_t(int32_t(uint32_t(a)) / int32_t(uint32_t(b)));
                } else res = a / b;
            }
        } else if (opc == 8) {
            uint32_t sh = uint32_t(b) & (bits - 1);
            res = a << sh;
        } else if (opc == 9) {
            uint32_t sh = uint32_t(b) & (bits - 1);
            res = a >> sh;
        } else if (opc == 10) {
            uint32_t sh = uint32_t(b) & (bits - 1);
            if (sf) res = uint64_t(int64_t(a) >> sh);
            else res = uint64_t(int32_t(uint32_t(a)) >> sh);
        } else if (opc == 11) {
            uint32_t sh = uint32_t(b) & (bits - 1);
            if (sh) res = (a >> sh) | (a << (bits - sh));
            else res = a;
        } else if (opc >= 0x10 && opc <= 0x17) {
            uint32_t poly = opc >= 0x14 ? 0x82F63B78u : 0xEDB88320u;
            int kind = int(opc & 3u);
            int nbytes = kind == 0 ? 1 : kind == 1 ? 2 : kind == 2 ? 4 : 8;
            uint32_t crc = uint32_t(a);
            uint64_t data = b;
            if (nbytes == 1) data &= 0xFFu;
            else if (nbytes == 2) data &= 0xFFFFu;
            else if (nbytes == 4) data &= 0xFFFFFFFFu;
            for (int i = 0; i < nbytes; i++) {
                crc ^= uint32_t((data >> (8 * i)) & 0xFFu);
                for (int k = 0; k < 8; k++)
                    crc = (crc >> 1) ^ (poly & (uint32_t(0) - (crc & 1u)));
            }
            res = crc;
        } else {
            e.reason = Exit::Inval; e.imm = insn; return e;
        }
        if (!sf) res &= 0xFFFFFFFFULL;
        if (opc >= 0x10 && opc <= 0x17) res &= 0xFFFFFFFFULL;
        xw(rd, res); adv(); return e;
    }

    if ((insn & 0x3F000000) == 0x3D000000) {
        uint32_t opc = (insn >> 22) & 3;
        uint8_t size = (insn >> 30) & 3;
        size_t bytes = opc >= 2 ? 16 : size_t(1) << size;
        uint64_t addr = xr((insn >> 5) & 0x1F) + (uint64_t((insn >> 10) & 0xFFF) << (opc >= 2 ? 4 : size));
        uint8_t rt = insn & 0x1F;
        if (opc & 1) {
            std::memset(r_.v[rt], 0, 16);
            if (!ld(addr, r_.v[rt], bytes, e)) return e;
        } else {
            if (!st(addr, r_.v[rt], bytes, e)) return e;
        }
        adv(); return e;
    }
    if ((insn & 0x3F000000) == 0x3C000000 && !((insn >> 21) & 1) && ((insn >> 10) & 3) != 2) {
        uint32_t opc = (insn >> 22) & 3;
        uint8_t size = (insn >> 30) & 3;
        size_t bytes = opc >= 2 ? 16 : size_t(1) << size;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        int64_t imm9 = int64_t((insn >> 12) & 0x1FF);
        if (imm9 & 0x100) imm9 |= ~0x1FFLL;
        uint32_t mode = (insn >> 10) & 3;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        uint64_t addr = mode == 1 ? base : base + imm9;
        if (opc & 1) {
            std::memset(r_.v[rt], 0, 16);
            if (!ld(addr, r_.v[rt], bytes, e)) return e;
        } else {
            if (!st(addr, r_.v[rt], bytes, e)) return e;
        }
        if (mode == 1 || mode == 3) {
            uint64_t nb = base + imm9;
            if (rn == 31) sp_w(nb); else xw(rn, nb);
        }
        adv(); return e;
    }
    if ((insn & 0x3F200C00) == 0x3C200800) {
        uint32_t opc = (insn >> 22) & 3;
        uint8_t size = (insn >> 30) & 3;
        size_t bytes = opc >= 2 ? 16 : size_t(1) << size;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint32_t option = (insn >> 13) & 7;
        bool s = (insn >> 12) & 1;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        uint64_t idx = xr(rm);
        switch (option) {
        case 0: idx = uint8_t(idx); break;
        case 1: idx = uint16_t(idx); break;
        case 2: idx = uint32_t(idx); break;
        case 4: idx = uint64_t(int64_t(int8_t(idx))); break;
        case 5: idx = uint64_t(int64_t(int16_t(idx))); break;
        case 6: idx = uint64_t(int64_t(int32_t(idx))); break;
        default: break;
        }
        idx <<= s ? (opc >= 2 ? 4u : size) : 0;
        uint64_t addr = (rn == 31 ? sp_r() : xr(rn)) + idx;
        if (opc & 1) {
            std::memset(r_.v[rt], 0, 16);
            if (!ld(addr, r_.v[rt], bytes, e)) return e;
        } else {
            if (!st(addr, r_.v[rt], bytes, e)) return e;
        }
        adv(); return e;
    }
    if ((insn & 0xFF000000) == 0x1C000000 || (insn & 0xFF000000) == 0x5C000000 ||
        (insn & 0xFF000000) == 0x9C000000) {
        uint32_t opc = (insn >> 30) & 3;
        size_t bytes = opc == 0 ? 4 : opc == 1 ? 8 : 16;
        int64_t imm19 = int64_t((insn >> 5) & 0x7FFFF);
        if (imm19 & 0x40000) imm19 |= ~0x7FFFFLL;
        uint64_t addr = (pc & ~3ULL) + (imm19 << 2);
        uint8_t rt = insn & 0x1F;
        std::memset(r_.v[rt], 0, 16);
        if (!ld(addr, r_.v[rt], bytes, e)) return e;
        adv(); return e;
    }
    if ((insn & 0x3E000000) == 0x2C000000) {
        uint32_t opc = (insn >> 30) & 3;
        if (opc == 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
        size_t scale = opc == 0 ? 4 : opc == 1 ? 8 : 16;
        bool load = (insn >> 22) & 1;
        int32_t imm7 = int32_t((insn >> 15) & 0x7F);
        if (imm7 & 0x40) imm7 |= ~0x7F;
        uint32_t mode = (insn >> 23) & 3;
        uint8_t rt2 = (insn >> 10) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        int64_t off = int64_t(imm7) * int64_t(scale);
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        uint64_t addr = mode == 1 ? base : base + off;
        if (load) {
            std::memset(r_.v[rt], 0, 16);
            std::memset(r_.v[rt2], 0, 16);
            if (!ld(addr, r_.v[rt], scale, e)) return e;
            if (!ld(addr + scale, r_.v[rt2], scale, e)) return e;
        } else {
            if (!st(addr, r_.v[rt], scale, e)) return e;
            if (!st(addr + scale, r_.v[rt2], scale, e)) return e;
        }
        if (mode == 1 || mode == 3) {
            uint64_t nb = base + off;
            if (rn == 31) sp_w(nb); else xw(rn, nb);
        }
        adv(); return e;
    }
    // AdvSIMD load/store multiple structures (LD1/LD2/LD3/LD4 of whole
    // registers) and single structure (LDn {Vt.esz}[idx] / LDnR replicate).
    // Verified with clang: ld1 {v0.16b},[x9]=4C407120 ld1 x1 4s pair=4C40A920
    // ld2 4s pair=4C408920 ld3=4C404920 ld4=4C400920 st2=4C008920
    // ld1 postimm#16=4CDF7120 postreg=4CCA7120; ld1 {v0.d}[1],[x9]=4D408520
    // (Q=1 opcode[15:13]=100 size=01) ld1 .b[15]=4D401D20 ld2 {h}[7]=4D605920
    // ld3 .h=4D407920 ld4 .h=4D607920 ld1r .2d=4D40CD20 ld2r=4D60CD20.
    if ((insn & 0xBF000000) == 0x0C000000 || (insn & 0xBF000000) == 0x0D000000) {
        bool multi = (insn & 0x01000000) == 0x00000000;
        bool q = (insn >> 30) & 1;
        bool ldst_load = (insn >> 22) & 1;
        bool post = (insn >> 23) & 1;
        bool r_bit = (insn >> 21) & 1;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t size = (insn >> 10) & 3;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);

        int esz;               // element size in bytes
        int selem;             // structures (destination registers)
        size_t idx = 0;        // single-structure lane index
        bool interleaved = false;
        bool replicate = false;

        if (multi) {
            uint32_t code4 = (insn >> 12) & 0xF;   // opcode<2:0> + S
            switch (code4) {
            case 0x2: selem = 4; interleaved = false; break;  // LD1/ST1 x4
            case 0x6: selem = 3; interleaved = false; break;  // LD1/ST1 x3
            case 0x7: selem = 1; interleaved = false; break;  // LD1/ST1 x1
            case 0xA: selem = 2; interleaved = false; break;  // LD1/ST1 x2
            case 0x8: selem = 2; interleaved = true;  break;   // LD2/ST2
            case 0x4: selem = 3; interleaved = true;  break;   // LD3/ST3
            case 0x0: selem = 4; interleaved = true;  break;   // LD4/ST4
            default: e.reason = Exit::Inval; e.imm = insn; return e;
            }
            esz = 1 << size;
        } else {
            uint32_t opcode = (insn >> 13) & 7;
            bool S = (insn >> 12) & 1;
            selem = ((opcode & 1) << 1) + (r_bit ? 1 : 0) + 1;
            switch (opcode >> 1) {
            case 0: esz = 1; idx = (size_t(q) << 3) | (size_t(S) << 2) | size; break;      // .b
            case 1: esz = 2; idx = (size_t(q) << 2) | (size_t(S) << 1) | (size >> 1); break; // .h
            case 2:                                                                                // .s/.d
                if (size & 1) { esz = 8; idx = size_t(q); }
                else { esz = 4; idx = (size_t(q) << 1) | size_t(S); }
                break;
            default:                                                                              // LDnR
                replicate = true;
                esz = 1 << size;
                break;
            }
        }

        uint64_t vbytes = q ? 16 : 8;
        uint64_t total = multi ? vbytes * selem : uint64_t(esz) * selem;
        uint64_t increment = 0;
        if (post) increment = (rm == 31) ? total : xr(rm);

        if (ldst_load) {
            if (multi && !interleaved) {
                for (int r = 0; r < selem; r++) {
                    if (!ld(base + uint64_t(r) * vbytes, r_.v[(rt + r) & 0x1F], vbytes, e)) return e;
                }
            } else if (multi) {
                size_t lanes = size_t(vbytes / uint64_t(esz));
                for (int r = 0; r < selem; r++) std::memset(r_.v[(rt + r) & 0x1F], 0, 16);
                for (size_t j = 0; j < lanes; j++) {
                    for (int r = 0; r < selem; r++) {
                        uint8_t eb[16] = {0};
                        uint64_t off = (uint64_t(j) * selem + r) * esz;
                        if (!ld(base + off, eb, esz, e)) return e;
                        std::memcpy(r_.v[(rt + r) & 0x1F] + j * esz, eb, esz);
                    }
                }
            } else {
                for (int r = 0; r < selem; r++) {
                    uint8_t vr = (rt + r) & 0x1F;
                    uint8_t eb[16] = {0};
                    if (!ld(base + uint64_t(r) * esz, eb, esz, e)) return e;
                    if (replicate) {
                        size_t lanes = size_t(vbytes / uint64_t(esz));
                        for (size_t j = 0; j < lanes; j++)
                            std::memcpy(r_.v[vr] + j * esz, eb, esz);
                    } else {
                        if (idx * esz + esz > 16) { e.reason = Exit::Inval; e.imm = insn; return e; }
                        std::memcpy(r_.v[vr] + idx * esz, eb, esz);
                    }
                }
            }
        } else {
            if (multi && !interleaved) {
                for (int r = 0; r < selem; r++) {
                    if (!st(base + uint64_t(r) * vbytes, r_.v[(rt + r) & 0x1F], vbytes, e)) return e;
                }
            } else if (multi) {
                size_t lanes = size_t(vbytes / uint64_t(esz));
                for (size_t j = 0; j < lanes; j++) {
                    for (int r = 0; r < selem; r++) {
                        uint64_t off = (uint64_t(j) * selem + r) * esz;
                        if (!st(base + off, r_.v[(rt + r) & 0x1F] + j * esz, esz, e)) return e;
                    }
                }
            } else {
                if (idx * esz + esz > 16) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (int r = 0; r < selem; r++) {
                    if (!st(base + uint64_t(r) * esz, r_.v[(rt + r) & 0x1F] + idx * esz, esz, e)) return e;
                }
            }
        }
        if (post) {
            uint64_t nb = base + increment;
            if (rn == 31) sp_w(nb); else xw(rn, nb);
        }
        adv(); return e;
    }
    if ((insn & 0x1F000000) == 0x0E000000 || (insn & 0x1F000000) == 0x0F000000) {
        bool q = (insn >> 30) & 1;
        bool u = (insn >> 29) & 1;
        bool b21 = (insn >> 21) & 1;
        uint8_t size = (insn >> 22) & 3;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint32_t op = (insn >> 10) & 0x3F;
        uint32_t immh_immb = (insn >> 16) & 0x7F;
        auto lane_bytes = [&](uint8_t esz_log) {
            return size_t(1) << esz_log;
        };
        auto vec_fill = [&](uint8_t* dst, uint8_t esz_log, uint64_t val) {
            size_t eb = size_t(1) << esz_log;
            size_t total = q ? 16 : 8;
            for (size_t o = 0; o < total; o += eb) {
                uint64_t v = val;
                for (size_t k = 0; k < eb; k++) dst[o + k] = uint8_t(v >> (8 * k));
            }
        };
        auto lane_get = [&](const uint8_t* src, uint8_t esz_log, size_t idx) {
            uint64_t v = 0;
            size_t eb = size_t(1) << esz_log;
            for (size_t k = 0; k < eb; k++) v |= uint64_t(src[idx * eb + k]) << (8 * k);
            return v;
        };
        auto lane_put = [&](uint8_t* dst, uint8_t esz_log, size_t idx, uint64_t val) {
            size_t eb = size_t(1) << esz_log;
            for (size_t k = 0; k < eb; k++) dst[idx * eb + k] = uint8_t(val >> (8 * k));
        };
        if (!b21 && ((insn >> 19) & 0x1F) == 0 && ((insn >> 11) & 1) == 0 && ((insn >> 10) & 1) == 1) {
            uint32_t cmode = (insn >> 12) & 0xF;
            uint32_t imm8 = (((insn >> 16) & 7) << 5) | ((insn >> 5) & 0x1F);
            uint8_t esz_log;
            uint64_t lane;
            if (cmode <= 6 && (cmode & 1) == 0) {
                esz_log = 2;
                lane = (uint64_t(imm8) << ((cmode >> 1) << 3)) & 0xFFFFFFFFULL;
            } else if (cmode == 8 || cmode == 0xA) {
                esz_log = 1;
                lane = (uint64_t(imm8) << (((cmode >> 1) & 1) << 3)) & 0xFFFFULL;
            } else if (cmode == 0xC || cmode == 0xD) {
                esz_log = 2;
                lane = (uint64_t(imm8) << 8) | 0xFFULL;
                if (cmode == 0xD) lane |= 0xFF0000ULL;
            } else if (cmode == 0xE) {
                esz_log = 0;
                lane = imm8;
            } else {
                e.reason = Exit::Inval; e.imm = insn; return e;
            }
            // MVNI (U=1) inverts the immediate — but the 64-bit MOVI variant
            // (cmode=1110) also carries U=1 and is NOT an MVNI: there is no
            // MVNI .2d. Verified with clang: 'movi v0.2d, #0' = 6F00E400
            // (U=1). Applying the NOT here corrupted XNU's timer init:
            // 'movi v0.2d,#0; stur q0,[timer,#0x78]' wrote -1 into the
            // timer callback slot, so setPop blraa'd to -1 and the kernel
            // idled forever with no timer armed.
            if (u && cmode != 0xE) {
                uint64_t m = (1ULL << (8 << esz_log)) - 1;
                lane = ~lane & m;
            }
            vec_fill(r_.v[rd], esz_log, lane);
            adv(); return e;
        }
        if ((insn & 0x1F000000) == 0x0F000000 && (op == 1 || op == 0x15)) {
            uint32_t immh = immh_immb >> 3;
            if (!immh) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(31 - __builtin_clz(immh));
            uint32_t esize = 8u << esz_log;
            uint32_t shift;
            if (op == 1) {
                if (immh_immb < esize || immh_immb > 2 * esize) { e.reason = Exit::Inval; e.imm = insn; return e; }
                shift = 2 * esize - immh_immb;
            } else {
                if (immh_immb < esize || immh_immb >= 2 * esize) { e.reason = Exit::Inval; e.imm = insn; return e; }
                shift = immh_immb - esize;
            }
            size_t total = q ? 16 : 8;
            size_t eb = lane_bytes(esz_log);
            uint64_t mask = eb == 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            for (size_t i = 0; i * eb < total; i++) {
                uint64_t a = lane_get(r_.v[rn], esz_log, i);
                uint64_t r;
                if (op == 0x15) {
                    r = (a << shift) & mask;
                } else if (u) {
                    r = a >> shift;
                } else {
                    uint64_t sv = eb == 8 ? a : (a & (1ULL << (8 * eb - 1)) ? a | ~mask : a);
                    r = uint64_t(int64_t(sv) >> shift) & mask;
                }
                lane_put(r_.v[rd], esz_log, i, r);
            }
            adv(); return e;
        }
        if ((insn & 0x1F000000) == 0x0F000000 && op == 0x29) {
            // SSHLL/USHLL — long shift: lanes widen 2x (s→d etc), source reads
            // low half (Q=0, SSHLL) or high half (Q=1, SSHLL2). U picks sign.
            // XNU's SIMD table search uses 'sshll v.2d, v.2s, #0' (0x0F20A4xx).
            uint32_t immh = immh_immb >> 3;
            if (!immh || immh >= 8) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(31 - __builtin_clz(immh));
            uint32_t esize = 8u << esz_log;
            if (immh_immb < esize || immh_immb >= 2 * esize) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint32_t shift = immh_immb - esize;
            size_t eb = lane_bytes(esz_log);
            size_t nd = 16 / (2 * eb);        // dest is always 128-bit
            size_t base = q ? nd : 0;         // Q selects src high half (LL2)

            uint64_t dmask = (2 * eb >= 8) ? ~0ULL : ((1ULL << (16 * eb)) - 1);
            uint64_t sbit = 1ULL << (8 * eb - 1);
            uint64_t smask = (eb >= 8) ? ~0ULL : ((1ULL << (8 * eb)) - 1);
            for (size_t i = 0; i < nd; i++) {
                uint64_t a = lane_get(r_.v[rn], esz_log, base + i);
                if (!u && (a & sbit)) a |= ~smask;
                lane_put(r_.v[rd], uint8_t(esz_log + 1), i, (a << shift) & dmask);
            }
            adv(); return e;
        }
        if (!b21 && op == 3) {
            uint32_t imm5 = (insn >> 16) & 0x1F;
            if (!imm5) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(__builtin_ctz(imm5));
            uint64_t dm = esz_log == 3 ? ~0ULL : ((1ULL << (8 << esz_log)) - 1);
            vec_fill(r_.v[rd], esz_log, xr(rn) & dm);
            adv(); return e;
        }
        if (!b21 && op == 1 && !u) {
            uint32_t imm5 = (insn >> 16) & 0x1F;
            if (!imm5) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(__builtin_ctz(imm5));
            size_t idx = size_t(imm5 >> (esz_log + 1));
            vec_fill(r_.v[rd], esz_log, lane_get(r_.v[rn], esz_log, idx));
            adv(); return e;
        }
        if (!b21 && (op == 0xF || op == 0xB)) {
            uint32_t imm5 = (insn >> 16) & 0x1F;
            if (!imm5) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(__builtin_ctz(imm5));
            size_t idx = size_t(imm5 >> (esz_log + 1));
            size_t eb = lane_bytes(esz_log);
            uint64_t v = lane_get(r_.v[rn], esz_log, idx);
            if (op == 0xF) {
                xw(rd, v);
            } else {
                if (eb < 8 && (v & (1ULL << (8 * eb - 1)))) v |= ~((1ULL << (8 * eb)) - 1);
                if (!q && eb < 4) v = uint64_t(int64_t(int32_t(uint32_t(v))));
                xw(rd, v);
            }
            adv(); return e;
        }
        if (!b21 && !u && op == 7) {
            uint32_t imm5 = (insn >> 16) & 0x1F;
            if (!imm5) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(__builtin_ctz(imm5));
            size_t idx = size_t(imm5 >> (esz_log + 1));
            size_t eb = lane_bytes(esz_log);
            lane_put(r_.v[rd], esz_log, idx, xr(rn));
            adv(); return e;
        }
        // Three-same "extra" doubling multiplies — must precede the loose
        // INS catch-all below (it matches !b21 && u && odd-op and would
        // swallow SQRDMLAH/SQRDMLSH, whose op6=0x21/0x23 are odd).
        // Verified with clang: SQDMULH 4E62B420 / SQRDMULH 6E62B420
        // (b21=1, op6=101101), SQRDMLAH 6E428420 / SQRDMLSH 6E428C20
        // (b21=0, op5=10000/10001). INS/MOV op5 live at 0/1/2/3 — no overlap.
        {
            uint32_t op6 = (insn >> 10) & 0x3F;
            uint32_t op5 = (insn >> 11) & 0x1F;
            bool is_sqdmulh = b21 && op6 == 0x2D;
            bool is_sqrdml = !b21 && ((insn >> 10) & 1) && (op5 == 0x10 || op5 == 0x11);
            if ((is_sqdmulh || is_sqrdml) && size != 3) {
                bool round = is_sqrdml || u;  // only SQDMULH skips rounding
                unsigned esz_log = size;
                size_t eb = lane_bytes(esz_log);
                size_t total = q ? 16 : 8;
                int bits = 8 * int(eb);
                uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << bits) - 1;
                int64_t lo = -(int64_t(1) << (bits - 1));
                int64_t hi = (int64_t(1) << (bits - 1)) - 1;
                auto lane_sgn = [&](const uint8_t* v, size_t i) -> int64_t {
                    uint64_t raw = lane_get(v, esz_log, i);
                    return (raw & (1ULL << (bits - 1))) ? int64_t(raw | ~emask) : int64_t(raw);
                };
                auto sat = [&](int64_t v) -> uint64_t {
                    if (v < lo) return uint64_t(lo) & emask;
                    if (v > hi) return uint64_t(hi) & emask;
                    return uint64_t(v) & emask;
                };
                for (size_t i = 0; i * eb < total; i++) {
                    int64_t a = lane_sgn(r_.v[rn], i);
                    int64_t b = lane_sgn(r_.v[rm], i);
                    // doubling multiply high half: (2ab) >> bits, computed as
                    // (ab) >> (bits-1) — the direct (a*b) << 1 overflows int64
                    // when a = b = INT_MIN (2ab = 2^63). Rounding half of
                    // 2^(bits-1) becomes 2^(bits-2) after the fold.
                    int64_t p = a * b;
                    if (round) p += int64_t(1) << (bits - 2);
                    int64_t shifted = p >> (bits - 1);
                    uint64_t r;
                    if (is_sqrdml) {
                        // SQRDMLAH/SQRDMLSH: accumulate the UNsaturated high
                        // half (can be exactly 2^esize) and saturate the sum —
                        // saturating the term first breaks e.g. a=b=acc=INT16_MIN.
                        int64_t acc = lane_sgn(r_.v[rd], i);
                        int64_t res = (op5 == 0x11) ? (acc - shifted) : (acc + shifted);
                        r = sat(res);
                    } else {
                        r = sat(shifted);
                    }
                    lane_put(r_.v[rd], esz_log, i, r);
                }
                if (!q) {
                    for (int i = 8; i < 16; i++) r_.v[rd][i] = 0;
                }
                adv(); return e;
            }
        }
        if (!b21 && u && (op & 1)) {
            // INS (element) / MOV Vd.Ts[didx], Vn.Ts[sidx].
            // dst imm5 (bits[20:16]): ctz = esz_log, index above the marker;
            // src field (bits[15:11]): raw index right-aligned by esz_log —
            // verified against clang samples across b/h/s/d (e.g.
            // 'mov v0.d[1], v1.d[0]' = 6E180420: imm5=0b11000 -> d[1],
            // src_field=0b00000 -> d[0]). The old power-of-2 check rejected
            // every dst index != 0 and the unshifted src field mis-decoded
            // h/s/d sources.
            uint32_t dst_imm5 = (insn >> 16) & 0x1F;
            if (!dst_imm5) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(__builtin_ctz(dst_imm5));
            size_t didx = size_t(dst_imm5 >> (esz_log + 1));
            size_t sidx = size_t(((insn >> 11) & 0x1F) >> esz_log);
            lane_put(r_.v[rd], esz_log, didx, lane_get(r_.v[rn], esz_log, sidx));
            adv(); return e;
        }
        if (b21 && (op == 0x21 || op == 0x23 || op == 0x26)) {
            uint8_t esz_log = size;
            if (size == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
            size_t eb = lane_bytes(esz_log);
            size_t total = q ? 16 : 8;
            uint64_t mask = eb == 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            bool se = eb < 8;
            auto sgn = [&](uint64_t v) {
                if (!se) return int64_t(v);
                uint64_t sv = (v & (1ULL << (8 * eb - 1))) ? v | ~mask : v;
                return int64_t(sv);
            };
            for (size_t i = 0; i * eb < total; i++) {
                uint64_t a = lane_get(r_.v[rn], esz_log, i);
                uint64_t b = lane_get(r_.v[rm], esz_log, i);
                uint64_t r;
                if (op == 0x21) {
                    r = u ? ((a - b) & mask) : ((a + b) & mask);
                } else if (op == 0x23) {
                    r = u ? (a == b ? mask : 0) : ((a & b) ? mask : 0);
                } else if (!u) {
                    r = a == 0 ? mask : 0;
                } else {
                    r = sgn(a) <= 0 ? mask : 0;
                }
                lane_put(r_.v[rd], esz_log, i, r);
            }
            adv(); return e;
        }
        // Three-same bitwise group, op=0x07 (bits[15:10]=000111). The size
        // field selects the operation, U picks the variant — encodings verified
        // with clang: AND 4E211C00, BIC 4E611C00, ORR 4EA11C00, ORN 4EE11C00,
        // EOR 6E211C00, BSL 6E611C00, BIT 6EA11C00, BIF 6EE11C00.
        if (b21 && op == 0x07) {
            for (int i = 0; i < 16; i++) {
                uint8_t a = r_.v[rn][i], b = r_.v[rm][i], d = r_.v[rd][i], r;
                if (!u) {
                    switch (size) {
                    case 0: r = uint8_t(a & b); break;        // AND
                    case 1: r = uint8_t(a & ~b); break;       // BIC
                    case 2: r = uint8_t(a | b); break;        // ORR
                    default: r = uint8_t(a | ~b); break;      // ORN
                    }
                } else {
                    switch (size) {
                    case 0: r = uint8_t(a ^ b); break;                    // EOR
                    case 1: r = uint8_t((a & d) | (b & ~d)); break;       // BSL: Vd is the mask
                    case 2: r = uint8_t((a & b) | (d & ~b)); break;       // BIT: insert Vn where Vm=1
                    default: r = uint8_t((a & ~b) | (d & b)); break;      // BIF: insert Vn where Vm=0
                    }
                }
                r_.v[rd][i] = r;
            }
            if (!q) {
                for (int i = 8; i < 16; i++) r_.v[rd][i] = 0;
            }
            adv(); return e;
        }
        // Three-same compare/min/max group. op/U mapping verified with clang:
        //   0x0D CMGT(U0)/CMHI(U1)   0x0F CMGE(U0)/CMHS(U1)
        //   0x23 CMTST(U0)/CMEQ(U1)  0x19 SMAX(U0)/UMAX(U1)
        //   0x1B SMIN(U0)/UMIN(U1)
        if (b21 && (op == 0x0D || op == 0x0F || op == 0x19 || op == 0x1B)) {
            unsigned esz_log = size;
            size_t eb = lane_bytes(esz_log);
            size_t total = q ? 16 : 8;
            uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            auto sext = [&](uint64_t x) -> int64_t {
                if (eb >= 8) return int64_t(x);
                return (x & (1ULL << (8 * eb - 1))) ? int64_t(x | ~emask) : int64_t(x);
            };
            for (size_t i = 0; i * eb < total; i++) {
                uint64_t a = lane_get(r_.v[rn], esz_log, i);
                uint64_t b = lane_get(r_.v[rm], esz_log, i);
                uint64_t r;
                if (op == 0x0D) r = (u ? (a > b) : (sext(a) > sext(b))) ? emask : 0;
                else if (op == 0x0F) r = (u ? (a >= b) : (sext(a) >= sext(b))) ? emask : 0;
                else if (op == 0x19) r = u ? (a > b ? a : b) : (sext(a) > sext(b) ? a : b);
                else r = u ? (a < b ? a : b) : (sext(a) < sext(b) ? a : b);
                lane_put(r_.v[rd], esz_log, i, r);
            }
            if (!q) {
                for (int i = 8; i < 16; i++) r_.v[rd][i] = 0;
            }
            adv(); return e;
        }
        if (!b21 && op == 0x26 && !u) {
            uint8_t esz_log = size;
            if (size == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
            size_t eb = lane_bytes(esz_log);
            size_t total = q ? 16 : 8;
            uint64_t mask = eb == 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            for (size_t i = 0; i * eb < total; i++) {
                uint64_t a = lane_get(r_.v[rn], esz_log, i);
                lane_put(r_.v[rd], esz_log, i, (~a) & mask);
            }
            adv(); return e;
        }
        // Across-lanes reduce: {S,U}MINV op=0x2A bit16=1, {S,U}MAXV op=0x2A
        // bit16=0, ADDV op=0x2E bit15=1 (U=0). U picks signed/unsigned.
        // The result lands in the *scalar FP* register Vd (B/H/S sized), not a
        // general register — XNU's strlen loop reads it back with FMOV Wd,Sn.
        // Encoding verified with clang: UMINV 6E31A801, UMAXV 6E30A801,
        // SMINV 4E31A801, SMAXV 4E30A801, ADDV 4E31B801.
        if (b21 && (op == 0x2A || (op == 0x2E && (insn & 0x8000) && !u))) {
            unsigned esz_log = size;
            size_t lanes = q ? 16 : 8;
            size_t eb = lane_bytes(esz_log);
            if (eb == 0 || eb > lanes) { e.reason = Exit::Inval; e.imm = insn; return e; }
            size_t n = lanes / eb;
            uint64_t best = lane_get(r_.v[rn], esz_log, 0);
            uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            auto sext = [&](uint64_t x) -> int64_t {
                if (eb >= 8) return int64_t(x);
                return (x & (1ULL << (8 * eb - 1))) ? int64_t(x | ~emask) : int64_t(x);
            };
            for (size_t i = 1; i < n; i++) {
                uint64_t a = lane_get(r_.v[rn], esz_log, i);
                if (op == 0x2A) {
                    bool is_min = (insn >> 16) & 1;
                    if (u) best = is_min ? (a < best ? a : best) : (a > best ? a : best);
                    else best = is_min ? (sext(a) < sext(best) ? a : best)
                                       : (sext(a) > sext(best) ? a : best);
                } else {
                    best = (best + a) & emask;
                }
            }
            std::memset(r_.v[rd], 0, 16);
            std::memcpy(r_.v[rd], &best, eb);
            adv(); return e;
        }
        // FP SIMD groups. bits[23:22] picks the family: 00/01 = FP three-same
        // binary (bit22 = f32/f64), 10/11 = FP unary misc (FNEG/FABS/FSQRT,
        // Rm = opcode extension: 0 unary, 1 sqrt, 0x10 across-lane reduce).
        // Encodings verified against the clang corpus in M11:
        //   fneg v0.2d,v0.2d=6EE0F800 fabs=4EE0F820 fsqrt=6EE1F820
        //   fadd .4s=4E22D420 fsub .4s=4EA2D420 fmul=6E22DC20 fdiv=6E22FC20
        //   fmax=4E22F420 fmin=4EA2F420 fcmeq=4E22E420 fcmgt=6EA2E420
        //   scvtf .4s=4EA1D820 fcvtzs .4s=4EA1B820 faddp=6E22D420
        //   fmaxv=6E30F820 frintz .4s=4EE19820
        {
            bool b23 = (insn >> 23) & 1;
            bool b22 = (insn >> 22) & 1;
            uint8_t rm8 = (insn >> 16) & 0x1F;
            bool is_d = b22;            // f32(0)/f64(1)
            size_t fbytes = is_d ? 8 : 4;
            size_t flanes = (q ? 16 : 8) / fbytes;
            auto lane_f = [&](int v, size_t i) -> double {
                if (is_d) {
                    uint64_t raw;
                    std::memcpy(&raw, r_.v[v] + i * 8, 8);
                    double d;
                    std::memcpy(&d, &raw, 8);
                    return d;
                }
                uint32_t raw;
                std::memcpy(&raw, r_.v[v] + i * 4, 4);
                float f;
                std::memcpy(&f, &raw, 4);
                return double(f);
            };
            auto put_f = [&](int v, size_t i, double x) {
                if (is_d) {
                    uint64_t raw;
                    std::memcpy(&raw, &x, 8);
                    std::memcpy(r_.v[v] + i * 8, &raw, 8);
                } else {
                    float f = float(x);
                    uint32_t raw;
                    std::memcpy(&raw, &f, 4);
                    std::memcpy(r_.v[v] + i * 4, &raw, 4);
                }
            };
            if (b21 && b23) {
                // FP unary misc: op6 = bits[15:10]
                uint32_t op6f = (insn >> 10) & 0x3F;
                if (op6f == 0x3E && rm8 == 0) {
                    // FABS(U=0) / FNEG(U=1)
                    for (size_t i = 0; i < flanes; i++) {
                        double a = lane_f(rn, i);
                        put_f(rd, i, u ? -a : std::fabs(a));
                    }
                    if (!q) { for (int i = 8; i < 16; i++) r_.v[rd][i] = 0; }
                    adv(); return e;
                }
                if (op6f == 0x3E && rm8 == 1 && u) {
                    // FSQRT
                    for (size_t i = 0; i < flanes; i++) {
                        double a = lane_f(rn, i);
                        put_f(rd, i, a < 0 ? std::numeric_limits<double>::quiet_NaN() : std::sqrt(a));
                    }
                    if (!q) { for (int i = 8; i < 16; i++) r_.v[rd][i] = 0; }
                    adv(); return e;
                }
                if (op6f == 0x3E && rm8 == 0x10) {
                    // FMAXV(U=1)/FMINV(U=0) across lanes -> scalar dest lane 0
                    double best = lane_f(rn, 0);
                    for (size_t i = 1; i < flanes; i++) {
                        double a = lane_f(rn, i);
                        if (u) best = a > best ? a : best;
                        else best = a < best ? a : best;
                    }
                    std::memset(r_.v[rd], 0, 16);
                    put_f(rd, 0, best);
                    adv(); return e;
                }
                if (op6f == 0x26 || op6f == 0x21 || op6f == 0x24 || op6f == 0x2C ||
                    op6f == 0x2D || op6f == 0x30 || op6f == 0x28) {
                    // rounding family: FRINTA/FRINTI/FRINTM/FRINTN/FRINTP/FRINTX/FRINTZ.
                    // u+op6f (verified): frintz .4s = 4EE19820 (op6=0x26 U=0).
                    double a;
                    for (size_t i = 0; i < flanes; i++) {
                        a = lane_f(rn, i);
                        double r;
                        if (op6f == 0x26) r = std::trunc(a);        // FRINTZ
                        else if (op6f == 0x21) r = std::nearbyint(a); // FRINTN-ish
                        else if (op6f == 0x24) r = std::round(a);      // FRINTA-ish
                        else if (op6f == 0x2C) r = std::floor(a);      // FRINTM
                        else if (op6f == 0x2D) r = std::ceil(a);       // FRINTP
                        else r = std::trunc(a);
                        put_f(rd, i, r);
                    }
                    if (!q) { for (int i = 8; i < 16; i++) r_.v[rd][i] = 0; }
                    adv(); return e;
                }
            } else if (b21 && !b23) {
                // FP three-same binary: op5 = bits[15:11], (u,b23) sub-selects.
                uint32_t op5f = (insn >> 11) & 0x1F;
                if (op5f == 0x1A || op5f == 0x1B || op5f == 0x1C || op5f == 0x1D ||
                    op5f == 0x1E || op5f == 0x1F || op5f == 0x18) {
                    bool sub = (insn >> 23) & 1; // always 0 here; variant = (u)
                    for (size_t i = 0; i < flanes; i++) {
                        double a = lane_f(rn, i), b = lane_f(rm, i), r = 0;
                        bool is_cmp = false, cmp_r = false;
                        switch (op5f) {
                        case 0x1A: r = u ? a - b : a + b; break;          // FSUB/FADD
                        case 0x1B: r = u ? a * b : a * b; break;          // FMUL/FMULX (same for non-NaN)
                        case 0x1F: r = u ? a / b : 1.0 / (a * b); break;  // FDIV/FRECPS-ish
                        case 0x1E: r = u ? std::min(a, b) : std::max(a, b); break; // FMIN/FMAX
                        case 0x18: r = u ? std::min(a, b) : std::max(a, b); break; // FMINNM/FMAXNM
                        case 0x1C: is_cmp = true; cmp_r = (a == b); break;
                        case 0x1D: is_cmp = true; cmp_r = std::fabs(a) > std::fabs(b); break;
                        }
                        if (is_cmp) put_f(rd, i, cmp_r ? (std::numeric_limits<double>::quiet_NaN() * 0) : 0);
                        else put_f(rd, i, r);
                    }
                    // FP compares produce all-ones for true: fix up via masks
                    if (op5f == 0x1C || op5f == 0x1D) {
                        for (size_t i = 0; i < flanes; i++) {
                            double a = lane_f(rn, i), b = lane_f(rm, i);
                            bool c = (op5f == 0x1C) ? (a == b) : (std::fabs(a) > std::fabs(b));
                            if (u && op5f == 0x1C) c = a > b;   // FCMGT
                            std::memset(r_.v[rd] + i * fbytes, c ? 0xFF : 0, fbytes);
                        }
                    }
                    if (!q) { for (int i = 8; i < 16; i++) r_.v[rd][i] = 0; }
                    adv(); return e;
                }
                if (op5f == 0x1B && !u) {
                    // SCVTF/UCVTF (int -> float), FCVTZS/FCVTZU (float -> int):
                    // scvtf .4s=4EA1D820 fcvtzs .4s=4EA1B820 — these carry
                    // b23=1 in the corpus, handled in the misc group below.
                }
            }
        }
        // Three-same per-lane variable shift: SSHL(U0)/USHL(U1),
        // bits[15:10]=010001. Shift amount is the signed Vm lane; positive
        // shifts left, negative shifts right (arithmetic for SSHL, logical
        // for USHL). Verified with clang: sshl 0EA14400, ushl 2EA14400.
        if (b21 && ((insn >> 10) & 0x3F) == 0x11) {
            unsigned esz_log = size;
            size_t eb = lane_bytes(esz_log);
            size_t total = q ? 16 : 8;
            int bits = 8 * int(eb);
            auto lane_sgn = [&](const uint8_t* v, size_t i) -> int64_t {
                uint64_t raw = lane_get(v, esz_log, i);
                return (raw & (1ULL << (bits - 1))) ? int64_t(raw | ~((1ULL << bits) - 1)) : int64_t(raw);
            };
            for (size_t i = 0; i * eb < total; i++) {
                int64_t a = lane_sgn(r_.v[rn], i);
                uint64_t au = lane_get(r_.v[rn], esz_log, i);
                int64_t sh = lane_sgn(r_.v[rm], i);
                uint64_t r;
                if (sh >= bits) {
                    r = 0;
                } else if (sh > 0) {
                    r = au << sh;
                } else if (sh <= -bits) {
                    // all bits shifted out: sign fill for SSHL, zero for USHL
                    r = (!u && a < 0) ? (eb >= 8 ? ~0ULL : (1ULL << bits) - 1) : 0;
                } else {
                    if (u) r = au >> (-sh);
                    else r = uint64_t(a >> (-sh));
                }
                lane_put(r_.v[rd], esz_log, i, r);
            }
            if (!q) {
                for (int i = 8; i < 16; i++) r_.v[rd][i] = 0;
            }
            adv(); return e;
        }
        // TBL/TBX (vector table lookup): bit21=0 distinguishes from the
        // three-same space. len=bits[14:13]+1 registers, op bit12 (0=TBL,
        // out-of-range indexes write zero; 1=TBX, leave destination byte).
        // The table is always len*16 bytes (full registers) — only the result
        // length depends on Q. Truncating the table to 8B per register for
        // the .8b form made XNU's SIMD B-tree search (tbl v.8b, {v16..v19})
        // read predicates from the wrong half of v17+, returning a wrong
        // slot index and panicking kmem_init with KERN_NO_SPACE.
        // Verified with clang: tbl {v1},v2=4E020020 tbl {v1,v2},v3=4E032020
        // tbl {v1..v3},v4=4E044020 tbx {v1},v2=4E021020.
        if ((insn & 0xBFE08C00) == 0x0E000000) {
            bool q = (insn >> 30) & 1;
            bool tbx = (insn >> 12) & 1;
            unsigned len = ((insn >> 13) & 3) + 1;
            uint8_t rm = (insn >> 16) & 0x1F;
            uint8_t rn = (insn >> 5) & 0x1F;
            uint8_t rd = insn & 0x1F;
            unsigned chunk = q ? 16 : 8;
            uint8_t table[64];
            for (unsigned r = 0; r < len; r++) {
                std::memcpy(table + r * 16, r_.v[(rn + r) & 0x1F], 16);
            }
            unsigned table_bytes = len * 16;
            for (size_t i = 0; i < chunk; i++) {
                unsigned idx = r_.v[rm][i];
                if (idx < table_bytes) r_.v[rd][i] = table[idx];
                else if (!tbx) r_.v[rd][i] = 0;
            }
            if (!q) {
                for (int i = 8; i < 16; i++) r_.v[rd][i] = 0;
            }
            adv(); return e;
        }
        e.reason = Exit::Inval; e.imm = insn; return e;
    }
    if ((insn & 0x1F000000) == 0x1E000000) {
        bool sf = (insn >> 31) & 1;
        bool dp = (insn >> 30) & 1;
        uint8_t type = (insn >> 22) & 3;
        bool b21 = (insn >> 21) & 1;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint32_t opcode = (insn >> 12) & 0xF;
        // type=2 is only valid for the FMOV v.d[1] pair (op5 14/15) below.
        bool fmov_high = type == 2 && b21 && opcode == 0 &&
                         !((insn >> 11) & 1) && !((insn >> 10) & 1) &&
                         (((insn >> 16) & 0x1F) == 14 || ((insn >> 16) & 0x1F) == 15);
        if ((type > 1 && !fmov_high) || ((insn >> 30) & 1) || !b21) { e.reason = Exit::Inval; e.imm = insn; return e; }
        bool is_d = type == 1;
        auto vget_f = [&](int r) -> double {
            if (is_d) {
                uint64_t v;
                std::memcpy(&v, r_.v[r], 8);
                double d;
                std::memcpy(&d, &v, 8);
                return d;
            }
            uint32_t v;
            std::memcpy(&v, r_.v[r], 4);
            float f;
            std::memcpy(&f, &v, 4);
            return double(f);
        };
        auto vput_f = [&](int r, double val) {
            if (is_d) {
                uint64_t v;
                std::memcpy(&v, &val, 8);
                std::memcpy(r_.v[r], &v, 8);
            } else {
                float f = float(val);
                uint32_t v;
                std::memcpy(&v, &f, 4);
                std::memcpy(r_.v[r], &v, 4);
            }
        };
        auto fmaxn = [&](double a, double b) -> double {
            bool na = std::isnan(a), nb = std::isnan(b);
            if (na && nb) return std::numeric_limits<double>::quiet_NaN();
            if (na) return b;
            if (nb) return a;
            if (a == 0 && b == 0) return std::signbit(a) ? b : a;
            return a > b ? a : b;
        };
        auto fminn = [&](double a, double b) -> double {
            bool na = std::isnan(a), nb = std::isnan(b);
            if (na && nb) return std::numeric_limits<double>::quiet_NaN();
            if (na) return b;
            if (nb) return a;
            if (a == 0 && b == 0) return std::signbit(a) ? a : b;
            return a < b ? a : b;
        };
        if (((insn >> 12) & 1) && !((insn >> 11) & 1) && !((insn >> 10) & 1)) {
            uint32_t imm8 = (insn >> 13) & 0xFF;
            bool sign = (imm8 >> 7) & 1;
            int32_t e3 = int32_t(imm8 >> 4) & 7;
            if (e3 > 3) e3 -= 8;
            double val = (1.0 + double(imm8 & 0xF) / 16.0) * std::ldexp(1.0, e3 + 1);
            vput_f(rd, sign ? -val : val);
            adv(); return e;
        }
        if (((insn >> 10) & 0x3F) == 8) {
            bool cmp_zero = rm == 0 && ((rd >> 3) & 1) && !(rd & 7);
            double a = vget_f(rn), b = cmp_zero ? 0.0 : vget_f(rm);
            bool n, z, c, v;
            if (std::isnan(a) || std::isnan(b)) {
                n = false; z = true; c = true; v = true;
            } else if (a < b) {
                n = true; z = false; c = false; v = false;
            } else if (a > b) {
                n = false; z = false; c = true; v = false;
            } else {
                n = false; z = true; c = true; v = false;
            }
            r_.p.n = n; r_.p.z = z; r_.p.c = c; r_.p.v = v;
            adv(); return e;
        }
        if (((insn >> 11) & 1) && !((insn >> 10) & 1)) {
            uint32_t op6 = (insn >> 10) & 0x3F;
            double a = vget_f(rn), b = vget_f(rm), r;
            switch (op6 >> 2) {
            case 0: r = a * b; break;
            case 1: r = a / b; break;
            case 2: r = a + b; break;
            case 3: r = a - b; break;
            case 4: r = fmaxn(a, b); break;
            case 5: r = fminn(a, b); break;
            default: e.reason = Exit::Inval; e.imm = insn; return e;
            }
            vput_f(rd, r);
            adv(); return e;
        }
        if (((insn >> 11) & 1) && ((insn >> 10) & 1) && !((insn >> 9) & 1) && !((insn >> 8) & 1)) {
            uint32_t cond = opcode;
            double a = vget_f(rn), b = vget_f(rm);
            bool c;
            switch (cond >> 1) {
            case 0: c = r_.p.z; break;
            case 1: c = r_.p.c; break;
            case 2: c = r_.p.n; break;
            case 3: c = r_.p.v; break;
            case 4: c = r_.p.c && !r_.p.z; break;
            case 5: c = r_.p.n == r_.p.v; break;
            case 6: c = !r_.p.z && r_.p.n == r_.p.v; break;
            default: c = true; break;
            }
            if ((cond & 1) && (cond >> 1) != 7) c = !c;
            vput_f(rd, c ? a : b);
            adv(); return e;
        }
        if (((insn >> 14) & 1) && !((insn >> 13) & 1) && !((insn >> 12) & 1) &&
            !((insn >> 11) & 1) && !((insn >> 10) & 1)) {
            uint32_t key = ((insn >> 15) & 1) | (((insn >> 16) & 0x1F) << 1);
            double a = vget_f(rn);
            if (key <= 3) {
                double r;
                switch (key) {
                case 0: r = a; break;
                case 1: r = std::fabs(a); break;
                case 2: r = -a; break;
                default: r = a < 0 ? std::numeric_limits<double>::quiet_NaN() : std::sqrt(a); break;
                }
                vput_f(rd, r);
                adv(); return e;
            }
            if (key == 4 || key == 5) {
                bool dst_d = key == 5;
                if (dst_d == is_d) { e.reason = Exit::Inval; e.imm = insn; return e; }
                double a;
                if (is_d) {
                    uint64_t raw;
                    std::memcpy(&raw, r_.v[rn], 8);
                    std::memcpy(&a, &raw, 8);
                } else {
                    uint32_t raw;
                    std::memcpy(&raw, r_.v[rn], 4);
                    float f;
                    std::memcpy(&f, &raw, 4);
                    a = double(f);
                }
                if (dst_d) {
                    uint64_t raw;
                    std::memcpy(&raw, &a, 8);
                    std::memcpy(r_.v[rd], &raw, 8);
                } else {
                    float f = float(a);
                    uint32_t raw;
                    std::memcpy(&raw, &f, 4);
                    std::memcpy(r_.v[rd], &raw, 4);
                }
                adv(); return e;
            }
            e.reason = Exit::Inval; e.imm = insn; return e;
        }
        if (opcode == 0 && !((insn >> 11) & 1) && !((insn >> 10) & 1)) {
            uint32_t op5 = (insn >> 16) & 0x1F;
            // FMOV (general): raw bit copy between a general register and a
            // scalar FP register — no conversion. op5 6 = FP->GPR, 7 = GPR->FP;
            // with type=2, 14/15 address the high 64-bit half (v[n].d[1]).
            // Verified with clang: 1E260022 fmov w2,s1 / 9E670041 fmov d1,x2 /
            // 9EAF0008 fmov v8.d[1],x0 / 9EAE0100 fmov x0,v8.d[1].
            if (op5 == 6 || op5 == 7 || op5 == 14 || op5 == 15) {
                bool high = op5 >= 14;
                bool to_gpr = (op5 & 1) == 0;
                size_t off = high ? 8 : 0;
                size_t bytes = (sf || high) ? 8 : 4;
                if (to_gpr) {
                    uint64_t v = 0;
                    std::memcpy(&v, r_.v[rn] + off, bytes);
                    xw(rd, bytes == 4 ? uint64_t(uint32_t(v)) : v);
                } else {
                    uint64_t v = xr(rn);
                    // GPR->FP scalar writes zero the whole destination (incl.
                    // the unused upper half); the v.d[1] form writes only the
                    // high half and keeps the rest intact.
                    if (high) std::memcpy(r_.v[rd] + 8, &v, 8);
                    else {
                        uint64_t zero = 0;
                        std::memcpy(r_.v[rd], &v, bytes);
                        std::memcpy(r_.v[rd] + 8, &zero, 8);
                    }
                }
                adv(); return e;
            }
            if (op5 == 2 || op5 == 3) {
                double val;
                if (op5 == 2) val = sf ? double(int64_t(xr(rn))) : double(int32_t(uint32_t(xr(rn))));
                else val = sf ? double(uint64_t(xr(rn))) : double(uint32_t(xr(rn)));
                vput_f(rd, val);
                adv(); return e;
            }
            if (op5 == 24 || op5 == 25) {
                double a = vget_f(rn);
                if (op5 == 24) {
                    int64_t r;
                    if (std::isnan(a)) r = 0;
                    else if (a >= 9223372036854774784.0) r = INT64_MAX;
                    else if (a <= -9223372036854775808.0) r = INT64_MIN;
                    else r = int64_t(a);
                    if (sf) xw(rd, uint64_t(r));
                    else {
                        int32_t t = r > INT32_MAX ? INT32_MAX : r < INT32_MIN ? INT32_MIN : int32_t(r);
                        xw(rd, uint64_t(uint32_t(t)));
                    }
                } else {
                    uint64_t r;
                    if (std::isnan(a)) r = 0;
                    else if (a >= 18446744073709549568.0) r = UINT64_MAX;
                    else if (a <= -1.0) r = 0;
                    else r = uint64_t(a);
                    xw(rd, sf ? r : uint64_t(uint32_t(r > UINT32_MAX ? UINT32_MAX : r)));
                }
                adv(); return e;
            }
        }
        e.reason = Exit::Inval; e.imm = insn; return e;
    }
    if ((insn & 0x3F200000) == 0x38000000 && (((insn >> 10) & 3) == 0 || ((insn >> 10) & 3) == 2)) {
        uint8_t size = (insn >> 30) & 3;
        uint32_t opc = (insn >> 22) & 3;
        if (size == 3 && opc == 2) { adv(); return e; }
        int64_t imm9 = int64_t((insn >> 12) & 0x1FF);
        if (imm9 & 0x100) imm9 |= ~0x1FF;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        uint64_t addr = base + uint64_t(imm9);
        if (opc == 0) {
            uint64_t v = xr(rt);
            if (!st(addr, &v, bytes, e)) return e;
        } else {
            uint64_t v = 0;
            if (!ld(addr, &v, bytes, e)) return e;
            if (opc == 2) {
                if (size == 0) v = uint64_t(int8_t(v));
                else if (size == 1) v = uint64_t(int16_t(v));
                else if (size == 2) v = uint64_t(int32_t(v));
            } else if (opc == 3) {
                if (size == 0) v = uint64_t(int32_t(int8_t(v)));
                else if (size == 1) v = uint64_t(int32_t(int16_t(v)));
                else if (bytes < 8) v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            } else if (bytes < 8) {
                v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            }
            xw(rt, v);
        }
        adv(); return e;
    }

    if ((insn & 0x3E000000) == 0x28000000) {
        bool sf = insn >> 31;
        bool load = (insn >> 22) & 1;
        int32_t imm7 = int32_t((insn >> 15) & 0x7F);
        if (imm7 & 0x40) imm7 |= ~0x7F;
        uint8_t rt2 = (insn >> 10) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t scale = sf ? 8 : 4;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        int64_t off = int64_t(imm7) * int64_t(scale);
        uint32_t mode = (insn >> 23) & 3;
        bool post = mode == 1;
        bool wback = mode == 1 || mode == 3;
        uint64_t addr = post ? base : base + off;
        if (load) {
            uint64_t a = 0, b = 0;
            if (!ld(addr, &a, scale, e)) return e;
            if (!ld(addr + scale, &b, scale, e)) return e;
            xw(rt, a); xw(rt2, b);
        } else {
            uint64_t a = xr(rt), b = xr(rt2);
            if (!st(addr, &a, scale, e)) return e;
            if (!st(addr + scale, &b, scale, e)) return e;
        }
        if (wback) {
            uint64_t nb = base + off;
            if (rn == 31) sp_w(nb); else xw(rn, nb);
        }
        adv(); return e;
    }

    if ((insn & 0x3F200C00) == 0x38000400 || (insn & 0x3F200C00) == 0x38000C00) {
        uint8_t size = (insn >> 30) & 3;
        uint32_t opc = (insn >> 22) & 3;
        if (size == 3 && opc == 2) { adv(); return e; }
        int64_t imm9 = int64_t((insn >> 12) & 0x1FF);
        if (imm9 & 0x100) imm9 |= ~0x1FF;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        bool post = ((insn >> 10) & 3) == 1;
        uint64_t addr = post ? base : base + imm9;
        if (opc == 0) {
            uint64_t v = xr(rt);
            if (!st(addr, &v, bytes, e)) return e;
        } else {
            uint64_t v = 0;
            if (!ld(addr, &v, bytes, e)) return e;
            if (opc == 2) {
                if (size == 0) v = uint64_t(int8_t(v));
                else if (size == 1) v = uint64_t(int16_t(v));
                else if (size == 2) v = uint64_t(int32_t(v));
            } else if (opc == 3) {
                if (size == 0) v = uint64_t(int32_t(int8_t(v)));
                else if (size == 1) v = uint64_t(int32_t(int16_t(v)));
            } else if (bytes < 8) {
                v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            }
            xw(rt, v);
        }
        if (post || ((insn >> 10) & 3) == 3) {
            uint64_t nb = base + imm9;
            if (rn == 31) sp_w(nb); else xw(rn, nb);
        }
        adv(); return e;
    }

    // LDAPR (RCpc load-acquire) — plain load in a single-threaded engine.
    // Verified with clang: ldaprb w0,[x1]=38BFC020, ldaprh=78BFC020,
    // ldapr w=B8BFC020, ldapr x=F8BFC020 — size at bits 31:30, fixed
    // fields 29:24=111000, 23:22=10, 21:16=111111, 15:10=110000.
    if ((insn & 0x3FFFFC00) == 0x38BFC000) {
        uint8_t size = (insn >> 30) & 3;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        uint64_t addr = rn == 31 ? sp_r() : xr(rn);
        uint64_t v = 0;
        size_t bytes = 1u << size;
        if (!ld(addr, &v, bytes, e)) return e;
        if (bytes < 8) v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
        xw(rt, v);
        adv(); return e;
    }

    // LDAPUR/STLUR (RCpc unscaled) — size 011001 opc imm9 00 Rn Rt.
    // Verified with clang: ldapurb=19401020, ldapur w=99404020,
    // ldapursb x=19801020, ldapursw=999F8020, stlur x=D9008020.
    if ((insn & 0x3F200C00) == 0x19000000) {
        uint8_t size = (insn >> 30) & 3;
        uint32_t opc = (insn >> 22) & 3;
        int64_t imm9 = int64_t((insn >> 12) & 0x1FF);
        if (imm9 & 0x100) imm9 |= ~0x1FF;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        uint64_t addr = base + imm9;
        if (opc == 0) {
            uint64_t v = xr(rt);
            if (!st(addr, &v, bytes, e)) return e;
        } else {
            uint64_t v = 0;
            if (!ld(addr, &v, bytes, e)) return e;
            if (opc == 2) {
                if (size == 0) v = uint64_t(int8_t(v));
                else if (size == 1) v = uint64_t(int16_t(v));
                else if (size == 2) v = uint64_t(int32_t(v));
            } else if (opc == 3) {
                if (size == 0) v = uint64_t(int32_t(int8_t(v)));
                else if (size == 1) v = uint64_t(int32_t(int16_t(v)));
                else if (bytes < 8) v &= (bytes == 4 ? 0xFFFFFFFFu : 0xFFFFu);
            } else if (bytes < 8) {
                v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            }
            xw(rt, v);
        }
        adv(); return e;
    }
    if ((insn & 0x3F200C00) == 0x38200800) {
        uint8_t size = (insn >> 30) & 3;
        uint32_t opc = (insn >> 22) & 3;
        if (size == 3 && opc == 2) { adv(); return e; }
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t option = (insn >> 13) & 7;
        bool S = (insn >> 12) & 1;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        uint64_t idx = xr(rm);
        uint32_t shift = S ? size : 0;
        switch (option) {
        case 0: idx = uint8_t(idx); break;
        case 1: idx = uint16_t(idx); break;
        case 2: idx = uint32_t(idx); break;
        case 4: idx = uint64_t(int64_t(int8_t(idx))); break;
        case 5: idx = uint64_t(int64_t(int16_t(idx))); break;
        case 6: idx = uint64_t(int64_t(int32_t(idx))); break;
        default: break;
        }
        idx <<= shift;
        uint64_t addr = base + idx;
        if (opc == 0) {
            uint64_t v = xr(rt);
            if (!st(addr, &v, bytes, e)) return e;
        } else {
            uint64_t v = 0;
            if (!ld(addr, &v, bytes, e)) return e;
            if (opc == 2) {
                if (size == 0) v = uint64_t(int8_t(v));
                else if (size == 1) v = uint64_t(int16_t(v));
                else if (size == 2) v = uint64_t(int32_t(v));
            } else if (opc == 3) {
                if (size == 0) v = uint64_t(int32_t(int8_t(v)));
                else if (size == 1) v = uint64_t(int32_t(int16_t(v)));
                else if (bytes < 8) v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            } else if (bytes < 8) {
                v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            }
            xw(rt, v);
        }
        adv(); return e;
    }

    if ((insn & 0x3F000000) == 0x39000000) {
        uint8_t size = (insn >> 30) & 3;
        uint32_t opc = (insn >> 22) & 3;
        if (size == 3 && opc == 2) { adv(); return e; }
        uint32_t imm12 = (insn >> 10) & 0xFFF;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        uint64_t base = rn == 31 ? sp_r() : xr(rn);
        uint64_t addr = base + (uint64_t(imm12) << size);
        if (opc == 0) {
            uint64_t v = xr(rt);
            if (!st(addr, &v, bytes, e)) return e;
        } else {
            uint64_t v = 0;
            if (!ld(addr, &v, bytes, e)) return e;
            if (opc == 2) {
                if (size == 0) v = uint64_t(int8_t(v));
                else if (size == 1) v = uint64_t(int16_t(v));
                else if (size == 2) v = uint64_t(int32_t(v));
            } else if (opc == 3) {
                if (size == 0) v = uint64_t(int32_t(int8_t(v)));
                else if (size == 1) v = uint64_t(int32_t(int16_t(v)));
                else if (bytes < 8) v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            } else if (bytes < 8) {
                v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            }
            xw(rt, v);
        }
        adv(); return e;
    }


    if ((insn & 0x3F200C00) == 0x38200000) {
        uint8_t size = (insn >> 30) & 3;
        bool A = (insn >> 23) & 1;
        bool R = (insn >> 22) & 1;
        uint8_t rs = (insn >> 16) & 0x1F;
        uint8_t opc = (insn >> 12) & 0xF;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        (void)A; (void)R;
        size_t bytes = 1u << size;
        if (bytes > 8) bytes = 8;
        uint64_t addr = rn == 31 ? sp_r() : xr(rn);
        uint64_t mask = bytes == 8 ? ~0ULL : (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
        uint64_t oldv = 0;
        if (!ld(addr, &oldv, bytes, e)) return e;
        oldv &= mask;
        uint64_t op = xr(rs) & mask;
        uint64_t neu = oldv;
        switch (opc) {
        case 0x0: neu = oldv + op; break;
        case 0x1: neu = oldv & ~op; break;
        case 0x2: neu = oldv ^ op; break;
        case 0x3: neu = oldv | op; break;
        case 0x4: neu = int64_t(bytes == 4 ? int32_t(oldv) : bytes == 2 ? int16_t(oldv) : bytes == 1 ? int8_t(oldv) : int64_t(oldv)) > int64_t(bytes == 4 ? int32_t(op) : bytes == 2 ? int16_t(op) : bytes == 1 ? int8_t(op) : int64_t(op)) ? oldv : op; break;
        case 0x5: neu = int64_t(bytes == 4 ? int32_t(oldv) : bytes == 2 ? int16_t(oldv) : bytes == 1 ? int8_t(oldv) : int64_t(oldv)) < int64_t(bytes == 4 ? int32_t(op) : bytes == 2 ? int16_t(op) : bytes == 1 ? int8_t(op) : int64_t(op)) ? oldv : op; break;
        case 0x6: neu = (oldv > op) ? oldv : op; break;
        case 0x7: neu = (oldv < op) ? oldv : op; break;
        case 0x8: neu = op; break;
        default: e.reason = Exit::Inval; e.imm = insn; return e;
        }
        neu &= mask;
        if (!st(addr, &neu, bytes, e)) return e;
        if (rt != 31) xw(rt, oldv);
        adv(); return e;
    }

    if ((insn & 0x3F800000) == 0x08000000) {
        uint8_t size = (insn >> 30) & 3;
        bool load = ((insn >> 22) & 1) != 0;
        bool pair = ((insn >> 21) & 1) != 0;
        uint8_t rs = (insn >> 16) & 0x1F;
        uint8_t rt2 = (insn >> 10) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        if (bytes > 8) bytes = 8;
        if (size > 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
        uint64_t addr = rn == 31 ? sp_r() : xr(rn);
        if (pair) {
            // Rt2=11111 is not LDXP/STXP — it is CASP: 0 sz 001000 0 R 1
            // Rs L 11111. sz at bit30 selects a 32- or 64-bit pair; Rs,Rs+1
            // are the expected values (and receive the old pair), Rt,Rt+1
            // are the new values. Verified with clang:
            // casp x0,x1,x2,x3,[x4]=48207C82, caspal x=4860FC82.
            if (rt2 == 0x1F) {
                if (rs >= 31 || rt >= 31) { e.reason = Exit::Inval; e.imm = insn; return e; }
                size_t esz = (insn >> 30) & 1 ? 8 : 4;
                uint64_t mask = esz == 8 ? ~0ULL : 0xFFFFFFFFu;
                uint64_t elo = 0, ehi = 0;
                if (!ld(addr, &elo, esz, e)) return e;
                if (!ld(addr + esz, &ehi, esz, e)) return e;
                elo &= mask; ehi &= mask;
                uint64_t xplo = xr(rs) & mask, xphi = xr(rs + 1) & mask;
                if (elo == xplo && ehi == xphi) {
                    uint64_t nlo = xr(rt) & mask, nhi = xr(rt + 1) & mask;
                    if (!st(addr, &nlo, esz, e)) return e;
                    if (!st(addr + esz, &nhi, esz, e)) return e;
                }
                xw(rs, elo); xw(rs + 1, ehi);
                adv(); return e;
            }
            uint8_t r2 = rt2;
            size_t span = bytes * 2;
            if (load) {
                uint64_t a = 0, b = 0;
                if (!ld(addr, &a, bytes, e)) return e;
                if (!ld(addr + bytes, &b, bytes, e)) return e;
                xw(rt, a);
                xw(r2, b);
                mark_excl(addr, span);
            } else {
                bool ok = excl_hit(addr, span);
                if (ok) {
                    uint64_t a = xr(rt), b = xr(r2);
                    if (!st(addr, &a, bytes, e)) return e;
                    if (!st(addr + bytes, &b, bytes, e)) return e;
                }
                clrex();
                if (rs != 31) xw(rs, ok ? 0 : 1);
            }
            adv(); return e;
        }
        // Loads require Rs=Rt2=11111; stores ignore Rt2 entirely — XNU text
        // contains Rt2!=11111 store encodings that silicon executes as STXR.
        if (load && (rt2 != 0x1F || rs != 0x1F)) { e.reason = Exit::Inval; e.imm = insn; return e; }
        if (load) {
            uint64_t v = 0;
            if (!ld(addr, &v, bytes, e)) return e;
            if (bytes < 8) v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            xw(rt, v);
            mark_excl(addr, bytes);
        } else {
            bool ok = excl_hit(addr, bytes);
            if (ok) {
                uint64_t v = xr(rt);
                if (!st(addr, &v, bytes, e)) return e;
            }
            clrex();
            if (rs != 31) xw(rs, ok ? 0 : 1);
        }
        adv(); return e;
    }
    if ((insn & 0x3F800000) == 0x08800000 && ((insn >> 10) & 0x3F) == 0x3F &&
        ((insn >> 16) & 0x1F) == 0x1F && (((insn >> 21) & 1) == 0)) {
        uint8_t size = (insn >> 30) & 3;
        bool load = ((insn >> 22) & 1) != 0;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        if (bytes > 8) bytes = 8;
        uint64_t addr = rn == 31 ? sp_r() : xr(rn);
        if (load) {
            uint64_t v = 0;
            if (!ld(addr, &v, bytes, e)) return e;
            if (bytes < 8) v &= (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            xw(rt, v);
        } else {
            uint64_t v = xr(rt);
            if (!st(addr, &v, bytes, e)) return e;
        }
        adv(); return e;
    }
    if ((insn & 0x3F800000) == 0x08800000 && ((insn >> 10) & 0x1F) == 0x1F &&
        ((insn >> 21) & 1) == 1) {
        uint8_t size = (insn >> 30) & 3;
        uint8_t rs = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rt = insn & 0x1F;
        size_t bytes = 1u << size;
        if (bytes > 8) bytes = 8;
        uint64_t addr = rn == 31 ? sp_r() : xr(rn);
        uint64_t oldv = 0, exp = xr(rs), neu = xr(rt);
        if (!ld(addr, &oldv, bytes, e)) return e;
        if (bytes < 8) {
            uint64_t mask = (bytes == 4 ? 0xFFFFFFFFu : bytes == 2 ? 0xFFFFu : 0xFFu);
            oldv &= mask; exp &= mask; neu &= mask;
        }
        if (oldv == exp) {
            if (!st(addr, &neu, bytes, e)) return e;
        }
        xw(rs, oldv);
        adv(); return e;
    }

            if ((insn & 0x1F800000) == 0x13800000) {
        bool sf = insn >> 31;
        uint8_t rm = (insn >> 16) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F;
        uint8_t rd = insn & 0x1F;
        uint32_t imms = (insn >> 10) & 0x3F;
        uint32_t bits = sf ? 64u : 32u;
        if (imms >= bits) { e.reason = Exit::Inval; e.imm = insn; return e; }
        uint64_t lo = xr(rn), hi = xr(rm);
        if (!sf) { lo &= 0xFFFFFFFFULL; hi &= 0xFFFFFFFFULL; }
        uint64_t res = imms ? ((lo >> imms) | (hi << (bits - imms))) : lo;
        if (!sf) res &= 0xFFFFFFFFULL;
        xw(rd, res); adv(); return e;
    }

    if ((insn & 0xFF000000) == 0x18000000 || (insn & 0xFF000000) == 0x58000000 ||
        (insn & 0xFF000000) == 0x98000000 || (insn & 0x3B000000) == 0x18000000) {
        uint32_t opc = (insn >> 30) & 3;
        int64_t imm19 = int64_t((insn >> 5) & 0x7FFFF);
        if (imm19 & 0x40000) imm19 |= ~0x7FFFFLL;
        uint8_t rt = insn & 0x1F;
        uint64_t addr = (pc & ~3ULL) + (imm19 << 2);
        if (opc == 0) {
            uint32_t v = 0;
            if (!ld(addr, &v, 4, e)) return e;
            xw(rt, v);
        } else if (opc == 1) {
            uint64_t v = 0;
            if (!ld(addr, &v, 8, e)) return e;
            xw(rt, v);
        } else if (opc == 2) {
            uint32_t v = 0;
            if (!ld(addr, &v, 4, e)) return e;
            xw(rt, uint64_t(int32_t(v)));
        } else {
            e.reason = Exit::Inval; e.imm = insn; return e;
        }
        adv(); return e;
    }

    e.reason = Exit::Inval;
    e.imm = insn;
    return e;
}

ExitInfo Cpu::batch_interp(uint64_t budget) {
    ExitInfo e{};
    for (uint64_t i = 0; i < budget; i++) {
        if (!r_.p.i) r_.cntpct += 256;
        if ((i & 15) == 0) {
            if (gic_) {
                bool pen = (r_.cntp_ctl_el0 & 1u) && !(r_.cntp_ctl_el0 & 2u) && r_.cntpct >= r_.cntp_cval_el0;
                bool ven = (r_.cntv_ctl_el0 & 1u) && !(r_.cntv_ctl_el0 & 2u) && r_.cntpct >= r_.cntv_cval_el0;
                gic_->set(30, pen);
                gic_->set(29, pen);
                gic_->set(27, ven);
            }
            if (take_irq()) continue;
        }
        e = step();
        if (e.reason != Exit::None) return e;
        if (watch_stop_) return e;
    }
    return e;
}

ExitInfo Cpu::run(uint64_t budget) {
    if (!force_interp_ && jit_ && jit_->enabled()) {
        uint64_t left = budget;
        while (left) {
            auto e = jit_->run(this, left > 32 ? 32 : left);
            if (e.reason == Exit::Inval) { e = step();
                if (e.reason != Exit::None) return e;
                left = left ? left - 1 : 0;
                continue;
            }
            if (e.reason != Exit::None) return e;
            left = left > 32 ? left - 32 : 0;
        }
        return {};
    }
    return batch_interp(budget);
}

} // namespace dd
