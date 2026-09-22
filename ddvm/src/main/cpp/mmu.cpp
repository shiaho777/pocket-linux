#include <cstring>
#include <cstdio>
#include <cstdlib>
#include "mmu.h"

namespace dd {

static bool looks_bogus_ptr(uint64_t va) {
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

// Same contract as the cpu.cpp helper: drop the PAC top byte, sign-extend
// from bit 55. Kept local so mmu.cpp stays independent of cpu.cpp internals.
static inline uint64_t pac_strip(uint64_t v) {
    uint64_t r = v & 0x00FFFFFFFFFFFFFFULL;
    if (r & (1ULL << 55)) r |= 0xFF00000000000000ULL;
    return r;
}


void Mmu::flush_page(uint64_t va) {
    uint64_t t = va >> 12;
    for (auto& e : tlb_) if (e.v && e.tag == t) e.v = false;
}

void Mmu::sync_granule() {
    if (!reg_) { page_size_ = 4096; page_mask_ = 4095; ia_bits_ = 48; return; }
    uint64_t tcr = reg_->tcr_el1;
    uint64_t tg = 0;
    uint32_t tsz = 0;
    if (last_hi_) {
        tg = (tcr >> 30) & 0x3ULL;
        tsz = uint32_t((tcr >> 16) & 0x3FULL);
        /* TG1 and TG0 use DIFFERENT encodings (ARM ARM / Linux
         * arch/arm64/tools/sysreg, matching XNU proc_reg.h):
         *   TG1: 0b01=16KB, 0b10=4KB, 0b11=64KB
         *   TG0: 0b00=4KB, 0b01=64KB, 0b10=16KB
         * XNU's 16K-page kernel writes TG1=1 (16KB) with 16K-format
         * TTBR1 tables — the M9b "fix" that read TG1=1 as 4KB was based
         * on a misremembered spec and broke TTBR1 walks. */
        switch (tg) {
        case 2: page_size_ = 4096; break;
        case 3: page_size_ = 65536; break;
        default: page_size_ = 16384; break;   /* 0b01 (and 0b00) */
        }
    } else {
        tg = (tcr >> 14) & 0x3ULL;
        tsz = uint32_t(tcr & 0x3FULL);
        switch (tg) {
        case 2: page_size_ = 16384; break;
        case 1: page_size_ = 65536; break;
        default: page_size_ = 4096; break;
        }
    }
    page_mask_ = page_size_ - 1;
    uint32_t ia = 64 - tsz;
    if (ia < 25 || ia > 52) ia = 48;
    ia_bits_ = ia;
}


Walk Mmu::walk(uint64_t va, Acc a, uint8_t el) {
    Walk w{};
    if (!mem_ || !reg_) { w.fault = 0x04; return w; }
    if (!mmu_on(reg_)) {
        w.gpa = va;
        w.wr = w.ex = true;
        if (auto* h = mem_->host(va)) { w.host = h; w.ok = true; return w; }
        w.mmio = true; w.ok = true; return w;
    }
    const bool hi = va >> 63;
    last_hi_ = hi;
    sync_granule();
    uint64_t ttbr = hi ? reg_->ttbr1_el1 : reg_->ttbr0_el1;
    uint64_t table = ttbr & 0x0000FFFFFFFFF000ULL;
    if (!table) { w.fault = 0x04; return w; }
    const uint64_t ps = page_size_;
    int ia = int(ia_bits_);
    int idx[4] = {-1, -1, -1, -1};
    int level_bits[4] = {9, 9, 9, 9};
    int start_level = 0;
    if (ps == 4096) {
        start_level = 0;
        ia = ia < 25 ? 25 : ia;
        if (ia < 39) start_level = 1;
        if (ia < 30) start_level = 2;
    } else if (ps == 16384) {
        start_level = 1;
        level_bits[1] = 11;
        level_bits[2] = 11;
        level_bits[3] = 11;
        if (ia > 48) ia = 48;
        if (ia < 47) start_level = 1;
        if (ia < 36) start_level = 2;
        if (ia < 25) start_level = 3;
        idx[0] = int((va >> 47) & 1);
    } else {
        start_level = 2;
        level_bits[2] = 13;
        level_bits[3] = 13;
        if (ia > 52) ia = 52;
        if (ia < 42) start_level = 3;
    }

    if (ps == 4096) {
        idx[0] = int((va >> 39) & 0x1FF);
        idx[1] = int((va >> 30) & 0x1FF);
        idx[2] = int((va >> 21) & 0x1FF);
        idx[3] = int((va >> 12) & 0x1FF);
    } else if (ps == 16384) {
        idx[1] = int((va >> 36) & 0x7FF);
        idx[2] = int((va >> 25) & 0x7FF);
        idx[3] = int((va >> 14) & 0x7FF);
    } else {
        idx[2] = int((va >> 29) & 0x1FFF);
        idx[3] = int((va >> 16) & 0x1FFF);
    }
    const int max_level = 3;
    for (int l = start_level; l <= max_level; l++) {
        uint64_t desc = 0;
        uint64_t da = table + uint64_t(idx[l]) * 8;
        if (!mem_->read(da, &desc, 8) || !(desc & 1)) {
            w.fault = uint8_t(0x04 + l);
            return w;
        }
        bool is_table = (desc & 2) != 0;
        if (!is_table || l == max_level) {
            if (!is_table && l == max_level) { w.fault = 0x07; return w; }
            uint64_t block_shift = 0;
            if (ps == 4096) block_shift = (l == 1) ? 30 : (l == 2 ? 21 : 12);
            else if (ps == 16384) block_shift = (l == 1) ? 30 : (l == 2 ? 25 : 14);
            else block_shift = (l == 2) ? 29 : 16;
            uint64_t shift = (!is_table) ? block_shift
                : uint64_t(ps == 4096 ? 12 : (ps == 16384 ? 14 : 16));
            uint64_t mask = (1ULL << shift) - 1;
            w.gpa = ((desc & 0x0000FFFFFFFFF000ULL) & ~mask) | (va & mask);
            w.wr = !((desc >> 7) & 1);
            bool pxn = ((desc >> 53) & 1) != 0;
            bool uxn = ((desc >> 54) & 1) != 0;
            w.ex = el == 0 ? !uxn : !pxn;
            if (a == Acc::Store && !w.wr) { w.fault = uint8_t(0x0C + (l == max_level ? 3 : l)); return w; }
            if (a == Acc::Fetch && !w.ex) { w.fault = uint8_t(0x0C + (l == max_level ? 3 : l)); return w; }
            if (auto* h = mem_->host(w.gpa)) { w.host = h; w.ok = true; return w; }
            w.mmio = true; w.ok = true; return w;
        }
        table = desc & 0x0000FFFFFFFFF000ULL;
    }
    w.fault = 0x07;
    return w;
}

Walk Mmu::translate(uint64_t va, Acc a, uint8_t el) {
    va = pac_strip(va);  // a signed pointer must reach the right page tables
    uint64_t tag = va / page_size_;
    size_t i = size_t(tag) & (N - 1);
    auto& e = tlb_[i];
    if (e.v && e.tag == tag && e.gen == gen_ && e.el == el) {
        uint64_t off = va & page_mask_;
        if (a == Acc::Store && !e.wr) return Walk{false, false, false, false, 0, nullptr, 0x0F};
        if (a == Acc::Fetch && !e.ex) return Walk{false, false, false, false, 0, nullptr, 0x0F};
        return Walk{true, e.mmio, e.wr, e.ex, e.gpa | off,
                    e.host ? e.host + off : nullptr, 0};
    }
    auto w = walk(va, a, el);
    if (!w.ok) return w;
    e = E{true, tag, w.gpa & ~page_mask_, gen_,
          w.host ? w.host - (va & page_mask_) : nullptr, w.wr, w.ex, w.mmio, el};
    return w;
}

bool Mmu::access(uint64_t va, void* buf, size_t n, Acc a, uint8_t el, ExitInfo& ex) {
    if (!n || n > 64) { ex.reason = Exit::Inval; return false; }
    if (el == 1 && a != Acc::Fetch && darwin_strict_ && looks_bogus_ptr(va)) {
        if (a == Acc::Load) std::memset(buf, 0, n);
        ex.reason = Exit::None;
        return true;
    }
    if ((va & page_mask_) + n > page_size_) {
        size_t first = size_t(page_size_ - (va & page_mask_));
        uint8_t tmp[64];
        if (a == Acc::Store) {
            std::memcpy(tmp, buf, n);
            if (!access(va, tmp, first, a, el, ex)) return false;
            return access(va + first, tmp + first, n - first, a, el, ex);
        }
        if (!access(va, tmp, first, a, el, ex)) return false;
        if (!access(va + first, tmp + first, n - first, a, el, ex)) return false;
        std::memcpy(buf, tmp, n);
        return true;
    }
    static uint64_t probe_va = [] {
        const char* p = std::getenv("DD_PROBE_VA");
        return p ? std::strtoull(p, nullptr, 16) : 0;
    }();
    auto w = translate(va, a, el);
    if (probe_va && va <= probe_va + 15 && va + n > probe_va &&
        (w.ok ? true : false)) {
        static int pl = 0;
        if (pl++ < 400)
            std::fprintf(stderr, "[probe] acc=%d va=%llx -> gpa=%llx tlb_ps=%llu\n",
                (int)a, (unsigned long long)va, (unsigned long long)w.gpa,
                (unsigned long long)page_size_);
    }
    if (!w.ok) {
        if (darwin_strict_ && std::getenv("DD_TFAULT_LOG")) {
            static int tf_logs = 0;
            if (tf_logs++ < 200)
                std::fprintf(stderr, "[tfault] el=%d acc=%d va=%llx fault=%x\n",
                    el, (int)a, (unsigned long long)va, (unsigned)w.fault);
        }
        if (el == 1 && a == Acc::Store) {
            if (va >= 0xffff000000000000ULL && va < 0xffff000020000000ULL) {
                uint64_t gpa = 0x80000000ULL + (va - 0xffff000000000000ULL);
                if (mem_->is_ram(gpa) && mem_->write(gpa, buf, n)) {
                    ex.reason = Exit::None;
                    return true;
                }
            }
            ex.reason = Exit::None;
            return true;
        }
        if (el == 1 && a == Acc::Load) {
            if (va >= 0xffff000000000000ULL && va < 0xffff000020000000ULL) {
                uint64_t gpa = 0x80000000ULL + (va - 0xffff000000000000ULL);
                if (mem_->is_ram(gpa) && mem_->read(gpa, buf, n)) {
                    ex.reason = Exit::None;
                    return true;
                }
            }
            std::memset(buf, 0, n);
            ex.reason = Exit::None;
            return true;
        }
        ex.reason = Exit::Fault; ex.addr = va; ex.imm = w.fault; return false;
    }
    if (w.mmio) {
        if (a == Acc::Store) {
            if (!mem_->write(w.gpa, buf, n)) {
                if (darwin_strict_ && std::getenv("DD_MMIO_TRACE")) {
                    static int mmio_wlogs = 0;
                    if (mmio_wlogs++ < 40)
                        std::fprintf(stderr, "[mmio-miss] gpa=%llx val=%llx n=%zu\n",
                            (unsigned long long)w.gpa, *(const uint64_t*)buf, n);
                }
                ex.reason = Exit::Fault; ex.addr = va; return false;
            }
        } else {
            if (!mem_->read(w.gpa, buf, n)) { ex.reason = Exit::Fault; ex.addr = va; return false; }
        }
        return true;
    }
    if (!w.host) { ex.reason = Exit::Fault; ex.addr = va; return false; }
    if (a == Acc::Store) {
        std::memcpy(w.host, buf, n);
        mem_->note_store(w.gpa, buf, n);
    }
    else std::memcpy(buf, w.host, n);
    if (probe_va && va <= probe_va + 15 && va + n > probe_va) {
        uint64_t v = 0; std::memcpy(&v, buf, n < 8 ? n : 8);
        std::fprintf(stderr, "[probe-data] acc=%d va=%llx gpa=%llx data=%llx\n",
            (int)a, (unsigned long long)va, (unsigned long long)w.gpa,
            (unsigned long long)v);
    }
    return true;
}

} // namespace dd
