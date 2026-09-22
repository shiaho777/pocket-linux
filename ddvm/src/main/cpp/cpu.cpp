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

// IEEE-754 half <-> double helpers for FCVTN/FCVTL.
static double f16_to_double(uint16_t h) {
    uint32_t s = (h >> 15) & 1, e = (h >> 10) & 0x1F, m = h & 0x3FF;
    double v;
    if (e == 0) v = std::ldexp(double(m) / 1024.0, -14);
    else if (e == 0x1F) v = m ? std::numeric_limits<double>::quiet_NaN()
                              : std::numeric_limits<double>::infinity();
    else v = std::ldexp(1.0 + double(m) / 1024.0, int(e) - 15);
    return s ? -v : v;
}

static uint16_t double_to_f16(double d) {
    if (std::isnan(d)) return 0x7E00;
    bool s = std::signbit(d);
    double a = std::fabs(d);
    if (a == 0.0) return s ? 0x8000 : 0;
    if (a >= 65520.0) return uint16_t((s << 15) | 0x7C00);   // inf
    int e;
    double m = std::frexp(a, &e);          // a = m * 2^e, m in [0.5,1)
    int e2 = e - 1;                        // unbiased exponent for 1.x form
    if (e2 < -14) {
        // subnormal: v = m2 * 2^-24
        uint32_t m2 = uint32_t(std::lrint(std::ldexp(a, 24)));
        return uint16_t((s << 15) | (m2 > 0x3FF ? 0x3FF : m2));
    }
    if (e2 > 15) return uint16_t((s << 15) | 0x7C00);
    uint32_t m10 = uint32_t(std::lrint((m * 2 - 1) * 1024.0));
    if (m10 == 1024) { m10 = 0; e2++; if (e2 > 15) return uint16_t((s << 15) | 0x7C00); }
    return uint16_t((s << 15) | (uint32_t(e2 + 15) << 10) | m10);
}

