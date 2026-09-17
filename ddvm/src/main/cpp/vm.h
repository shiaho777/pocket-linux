#pragma once
#include "cpu.h"
#include "dev.h"
#include "jit.h"
#include "mem.h"
#include "mmu.h"
#include "fdt.h"
#include <atomic>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace dd {

class Vm {
public:
    Vm();
    ~Vm();
    bool create(const Config& cfg);
    void destroy();
    bool load_kernel(const void* data, size_t n, uint64_t entry = 0);
    bool load_kernel_file(const std::string& path);
    bool attach_disk(const std::string& path);
    bool attach_bdif(const std::string& root, const std::string& aux);
    bool boot_disk(size_t max_bytes = 4u << 20);
    bool install_idmap();
    bool install_idmap16k();
    bool start();
    void pause();
    void resume();
    void stop();
    ExitInfo tick(uint32_t budget = 1024);
    State state() const { return state_.load(); }
    void on_uart(UartFn fn);
    void on_frame(FrameFn fn);
    void on_state(StateFn fn);
    void uart_in(const char* s, size_t n);
    std::string uart_take();
    void set_surface(void* win);
    bool snapshot(const std::string& path);
    bool restore(const std::string& path);
    uint64_t insns() const;
    uint64_t jit_hits() const { return jit_ ? jit_->hits() : 0; }
    uint32_t smp() const { return uint32_t(cpus_.size()); }
    bool mmu_on() const;
    void pump_frame();
    void set_jit(bool on);
    void pointer(int32_t x, int32_t y, uint32_t buttons);
    bool load_blob(uint64_t addr, const void* data, size_t n);
    void set_reg(int i, uint64_t v);
    uint64_t reg(int i) const;
    uint64_t pc() const;
    void set_watch(uint64_t pc, uint64_t n = 1);
    void set_watch2(uint64_t pc, uint64_t n = 1);
    bool watch_stop() const;
    void set_mem_watch(uint64_t addr, uint64_t n);
    void set_trace_x29(bool v);
    void set_aic_trace(bool v);
    void dump_trace() const;
    bool peek(uint64_t addr, void* dst, size_t n) const;
    bool linux_setup(const void* initrd, size_t initrd_n);
    bool darwin_setup(const void* kernelcache, size_t n, const char* cmdline,
                      uint32_t width, uint32_t height, uint64_t fb_addr);
    std::string last_boot_error() const { return boot_error_; }
    uint64_t dbg_sys(int which) const;
    // GIC debug word: which=0 pend[26..31]<<6|en[26..31], 1=ctlr|cctlr, 2=pmr
    uint32_t dbg_gic(int which) const;
    // Live TTBR1 translate of a kernel VA → guest PA (~0 on fail).
    uint64_t dbg_translate(uint64_t va) const;
    static constexpr uint64_t PARK = RAM_BASE + 0x3000;
    static constexpr uint64_t MAILBOX = RAM_BASE + 0x2F00;

private:
    Config cfg_{};
    std::unique_ptr<Mem> mem_;
    std::unique_ptr<Jit> jit_;
    std::vector<std::unique_ptr<Mmu>> mmus_;
    std::vector<std::unique_ptr<Cpu>> cpus_;
    Devices dev_;
    std::atomic<State> state_{State::Idle};
    std::atomic<bool> run_{false}, pause_{false};
    std::thread thr_;
    StateFn on_state_;
    FrameFn on_frame_;
    void* window_{};
    std::mutex surf_mu_;
    void set_state(State s);
    std::string boot_error_;
    void loop();
    void park_secondaries();
    void wake_secondaries();
    void blit_surface();
};

} // namespace dd
