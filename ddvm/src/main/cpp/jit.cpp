#include "jit.h"
#include "cpu.h"
#include <sys/mman.h>
#if defined(__ANDROID__)
#include <sys/syscall.h>
#include <unistd.h>
#endif

namespace dd {

Jit::Jit(Mem* m) : mem_(m) {}
Jit::~Jit() { shutdown(); }

bool Jit::init(size_t bytes) {
    shutdown();
#if !defined(__aarch64__)
    (void)bytes;
    ok_ = false;
    return false;
#elif defined(__APPLE__) && !defined(__ANDROID__)
    (void)bytes;
    ok_ = false;
    return false;
#else
    cap_ = bytes;
    cache_ = static_cast<uint8_t*>(mmap(nullptr, cap_, PROT_READ | PROT_WRITE,
                                        MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (cache_ == MAP_FAILED) { cache_ = nullptr; return false; }
    if (mprotect(cache_, cap_, PROT_READ | PROT_WRITE | PROT_EXEC) == 0) rwx_ = true;
    else if (mprotect(cache_, cap_, PROT_READ | PROT_EXEC) != 0) {
        munmap(cache_, cap_); cache_ = nullptr; return false;
    }
    ok_ = true;
    return true;
#endif
}

void Jit::shutdown() {
    if (cache_) { munmap(cache_, cap_); cache_ = nullptr; }
    used_ = cap_ = 0; ok_ = false; hits_ = misses_ = 0;
    for (auto& b : tab_) b = {};
}

void Jit::flush() {
    used_ = 0;
    for (auto& b : tab_) b = {};
    if (cache_ && !rwx_) mprotect(cache_, cap_, PROT_READ | PROT_WRITE);
}

bool Jit::is_unsafe(uint32_t insn) {
    if ((insn & 0xFFE0001F) == 0xD4000001) return true;
    if ((insn & 0xFFE0001F) == 0xD4000002) return true;
    if ((insn & 0xFFE0001F) == 0xD4000003) return true;
    if ((insn & 0xFFE0001F) == 0xD4200000) return true;
    if ((insn & 0xFFE0001F) == 0xD4400000) return true;
    if ((insn & 0xFFE00000) == 0xD4800000) return true;
    if (insn == 0xD503207F) return true;
    if ((insn & 0xFFF00000) == 0xD5100000) return true;
    if ((insn & 0xFFF00000) == 0xD5300000) return true;
    if ((insn & 0xFFF80000) == 0xD5080000) return true;
    if ((insn & 0xFFF80000) == 0xD5280000) return true;
    if ((insn & 0xFC000000) == 0x14000000) return true;
    if ((insn & 0xFC000000) == 0x94000000) return true;
    if ((insn & 0xFF000000) == 0x54000000) return true;
    if ((insn & 0x7E000000) == 0x34000000) return true;
    if ((insn & 0x7E000000) == 0x36000000) return true;
    if ((insn & 0xFE000000) == 0xD6000000) return true;
    if ((insn & 0x1F000000) == 0x10000000) return true;
    if ((insn & 0xFF000000) == 0x18000000) return true;
    if ((insn & 0xFF000000) == 0x98000000) return true;
    if ((insn & 0x3B000000) == 0x38000000) return true;
    if ((insn & 0x3B000000) == 0x39000000) return true;
    if ((insn & 0x3B000000) == 0x28000000) return true;
    if ((insn & 0x3B000000) == 0x29000000) return true;
    if ((insn & 0x3B000000) == 0x78000000) return true;
    if ((insn & 0x3B000000) == 0x79000000) return true;
    if ((insn & 0x3B000000) == 0xB8000000) return true;
    if ((insn & 0x3B000000) == 0xB9000000) return true;
    if ((insn & 0x3B000000) == 0xF8000000) return true;
    if ((insn & 0x3B000000) == 0xF9000000) return true;
    if ((insn & 0x3B000000) == 0x08000000) return true;
    if ((insn & 0x3B000000) == 0x09000000) return true;
    // PAC family: a native PACIASP would sign the trampoline's x30 and the
    // block terminator (BR x30) would then jump into the weeds. 0xDAC1 is the
    // DP space (PAC*/AUT*/XPAC*), 0x9AC23 the PACGA group, 0xD5032 the
    // hint-space variants (PACIASP/AUTIAZ/XPACLRI/...1716).
    if ((insn & 0xFFFF0000) == 0xDAC10000) return true;
    if ((insn & 0xFFFF3C00) == 0x9AC23000) return true;
    if ((insn & 0xFFFFF3BF) == 0xD503239F) return true;
    if ((insn & 0xFFFFF3DF) == 0xD503219F) return true;
    if (insn == 0xD50320FF) return true;
    uint8_t g = (insn >> 25) & 0xF;
    if (g == 0x7 || g == 0xE || g == 0xF) return true;
    uint8_t rd = insn & 0x1F, rn = (insn >> 5) & 0x1F, rm = (insn >> 16) & 0x1F;
    if (rd == 16 || rn == 16 || rm == 16) return true;
    if (rd == 30 || rn == 30 || rm == 30) return true;
    if ((rd == 31 || rn == 31) &&
        ((insn & 0x1F000000) == 0x11000000 || (insn & 0x1F000000) == 0x0B000000))
        return true;
    return false;
}

Jit::Block* Jit::translate(uint64_t gpc) {
    size_t idx = size_t(gpc >> 2) & (BN - 1);
    if (tab_[idx].code && tab_[idx].gpc == gpc) { hits_++; return &tab_[idx]; }
    misses_++;
    if (!cache_) {
        tab_[idx] = Block{gpc, nullptr, 0};
        return &tab_[idx];
    }
    if (used_ + 512 > cap_) flush();
    if (!rwx_) mprotect(cache_, cap_, PROT_READ | PROT_WRITE);
    uint8_t* start = cache_ + used_;
    uint8_t* p = start;
    uint64_t pc = gpc;
    uint32_t n = 0;
    for (; n < 48; n++) {
        auto* host = mem_->host(pc);
        if (!host) break;
        uint32_t insn = 0;
        std::memcpy(&insn, host, 4);
        if (is_unsafe(insn)) break;
        emit_u32(p, insn);
        pc += 4;
    }
    if (n == 0) {
        tab_[idx] = Block{gpc, nullptr, 0};
        return &tab_[idx];
    }
    emit_u32(p, 0xD61F03C0);
    used_ = size_t(p - cache_);
    if (!rwx_) mprotect(cache_, cap_, PROT_READ | PROT_EXEC);
    tab_[idx] = Block{gpc, start, n};
    return &tab_[idx];
}

#if !defined(__aarch64__)
ExitInfo Jit::run(Cpu* cpu, uint64_t budget) {
    (void)cpu;
    (void)budget;
    ExitInfo e{};
    e.reason = Exit::Inval;
    return e;
}
#else
ExitInfo Jit::run(Cpu* cpu, uint64_t budget) {
    ExitInfo e{};
    if (!ok_ || !cpu || !cache_) { e.reason = Exit::Inval; return e; }
    uint64_t left = budget;
    while (left) {
        auto* b = translate(cpu->regs().pc);
        if (!b || !b->code || b->ninsns == 0) {
            e.reason = Exit::Inval;
            return e;
        }
        dd_jit_enter(b->code, &cpu->regs());
        cpu->regs().pc += uint64_t(b->ninsns) * 4;
        cpu->add_insns(b->ninsns);
        left = left > b->ninsns ? left - b->ninsns : 0;
    }
    return e;
}
#endif

} // namespace dd