// Saturating float->int for the FCVT*S/U vector+scalar ops.
// mode: 0=nearest-even, 1=floor, 2=trunc, 3=ceil, 4=away.
static uint64_t fcvt_sat(double a, int mode, bool uns, int bits) {
    double r;
    switch (mode) {
    case 0: r = std::nearbyint(a); break;
    case 1: r = std::floor(a); break;
    case 3: r = std::ceil(a); break;
    case 4: r = std::round(a); break;
    default: r = std::trunc(a); break;
    }
    if (std::isnan(r)) r = 0;
    if (uns) {
        if (r <= 0) return 0;
        double hi = bits == 64 ? 18446744073709551615.0 : 4294967295.0;
        if (r >= hi) return bits == 64 ? ~0ULL : 0xFFFFFFFFULL;
        return uint64_t(r);
    }
    double lo = bits == 64 ? -9223372036854775808.0 : -2147483648.0;
    double hi = bits == 64 ? 9223372036854775807.0 : 2147483647.0;
    if (r <= lo) return bits == 64 ? uint64_t(INT64_MIN) : uint64_t(uint32_t(INT32_MIN));
    if (r >= hi) return bits == 64 ? uint64_t(INT64_MAX) : uint64_t(uint32_t(INT32_MAX));
    return uint64_t(int64_t(r));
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
    if ((insn & 0xFFE0FC00) == 0x9AC03000) {
        // PACGA Xd, Xn, Xm — with auth=strip the computed PAC is 0, which is
        // what the strip model needs when XNU XORs it into a signed pointer.
        xw(insn & 0x1F, 0);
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

    if ((insn & 0xFF000000) == 0xD8000000) { adv(); return e; }   // PRFM literal — prefetch, no architectural effect
    if ((insn & 0xFFF00000) == 0xD5000000) { adv(); return e; }   // MSR op0=0 space (unallocated sysreg writes)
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
            a = rn == 31 ? sp_r() : xr(rn);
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
        // AND/ORR/EOR (immediate) with Rd=31 write SP, not XZR — only the
        // flag-setting ANDS (TST) discards. XNU realigns SP this way in
        // vm_map_enter's prologue; dropping it left sp short and the frame
        // zero-init clobbered the caller's meta_r, panicking zalloc init.
        if (rd == 31 && opc != 3) sp_w(res); else xw(rd, res);
        adv(); return e;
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
        // ==================== crypto (AES/SHA512/SHA3) ====================
        // Semantics ported from QEMU target/arm/crypto_helper.c.
        // AES two-reg: 4E28xxxx, opc bits16:12 ∈ {4:AESE,5:AESD,6:AESMC,7:AESIMC}.
        if ((insn & 0xFFFF0C00) == 0x4E280800) {
        uint32_t opc = (insn >> 12) & 0x1F;
        uint8_t rd = insn & 0x1F, rn = (insn >> 5) & 0x1F;
        static const uint8_t SBOX[256] = {
            0x63,0x7c,0x77,0x7b,0xf2,0x6b,0x6f,0xc5,0x30,0x01,0x67,0x2b,0xfe,0xd7,0xab,0x76,
            0xca,0x82,0xc9,0x7d,0xfa,0x59,0x47,0xf0,0xad,0xd4,0xa2,0xaf,0x9c,0xa4,0x72,0xc0,
            0xb7,0xfd,0x93,0x26,0x36,0x3f,0xf7,0xcc,0x34,0xa5,0xe5,0xf1,0x71,0xd8,0x31,0x15,
            0x04,0xc7,0x23,0xc3,0x18,0x96,0x05,0x9a,0x07,0x12,0x80,0xe2,0xeb,0x27,0xb2,0x75,
            0x09,0x83,0x2c,0x1a,0x1b,0x6e,0x5a,0xa0,0x52,0x3b,0xd6,0xb3,0x29,0xe3,0x2f,0x84,
            0x53,0xd1,0x00,0xed,0x20,0xfc,0xb1,0x5b,0x6a,0xcb,0xbe,0x39,0x4a,0x4c,0x58,0xcf,
            0xd0,0xef,0xaa,0xfb,0x43,0x4d,0x33,0x85,0x45,0xf9,0x02,0x7f,0x50,0x3c,0x9f,0xa8,
            0x51,0xa3,0x40,0x8f,0x92,0x9d,0x38,0xf5,0xbc,0xb6,0xda,0x21,0x10,0xff,0xf3,0xd2,
            0xcd,0x0c,0x13,0xec,0x5f,0x97,0x44,0x17,0xc4,0xa7,0x7e,0x3d,0x64,0x5d,0x19,0x73,
            0x60,0x81,0x4f,0xdc,0x22,0x2a,0x90,0x88,0x46,0xee,0xb8,0x14,0xde,0x5e,0x0b,0xdb,
            0xe0,0x32,0x3a,0x0a,0x49,0x06,0x24,0x5c,0xc2,0xd3,0xac,0x62,0x91,0x95,0xe4,0x79,
            0xe7,0xc8,0x37,0x6d,0x8d,0xd5,0x4e,0xa9,0x6c,0x56,0xf4,0xea,0x65,0x7a,0xae,0x08,
            0xba,0x78,0x25,0x2e,0x1c,0xa6,0xb4,0xc6,0xe8,0xdd,0x74,0x1f,0x4b,0xbd,0x8b,0x8a,
            0x70,0x3e,0xb5,0x66,0x48,0x03,0xf6,0x0e,0x61,0x35,0x57,0xb9,0x86,0xc1,0x1d,0x9e,
            0xe1,0xf8,0x98,0x11,0x69,0xd9,0x8e,0x94,0x9b,0x1e,0x87,0xe9,0xce,0x55,0x28,0xdf,
            0x8c,0xa1,0x89,0x0d,0xbf,0xe6,0x42,0x68,0x41,0x99,0x2d,0x0f,0xb0,0x54,0xbb,0x16 };
        static const uint8_t ISBOX[256] = {
            0x52,0x09,0x6a,0xd5,0x30,0x36,0xa5,0x38,0xbf,0x40,0xa3,0x9e,0x81,0xf3,0xd7,0xfb,
            0x7c,0xe3,0x39,0x82,0x9b,0x2f,0xff,0x87,0x34,0x8e,0x43,0x44,0xc4,0xde,0xe9,0xcb,
            0x54,0x7b,0x94,0x32,0xa6,0xc2,0x23,0x3d,0xee,0x4c,0x95,0x0b,0x42,0xfa,0xc3,0x4e,
            0x08,0x2e,0xa1,0x66,0x28,0xd9,0x24,0xb2,0x76,0x5b,0xa2,0x49,0x6d,0x8b,0xd1,0x25,
            0x72,0xf8,0xf6,0x64,0x86,0x68,0x98,0x16,0xd4,0xa4,0x5c,0xcc,0x5d,0x65,0xb6,0x92,
            0x6c,0x70,0x48,0x50,0xfd,0xed,0xb9,0xda,0x5e,0x15,0x46,0x57,0xa7,0x8d,0x9d,0x84,
            0x90,0xd8,0xab,0x00,0x8c,0xbc,0xd3,0x0a,0xf7,0xe4,0x58,0x05,0xb8,0xb3,0x45,0x06,
            0xd0,0x2c,0x1e,0x8f,0xca,0x3f,0x0f,0x02,0xc1,0xaf,0xbd,0x03,0x01,0x13,0x8a,0x6b,
            0x3a,0x91,0x11,0x41,0x4f,0x67,0xdc,0xea,0x97,0xf2,0xcf,0xce,0xf0,0xb4,0xe6,0x73,
            0x96,0xac,0x74,0x22,0xe7,0xad,0x35,0x85,0xe2,0xf9,0x37,0xe8,0x1c,0x75,0xdf,0x6e,
            0x47,0xf1,0x1a,0x71,0x1d,0x29,0xc5,0x89,0x6f,0xb7,0x62,0x0e,0xaa,0x18,0xbe,0x1b,
            0xfc,0x56,0x3e,0x4b,0xc6,0xd2,0x79,0x20,0x9a,0xdb,0xc0,0xfe,0x78,0xcd,0x5a,0xf4,
            0x1f,0xdd,0xa8,0x33,0x88,0x07,0xc7,0x31,0xb1,0x12,0x10,0x59,0x27,0x80,0xec,0x5f,
            0x60,0x51,0x7f,0xa9,0x19,0xb5,0x4a,0x0d,0x2d,0xe5,0x7a,0x9f,0x93,0xc9,0x9c,0xef,
            0xa0,0xe0,0x3b,0x4d,0xae,0x2a,0xf5,0xb0,0xc8,0xeb,0xbb,0x3c,0x83,0x53,0x99,0x61,
            0x17,0x2b,0x04,0x7e,0xba,0x77,0xd6,0x26,0xe1,0x69,0x14,0x63,0x55,0x21,0x0c,0x7d };
        auto xtime = [](uint8_t b) { return uint8_t((b << 1) ^ ((b & 0x80) ? 0x1B : 0)); };
        auto gmul = [&](uint8_t a, uint8_t b) {
            uint8_t r = 0;
            while (b) { if (b & 1) r ^= a; a = xtime(a); b >>= 1; }
            return r;
        };
        static const uint8_t FWD_SHIFT[16] = { 0,5,10,15,4,9,14,3,8,13,2,7,12,1,6,11 };
        static const uint8_t INV_SHIFT[16] = { 0,13,10,7,4,1,14,11,8,5,2,15,12,9,6,3 };
        uint8_t st[16], out[16];
        std::memcpy(st, r_.v[rd], 16);              // state/key = Vd ⊕ Vn
        switch (opc) {
        case 4: case 5: { // AESE/AESD: out = ShiftRows(SubBytes(Vd ^ Vn))
            const uint8_t* box = opc == 4 ? SBOX : ISBOX;
            const uint8_t* shf = opc == 4 ? FWD_SHIFT : INV_SHIFT;
            for (int i = 0; i < 16; i++) out[i] = uint8_t(r_.v[rn][i] ^ r_.v[rd][i]);
            for (int i = 0; i < 16; i++) r_.v[rd][i] = box[out[shf[i]]];
            break;
        }
        case 6: // AESMC: MixColumns
            for (int c = 0; c < 4; c++) {
                uint8_t* p = st + c * 4;
                uint8_t a0 = p[0], a1 = p[1], a2 = p[2], a3 = p[3];
                r_.v[rd][c * 4 + 0] = gmul(a0, 2) ^ gmul(a1, 3) ^ a2 ^ a3;
                r_.v[rd][c * 4 + 1] = a0 ^ gmul(a1, 2) ^ gmul(a2, 3) ^ a3;
                r_.v[rd][c * 4 + 2] = a0 ^ a1 ^ gmul(a2, 2) ^ gmul(a3, 3);
                r_.v[rd][c * 4 + 3] = gmul(a0, 3) ^ a1 ^ a2 ^ gmul(a3, 2);
            }
            break;
        case 7: // AESIMC: InvMixColumns
            for (int c = 0; c < 4; c++) {
                uint8_t* p = st + c * 4;
                uint8_t a0 = p[0], a1 = p[1], a2 = p[2], a3 = p[3];
                r_.v[rd][c * 4 + 0] = gmul(a0, 14) ^ gmul(a1, 11) ^ gmul(a2, 13) ^ gmul(a3, 9);
                r_.v[rd][c * 4 + 1] = gmul(a0, 9) ^ gmul(a1, 14) ^ gmul(a2, 11) ^ gmul(a3, 13);
                r_.v[rd][c * 4 + 2] = gmul(a0, 13) ^ gmul(a1, 9) ^ gmul(a2, 14) ^ gmul(a3, 11);
                r_.v[rd][c * 4 + 3] = gmul(a0, 11) ^ gmul(a1, 13) ^ gmul(a2, 9) ^ gmul(a3, 14);
            }
            break;
        default: e.reason = Exit::Inval; e.imm = insn; return e;
        }
        adv(); return e;
        }
    // SHA-512 three-register: CE60xxxx, opc bits11:10 ∈ {0:H,1:H2,2:SU1}.
    if ((insn & 0xFFE0F000) == 0xCE608000) {
        uint32_t opc = (insn >> 10) & 3;
        uint8_t rd = insn & 0x1F, rn = (insn >> 5) & 0x1F, rm = (insn >> 16) & 0x1F;
        auto ror64 = [](uint64_t v, int s) { return (v >> s) | (v << (64 - s)); };
        auto r64 = [&](const uint8_t* v, int i) { uint64_t x; std::memcpy(&x, v + 8 * i, 8); return x; };
        auto w64 = [&](uint8_t* v, int i, uint64_t x) { std::memcpy(v + 8 * i, &x, 8); };
        auto cho = [](uint64_t x, uint64_t y, uint64_t z) { return (x & (y ^ z)) ^ z; };
        auto majf = [](uint64_t x, uint64_t y, uint64_t z) { return (x & y) | ((x | y) & z); };
        auto S0 = [&](uint64_t v) { return ror64(v, 28) ^ ror64(v, 34) ^ ror64(v, 39); };
        auto S1 = [&](uint64_t v) { return ror64(v, 14) ^ ror64(v, 18) ^ ror64(v, 41); };
        auto s1 = [&](uint64_t v) { return ror64(v, 19) ^ ror64(v, 61) ^ (v >> 6); };
        uint64_t d0 = r64(r_.v[rd], 0), d1 = r64(r_.v[rd], 1);
        uint64_t n0 = r64(r_.v[rn], 0), n1 = r64(r_.v[rn], 1);
        uint64_t m0 = r64(r_.v[rm], 0), m1 = r64(r_.v[rm], 1);
        if (opc == 0) {          // SHA512H
            d1 += S1(m1) + cho(m1, n0, n1);
            d0 += S1(d1 + m0) + cho(d1 + m0, m1, n0);
        } else if (opc == 1) {   // SHA512H2
            d1 += S0(m0) + majf(n0, m1, m0);
            d0 += S0(d1) + majf(d1, m0, m1);
        } else if (opc == 2) {   // SHA512SU1
            d0 += s1(n0) + m0;
            d1 += s1(n1) + m1;
        } else {
            // opc==3 in this slot is RAX1 (SHA3): Vd.2d = Vn ^ ROL64(Vm,1).
            if (((insn >> 10) & 0x3F) != 0x23) { e.reason = Exit::Inval; e.imm = insn; return e; }
            w64(r_.v[rd], 0, n0 ^ ((m0 << 1) | (m0 >> 63)));
            w64(r_.v[rd], 1, n1 ^ ((m1 << 1) | (m1 >> 63)));
            adv(); return e;
        }
        w64(r_.v[rd], 0, d0); w64(r_.v[rd], 1, d1);
        adv(); return e;
    }
    // SHA512SU0 two-register: CEC0xxxx.
    if ((insn & 0xFFFFF000) == 0xCEC08000) {
        uint8_t rd = insn & 0x1F, rn = (insn >> 5) & 0x1F;
        auto ror64 = [](uint64_t v, int s) { return (v >> s) | (v << (64 - s)); };
        auto r64 = [&](const uint8_t* v, int i) { uint64_t x; std::memcpy(&x, v + 8 * i, 8); return x; };
        auto w64 = [&](uint8_t* v, int i, uint64_t x) { std::memcpy(v + 8 * i, &x, 8); };
        auto s0 = [&](uint64_t v) { return ror64(v, 1) ^ ror64(v, 8) ^ (v >> 7); };
        uint64_t d0 = r64(r_.v[rd], 0), d1 = r64(r_.v[rd], 1);
        d0 += s0(r64(r_.v[rd], 1));
        d1 += s0(r64(r_.v[rn], 0));
        w64(r_.v[rd], 0, d0); w64(r_.v[rd], 1, d1);
        adv(); return e;
    }
    // SHA3 (remaining 0xCE after the SHA512 gates): opc bits23:21 ∈
    // {0:EOR3,1:BCAX,4:XAR}. EOR3/BCAX are four-input (Ra bits14:10, bit15=0);
    // XAR is three-input with imm6 at bits15:10. RAX1 sits in the SHA512
    // opc==3 slot and is handled there.
    if ((insn & 0xFF000000) == 0xCE000000) {
        uint32_t opc = (insn >> 21) & 7;
        uint8_t rd = insn & 0x1F, rn = (insn >> 5) & 0x1F, rm = (insn >> 16) & 0x1F;
        auto r64 = [&](const uint8_t* v, int i) { uint64_t x; std::memcpy(&x, v + 8 * i, 8); return x; };
        auto w64 = [&](uint8_t* v, int i, uint64_t x) { std::memcpy(v + 8 * i, &x, 8); };
        if (opc == 4) {          // XAR: Vd.2d = ROR64(Vn ^ Vm, imm6)
            int imm6 = (insn >> 10) & 0x3F;
            for (int i = 0; i < 2; i++) {
                uint64_t x = r64(r_.v[rn], i) ^ r64(r_.v[rm], i);
                w64(r_.v[rd], i, imm6 ? (x >> imm6) | (x << (64 - imm6)) : x);
            }
        } else if (opc == 0 || opc == 1) {
            // EOR3: d = n ^ m ^ a;  BCAX: d = n ^ (m & ~a). Ra at bits14:10.
            uint8_t ra = (insn >> 10) & 0x1F;
            for (int i = 0; i < 2; i++) {
                uint64_t x = r64(r_.v[rn], i), y = r64(r_.v[rm], i), z = r64(r_.v[ra], i);
                w64(r_.v[rd], i, opc == 0 ? x ^ y ^ z : x ^ (y & ~z));
            }
        } else { e.reason = Exit::Inval; e.imm = insn; return e; }
        adv(); return e;
    }

        if (!b21 && ((insn >> 19) & 0x1F) == 0 && ((insn >> 11) & 1) == 0 && ((insn >> 10) & 1) == 1) {
            uint32_t cmode = (insn >> 12) & 0xF;
            uint32_t imm8 = (((insn >> 16) & 7) << 5) | ((insn >> 5) & 0x1F);
            // ORR/BIC immediate — odd cmode ≤ 0xB (LSL forms only).
            if ((cmode & 1) && cmode <= 0xB) {
                uint8_t esz_log;
                uint64_t lane;
                if (cmode <= 7) {
                    esz_log = 2;
                    lane = (uint64_t(imm8) << ((cmode >> 1) << 3)) & 0xFFFFFFFFULL;
                } else if (cmode <= 0xB) {
                    esz_log = 1;
                    lane = (uint64_t(imm8) << (((cmode >> 1) & 1) << 3)) & 0xFFFFULL;
                } else { e.reason = Exit::Inval; e.imm = insn; return e; }
                size_t eb = lane_bytes(esz_log), total = q ? 16 : 8;
                for (size_t i = 0; i < total / eb; i++) {
                    uint64_t d = lane_get(r_.v[rd], esz_log, i);
                    lane_put(r_.v[rd], esz_log, i, u ? (d & ~lane) : (d | lane));
                }
                if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                adv(); return e;
            }
            if (cmode == 0xF) {
                // FMOV immediate: imm8 → fp (s=e3 sign-ext; val=(1+m/16)*2^(e3+1)).
                uint32_t i8 = imm8;
                bool sgn = (i8 >> 7) & 1;
                int32_t e3 = int32_t(i8 >> 4) & 7;
                if (e3 > 3) e3 -= 8;
                double val = (1.0 + double(i8 & 0xF) / 16.0) * std::ldexp(1.0, e3 + 1);
                if (sgn) val = -val;
                if (u) {
                    uint64_t r64;
                    std::memcpy(&r64, &val, 8);
                    vec_fill(r_.v[rd], 3, r64);
                } else {
                    float f = float(val);
                    uint32_t r32;
                    std::memcpy(&r32, &f, 4);
                    vec_fill(r_.v[rd], 2, r32);
                }
                if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                adv(); return e;
            }
            uint8_t esz_log;
            uint64_t lane;
            if (cmode <= 6) {
                esz_log = 2;
                lane = (uint64_t(imm8) << ((cmode >> 1) << 3)) & 0xFFFFFFFFULL;
            } else if (cmode == 8 || cmode == 0xA) {
                esz_log = 1;
                lane = (uint64_t(imm8) << (((cmode >> 1) & 1) << 3)) & 0xFFFFULL;
            } else if (cmode == 0xC || cmode == 0xD) {
                // MSL: imm8 << (8|16), low bits set. cmode C=msl8, D=msl16.
                esz_log = 2;
                lane = cmode == 0xC ? (uint64_t(imm8) << 8) | 0xFFULL
                                    : (uint64_t(imm8) << 16) | 0xFFFFULL;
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
        // Vector × indexed element — 0x0F family with bit10=0.
        // index fields: h → H:L:M = bit11:bit21:bit20; s → H:L = bit11:bit21;
        // d → H = bit11. Rm occupies bits19:16. opc4 = bits15:12.
        if ((insn & 0x1F000000) == 0x0F000000 && !(insn & 0x400)) {
            unsigned opc4 = (insn >> 12) & 0xF;
            unsigned esz_log = size;
            size_t idx;
            if (esz_log == 0 || esz_log > 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
            if (esz_log == 1) idx = (((insn >> 11) & 1) << 2) | (((insn >> 21) & 1) << 1) | ((insn >> 20) & 1);
            else if (esz_log == 2) idx = (((insn >> 11) & 1) << 1) | ((insn >> 21) & 1);
            else idx = (insn >> 11) & 1;
            uint64_t ev = lane_get(r_.v[rm], esz_log, idx);
            size_t eb = lane_bytes(esz_log);
            size_t n = (q ? 16 : 8) / eb;
            uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            uint64_t sbit = eb >= 8 ? (1ULL << 63) : (1ULL << (8 * eb - 1));
            auto sgn = [&](uint64_t v) -> int64_t {
                return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
            };
            bool done = true;
            switch (opc4 | (u ? 0x10 : 0)) {
            case 0x10: case 0x14: { // MLA(u1,o0)/MLS(u1,o4): dst ± a*elem
                for (size_t i = 0; i < n; i++) {
                    uint64_t a = lane_get(r_.v[rn], esz_log, i);
                    uint64_t d = lane_get(r_.v[rd], esz_log, i);
                    uint64_t p = (a * ev) & emask;
                    lane_put(r_.v[rd], esz_log, i, opc4 == 0 ? (d + p) & emask : (d - p) & emask);
                }
                break;
            }
            case 0x08: // MUL (u0,o8)
                for (size_t i = 0; i < n; i++)
                    lane_put(r_.v[rd], esz_log, i, (lane_get(r_.v[rn], esz_log, i) * ev) & emask);
                break;
            case 0x0C: case 0x0D: { // SQDMULH(u0,oC)/SQRDMULH(u0,oD): 2*a*e sat/round
                if (esz_log == 0 || esz_log == 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                int sh = 8 * int(eb);
                for (size_t i = 0; i < n; i++) {
                    int64_t a = sgn(lane_get(r_.v[rn], esz_log, i));
                    int64_t e = sgn(ev);
                    __int128 p = (__int128)a * e * 2;
                    if (opc4 == 0x0D) p += (__int128)1 << (sh - 1);
                    p >>= sh;
                    int64_t lo = -int64_t(sbit), hi = int64_t(sbit) - 1;
                    if (p < lo) p = lo; if (p > hi) p = hi;
                    lane_put(r_.v[rd], esz_log, i, uint64_t(p) & emask);
                }
                break;
            }
            case 0x1D: case 0x1F: { // SQRDMLAH(u1,oD)/SQRDMLSH(u1,oF)
                if (esz_log == 0 || esz_log == 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                int sh = 8 * int(eb);
                for (size_t i = 0; i < n; i++) {
                    int64_t a = sgn(lane_get(r_.v[rn], esz_log, i));
                    int64_t e = sgn(ev);
                    __int128 p = ((__int128)a * e * 2 + ((__int128)1 << (sh - 1))) >> sh;
                    __int128 d = sgn(lane_get(r_.v[rd], esz_log, i));
                    __int128 r = opc4 == 0x0D ? d + p : d - p;
                    __int128 lo = -(__int128)sbit, hi = (__int128)sbit - 1;
                    if (r < lo) r = lo; if (r > hi) r = hi;
                    lane_put(r_.v[rd], esz_log, i, uint64_t(r) & emask);
                }
                break;
            }
            case 0x02: case 0x06: case 0x0A:            // SMLAL/SMLSL/SMULL (u0)
            case 0x03: case 0x07: case 0x0B:           // SQDMLAL/SQDMLSL/SQDMULL (u0)
            case 0x12: case 0x16: case 0x1A: {         // UMLAL/UMLSL/UMULL (u1)
                if (esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                unsigned dlog = esz_log + 1;
                size_t db = lane_bytes(dlog);
                size_t nd = 16 / db;
                size_t base = q ? nd : 0;
                uint64_t dmask = db >= 8 ? ~0ULL : (1ULL << (8 * db)) - 1;
                uint64_t dsb = db >= 8 ? (1ULL << 63) : (1ULL << (8 * db - 1));
                bool sqd = opc4 == 3 || opc4 == 7 || opc4 == 0xB;
                bool acc = opc4 == 2 || opc4 == 6 || opc4 == 3 || opc4 == 7;
                bool neg = opc4 == 6 || opc4 == 7;
                for (size_t i = 0; i < nd; i++) {
                    uint64_t raw = lane_get(r_.v[rn], esz_log, base + i);
                    __int128 p;
                    if (u) p = (__int128)(__uint128_t)raw * (__uint128_t)ev;
                    else p = (__int128)sgn(raw) * sgn(ev);
                    if (sqd) p *= 2;
                    __int128 r = p;
                    if (acc) {
                        uint64_t dv = lane_get(r_.v[rd], dlog, i);
                        __int128 d = u ? (__int128)(__uint128_t)dv
                                       : (__int128)((dv & dsb) ? int64_t(dv | ~dmask) : int64_t(dv));
                        r = neg ? d - p : d + p;
                    }
                    if (sqd) {
                        __int128 lo = -(__int128)dsb, hi = (__int128)dsb - 1;
                        if (r < lo) r = lo; if (r > hi) r = hi;
                    }
                    lane_put(r_.v[rd], dlog, i, uint64_t(r) & dmask);
                }
                break;
            }
            case 0x01: case 0x05: case 0x09: case 0x19: { // FMLA(u0,o1)/FMLS(u0,o5)/FMUL(u0,o9)/FMULX(u1,o9)
                if (esz_log != 2 && esz_log != 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                bool is64 = esz_log == 3;
                double fev;
                if (is64) { uint64_t t = lane_get(r_.v[rm], 3, idx); std::memcpy(&fev, &t, 8); }
                else { uint32_t t = uint32_t(lane_get(r_.v[rm], 2, idx)); float f; std::memcpy(&f, &t, 4); fev = f; }
                for (size_t i = 0; i < n; i++) {
                    uint64_t raw = lane_get(r_.v[rn], esz_log, i);
                    double a;
                    if (is64) { std::memcpy(&a, &raw, 8); }
                    else { uint32_t r32 = uint32_t(raw); float f; std::memcpy(&f, &r32, 4); a = f; }
                    double r;
                    if (opc4 == 9) {
                        r = a * fev;
                        if (u) { // FMULX: 0*inf → ±2 (not NaN)
                            if (a == 0.0 || fev == 0.0) {
                                if (std::isinf(a) || std::isinf(fev))
                                    r = (std::signbit(a) == std::signbit(fev)) ? 2.0 : -2.0;
                            }
                        }
                    } else {
                        uint64_t draw = lane_get(r_.v[rd], esz_log, i);
                        double d;
                        if (is64) std::memcpy(&d, &draw, 8);
                        else { uint32_t r32 = uint32_t(draw); float f; std::memcpy(&f, &r32, 4); d = f; }
                        r = opc4 == 1 ? d + a * fev : d - a * fev;
                    }
                    if (is64) { uint64_t t; std::memcpy(&t, &r, 8); lane_put(r_.v[rd], 3, i, t); }
                    else { float f = float(r); uint32_t t; std::memcpy(&t, &f, 4); lane_put(r_.v[rd], 2, i, t); }
                }
                break;
            }
            default: done = false; break;
            }
            if (!done) { e.reason = Exit::Inval; e.imm = insn; return e; }
            if (!q) std::memset(r_.v[rd] + 8, 0, 8);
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
                    if (u) {
                        // SLI: shift left and insert — keep low `shift` dst bits.
                        uint64_t keep = lane_get(r_.v[rd], esz_log, i) & ((1ULL << shift) - 1);
                        r = ((a << shift) | keep) & mask;
                    } else {
                        r = (a << shift) & mask;
                    }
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
        // Remaining shift-by-immediate ops (encodings verified with clang):
        //   op6 0x05 SSRA/USRA, 0x09 SRSHR/URSHR, 0x0D SRSRA/URSRA,
        //   0x11 SRI(u=1), 0x15 SHL/SLI (SHL handled above), 0x19 SQSHLU(u=1),
        //   0x1D SQSHL/UQSHL, 0x21 SHRN/SQSHRUN, 0x23 RSHRN/SQRSHRUN,
        //   0x25 SQSHRN/UQSHRN, 0x27 SQRSHRN/UQRSHRN.
        // Right shifts use shift = 2*esize - imm; left shifts shift = imm - esize.
        if ((insn & 0x1F000000) == 0x0F000000 &&
            (op == 0x05 || op == 0x09 || op == 0x0D || op == 0x11 ||
             op == 0x19 || op == 0x1D || op == 0x21 || op == 0x23 ||
             op == 0x25 || op == 0x27)) {
            uint32_t immh = immh_immb >> 3;
            if (!immh) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(31 - __builtin_clz(immh));
            uint32_t esize = 8u << esz_log;
            bool right = op == 0x05 || op == 0x09 || op == 0x0D || op == 0x11 ||
                         op >= 0x21;
            if (immh_immb < esize || immh_immb >= 2 * esize) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint32_t shift = right ? 2 * esize - immh_immb : immh_immb - esize;
            size_t eb = lane_bytes(esz_log);
            size_t total = q ? 16 : 8;
            size_t n = total / eb;
            uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            uint64_t sbit = eb >= 8 ? (1ULL << 63) : (1ULL << (8 * eb - 1));
            auto sgn = [&](uint64_t v) -> int64_t {
                return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
            };
            bool narrow = op >= 0x21;
            if (narrow) {
                // Narrow ops: immh encodes the DEST (narrow) element size;
                // the source lanes are 2x wider and always fill 128 bits.
                unsigned nlog = esz_log;         // dest element log
                unsigned slog = esz_log + 1;     // src element log
                if (slog > 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                size_t ndb = lane_bytes(nlog);
                size_t sb = lane_bytes(slog);
                size_t nd = 8 / ndb;             // dest lanes written per half
                size_t ns = 16 / sb;             // src lanes (always 128b)
                uint64_t nmask = (1ULL << (8 * ndb)) - 1;
                uint64_t nsbit = 1ULL << (8 * ndb - 1);
                uint64_t ssbit = 1ULL << (8 * sb - 1);
                uint64_t semask = sb >= 8 ? ~0ULL : (1ULL << (8 * sb)) - 1;
                auto ssgn = [&](uint64_t v) -> int64_t {
                    return (v & ssbit) ? int64_t(v | ~semask) : int64_t(v);
                };
                for (size_t i = 0; i < ns; i++) {
                    uint64_t a = lane_get(r_.v[rn], slog, i);
                    uint64_t v;
                    switch (op) {
                    case 0x21: // SHRN(u=0)/SQSHRUN(u=1)
                        if (!u) v = (a >> shift) & nmask;
                        else { // SQSHRUN: signed src → unsigned dst sat
                            int64_t s = ssgn(a);
                            __int128 r = s >> shift;
                            v = r < 0 ? 0 : r > (__int128)nmask ? nmask : uint64_t(r);
                        }
                        break;
                    case 0x23: // RSHRN(u=0)/SQRSHRUN(u=1)
                        if (!u) v = ((a + (1ULL << (shift - 1))) >> shift) & nmask;
                        else {
                            int64_t s = ssgn(a);
                            __int128 r = ((__int128)s + ((__int128)1 << (shift - 1))) >> shift;
                            v = r < 0 ? 0 : r > (__int128)nmask ? nmask : uint64_t(r);
                        }
                        break;
                    default: { // 0x25 SQSHRN/UQSHRN, 0x27 SQRSHRN/UQRSHRN
                        bool sat_s = !u;             // signed→signed vs unsigned→unsigned
                        bool round = op == 0x27;
                        int64_t lim_lo, lim_hi;
                        if (sat_s) { lim_lo = -int64_t(nsbit); lim_hi = int64_t(nsbit) - 1; }
                        else { lim_lo = 0; lim_hi = int64_t(nmask); }
                        __int128 src = sat_s ? (__int128)ssgn(a) : (__int128)a;
                        if (round) src += (__int128)1 << (shift - 1);
                        __int128 r = src >> shift;
                        if (r < lim_lo) r = lim_lo;
                        if (r > lim_hi) r = lim_hi;
                        v = uint64_t(r) & nmask;
                        break;
                    }
                    }
                    lane_put(r_.v[rd], nlog, (q ? nd : 0) + i, v);
                }
                if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                adv(); return e;
            }
            for (size_t i = 0; i < n; i++) {
                uint64_t a = lane_get(r_.v[rn], esz_log, i);
                uint64_t r;
                switch (op) {
                case 0x05: { // SSRA/USRA: dst += a>>shift
                    uint64_t d = lane_get(r_.v[rd], esz_log, i);
                    uint64_t s = u ? (a >> shift) : uint64_t(sgn(a) >> shift);
                    r = (d + s) & emask;
                    break;
                }
                case 0x09: // SRSHR/URSHR: dst = (a + 1<<(sh-1)) >> sh
                    r = u ? ((a + (1ULL << (shift - 1))) >> shift)
                          : uint64_t((sgn(a) + (int64_t(1) << (shift - 1))) >> shift) & emask;
                    break;
                case 0x0D: { // SRSRA/URSRA: dst += rounded shift
                    uint64_t d = lane_get(r_.v[rd], esz_log, i);
                    uint64_t s = u ? ((a + (1ULL << (shift - 1))) >> shift)
                                   : uint64_t((sgn(a) + (int64_t(1) << (shift - 1))) >> shift) & emask;
                    r = (d + s) & emask;
                    break;
                }
                case 0x11: // SRI: shift right, keep top `shift` bits of dst
                    if (!u) { e.reason = Exit::Inval; e.imm = insn; return e; }
                    r = (a >> shift) | (lane_get(r_.v[rd], esz_log, i) & (emask & ~(emask >> shift)));
                    break;
                case 0x19: // SQSHLU (u=1): signed→unsigned saturating shl
                    if (!u) { e.reason = Exit::Inval; e.imm = insn; return e; }
                    {
                        __int128 v = (__int128)sgn(a) << shift;
                        __int128 hi = (__int128)emask;
                        r = v < 0 ? 0 : v > hi ? emask : uint64_t(v);
                    }
                    break;
                case 0x1D: { // SQSHL(u=0)/UQSHL(u=1): saturating shl
                    __int128 v = u ? (__int128)(__uint128_t)a << shift
                                   : (__int128)sgn(a) << shift;
                    __int128 lo = u ? 0 : -(__int128)sbit;
                    __int128 hi = u ? (__int128)emask : (__int128)sbit - 1;
                    if (v < lo) v = lo; if (v > hi) v = hi;
                    r = uint64_t(v) & emask;
                    break;
                }
                default: e.reason = Exit::Inval; e.imm = insn; return e;
                }
                lane_put(r_.v[rd], esz_log, i, r);
            }
            if (!q) std::memset(r_.v[rd] + 8, 0, 8);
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
        // Across-lane reduce: bit20=1 selects the across-lane class from the
        // 2-reg-misc space sharing op6 (ABS f5=0x0B and CMLT0 f5=0x0A also map
        // to op6 0x2E/0x2A — without the bit20 check they mis-executed as
        // ADDV/SMAXV).
        if (b21 && (insn & 0x100000) && (op == 0x2A || op == 0x0E || (op == 0x2E && (insn & 0x8000) && !u))) {
            unsigned esz_log = size;
            size_t lanes = q ? 16 : 8;
            size_t eb = lane_bytes(esz_log);
            if (eb == 0 || eb > lanes) { e.reason = Exit::Inval; e.imm = insn; return e; }
            size_t n = lanes / eb;
            // SADDLV/UADDLV (f5=0x03): sum lanes into a double-width scalar.
            if (op == 0x0E) {
                // SADDLV/UADDLV — sum all lanes into one double-width lane
                // (b→h, h→s, s→d). Sum of 16 lanes never exceeds 2x width.
                if (esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                uint64_t sbit = 1ULL << (8 * eb - 1);
                uint64_t sm = (1ULL << (8 * eb)) - 1;
                int64_t sum = 0;
                for (size_t i = 0; i < n; i++) {
                    uint64_t v = lane_get(r_.v[rn], esz_log, i);
                    if (!u && (v & sbit)) v |= ~sm;
                    sum += int64_t(v);
                }
                std::memset(r_.v[rd], 0, 16);
                lane_put(r_.v[rd], uint8_t(esz_log + 1), 0, uint64_t(sum));
                adv(); return e;
            }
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
            if (b21 && !(insn & 0x400)) {
                // FP unary/misc + across-lane: op6f = bits[15:10].
                uint32_t op6f = (insn >> 10) & 0x3F;
                if ((op6f == 0x3E || op6f == 0x32) && rm8 == 0x10) {
                    // Across-lane / pairwise FP: bit28 0=reduce-all(V) 1=pair(P).
                    // op6f 0x32 = MAXNM/MINNM, 0x3E = MAX/MIN; b23 picks MIN.
                    bool pair = (insn >> 28) & 1;
                    double best = lane_f(rn, 0);
                    double alt = lane_f(rn, 1);
                    if (pair) {
                        best = op6f == 0x32
                            ? (b23 ? fminn(best, alt) : fmaxn(best, alt))
                            : (b23 ? std::min(best, alt) : std::max(best, alt));
                    } else {
                        for (size_t i = 1; i < flanes; i++) {
                            double a = lane_f(rn, i);
                            best = op6f == 0x32
                                ? (b23 ? fminn(best, a) : fmaxn(best, a))
                                : (b23 ? std::min(a, best) : std::max(a, best));
                        }
                    }
                    std::memset(r_.v[rd], 0, 16);
                    put_f(rd, 0, best);
                    adv(); return e;
                }
                if (op6f == 0x36 && rm8 == 0x10) {
                    // FADDP: pairwise add → scalar lane 0.
                    double r = lane_f(rn, 0) + lane_f(rn, 1);
                    std::memset(r_.v[rd], 0, 16);
                    put_f(rd, 0, r);
                    adv(); return e;
                }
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
            }
            if (b21 && (insn & 0x400) && ((insn >> 10) & 0x30) == 0x30) {
                // FP three-same binary: op6f = bits[15:10] ≥ 0x30 (lower op6f
                // values are the integer three-same space — fall through).
                // (u, b23) sub-select.
                // Verified: fmla 4E22CC20 fmls 4EA2CC20 fadd 4E22D420
                // fsub 4EA2D420 fmul 6E22DC20 fmulx 4E22DC20 fdiv 6E22FC20
                // frecps 4E22FC20 frsqrts 4EA2FC20 fmax 4E22F420 fmin 4EA2F420
                // fmaxnm 4E22C420 fminnm 4EA2C420 fcmeq 4E22E420
                // fcmge 6E22E420 fcmgt 6EA2E420 fabd 6EA2D420.
                uint32_t op6f = (insn >> 10) & 0x3F;
                bool neg = u, sub = b23;
                for (size_t i = 0; i < flanes; i++) {
                    double a = lane_f(rn, i), b = lane_f(rm, i), r = 0;
                    bool is_cmp = true;
                    switch (op6f) {
                    case 0x31: is_cmp = false; r = sub ? fminn(a, b) : fmaxn(a, b); break; // FMINNM/FMAXNM
                    case 0x33: {   // FMLA/FMLS: dst += a*b / dst -= a*b
                        is_cmp = false;
                        double d = lane_f(rd, i);
                        r = d + std::fma(a, b, 0.0) * (sub ? -1.0 : 1.0);
                        break;
                    }
                    case 0x35: is_cmp = false; r = neg ? std::fabs(a - b) : (sub ? a - b : a + b); break; // FABD/FSUB/FADD
                    case 0x37: is_cmp = false; r = a * b; break;   // FMULX(u0)/FMUL(u1)
                    case 0x39: r = neg ? (sub ? a > b : a >= b) : (a == b); break;  // FCMGT/FCMGE/FCMEQ
                    case 0x3D: is_cmp = false; r = sub ? std::min(a, b) : std::max(a, b); break; // FMIN/FMAX
                    case 0x3F: {
                        if (neg) { is_cmp = false; r = a / b; break; }   // FDIV
                        // FRECPS/FRSQRTS Newton step helpers:
                        // recps = 2 - a*b, rsqrts = (3 - a*b)/2.
                        is_cmp = false;
                        r = sub ? (3.0 - a * b) / 2.0 : 2.0 - a * b;
                        break;
                    }
                    default: e.reason = Exit::Inval; e.imm = insn; return e;
                    }
                    if (is_cmp) std::memset(r_.v[rd] + i * fbytes, r != 0 ? 0xFF : 0, fbytes);
                    else put_f(rd, i, r);
                }
                if (!q) { for (int i = 8; i < 16; i++) r_.v[rd][i] = 0; }
                adv(); return e;
            }
        }
        // SDOT/UDOT (vector): b21=0, bits15:10=100101, size=2 — each 32-bit
        // lane accumulates 4 signed/unsigned 8-bit products. Verified with
        // clang: sdot.4s 4E8294E1, udot.4s 6E8294E1.
        if (!b21 && ((insn >> 10) & 0x3F) == 0x25 && size == 2) {
            size_t n = q ? 4 : 2;
            for (size_t i = 0; i < n; i++) {
                uint32_t acc = uint32_t(lane_get(r_.v[rd], 2, i));
                for (int k = 0; k < 4; k++) {
                    uint64_t a8 = lane_get(r_.v[rn], 0, 4 * i + k);
                    uint64_t b8 = lane_get(r_.v[rm], 0, 4 * i + k);
                    int32_t p = u ? int32_t(uint32_t(a8) * uint32_t(b8))
                                  : int32_t(int8_t(a8)) * int32_t(int8_t(b8));
                    acc += uint32_t(p);
                }
                lane_put(r_.v[rd], 2, i, acc);
            }
            if (!q) std::memset(r_.v[rd] + 8, 0, 8);
            adv(); return e;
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
        // ==== M13 coverage blocks (all encodings verified with clang) ====
        // EXT (0x0E family, u=1,b21=0,size=0,op6 bit15|bit10=0):
        // byte extract Vn:Vm at imm4. The 0x0E family check keeps indexed
        // element ops (0x0F) with u=1,size=0 from misdecoding as EXT.
        if ((insn & 0x1F000000) == 0x0E000000 && !b21 && u && size == 0 &&
            !(insn & 0x01000000) && !(op & 0x21)) {
            unsigned imm4 = (insn >> 11) & 0xF;
            size_t nb = q ? 16 : 8;
            if (imm4 >= nb) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t tmp[16];
            for (size_t i = 0; i < nb; i++)
                tmp[i] = i + imm4 < nb ? r_.v[rn][i + imm4]
                                       : r_.v[rm][i + imm4 - nb];
            std::memcpy(r_.v[rd], tmp, nb);
            if (!q) std::memset(r_.v[rd] + 8, 0, 8);
            adv(); return e;
        }
        // UZP1/UZP2/TRN1/TRN2/ZIP1/ZIP2: u=0,b21=0,bit15=0,bits11:10=10,
        // opc=bits14:12 in {1:UZP1,2:TRN1,3:ZIP1,5:UZP2,6:TRN2,7:ZIP2}.
        if (!b21 && !u && !(insn & 0x01000000) && !(insn & 0x8000) &&
            ((insn >> 10) & 3) == 2) {
            unsigned opc = (insn >> 12) & 7;
            if (opc == 0 || opc == 4) { e.reason = Exit::Inval; e.imm = insn; return e; }
            unsigned esz_log = size;
            if (esz_log == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
            size_t eb = lane_bytes(esz_log);
            size_t n = (q ? 16 : 8) / eb;
            uint8_t tmp[16];
            for (size_t i = 0; i < n; i++) {
                uint64_t v = 0;
                switch (opc) {
                case 1: v = lane_get(i < n/2 ? r_.v[rn] : r_.v[rm], esz_log, 2*(i%(n/2))); break;   // UZP1: even
                case 5: v = lane_get(i < n/2 ? r_.v[rn] : r_.v[rm], esz_log, 2*(i%(n/2))+1); break; // UZP2: odd
                case 2: v = lane_get(i & 1 ? r_.v[rm] : r_.v[rn], esz_log, i & ~size_t(1)); break;   // TRN1: vn[i&~1]/vm[i&~1]
                case 6: v = lane_get(i & 1 ? r_.v[rm] : r_.v[rn], esz_log, (i & ~size_t(1))+1); break; // TRN2
                case 3: v = lane_get(i & 1 ? r_.v[rm] : r_.v[rn], esz_log, i >> 1); break;           // ZIP1
                case 7: v = lane_get(i & 1 ? r_.v[rm] : r_.v[rn], esz_log, (i >> 1) + n/2); break;   // ZIP2
                }
                lane_put(tmp, esz_log, i, v);
            }
            std::memcpy(r_.v[rd], tmp, n * eb);
            if (!q) std::memset(r_.v[rd] + 8, 0, 8);
            adv(); return e;
        }
        // Two-register misc (b21=1, bits20:17=0, bits11:10=10): f5=bits16:12.
        if (b21 && !(insn & 0x01000000) && ((insn >> 17) & 0xF) == 0 &&
            (insn & 0x800) && !(insn & 0x400)) {
            uint32_t f5 = (insn >> 12) & 0x1F;
            unsigned esz_log = size;
            size_t eb = lane_bytes(esz_log);
            size_t total = q ? 16 : 8;
            size_t n = total / eb;
            uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            uint64_t sbit = eb >= 8 ? (1ULL << 63) : (1ULL << (8 * eb - 1));
            auto sgn = [&](uint64_t v) -> int64_t {
                return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
            };
            auto satq = [&](int64_t v, bool to_uns) -> uint64_t {
                int64_t lo = to_uns ? 0 : -int64_t(sbit);
                int64_t hi = to_uns ? int64_t(emask) : int64_t(sbit) - 1;
                if (v < lo) v = lo; if (v > hi) v = hi;
                return uint64_t(v) & emask;
            };
            switch (f5) {
            case 0x00: { // REV64(u=0)/REV32(u=1): reverse elems within 8B/4B groups
                if ((!u && esz_log >= 3) || (u && esz_log >= 2)) { e.reason = Exit::Inval; e.imm = insn; return e; }
                size_t gs = (u ? 4 : 8) / eb;   // elems per group
                for (size_t g = 0; g < n; g += gs)
                    for (size_t k = 0; k < gs; k++)
                        lane_put(r_.v[rd], esz_log, g + k, lane_get(r_.v[rn], esz_log, g + gs - 1 - k));
                break;
            }
            case 0x01: // REV16: swap bytes within h lanes
                if (u || esz_log != 0) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < n; i += 2)
                    for (size_t k = 0; k < 2; k++)
                        lane_put(r_.v[rd], 0, i + k, lane_get(r_.v[rn], 0, i + 1 - k));
                break;
            case 0x02: case 0x06: { // SADDLP/UADDLP (0x02), SADALP/UADALP (0x06)
                if (esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                unsigned dlog = esz_log + 1;
                for (size_t i = 0; i < n / 2; i++) {
                    uint64_t a = lane_get(r_.v[rn], esz_log, 2*i), b = lane_get(r_.v[rn], esz_log, 2*i+1);
                    if (!u) { a = uint64_t(sgn(a)); b = uint64_t(sgn(b)); }
                    uint64_t acc = f5 == 0x06 ? lane_get(r_.v[rd], dlog, i) : 0;
                    lane_put(r_.v[rd], dlog, i, acc + a + b);
                }
                break;
            }
            case 0x03: // SUQADD(u=0)/USQADD(u=1): dst = sat(dst ± src)
                if (esz_log == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < n; i++) {
                    uint64_t a = lane_get(r_.v[rn], esz_log, i);
                    uint64_t d = lane_get(r_.v[rd], esz_log, i);
                    // SUQADD: Vd is signed acc, Vn unsigned; USQADD: Vd unsigned acc, Vn signed
                    int64_t r = u ? int64_t(d) + sgn(a) : sgn(d) + int64_t(a & emask);
                    lane_put(r_.v[rd], esz_log, i, satq(r, u));
                }
                break;
            case 0x04: // CLS(u=0)/CLZ(u=1)
                if (esz_log == 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < n; i++) {
                    uint64_t a = lane_get(r_.v[rn], esz_log, i);
                    int bits = 8 * int(eb), cnt = 0;
                    if (u) {
                        while (cnt < bits && !(a & (1ULL << (bits - 1 - cnt)))) cnt++;
                    } else {
                        int64_t s = sgn(a);
                        bool neg = s < 0;
                        while (cnt < bits - 1) {
                            bool bit = (a >> (bits - 2 - cnt)) & 1;
                            if (bit == neg) break;
                            cnt++;
                        }
                        // CLS = number of leading bits matching the sign bit minus 1
                        int lead = 0;
                        while (lead < bits && (bool((a >> (bits - 1 - lead)) & 1) == neg)) lead++;
                        cnt = lead - 1;
                    }
                    lane_put(r_.v[rd], esz_log, i, uint64_t(cnt));
                }
                break;
            case 0x05:
                if (u) {
                    if (esz_log == 0) { // MVN/NOT
                        for (size_t i = 0; i < n; i++)
                            lane_put(r_.v[rd], 0, i, ~lane_get(r_.v[rn], 0, i) & 0xFF);
                    } else if (esz_log == 1) { // RBIT: reverse bits in each byte
                        for (size_t i = 0; i < total; i++) {
                            uint8_t b = r_.v[rn][i], r = 0;
                            for (int k = 0; k < 8; k++) r = uint8_t((r << 1) | ((b >> k) & 1));
                            r_.v[rd][i] = r;
                        }
                    } else { e.reason = Exit::Inval; e.imm = insn; return e; }
                } else {
                    if (esz_log != 0) { e.reason = Exit::Inval; e.imm = insn; return e; }
                    for (size_t i = 0; i < n; i++) { // CNT: popcount per byte
                        uint8_t b = uint8_t(lane_get(r_.v[rn], 0, i));
                        lane_put(r_.v[rd], 0, i, uint64_t(__builtin_popcount(b)));
                    }
                }
                break;
            case 0x07: // SQABS(u=0)/SQNEG(u=1): saturating abs / negate
                if (esz_log == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < n; i++) {
                    int64_t a = sgn(lane_get(r_.v[rn], esz_log, i));
                    lane_put(r_.v[rd], esz_log, i, satq(u ? -a : (a < 0 ? -a : a), false));
                }
                break;
            case 0x08: // CMGT0(u=0)/CMGE0(u=1)
                if (esz_log == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < n; i++) {
                    int64_t a = sgn(lane_get(r_.v[rn], esz_log, i));
                    lane_put(r_.v[rd], esz_log, i, (u ? a >= 0 : a > 0) ? emask : 0);
                }
                break;
            case 0x0A: // CMLT0
                if (u) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < n; i++)
                    lane_put(r_.v[rd], esz_log, i, sgn(lane_get(r_.v[rn], esz_log, i)) < 0 ? emask : 0);
                break;
            case 0x0B: // ABS(u=0)/NEG(u=1)
                if (esz_log == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < n; i++) {
                    int64_t a = sgn(lane_get(r_.v[rn], esz_log, i));
                    int64_t r = u ? -a : (a < 0 ? -a : a);
                    lane_put(r_.v[rd], esz_log, i, uint64_t(r) & emask);
                }
                break;
            case 0x12: case 0x14: { // XTN/XTN2 (0x12), SQXTN/UQXTN (0x14)
                if (esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                unsigned slog = esz_log + 1;
                size_t nsrc = 16 >> slog;   // src is always the full 128b reg
                for (size_t i = 0; i < nsrc; i++) {
                    uint64_t a = lane_get(r_.v[rn], slog, i);
                    uint64_t v;
                    if (f5 == 0x12) v = a & emask;
                    else if (u) { // UQXTN: unsigned→unsigned sat
                        int64_t hi = int64_t(emask);
                        v = a > uint64_t(hi) ? emask : a;
                    } else { // SQXTN: signed→signed sat
                        uint64_t sbit2 = slog == 3 ? (1ULL << 63) : (1ULL << (8 * (2 * eb) - 1));
                        uint64_t sm2 = (2 * eb) >= 8 ? ~0ULL : ((1ULL << (16 * eb)) - 1);
                        int64_t sv = (a & sbit2) ? int64_t(a | ~sm2) : int64_t(a);
                        v = satq(sv, false);
                    }
                    lane_put(r_.v[rd], esz_log, (q ? nsrc : 0) + i, v);
                }
                if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                break;
            }
            case 0x13: // SHLL/SHLL2 (u=1): zero-extend + left shift by src width
                if (!u || esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < (size_t)(16 >> (esz_log + 1)); i++)
                    lane_put(r_.v[rd], esz_log + 1, i,
                             lane_get(r_.v[rn], esz_log, (q ? (16 >> (esz_log + 1)) : 0) + i) << (8 * eb));
                break;
            // ---- FP misc: f5 0x16/0x17 narrow/long cvt; 0x1A-0x1D cvt/est ----
            case 0x16: case 0x17: {
                // FCVTN/FCVTN2 (0x16,u=0), FCVTXN/FCVTXN2 (0x16,u=1):
                //   size=0 → f32→f16, size=1 → f64→f32 (narrow into half).
                // FCVTL/FCVTL2 (0x17,u=0): size=0 → f16→f32, size=1 → f32→f64;
                //   Q picks the source half, dest is always 128-bit.
                if (size >= 2 || (f5 == 0x17 && u)) { e.reason = Exit::Inval; e.imm = insn; return e; }
                if (f5 == 0x16) {
                    unsigned slog = size + 2;                 // src: f32(2)/f64(3)
                    unsigned dlog = size + 1;                 // dst: f16(1)/f32(2)
                    size_t nsrc = 16 / lane_bytes(slog);      // narrow reads full 128b src
                    for (size_t i = 0; i < nsrc; i++) {
                        uint64_t raw = lane_get(r_.v[rn], slog, i);
                        double a;
                        if (slog == 2) { uint32_t r32 = uint32_t(raw); float f; std::memcpy(&f, &r32, 4); a = f; }
                        else { double d; std::memcpy(&d, &raw, 8); a = d; }
                        uint64_t v;
                        if (size == 0) v = double_to_f16(a);          // →h
                        else { float f = float(a); uint32_t r32; std::memcpy(&r32, &f, 4); v = r32; }
                        lane_put(r_.v[rd], dlog, (q ? nsrc : 0) + i, v);
                    }
                    if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                } else {
                    size_t ndst = 16 / lane_bytes(size + 1);
                    size_t base = q ? ndst : 0;
                    for (size_t i = 0; i < ndst; i++) {
                        uint64_t raw = lane_get(r_.v[rn], size, base + i);
                        double a = size == 0 ? f16_to_double(uint16_t(raw))
                                             : ({ uint32_t r32 = uint32_t(raw); float f; std::memcpy(&f, &r32, 4); double d = f; d; });
                        if (size == 0) { float f = float(a); uint32_t r32; std::memcpy(&r32, &f, 4); lane_put(r_.v[rd], 2, i, r32); }
                        else { uint64_t r64; std::memcpy(&r64, &a, 8); lane_put(r_.v[rd], 3, i, r64); }
                    }
                }
                break;
            }
            case 0x1A: case 0x1B: case 0x1C: case 0x1D: {
                // FP/int cvt + estimate ops. size&1 selects lane width
                // (0=f32,1=f64); size&2 picks the secondary op:
                //   0x1A: FCVTNS/U (size<2) / FCVTPS/U (size>=2)
                //   0x1B: FCVTMS/U          / FCVTZS/U
                //   0x1C: FCVTAS/U          / URECPE/URSQRTE
                //   0x1D: SCVTF/UCVTF       / FRECPE/FRSQRTE
                bool is64 = (size & 1) != 0;
                bool hi2 = (size & 2) != 0;
                unsigned flog = is64 ? 3 : 2;
                size_t nf = (q ? 16 : 8) >> flog;
                for (size_t i = 0; i < nf; i++) {
                    uint64_t raw = lane_get(r_.v[rn], flog, i);
                    double a;
                    if (is64) { double d; std::memcpy(&d, &raw, 8); a = d; }
                    else { uint32_t r32 = uint32_t(raw); float f; std::memcpy(&f, &r32, 4); a = f; }
                    uint64_t out;
                    switch (f5) {
                    case 0x1A: out = fcvt_sat(a, hi2 ? 3 : 0, u, is64 ? 64 : 32); break;
                    case 0x1B: out = fcvt_sat(a, hi2 ? 2 : 1, u, is64 ? 64 : 32); break;
                    case 0x1C:
                        if (hi2) {
                            if (is64) { e.reason = Exit::Inval; e.imm = insn; return e; }
                            // URECPE(u=0)/URSQRTE(u=1): uint32 → float estimate.
                            double x = double(uint32_t(raw)) * 4.6566128730773926e-10; // /2^32
                            double est = u ? 1.0 / std::sqrt(x) : (x == 0 ? std::numeric_limits<double>::infinity() : 1.0 / x);
                            float f = float(est); uint32_t r32; std::memcpy(&r32, &f, 4); out = r32;
                        } else out = fcvt_sat(a, 4, u, is64 ? 64 : 32);  // FCVTAS/AU
                        break;
                    default:   // 0x1D
                        if (hi2) {
                            // FRECPE(u=0)/FRSQRTE(u=1): float → float estimate.
                            double est = u ? 1.0 / std::sqrt(a) : 1.0 / a;
                            if (is64) { std::memcpy(&out, &est, 8); }
                            else { float f = float(est); uint32_t r32; std::memcpy(&r32, &f, 4); out = r32; }
                        } else {
                            // SCVTF(u=0)/UCVTF(u=1): int → float.
                            double d = u ? (is64 ? double(raw) : double(uint32_t(raw)))
                                         : (is64 ? double(int64_t(raw)) : double(int32_t(uint32_t(raw))));
                            if (is64) std::memcpy(&out, &d, 8);
                            else { float f = float(d); uint32_t r32; std::memcpy(&r32, &f, 4); out = r32; }
                        }
                        break;
                    }
                    lane_put(r_.v[rd], flog, i, out);
                }
                if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                break;
            }
            default:
                e.reason = Exit::Inval; e.imm = insn; return e;
            }
            // non-Q dests keep lanes below 64b; zero the unused upper half.
            // (narrow ops already zeroed; this covers the rest idempotently.)
            if (!q) std::memset(r_.v[rd] + 8, 0, 8);
            adv(); return e;
        }
        // Three-same integer arithmetic — b21=1, bit10=1, op6 ≤ 0x2F.
        // (op6 ≥ 0x30 = FP three-same; 0x0F space excluded via bit24.)
        {
            bool is3same = b21 && !(insn & 0x01000000) && (op & 1) &&
                           (op == 0x01 || op == 0x03 || op == 0x05 || op == 0x09 ||
                            op == 0x0B || op == 0x13 || op == 0x15 || op == 0x17 ||
                            op == 0x1D || op == 0x1F || op == 0x25 || op == 0x27 ||
                            op == 0x29 || op == 0x2B || op == 0x2F);
            if (is3same) {
                unsigned esz_log = size;
                if (esz_log == 3 && !q) { e.reason = Exit::Inval; e.imm = insn; return e; }
                if (op == 0x27 && u && esz_log != 0) { e.reason = Exit::Inval; e.imm = insn; return e; }
                size_t eb = lane_bytes(esz_log);
                size_t n = (q ? 16 : 8) / eb;
                uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
                uint64_t sbit = eb >= 8 ? (1ULL << 63) : (1ULL << (8 * eb - 1));
                auto sgn = [&](uint64_t v) -> int64_t {
                    return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
                };
                auto satq = [&](int64_t v, bool to_uns) -> uint64_t {
                    int64_t lo = to_uns ? 0 : -int64_t(sbit);
                    int64_t hi = to_uns ? int64_t(emask) : int64_t(sbit) - 1;
                    if (v < lo) v = lo; if (v > hi) v = hi;
                    return uint64_t(v) & emask;
                };
                // saturating ops need wider intermediates for the .2d case
                auto satq128 = [&](__int128 v, bool to_uns) -> uint64_t {
                    __int128 lo = to_uns ? 0 : -(__int128)sbit;
                    __int128 hi = to_uns ? (__int128)(__uint128_t)emask : (__int128)sbit - 1;
                    if (v < lo) v = lo; if (v > hi) v = hi;
                    return uint64_t(v) & emask;
                };
                int bits = 8 * int(eb);
                for (size_t i = 0; i < n; i++) {
                    uint64_t ra = lane_get(r_.v[rn], esz_log, i);
                    uint64_t rb = lane_get(r_.v[rm], esz_log, i);
                    uint64_t res = 0;
                    switch (op) {
                    case 0x01: // SHADD/UHADD: (a+b)>>1, carry-safe
                        res = u ? ((ra >> 1) + (rb >> 1) + (ra & rb & 1))
                                : uint64_t((sgn(ra) + sgn(rb)) >> 1) & emask;
                        break;
                    case 0x05: // SRHADD/URHADD: (a+b+1)>>1
                        res = u ? ((ra >> 1) + (rb >> 1) + ((ra | rb) & 1))
                                : uint64_t((sgn(ra) + sgn(rb) + 1) >> 1) & emask;
                        break;
                    case 0x09: // SHSUB/UHSUB: (a-b)>>1
                        res = u ? (((ra >> 1) - (rb >> 1) - ((~ra & rb) & 1)) & emask)
                                : uint64_t((sgn(ra) - sgn(rb)) >> 1) & emask;
                        break;
                    case 0x03: // SQADD/UQADD
                        res = u ? satq128((__int128)(__uint128_t)ra + rb, true)
                                : satq128((__int128)sgn(ra) + sgn(rb), false);
                        break;
                    case 0x0B: // SQSUB/UQSUB
                        res = u ? satq128((__int128)ra - (__int128)rb, true)
                                : satq128((__int128)sgn(ra) - sgn(rb), false);
                        break;
                    case 0x13: case 0x15: case 0x17: {
                        // SQSHL/SRSHL/SQRSHL (+U): per-lane signed shift amount
                        // from Vm; 0x15 rounds without saturating, 0x17 does
                        // both, 0x13 saturates without rounding.
                        int64_t sh = sgn(rb);
                        __int128 v = u ? (__int128)(__uint128_t)ra : (__int128)sgn(ra);
                        bool sat = op != 0x15;
                        __int128 r;
                        if (sh > 0) r = v << (sh > 64 ? 64 : sh);
                        else if (sh < 0) {
                            int rs = int(-sh);
                            if (rs >= bits) {
                                r = (!u && v < 0) ? -1 : 0;
                            } else {
                                if (op != 0x13) v += (__int128)1 << (rs - 1); // round
                                r = u ? __int128((__uint128_t)v >> rs) : v >> rs;
                            }
                        } else r = v;
                        res = sat ? satq128(r, u) : uint64_t(r) & emask;
                        break;
                    }
                    case 0x1D: // SABD/UABD: |a-b|
                        res = u ? (ra > rb ? ra - rb : rb - ra)
                                : uint64_t(sgn(ra) > sgn(rb) ? sgn(ra) - sgn(rb) : sgn(rb) - sgn(ra)) & emask;
                        break;
                    case 0x1F: { // SABA/UABA: dst += |a-b|
                        uint64_t d = lane_get(r_.v[rd], esz_log, i);
                        uint64_t diff = u ? (ra > rb ? ra - rb : rb - ra)
                                          : uint64_t(sgn(ra) > sgn(rb) ? sgn(ra) - sgn(rb) : sgn(rb) - sgn(ra)) & emask;
                        res = (d + diff) & emask;
                        break;
                    }
                    case 0x25: { // MLA(u=0)/MLS(u=1): dst ± a*b
                        uint64_t d = lane_get(r_.v[rd], esz_log, i);
                        uint64_t p = (ra * rb) & emask;
                        res = u ? (d - p) & emask : (d + p) & emask;
                        break;
                    }
                    case 0x27: // MUL(u=0)/PMUL(u=1,size=0, GF(2) carryless b-mul)
                        if (u) {
                            uint8_t r8 = 0;
                            for (int k = 0; k < 8; k++)
                                if ((rb >> k) & 1) r8 ^= uint8_t(ra << k);
                            res = r8;
                        } else res = (ra * rb) & emask;
                        break;
                    case 0x29: case 0x2B: { // SMAXP/SMINP (u=0), UMAXP/UMINP (u=1): pairwise
                        size_t h = n / 2;
                        const uint8_t* src = i < h ? r_.v[rn] : r_.v[rm];
                        size_t p = 2 * (i % h);
                        uint64_t x = lane_get(src, esz_log, p), y = lane_get(src, esz_log, p + 1);
                        if (op == 0x29) res = u ? (x > y ? x : y) : uint64_t(sgn(x) > sgn(y) ? x : y);
                        else res = u ? (x < y ? x : y) : uint64_t(sgn(x) < sgn(y) ? x : y);
                        break;
                    }
                    case 0x2F: { // ADDP: pairwise add across Vn,Vm halves
                        size_t h = n / 2;
                        const uint8_t* src = i < h ? r_.v[rn] : r_.v[rm];
                        size_t p = 2 * (i % h);
                        res = (lane_get(src, esz_log, p) + lane_get(src, esz_log, p + 1)) & emask;
                        break;
                    }
                    }
                    lane_put(r_.v[rd], esz_log, i, res);
                }
                if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                adv(); return e;
            }
        }
        // Three-different (widening/narrowing) — b21=1, bit10=0, bit11=0,
        // bit24=0. op6 (even) selects the op; Q selects the source half for
        // the "long" ops and the dest half for the "narrow" (HN) ops.
        if (b21 && !(insn & 0x01000000) && !(op & 3)) {
            unsigned esz_log = size;
            size_t eb = lane_bytes(esz_log);
            size_t db = 2 * eb;                    // dest (or src) wide width
            unsigned dlog = esz_log + 1;
            size_t ndst = 16 / db;                 // dest lanes (always 128b)
            size_t base = q ? ndst : 0;            // src high half for *2 ops
            uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            uint64_t dmask = db >= 8 ? ~0ULL : (1ULL << (8 * db)) - 1;
            uint64_t sbit = eb >= 8 ? (1ULL << 63) : (1ULL << (8 * eb - 1));
            uint64_t sbit2 = db >= 8 ? (1ULL << 63) : (1ULL << (8 * db - 1));
            uint64_t dsmask = db >= 8 ? ~0ULL : (1ULL << (8 * db)) - 1;
            auto sxt = [&](uint64_t v) -> int64_t {   // sign-extend narrow src
                return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
            };
            auto sxt2 = [&](uint64_t v) -> int64_t {  // sign-extend wide lane
                return (v & sbit2) ? int64_t(v | ~dsmask) : int64_t(v);
            };
            auto ext = [&](const uint8_t* v, size_t i) -> uint64_t {
                uint64_t x = lane_get(v, esz_log, base + i);
                return u ? x : uint64_t(sxt(x));
            };
            bool ok = true;
            switch (op) {
            case 0x00: case 0x04: case 0x08: case 0x0C:   // {S,U}ADDL/SUB{L,W}
            case 0x14: case 0x1C: {                      // {S,U}ABAL/ABDL
                if (esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                bool wide_n = (op == 0x04 || op == 0x0C);   // ADDW/SUBW: Vn already wide
                for (size_t i = 0; i < ndst; i++) {
                    int64_t a = wide_n ? int64_t(lane_get(r_.v[rn], dlog, i))
                                       : int64_t(ext(r_.v[rn], i));
                    int64_t b = int64_t(ext(r_.v[rm], i));
                    int64_t r;
                    if (op == 0x14) { // SABAL/UABAL: dst += |a-b| — both narrow here
                        a = int64_t(ext(r_.v[rn], i));
                        int64_t d = sxt2(lane_get(r_.v[rd], dlog, i));
                        r = d + (a > b ? a - b : b - a);
                    } else if (op == 0x1C) r = a > b ? a - b : b - a;
                    else r = (op == 0x08 || op == 0x0C) ? a - b : a + b;
                    lane_put(r_.v[rd], dlog, i, uint64_t(r) & dmask);
                }
                break;
            }
            case 0x10: case 0x18: { // ADDHN/SUBHN (u=0), RADDHN/RSUBHN (u=1)
                if (esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                uint32_t sh = 8 * uint32_t(eb);
                for (size_t i = 0; i < ndst; i++) {
                    uint64_t a = lane_get(r_.v[rn], dlog, i), b = lane_get(r_.v[rm], dlog, i);
                    uint64_t s = (op == 0x10) ? (a + b) & dmask : (a - b) & dmask;
                    if (u) s = (s + (1ULL << (sh - 1))) & dmask;         // rounding
                    uint64_t v = (s >> sh) & emask;
                    lane_put(r_.v[rd], esz_log, (q ? ndst : 0) + i, v);
                }
                if (!q) std::memset(r_.v[rd] + 8, 0, 8);
                break;
            }
            case 0x20: case 0x28: case 0x30:              // {S,U}MLAL/MLSL/MULL
            case 0x24: case 0x2C: case 0x34: {           // SQDMLAL/SQDMLSL/SQDMULL
                if (esz_log >= 3) { e.reason = Exit::Inval; e.imm = insn; return e; }
                bool acc = (op == 0x20 || op == 0x28 || op == 0x24 || op == 0x2C);
                bool neg = (op == 0x28 || op == 0x2C);
                bool sat2 = op >= 0x24 && op <= 0x34 && !(op == 0x30 || op == 0x20 || op == 0x28);
                (void)sat2;
                bool sqd = (op == 0x24 || op == 0x2C || op == 0x34);
                if (sqd && esz_log == 0) { e.reason = Exit::Inval; e.imm = insn; return e; }
                for (size_t i = 0; i < ndst; i++) {
                    int64_t a = sxt(lane_get(r_.v[rn], esz_log, base + i));
                    int64_t b = sxt(lane_get(r_.v[rm], esz_log, base + i));
                    __int128 p;
                    if (sqd) {
                        p = (__int128)(a * b) * 2;      // doubling multiply
                    } else if (u) {
                        p = (__int128)(uint64_t)lane_get(r_.v[rn], esz_log, base + i) *
                            (uint64_t)lane_get(r_.v[rm], esz_log, base + i);
                    } else p = (__int128)a * b;
                    __int128 r = p;
                    if (acc) {
                        __int128 d = u ? (__int128)lane_get(r_.v[rd], dlog, i)
                                       : (__int128)sxt2(lane_get(r_.v[rd], dlog, i));
                        r = neg ? d - p : d + p;
                    }
                    uint64_t res;
                    if (sqd) {
                        __int128 lo = -(__int128)sbit2, hi = (__int128)sbit2 - 1;
                        if (r < lo) r = lo; if (r > hi) r = hi;
                        res = uint64_t(r) & dmask;
                    } else res = uint64_t(r) & dmask;
                    lane_put(r_.v[rd], dlog, i, res);
                }
                break;
            }
            case 0x38: { // PMULL/PMULL2: GF(2) polynomial multiply 64→128 (size=3) or 8→16 (size=0)
                if (u || (esz_log != 0 && esz_log != 3)) { e.reason = Exit::Inval; e.imm = insn; return e; }
                if (esz_log == 0) {
                    for (size_t i = 0; i < 8; i++) {
                        uint64_t a = lane_get(r_.v[rn], 0, base + i), b = lane_get(r_.v[rm], 0, base + i);
                        uint16_t p = 0;
                        for (int k = 0; k < 8; k++) if ((b >> k) & 1) p ^= uint16_t(a << k);
                        lane_put(r_.v[rd], 1, i, p);
                    }
                } else {
                    uint64_t a = lane_get(r_.v[rn], 3, base), b = lane_get(r_.v[rm], 3, base);
                    __uint128_t p = 0;
                    for (int k = 0; k < 64; k++) if ((b >> k) & 1) p ^= (__uint128_t)a << k;
                    std::memcpy(r_.v[rd], &p, 16);
                }
                break;
            }
            default: ok = false; break;
            }
            if (!ok) { e.reason = Exit::Inval; e.imm = insn; return e; }
            adv(); return e;
        }
        e.reason = Exit::Inval; e.imm = insn; return e;
    }
    // SHA-1/SHA-256 two-reg scalar ops: 5E28xxxx, f5 ∈ {0:SHA1H,1:SHA1SU1,2:SHA256SU0}.
    // (0x5E tops never enter this umbrella — kept here harmlessly; the real
    //  scalar-SIMD dispatch lives below the umbrella.)
    if ((insn & 0xFFFF0C00) == 0x5E280800) {
        uint32_t f5 = (insn >> 12) & 0x1F;
        uint8_t rd = insn & 0x1F, rn = (insn >> 5) & 0x1F;
        auto rol32 = [](uint32_t v, int s) { return (v << s) | (v >> (32 - s)); };
        auto r32 = [&](const uint8_t* v, int i) {
            uint32_t x; std::memcpy(&x, v + 4 * i, 4); return x;
        };
        auto w32 = [&](uint8_t* v, int i, uint32_t x) { std::memcpy(v + 4 * i, &x, 4); };
        auto ror32 = [](uint32_t v, int s) { return (v >> s) | (v << (32 - s)); };
        switch (f5) {
        case 0: { // SHA1H: Sd = ror(Sn[0],2), upper lanes zero
            std::memset(r_.v[rd], 0, 16);
            w32(r_.v[rd], 0, ror32(r32(r_.v[rn], 0), 2));
            break;
        }
        case 1: { // SHA1SU1 — QEMU crypto_sha1su1: d[0..2] ^= n[1..3], rol1;
                  // d[3] ^= NEW d[0], rol1.
            uint32_t d0 = rol32(r32(r_.v[rd], 0) ^ r32(r_.v[rn], 1), 1);
            uint32_t d1 = rol32(r32(r_.v[rd], 1) ^ r32(r_.v[rn], 2), 1);
            uint32_t d2 = rol32(r32(r_.v[rd], 2) ^ r32(r_.v[rn], 3), 1);
            uint32_t d3 = rol32(r32(r_.v[rd], 3) ^ d0, 1);
            w32(r_.v[rd], 0, d0); w32(r_.v[rd], 1, d1);
            w32(r_.v[rd], 2, d2); w32(r_.v[rd], 3, d3);
            break;
        }
        case 2: { // SHA256SU0 — QEMU: d[i] += σ0(d[i+1]); d[3] += σ0(n[0]).
            auto s0 = [&](uint32_t x) { return ror32(x, 7) ^ ror32(x, 18) ^ (x >> 3); };
            uint32_t d0 = r32(r_.v[rd], 0) + s0(r32(r_.v[rd], 1));
            uint32_t d1 = r32(r_.v[rd], 1) + s0(r32(r_.v[rd], 2));
            uint32_t d2 = r32(r_.v[rd], 2) + s0(r32(r_.v[rd], 3));
            uint32_t d3 = r32(r_.v[rd], 3) + s0(r32(r_.v[rn], 0));
            w32(r_.v[rd], 0, d0); w32(r_.v[rd], 1, d1);
            w32(r_.v[rd], 2, d2); w32(r_.v[rd], 3, d3);
            break;
        }
        default: e.reason = Exit::Inval; e.imm = insn; return e;
        }
        adv(); return e;
    }
    // SHA-1/SHA-256 three-register: 5E00xxxx, opc bits14:12.
    if ((insn & 0xFF208C00) == 0x5E000000) {
        uint32_t opc = (insn >> 12) & 7;
        uint8_t rd = insn & 0x1F, rn = (insn >> 5) & 0x1F, rm = (insn >> 16) & 0x1F;
        auto rol32 = [](uint32_t v, int s) { return (v << s) | (v >> (32 - s)); };
        auto r32 = [&](const uint8_t* v, int i) { uint32_t x; std::memcpy(&x, v + 4 * i, 4); return x; };
        auto w32 = [&](uint8_t* v, int i, uint32_t x) { std::memcpy(v + 4 * i, &x, 4); };
        auto ror32 = [](uint32_t v, int s) { return (v >> s) | (v << (32 - s)); };
        auto cho = [](uint32_t x, uint32_t y, uint32_t z) { return (x & (y ^ z)) ^ z; };
        auto par = [](uint32_t x, uint32_t y, uint32_t z) { return x ^ y ^ z; };
        auto majf = [](uint32_t x, uint32_t y, uint32_t z) { return (x & y) | ((x | y) & z); };
        switch (opc) {
        case 0: case 1: case 2: { // SHA1C/SHA1P/SHA1M — QEMU crypto_sha1_3reg:
                                  // 4 rounds; state d[0..3]=(E,B,C,D), n0=A.
            uint32_t d[4], n0 = r32(r_.v[rn], 0);
            for (int i = 0; i < 4; i++) d[i] = r32(r_.v[rd], i);
            for (int i = 0; i < 4; i++) {
                uint32_t f = opc == 0 ? cho(d[1], d[2], d[3])
                           : opc == 1 ? par(d[1], d[2], d[3])
                                      : majf(d[1], d[2], d[3]);
                uint32_t t = f + rol32(d[0], 5) + n0 + r32(r_.v[rm], i);
                n0 = d[3];
                d[3] = d[2];
                d[2] = ror32(d[1], 2);
                d[1] = d[0];
                d[0] = t;
            }
            for (int i = 0; i < 4; i++) w32(r_.v[rd], i, d[i]);
            break;
        }
        case 3: { // SHA1SU0 — QEMU: qword halves: d.lo ^= d.hi ^ m.lo;
                  // d.hi = n.lo ^ d.hi ^ m.hi (all old values).
            uint32_t o0 = r32(r_.v[rd], 0) ^ r32(r_.v[rd], 2) ^ r32(r_.v[rm], 0);
            uint32_t o1 = r32(r_.v[rd], 1) ^ r32(r_.v[rd], 3) ^ r32(r_.v[rm], 1);
            uint32_t o2 = r32(r_.v[rn], 0) ^ r32(r_.v[rd], 2) ^ r32(r_.v[rm], 2);
            uint32_t o3 = r32(r_.v[rn], 1) ^ r32(r_.v[rd], 3) ^ r32(r_.v[rm], 3);
            w32(r_.v[rd], 0, o0); w32(r_.v[rd], 1, o1);
            w32(r_.v[rd], 2, o2); w32(r_.v[rd], 3, o3);
            break;
        }
        case 4: case 5: { // SHA256H / SHA256H2 — QEMU crypto_sha256h/h2.
            auto S1 = [&](uint32_t v) { return ror32(v, 6) ^ ror32(v, 11) ^ ror32(v, 25); };
            auto S0 = [&](uint32_t v) { return ror32(v, 2) ^ ror32(v, 13) ^ ror32(v, 22); };
            uint32_t d[4], n[4];
            for (int i = 0; i < 4; i++) { d[i] = r32(r_.v[rd], i); n[i] = r32(r_.v[rn], i); }
            if (opc == 4) {
                for (int i = 0; i < 4; i++) {
                    uint32_t t = cho(n[0], n[1], n[2]) + n[3] + S1(n[0]) + r32(r_.v[rm], i);
                    n[3] = n[2]; n[2] = n[1]; n[1] = n[0]; n[0] = d[3] + t;
                    t += majf(d[0], d[1], d[2]) + S0(d[0]);
                    d[3] = d[2]; d[2] = d[1]; d[1] = d[0]; d[0] = t;
                }
            } else {
                for (int i = 0; i < 4; i++) {
                    uint32_t t = cho(d[0], d[1], d[2]) + d[3] + S1(d[0]) + r32(r_.v[rm], i);
                    d[3] = d[2]; d[2] = d[1]; d[1] = d[0]; d[0] = n[3 - i] + t;
                }
            }
            for (int i = 0; i < 4; i++) w32(r_.v[rd], i, d[i]);
            break;
        }
        case 6: { // SHA256SU1 — QEMU: sequential, d[2] uses NEW d[0], d[3] NEW d[1].
            auto s1 = [&](uint32_t v) { return ror32(v, 17) ^ ror32(v, 19) ^ (v >> 10); };
            uint32_t d[4], n[4], m[4];
            for (int i = 0; i < 4; i++) { d[i] = r32(r_.v[rd], i); n[i] = r32(r_.v[rn], i); m[i] = r32(r_.v[rm], i); }
            d[0] += s1(m[2]) + n[1];
            d[1] += s1(m[3]) + n[2];
            d[2] += s1(d[0]) + n[3];
            d[3] += s1(d[1]) + m[0];
            for (int i = 0; i < 4; i++) w32(r_.v[rd], i, d[i]);
            break;
        }
        default: e.reason = Exit::Inval; e.imm = insn; return e;
        }
        adv(); return e;
    }

    // ==================== scalar SIMD (0x5E/0x7E/0x5F/0x7F) ====================
    if ((insn & 0xDF000000) == 0x5E000000 || (insn & 0xDF000000) == 0x5F000000) {
        bool u = (insn >> 29) & 1;
        bool sfam = (insn >> 24) & 1;              // 0x5F/0x7F = shift-imm/element
        uint8_t size = (insn >> 22) & 3;
        uint8_t rn = (insn >> 5) & 0x1F, rd = insn & 0x1F, rm = (insn >> 16) & 0x1F;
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
        auto vput_d = [&](double val, bool is64) {
            std::memset(r_.v[rd], 0, 16);
            if (is64) std::memcpy(r_.v[rd], &val, 8);
            else { float f = float(val); uint32_t t; std::memcpy(&t, &f, 4); std::memcpy(r_.v[rd], &t, 4); }
        };
        if (!sfam) {
            // DUP (scalar, element→lane0): 5E xx imm5 0000 01 Rn Rd —
            // imm5 lowest-set bit selects element size, upper bits = index.
            if (!u && (insn & 0xDFE0FC00) == 0x5E000400) {
                uint32_t imm5 = (insn >> 16) & 0x1F;
                if (!imm5) { e.reason = Exit::Inval; e.imm = insn; return e; }
                unsigned esz_log = __builtin_ctz(imm5);
                size_t idx = imm5 >> (esz_log + 1);
                if (idx >= (16u >> esz_log)) { e.reason = Exit::Inval; e.imm = insn; return e; }
                std::memset(r_.v[rd], 0, 16);
                lane_put(r_.v[rd], esz_log, 0, lane_get(r_.v[rn], esz_log, idx));
                adv(); return e;
            }

            // Scalar pairwise ADDP: op6=0x2E, u=0, .2d only (bits20:16 ignored).
            if (((insn >> 10) & 0x3F) == 0x2E && !u && size == 3 && (insn & 0x200000)) {
                std::memset(r_.v[rd], 0, 16);
                lane_put(r_.v[rd], 3, 0,
                         lane_get(r_.v[rn], 3, 0) + lane_get(r_.v[rn], 3, 1));
                adv(); return e;
            }
            // Scalar 2-reg misc: bit21=1, bits20:17=0, bit11=1, bit10=0.
            if ((insn & 0x200000) && ((insn >> 17) & 0xF) == 0 &&
                (insn & 0x800) && !(insn & 0x400)) {
                uint32_t f5 = (insn >> 12) & 0x1F;
                bool is64 = (size & 1) != 0;
                bool hi2 = (size & 2) != 0;
                uint64_t raw = lane_get(r_.v[rn], is64 ? 3 : 2, 0);
                double a;
                if (is64) { std::memcpy(&a, &raw, 8); }
                else { uint32_t r32 = uint32_t(raw); float f; std::memcpy(&f, &r32, 4); a = f; }
                std::memset(r_.v[rd], 0, 16);
                switch (f5) {
                case 0x1D: { // SCVTF(u=0)/UCVTF(u=1) scalar int→fp
                    if (hi2) { e.reason = Exit::Inval; e.imm = insn; return e; }
                    double d = u ? (is64 ? double(raw) : double(uint32_t(raw)))
                                 : (is64 ? double(int64_t(raw)) : double(int32_t(uint32_t(raw))));
                    vput_d(d, is64);
                    break;
                }
                case 0x1A: case 0x1B: // FCVT{N,P}/{M,Z} S/U scalar fp→int
                    lane_put(r_.v[rd], is64 ? 3 : 2, 0,
                             fcvt_sat(a, f5 == 0x1A ? (hi2 ? 3 : 0) : (hi2 ? 2 : 1),
                                      u, is64 ? 64 : 32));
                    break;
                case 0x1C: // FCVTAS/AU or URECPE/URSQRTE scalar
                    if (hi2) {
                        if (is64) { e.reason = Exit::Inval; e.imm = insn; return e; }
                        double x = double(uint32_t(raw)) * 4.6566128730773926e-10;
                        double est = u ? 1.0 / std::sqrt(x) : 1.0 / x;
                        float f = float(est); uint32_t t; std::memcpy(&t, &f, 4);
                        std::memcpy(r_.v[rd], &t, 4);
                    } else {
                        lane_put(r_.v[rd], is64 ? 3 : 2, 0,
                                 fcvt_sat(a, 4, u, is64 ? 64 : 32));
                    }
                    break;
                default:
                    e.reason = Exit::Inval; e.imm = insn; return e;
                }
                adv(); return e;
            }
            // Scalar 3-same: bit21=1, bit10=1.
            if ((insn & 0x200000) && (insn & 0x400)) {
                uint32_t op6 = (insn >> 10) & 0x3F;
                unsigned esz_log = size;
                size_t eb = size_t(1) << esz_log;
                uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
                uint64_t sbit = eb >= 8 ? (1ULL << 63) : (1ULL << (8 * eb - 1));
                auto sgn = [&](uint64_t v) -> int64_t {
                    return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
                };
                auto satq = [&](__int128 v, bool to_uns) -> uint64_t {
                    __int128 lo = to_uns ? 0 : -(__int128)sbit;
                    __int128 hi = to_uns ? (__int128)(__uint128_t)emask : (__int128)sbit - 1;
                    if (v < lo) v = lo; if (v > hi) v = hi;
                    return uint64_t(v) & emask;
                };
                uint64_t ra = lane_get(r_.v[rn], esz_log, 0);
                uint64_t rb = lane_get(r_.v[rm], esz_log, 0);
                uint64_t res;
                int bits = 8 * int(eb);
                std::memset(r_.v[rd], 0, 16);
                switch (op6) {
                case 0x03: res = u ? satq((__int128)(__uint128_t)ra + rb, true)
                                   : satq((__int128)sgn(ra) + sgn(rb), false); break; // SQADD/UQADD
                case 0x0B: res = u ? satq((__int128)ra - (__int128)rb, true)
                                   : satq((__int128)sgn(ra) - sgn(rb), false); break; // SQSUB/UQSUB
                case 0x0D: res = (u ? ra > rb : sgn(ra) > sgn(rb)) ? emask : 0; break;  // CMGT/CMHI
                case 0x0F: res = (u ? ra >= rb : sgn(ra) >= sgn(rb)) ? emask : 0; break; // CMGE/CMHS
                case 0x11: case 0x13: case 0x15: case 0x17: {
                    // SSHL/USHL(0x11), SQSHL/UQSHL(0x13), SRSHL/URSHL(0x15),
                    // SQRSHL/UQRSHL(0x17) — signed shift count in Rb.
                    int64_t sh = sgn(rb);
                    __int128 v = u ? (__int128)(__uint128_t)ra : (__int128)sgn(ra);
                    __int128 r;
                    if (sh > 0) r = v << (sh > 64 ? 64 : sh);
                    else if (sh < 0) {
                        int rs = int(-sh);
                        if (rs >= bits) r = (!u && v < 0) ? -1 : 0;
                        else {
                            if (op6 != 0x11 && op6 != 0x13) v += (__int128)1 << (rs - 1);
                            r = u ? __int128((__uint128_t)v >> rs) : v >> rs;
                        }
                    } else r = v;
                    res = (op6 == 0x13 || op6 == 0x17) ? satq(r, u) : uint64_t(r) & emask;
                    break;
                }
                case 0x19: res = u ? (ra > rb ? ra : rb) : uint64_t(sgn(ra) > sgn(rb) ? ra : rb) & emask; break; // SMAX/UMAX
                case 0x1B: res = u ? (ra < rb ? ra : rb) : uint64_t(sgn(ra) < sgn(rb) ? ra : rb) & emask; break; // SMIN/UMIN
                case 0x1D: { // SABD/UABD
                    __int128 d = u ? (__int128)ra - rb : (__int128)sgn(ra) - sgn(rb);
                    res = uint64_t(d < 0 ? -d : d) & emask; break;
                }
                case 0x1F: { // SABA/UABA: dst += |a-b|
                    __int128 d = u ? (__int128)ra - rb : (__int128)sgn(ra) - sgn(rb);
                    res = (lane_get(r_.v[rd], esz_log, 0) + uint64_t(d < 0 ? -d : d)) & emask; break;
                }
                case 0x21: res = u ? (ra - rb) & emask : (ra + rb) & emask; break; // ADD/SUB
                case 0x23: res = u ? (ra == rb ? emask : 0) : ((ra & rb) ? emask : 0); break; // CMEQ/CMTST
                case 0x25: { // MLA/MLS scalar
                    res = (lane_get(r_.v[rd], esz_log, 0) +
                           (u ? 0 - ra * rb : ra * rb)) & emask; break;
                }
                case 0x27: res = (ra * rb) & emask; break;   // MUL scalar
                case 0x2D: { // SQDMULH(u0)/SQRDMULH(u1) scalar
                    if (esz_log == 3 || esz_log == 0) { e.reason = Exit::Inval; e.imm = insn; return e; }
                    int sh = 8 * int(eb);
                    __int128 p = (__int128)sgn(ra) * sgn(rb) * 2;
                    if (u) p += (__int128)1 << (sh - 1);
                    p >>= sh;
                    __int128 lo = -(__int128)sbit, hi = (__int128)sbit - 1;
                    if (p < lo) p = lo; if (p > hi) p = hi;
                    res = uint64_t(p) & emask;
                    break;
                }
                default: {
                    // FP scalar 3-same (op6 >= 0x30): FMAXNM/FMLA/FADD/FMULX/
                    // FCMEQ/FMUL/FABD/FCMGE/FCMGT/FMINNM/FMLS/FSUB/FMIN/FDIV.
                    if (esz_log < 2) { e.reason = Exit::Inval; e.imm = insn; return e; }
                    bool is64 = esz_log == 3;
                    double fa, fb, fr = 0;
                    if (is64) { std::memcpy(&fa, &ra, 8); std::memcpy(&fb, &rb, 8); }
                    else { uint32_t t; t = uint32_t(ra); float f; std::memcpy(&f,&t,4); fa = f;
                           t = uint32_t(rb); std::memcpy(&f,&t,4); fb = f; }
                    bool is_cmp = false; bool cmp = false;
                    switch (op6) {
                    case 0x31: { // FMAXNM(u0)/FMINNM(u1)
                        if (std::isnan(fa) && std::isnan(fb)) fr = std::numeric_limits<double>::quiet_NaN();
                        else if (std::isnan(fa)) fr = fb; else if (std::isnan(fb)) fr = fa;
                        else fr = u ? std::min(fa, fb) : std::max(fa, fb); break;
                    }
                    case 0x33: fr = u ? fa * fb : fa + fb; break;   // FADD/FMUL? (u split)
                    case 0x35: fr = u ? fa * fb : fa + fb; break;   // FADD/FMUL
                    case 0x37: fr = fa * fb;                        // FMULX(u1)
                        if (u && (fa == 0.0 || fb == 0.0) && (std::isinf(fa) || std::isinf(fb)))
                            fr = (std::signbit(fa) == std::signbit(fb)) ? 2.0 : -2.0;
                        break;
                    case 0x39: fr = u ? fa / fb : fa - fb; break;   // FSUB/FDIV
                    case 0x3B: fr = std::fabs(fa - fb); break;      // FABD(u1)
                    case 0x3D: is_cmp = true; cmp = u ? (fa >= fb) : (fa == fb); break; // FCMEQ/FCMGE
                    case 0x3F: is_cmp = true; cmp = fa > fb; break; // FCMGT
                    default: e.reason = Exit::Inval; e.imm = insn; return e;
                    }
                    uint64_t o;
                    if (is_cmp) o = cmp ? emask : 0;
                    else if (is64) { std::memcpy(&o, &fr, 8); }
                    else { float f = float(fr); uint32_t t; std::memcpy(&t, &f, 4); o = t; }
                    lane_put(r_.v[rd], esz_log, 0, o);
                    adv(); return e;
                }
                }
                lane_put(r_.v[rd], esz_log, 0, res);
                adv(); return e;
            }
            e.reason = Exit::Inval; e.imm = insn; return e;
        }
        // ===== scalar shift-imm / indexed element (0x5F/0x7F) =====
        uint32_t immh_immb = (insn >> 16) & 0x7F;
        uint32_t immh = immh_immb >> 3;
        if (insn & 0x400) {
            if (!immh) { e.reason = Exit::Inval; e.imm = insn; return e; }
            uint8_t esz_log = uint8_t(31 - __builtin_clz(immh));
            uint32_t esize = 8u << esz_log;
            uint32_t op6 = (insn >> 10) & 0x3F;
            uint64_t emask = esz_log == 3 ? ~0ULL : (1ULL << (8 << esz_log)) - 1;
            uint64_t sbit = esz_log == 3 ? (1ULL << 63) : (1ULL << (8 * esz_log - 1));
            auto sgn = [&](uint64_t v) -> int64_t {
                return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
            };
            uint64_t a = lane_get(r_.v[rn], esz_log, 0);
            bool ok = true;
            std::memset(r_.v[rd], 0, 16);
            switch (op6) {
            case 0x15: { // SHL/SLI scalar
                if (immh_immb < esize || immh_immb >= 2 * esize) { ok = false; break; }
                uint32_t shift = immh_immb - esize;
                if (u) {
                    uint64_t keep = lane_get(r_.v[rd], esz_log, 0) & ((1ULL << shift) - 1);
                    lane_put(r_.v[rd], esz_log, 0, ((a << shift) | keep) & emask);
                } else lane_put(r_.v[rd], esz_log, 0, (a << shift) & emask);
                break;
            }
            case 0x01: case 0x05: case 0x09: case 0x0D: { // SSHR/SSRA/SRSHR/SRSRA
                if (immh_immb < esize || immh_immb > 2 * esize) { ok = false; break; }
                uint32_t shift = 2 * esize - immh_immb;
                uint64_t s;
                if (op6 == 0x01 || op6 == 0x05)
                    s = u ? (a >> shift) : uint64_t(sgn(a) >> shift) & emask;
                else {
                    uint64_t rb = 1ULL << (shift - 1);
                    s = u ? ((a + rb) >> shift)
                          : uint64_t((sgn(a) + int64_t(rb)) >> shift) & emask;
                }
                if (op6 == 0x05 || op6 == 0x0D)
                    s = (lane_get(r_.v[rd], esz_log, 0) + s) & emask;
                lane_put(r_.v[rd], esz_log, 0, s);
                break;
            }
            case 0x1D: { // SQSHL/UQSHL scalar
                if (immh_immb < esize || immh_immb >= 2 * esize) { ok = false; break; }
                uint32_t shift = immh_immb - esize;
                __int128 v = u ? (__int128)(__uint128_t)a << shift
                               : (__int128)sgn(a) << shift;
                __int128 lo = u ? 0 : -(__int128)sbit;
                __int128 hi = u ? (__int128)(__uint128_t)emask : (__int128)sbit - 1;
                if (v < lo) v = lo; if (v > hi) v = hi;
                lane_put(r_.v[rd], esz_log, 0, uint64_t(v) & emask);
                break;
            }
            case 0x19: { // SQSHLU scalar
                if (!u || immh_immb < esize || immh_immb >= 2 * esize) { ok = false; break; }
                uint32_t shift = immh_immb - esize;
                __int128 v = (__int128)sgn(a) << shift;
                lane_put(r_.v[rd], esz_log, 0,
                         v < 0 ? 0 : v > (__int128)(__uint128_t)emask ? emask : uint64_t(v));
                break;
            }
            case 0x39: { // SCVTF/UCVTF fixed scalar: Vd.fp = int(Vn) × 2^-fbits
                if (immh_immb < esize || immh_immb > 2 * esize) { ok = false; break; }
                int fbits = int(2 * esize - immh_immb);
                double v = u ? double(a) : double(sgn(a));
                v *= std::ldexp(1.0, -fbits);
                if (esz_log == 3) std::memcpy(r_.v[rd], &v, 8);
                else if (esz_log == 2) { float f = float(v); uint32_t t; std::memcpy(&t, &f, 4); std::memcpy(r_.v[rd], &t, 4); }
                else if (esz_log == 1) { uint16_t h = double_to_f16(v); std::memcpy(r_.v[rd], &h, 2); }
                else { ok = false; break; }
                break;
            }
            case 0x3F: { // FCVTZS/FCVTZU fixed scalar: Vd = sat(Fn × 2^fbits)
                double fv;
                if (esz_log == 3) { double d; std::memcpy(&d, &a, 8); fv = d; }
                else if (esz_log == 2) { uint32_t r32 = uint32_t(a); float f; std::memcpy(&f, &r32, 4); fv = f; }
                else if (esz_log == 1) { uint16_t h = uint16_t(a); fv = f16_to_double(h); }
                else { ok = false; break; }
                if (immh_immb < esize || immh_immb > 2 * esize) { ok = false; break; }
                int fbits = int(2 * esize - immh_immb);
                lane_put(r_.v[rd], esz_log, 0,
                         fcvt_sat(fv * std::ldexp(1.0, fbits), 2, u, 8 << esz_log));
                break;
            }
            default: ok = false; break;
            }
            if (!ok) { e.reason = Exit::Inval; e.imm = insn; return e; }
            adv(); return e;
        }
        // Scalar indexed-element (bit10=0) — same index layout as vector form.
        {
            uint32_t opc4 = (insn >> 12) & 0xF;
            unsigned esz_log = size;
            size_t idx;
            if (esz_log == 1) idx = (((insn >> 11) & 1) << 2) | (((insn >> 21) & 1) << 1) | ((insn >> 20) & 1);
            else if (esz_log == 2) idx = (((insn >> 11) & 1) << 1) | ((insn >> 21) & 1);
            else if (esz_log == 3) idx = (insn >> 11) & 1;
            else { e.reason = Exit::Inval; e.imm = insn; return e; }
            size_t eb = size_t(1) << esz_log;
            uint64_t emask = eb >= 8 ? ~0ULL : (1ULL << (8 * eb)) - 1;
            uint64_t sbit = eb >= 8 ? (1ULL << 63) : (1ULL << (8 * eb - 1));
            auto sgn = [&](uint64_t v) -> int64_t {
                return (v & sbit) ? int64_t(v | ~emask) : int64_t(v);
            };
            uint64_t ev = lane_get(r_.v[rm], esz_log, idx);
            uint64_t a = lane_get(r_.v[rn], esz_log, 0);
            std::memset(r_.v[rd], 0, 16);
            bool ok = true;
            switch (opc4 | (u ? 0x10 : 0)) {
            case 0x0C: case 0x0D: { // SQDMULH/SQRDMULH scalar
                if (esz_log == 3 || esz_log == 0) { ok = false; break; }
                int sh = 8 * int(eb);
                __int128 p = (__int128)sgn(a) * sgn(ev) * 2;
                if (opc4 == 0x0D) p += (__int128)1 << (sh - 1);
                p >>= sh;
                __int128 lo = -(__int128)sbit, hi = (__int128)sbit - 1;
                if (p < lo) p = lo; if (p > hi) p = hi;
                lane_put(r_.v[rd], esz_log, 0, uint64_t(p) & emask);
                break;
            }
            case 0x1D: case 0x1F: { // SQRDMLAH/SQRDMLSH scalar
                if (esz_log == 3 || esz_log == 0) { ok = false; break; }
                int sh = 8 * int(eb);
                __int128 p = ((__int128)sgn(a) * sgn(ev) * 2 + ((__int128)1 << (sh - 1))) >> sh;
                __int128 d = sgn(lane_get(r_.v[rd], esz_log, 0));
                __int128 r = opc4 == 0x0D ? d + p : d - p;
                __int128 lo = -(__int128)sbit, hi = (__int128)sbit - 1;
                if (r < lo) r = lo; if (r > hi) r = hi;
                lane_put(r_.v[rd], esz_log, 0, uint64_t(r) & emask);
                break;
            }
            case 0x02: case 0x06: case 0x0A:   // SMLAL/SMLSL/SMULL scalar
            case 0x03: case 0x07: case 0x0B:   // SQDMLAL/SQDMLSL/SQDMULL scalar
            case 0x12: case 0x16: case 0x1A: { // UMLAL/UMLSL/UMULL scalar
                if (esz_log >= 3) { ok = false; break; }
                unsigned dlog = esz_log + 1;
                size_t db = size_t(1) << dlog;
                uint64_t dmask = db >= 8 ? ~0ULL : (1ULL << (8 * db)) - 1;
                uint64_t dsb = db >= 8 ? (1ULL << 63) : (1ULL << (8 * db - 1));
                bool sqd = opc4 == 3 || opc4 == 7 || opc4 == 0xB;
                bool acc = opc4 == 2 || opc4 == 6 || opc4 == 3 || opc4 == 7;
                bool neg = opc4 == 6 || opc4 == 7;
                __int128 p = u ? (__int128)(__uint128_t)a * (__uint128_t)ev
                               : (__int128)sgn(a) * sgn(ev);
                if (sqd) p *= 2;
                __int128 r = p;
                if (acc) {
                    uint64_t dv = lane_get(r_.v[rd], dlog, 0);
                    __int128 d = u ? (__int128)(__uint128_t)dv
                                   : (__int128)((dv & dsb) ? int64_t(dv | ~dmask) : int64_t(dv));
                    r = neg ? d - p : d + p;
                }
                if (sqd) {
                    __int128 lo = -(__int128)dsb, hi = (__int128)dsb - 1;
                    if (r < lo) r = lo; if (r > hi) r = hi;
                }
                lane_put(r_.v[rd], dlog, 0, uint64_t(r) & dmask);
                break;
            }
            case 0x01: case 0x05: case 0x09: case 0x19: { // FMLA/FMLS/FMUL/FMULX scalar
                if (esz_log != 2 && esz_log != 3) { ok = false; break; }
                bool is64 = esz_log == 3;
                double fev, fa, dv = 0;
                if (is64) {
                    std::memcpy(&fev, &ev, 8); std::memcpy(&fa, &a, 8);
                    uint64_t t = lane_get(r_.v[rd], 3, 0); std::memcpy(&dv, &t, 8);
                } else {
                    float f;
                    uint32_t t32 = uint32_t(ev); std::memcpy(&f, &t32, 4); fev = f;
                    t32 = uint32_t(a); std::memcpy(&f, &t32, 4); fa = f;
                    t32 = uint32_t(lane_get(r_.v[rd], 2, 0)); std::memcpy(&f, &t32, 4); dv = f;
                }
                double r;
                if (opc4 == 9) {
                    r = fa * fev;
                    if (u && (fa == 0.0 || fev == 0.0) && (std::isinf(fa) || std::isinf(fev)))
                        r = (std::signbit(fa) == std::signbit(fev)) ? 2.0 : -2.0;
                } else r = opc4 == 1 ? dv + fa * fev : dv - fa * fev;
                if (is64) { uint64_t t; std::memcpy(&t, &r, 8); std::memcpy(r_.v[rd], &t, 8); }
                else { float f = float(r); uint32_t t; std::memcpy(&t, &f, 4); std::memcpy(r_.v[rd], &t, 4); }
                break;
            }
            default: ok = false; break;
            }
            if (!ok) { e.reason = Exit::Inval; e.imm = insn; return e; }
            adv(); return e;
        }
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
        if ((insn >> 30) & 1) { e.reason = Exit::Inval; e.imm = insn; return e; }
        if (!b21) {
            // Scalar fixed-point FP↔GPR: op5 ∈ {2:SCVTF,3:UCVTF,0x18:FCVTZS,0x19:FCVTZU},
            // scale at bits15:10 → fbits = 64-scale.
            uint32_t op5 = (insn >> 16) & 0x1F;
            uint32_t scale = (insn >> 10) & 0x3F;
            if (type > 1) { e.reason = Exit::Inval; e.imm = insn; return e; }
            bool is_d = type == 1;
            int fbits = 64 - int(scale);
            if (op5 == 2 || op5 == 3) {         // int GPR → fp
                double v;
                if (op5 == 2) v = sf ? double(int64_t(xr(rn))) : double(int32_t(uint32_t(xr(rn))));
                else v = sf ? double(uint64_t(xr(rn))) : double(uint32_t(xr(rn)));
                v *= std::ldexp(1.0, -fbits);
                std::memset(r_.v[rd], 0, 16);
                if (is_d) std::memcpy(r_.v[rd], &v, 8);
                else { float f = float(v); uint32_t t; std::memcpy(&t, &f, 4); std::memcpy(r_.v[rd], &t, 4); }
                adv(); return e;
            }
            if (op5 == 0x18 || op5 == 0x19) {   // fp → int GPR
                double a;
                if (is_d) { uint64_t raw; std::memcpy(&raw, r_.v[rn], 8); std::memcpy(&a, &raw, 8); }
                else { uint32_t raw; std::memcpy(&raw, r_.v[rn], 4); float f; std::memcpy(&f, &raw, 4); a = f; }
                double sv = a * std::ldexp(1.0, fbits);
                uint64_t r = fcvt_sat(sv, 2, op5 == 0x19, sf ? 64 : 32);
                xw(rd, sf ? r : uint64_t(uint32_t(r)));
                adv(); return e;
            }
            e.reason = Exit::Inval; e.imm = insn; return e;
        }
        if (type == 2 && !fmov_high) { e.reason = Exit::Inval; e.imm = insn; return e; }
        bool is_d = type == 1;
        bool is_h = type == 3;
        auto vget_f = [&](int r) -> double {
            if (is_d) {
                uint64_t v;
                std::memcpy(&v, r_.v[r], 8);
                double d;
                std::memcpy(&d, &v, 8);
                return d;
            }
            if (is_h) {
                uint16_t h;
                std::memcpy(&h, r_.v[r], 2);
                return f16_to_double(h);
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
            } else if (is_h) {
                uint16_t h = double_to_f16(val);
                std::memset(r_.v[r], 0, 16);
                std::memcpy(r_.v[r], &h, 2);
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
            case 4: r = std::isnan(a) || std::isnan(b) ? std::numeric_limits<double>::quiet_NaN() : std::max(a, b); break; // FMAX
            case 5: r = std::isnan(a) || std::isnan(b) ? std::numeric_limits<double>::quiet_NaN() : std::min(a, b); break; // FMIN
            case 6: r = fmaxn(a, b); break;   // FMAXNM
            case 7: r = fminn(a, b); break;   // FMINNM
            case 8: r = -(a * b); break;      // FNMUL
            default: e.reason = Exit::Inval; e.imm = insn; return e;
            }
            vput_f(rd, r);
            adv(); return e;
        }
        if (((insn >> 10) & 3) == 3) {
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
        if (((insn >> 10) & 3) == 1) {
            // FCCMP/FCCMPE: if cond true → NZCV = fcmp(Vn,Vm); else NZCV = imm4.
            uint32_t cond = opcode;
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
            bool n, z, cc, v;
            if (c) {
                double a = vget_f(rn), b = vget_f(rm);
                if (std::isnan(a) || std::isnan(b)) { n = false; z = true; cc = true; v = true; }
                else if (a < b) { n = true; z = false; cc = false; v = false; }
                else if (a > b) { n = false; z = false; cc = true; v = false; }
                else { n = false; z = true; cc = true; v = false; }
            } else {
                uint32_t nzcv = insn & 0xF;
                n = (nzcv >> 3) & 1; z = (nzcv >> 2) & 1; cc = (nzcv >> 1) & 1; v = nzcv & 1;
            }
            r_.p.n = n; r_.p.z = z; r_.p.c = cc; r_.p.v = v;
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
            if (key == 4 || key == 5 || key == 7) {
                // FCVT scalar: type = src (0=s,1=d,3=h), key = dst (4→s,5→d,7→h).
                int dst_sz = key == 4 ? 4 : key == 5 ? 8 : 2;
                int src_sz = type == 0 ? 4 : type == 1 ? 8 : 2;
                if (dst_sz == src_sz) { e.reason = Exit::Inval; e.imm = insn; return e; }
                double a;
                if (src_sz == 8) {
                    uint64_t raw; std::memcpy(&raw, r_.v[rn], 8); std::memcpy(&a, &raw, 8);
                } else if (src_sz == 4) {
                    uint32_t raw; std::memcpy(&raw, r_.v[rn], 4); float f; std::memcpy(&f, &raw, 4); a = f;
                } else {
                    uint16_t h; std::memcpy(&h, r_.v[rn], 2); a = f16_to_double(h);
                }
                std::memset(r_.v[rd], 0, 16);
                if (dst_sz == 8) std::memcpy(r_.v[rd], &a, 8);
                else if (dst_sz == 4) { float f = float(a); uint32_t raw; std::memcpy(&raw, &f, 4); std::memcpy(r_.v[rd], &raw, 4); }
                else { uint16_t h = double_to_f16(a); std::memcpy(r_.v[rd], &h, 2); }
                adv(); return e;
            }
            // FRINT*: key 8=N 9=P 10=M 11=Z 12=A 14=X 15=I(current/inexact)
            if (key >= 8) {
                double a = vget_f(rn), r;
                switch (key) {
                case 8: r = std::nearbyint(a); break;
                case 9: r = std::ceil(a); break;
                case 10: r = std::floor(a); break;
                case 11: r = std::trunc(a); break;
                case 12: r = std::round(a); break;
                default: r = std::nearbyint(a); break;   // X/I: current mode (RN)
                }
                vput_f(rd, r);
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
            // FCVT{N,A,P,M,Z}{S,U} scalar FP→GPR: op5 = (mode<<2)|uns where
            // mode ∈ {0:N,1:A,2:P,4:M,6:Z}; uns bit0. FJCVTZS = op5 0x1E.
            if (op5 == 0x1E) {
                double a = vget_f(rn);
                int32_t r;
                if (std::isnan(a) || a == 0.0) r = 0;
                else {
                    double t = std::fmod(std::trunc(a), 4294967296.0);
                    r = int32_t(uint32_t(int64_t(t)));
                }
                xw(rd, uint64_t(uint32_t(r)));
                adv(); return e;
            }
            {
                // op5>>2 mode: 0=N,1=A,2=P,4=M,6=Z → fcvt_sat mode {0,4,3,1,2}
                static const int sat_of[8] = { 0, 4, 3, -1, 1, -1, 2, -1 };
                int mi = (op5 < 26) ? sat_of[op5 >> 2] : -1;
                if (mi >= 0) {
                    double a = vget_f(rn);
                    bool uns = op5 & 1;
                    uint64_t r = fcvt_sat(a, mi, uns, sf ? 64 : 32);
                    xw(rd, sf ? r : uint64_t(uint32_t(r)));
                    adv(); return e;
                }
            }
        }
        e.reason = Exit::Inval; e.imm = insn; return e;
    }
// Scalar FMA: 1F sf type rm o0 ra rn rd — o1=bit21, o0=bit15.
    // FMADD(o1=0,o0=0): Rd=Ra+Rn*Rm   FMSUB(o1=0,o0=1): Rd=Ra-Rn*Rm
    // FNMADD(o1=1,o0=0): Rd=-Ra-Rn*Rm FNMSUB(o1=1,o0=1): Rd=-Ra+Rn*Rm
    if ((insn & 0x1F000000) == 0x1F000000) {
        uint8_t type = (insn >> 22) & 3;
        if (((insn >> 30) & 1) || type == 2) { e.reason = Exit::Inval; e.imm = insn; return e; }
        bool is_d = type == 1, is_h = type == 3;
        bool neg = (insn >> 21) & 1, sub = (insn >> 15) & 1;
        uint8_t rm = (insn >> 16) & 0x1F, ra = (insn >> 10) & 0x1F;
        uint8_t rn = (insn >> 5) & 0x1F, rd = insn & 0x1F;
        auto getf = [&](int r) -> double {
            if (is_d) { uint64_t v; std::memcpy(&v, r_.v[r], 8); double d; std::memcpy(&d, &v, 8); return d; }
            if (is_h) { uint16_t h; std::memcpy(&h, r_.v[r], 2); return f16_to_double(h); }
            uint32_t v; std::memcpy(&v, r_.v[r], 4); float f; std::memcpy(&f, &v, 4); return double(f);
        };
        double n = getf(rn), m = getf(rm), a = getf(ra);
        double p = std::fma(n, m, 0.0);   // fused product, single rounding
        double r;
        if (!neg && !sub) r = p + a;
        else if (!neg && sub) r = a - p;
        else if (neg && !sub) r = -(p + a);
        else r = p - a;
        std::memset(r_.v[rd], 0, 16);
        if (is_d) { uint64_t v; std::memcpy(&v, &r, 8); std::memcpy(r_.v[rd], &v, 8); }
        else if (is_h) { uint16_t h = double_to_f16(r); std::memcpy(r_.v[rd], &h, 2); }
        else { float f = float(r); uint32_t t; std::memcpy(&t, &f, 4); std::memcpy(r_.v[rd], &t, 4); }
        adv(); return e;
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
