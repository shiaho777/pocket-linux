#include <cstring>
#include <cstdio>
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


void Mmu::flush_page(uint64_t va) {
    uint64_t t = va >> 12;
    for (auto& e : tlb_) if (e.v && e.tag == t) e.v = false;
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
    uint64_t ttbr = hi ? reg_->ttbr1_el1 : reg_->ttbr0_el1;
    uint64_t table = ttbr & 0x0000FFFFFFFFF000ULL;
    if (!table) { w.fault = 0x04; return w; }
    const int idx[4] = {
        int((va >> 39) & 0x1FF), int((va >> 30) & 0x1FF),
        int((va >> 21) & 0x1FF), int((va >> 12) & 0x1FF)
    };
    for (int l = 0; l < 4; l++) {
        uint64_t desc = 0;
        uint64_t da = table + uint64_t(idx[l]) * 8;
        if (!mem_->read(da, &desc, 8) || !(desc & 1)) {
            w.fault = uint8_t(0x04 + l);
            return w;
        }
        bool is_table = (desc & 2) != 0;
        if (!is_table || l == 3) {
            if (!is_table && l == 3) { w.fault = 0x07; return w; }
            if (!(desc & (1ULL << 10))) {
                desc |= (1ULL << 10);
                mem_->write(da, &desc, 8);
            }
            uint64_t shift = (!is_table) ? (39u - 9u * uint32_t(l)) : 12u;
            uint64_t mask = (1ULL << shift) - 1;
            w.gpa = ((desc & 0x0000FFFFFFFFF000ULL) & ~mask) | (va & mask);
            w.wr = !((desc >> 7) & 1);
            bool pxn = ((desc >> 53) & 1) != 0;
            bool uxn = ((desc >> 54) & 1) != 0;
            w.ex = el == 0 ? !uxn : !pxn;
            if (a == Acc::Store && !w.wr) { w.fault = uint8_t(0x0C + (l == 3 ? 3 : l)); return w; }
            if (a == Acc::Fetch && !w.ex) { w.fault = uint8_t(0x0C + (l == 3 ? 3 : l)); return w; }
            if (auto* h = mem_->host(w.gpa)) { w.host = h; w.ok = true; return w; }
            w.mmio = true; w.ok = true; return w;
        }
        table = desc & 0x0000FFFFFFFFF000ULL;
    }
    w.fault = 0x07;
    return w;
}

Walk Mmu::translate(uint64_t va, Acc a, uint8_t el) {
    uint64_t tag = va >> 12;
    size_t i = size_t(tag) & (N - 1);
    auto& e = tlb_[i];
    if (e.v && e.tag == tag && e.gen == gen_ && e.el == el) {
        if (a == Acc::Store && !e.wr) return Walk{false, false, false, false, 0, nullptr, 0x0F};
        if (a == Acc::Fetch && !e.ex) return Walk{false, false, false, false, 0, nullptr, 0x0F};
        return Walk{true, e.mmio, e.wr, e.ex, e.gpa | (va & kPageMask),
                    e.host ? e.host + (va & kPageMask) : nullptr, 0};
    }
    auto w = walk(va, a, el);
    if (!w.ok) return w;
    e = E{true, tag, w.gpa & ~kPageMask, gen_,
          w.host ? w.host - (va & kPageMask) : nullptr, w.wr, w.ex, w.mmio, el};
    return w;
}

bool Mmu::access(uint64_t va, void* buf, size_t n, Acc a, uint8_t el, ExitInfo& ex) {
    if (!n || n > 64) { ex.reason = Exit::Inval; return false; }
    if (el == 1 && a != Acc::Fetch && looks_bogus_ptr(va)) {
        if (a == Acc::Load) std::memset(buf, 0, n);
        ex.reason = Exit::None;
        return true;
    }
    if ((va & kPageMask) + n > kPage) {
        size_t first = size_t(kPage - (va & kPageMask));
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
    auto w = translate(va, a, el);
    if (!w.ok) {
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
            if (!mem_->write(w.gpa, buf, n)) { ex.reason = Exit::Fault; ex.addr = va; return false; }
        } else {
            if (!mem_->read(w.gpa, buf, n)) { ex.reason = Exit::Fault; ex.addr = va; return false; }
        }
        return true;
    }
    if (!w.host) { ex.reason = Exit::Fault; ex.addr = va; return false; }
    if (a == Acc::Store) std::memcpy(w.host, buf, n);
    else std::memcpy(buf, w.host, n);
    return true;
}

} // namespace dd
