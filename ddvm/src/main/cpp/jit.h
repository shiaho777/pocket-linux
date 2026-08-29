#pragma once
#include "dd.h"
#include "mem.h"

namespace dd {

class Cpu;

class Jit {
public:
    explicit Jit(Mem* m);
    ~Jit();
    bool init(size_t bytes = 16u << 20);
    void shutdown();
    void flush();
    ExitInfo run(Cpu* cpu, uint64_t budget);
    bool enabled() const { return ok_; }
    uint64_t hits() const { return hits_; }
    uint64_t misses() const { return misses_; }

    static bool is_unsafe(uint32_t insn);

private:
    struct Block {
        uint64_t gpc{};
        uint8_t* code{};
        uint32_t ninsns{};
    };
    Mem* mem_;
    uint8_t* cache_{};
    size_t cap_{}, used_{};
    bool ok_{}, rwx_{};
    uint64_t hits_{}, misses_{};
    static constexpr size_t BN = 2048;
    Block tab_[BN]{};
    Block* translate(uint64_t gpc);
    static bool unsafe(uint32_t insn);
    static void emit_u32(uint8_t*& p, uint32_t v) { std::memcpy(p, &v, 4); p += 4; }
};

extern "C" void dd_jit_enter(void* code, Regs* regs);

} // namespace dd
