#pragma once
#include <atomic>
#include <cstdint>
#include <cstddef>
#include <cstring>
#include <functional>
#include <string>
#include <vector>

namespace dd {

inline constexpr uint64_t RAM_BASE = 0x80000000ULL;
inline constexpr uint64_t GIC_DIST = 0x08000000ULL;
inline constexpr uint64_t GIC_REDIST = 0x080A0000ULL;
inline constexpr uint64_t UART_BASE = 0x09000000ULL;
inline constexpr uint64_t TIMER_BASE = 0x09020000ULL;
inline constexpr uint64_t FB_CTRL = 0x09030000ULL;
inline constexpr uint64_t FB_MEM = 0x10000000ULL;
inline constexpr uint64_t INPUT_BASE = 0x09040000ULL;
inline constexpr uint64_t VIRTIO0 = 0x0A000000ULL;
inline constexpr uint32_t kUartRxIrq = 33;
inline constexpr uint32_t kVirtioBlkIrq = 34;
inline constexpr uint64_t kPage = 4096;
inline constexpr uint64_t kPageMask = kPage - 1;

enum class State : uint8_t { Idle, Running, Paused, Halted, Error };
enum class Exit : uint8_t {
    None, Hlt, MmioR, MmioW, Svc, Sysreg, Irq, Fault, Shutdown, Inval
};

struct alignas(16) PState {
    uint8_t n{}, z{}, c{}, v{}, el{1}, sp{1}, d{1}, a{1}, i{1}, f{1};
    uint8_t pad_[6]{};
    uint32_t spsr() const {
        return (uint32_t(n) << 31) | (uint32_t(z) << 30) | (uint32_t(c) << 29) |
               (uint32_t(v) << 28) | (uint32_t(d) << 9) | (uint32_t(a) << 8) |
               (uint32_t(i) << 7) | (uint32_t(f) << 6) | (sp ? 1u : 0u) | (el << 2) | 1u;
    }
    void from_spsr(uint32_t s) {
        n = (s >> 31) & 1; z = (s >> 30) & 1; c = (s >> 29) & 1; v = (s >> 28) & 1;
        d = (s >> 9) & 1; a = (s >> 8) & 1; i = (s >> 7) & 1; f = (s >> 6) & 1;
        sp = s & 1; el = (s >> 2) & 3;
    }
    uint64_t nzcv() const {
        return (uint64_t(n) << 31) | (uint64_t(z) << 30) | (uint64_t(c) << 29) | (uint64_t(v) << 28);
    }
    void from_nzcv(uint64_t x) {
        n = (x >> 31) & 1; z = (x >> 30) & 1; c = (x >> 29) & 1; v = (x >> 28) & 1;
    }
};

struct Regs {
    uint64_t x[31]{};
    uint64_t sp{}, pc{};
    PState p{};
    uint64_t sctlr_el1{0x30C50838}, ttbr0_el1{}, ttbr1_el1{}, tcr_el1{};
    uint64_t vbar_el1{}, esr_el1{}, far_el1{}, elr_el1{}, spsr_el1{};
    uint64_t mair_el1{}, tpidr_el0{}, tpidrro_el0{}, tpidr_el1{}, cntkctl_el1{};
    uint64_t par_el1{};
    uint64_t cntv_cval_el0{}, cntv_ctl_el0{}, cntp_cval_el0{}, cntp_ctl_el0{};
    uint64_t cntfrq_el0{24000000};
    uint64_t cntpct{};
    uint64_t sp_el0{}, sp_el1{};
    uint8_t v[32][16]{};
    uint64_t fpcr{}, fpsr{};
};

struct ExitInfo {
    Exit reason{Exit::None};
    uint64_t addr{}, value{};
    uint32_t imm{}, size{1};
    uint8_t rt{};
    bool write{};
};

struct Config {
    uint64_t ram_bytes{512ull << 20};
    uint32_t width{1280};
    uint32_t height{720};
    bool jit{true};
    uint32_t smp{1};
    std::string kernel;
    std::string disk;
};

using UartFn = std::function<void(char)>;
using FrameFn = std::function<void(const uint8_t*, uint32_t, uint32_t, uint32_t)>;
using StateFn = std::function<void(State)>;

} // namespace dd
