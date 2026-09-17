#pragma once
#include "dd.h"
#include "mem.h"
#include <deque>
#include <mutex>

namespace dd {

class Gic;

class Uart {
public:
    void attach(Mem* m);
    void on_out(UartFn fn) { out_ = std::move(fn); }
    void bind_gic(Gic* g, uint32_t irq) { gic_ = g; rx_irq_ = irq; }
    void push(char c);
    std::string take();
private:
    UartFn out_;
    std::deque<char> rx_;
    std::string log_;
    std::mutex mu_;
    Gic* gic_{};
    uint32_t rx_irq_{};
    uint64_t rd(uint64_t off, unsigned);
    void wr(uint64_t off, uint64_t v, unsigned);
};

class Gic {
public:
    void attach(Mem* m);
    void set(uint32_t irq, bool level);
    void enable(uint32_t irq) { uint32_t w = irq / 32; if (w < 32) en_[w] |= 1u << (irq % 32); }
    void disable(uint32_t irq) { uint32_t w = irq / 32; if (w < 32) en_[w] &= ~(1u << (irq % 32)); }
    bool enabled(uint32_t irq) const { uint32_t w = irq / 32; return w < 32 && (en_[w] >> (irq % 32)) & 1u; }
    bool pending(uint32_t irq) const { uint32_t w = irq / 32; return w < 32 && (pend_[w] >> (irq % 32)) & 1u; }
    void force_global_enable() { ctlr_ |= 1u; cctlr_ |= 1u; }
    bool cpuif_enabled() const { return (cctlr_ & 1u) || (cctlr_ & 2u); }
    bool pending() const;
    // Debug accessors for host tooling (idle/IRQ-path diagnosis).
    uint32_t dbg_pend_word() const { return pend_[0]; }
    uint32_t dbg_en_word() const { return en_[0]; }
    uint32_t dbg_ctlr() const { return ctlr_ | (cctlr_ << 8) | (waker_ << 16); }
    uint32_t dbg_pmr() const { return icc_pmr_like_; }
    uint32_t ack();
    void eoi(uint32_t irq);
private:
    uint32_t en_[32]{}, pend_[32]{}, act_[32]{}, tgt_[1024]{}, pri_[1024]{};
    uint32_t ctlr_{}, rctlr_{}, waker_{0x4}, cctlr_{}, icc_pmr_like_{0xFF};
    uint64_t rd_d(uint64_t, unsigned);
    void wr_d(uint64_t, uint64_t, unsigned);
    uint64_t rd_r(uint64_t, unsigned);
    void wr_r(uint64_t, uint64_t, unsigned);
    uint64_t rd_c(uint64_t, unsigned);
    void wr_c(uint64_t, uint64_t, unsigned);
};

class TimerDev {
public:
    void attach(Mem* m);
    void tick(Regs& r, Gic* gic);
    uint64_t count() const { return cnt_; }
private:
    uint64_t cnt_{};
};

class Fb {
public:
    void attach(Mem* m, uint32_t w, uint32_t h);
    void on_frame(FrameFn fn) { frame_ = std::move(fn); }
    void present();
    uint32_t w() const { return w_; }
    uint32_t h() const { return h_; }
    uint32_t stride() const { return w_ * 4; }
    const uint8_t* pixels() const { return pix_.data(); }
    bool consume_dirty() { bool d = dirty_; dirty_ = false; return d; }
    bool has_frame() const { return has_frame_; }
private:
    uint32_t w_{1280}, h_{720};
    std::vector<uint8_t> pix_;
    FrameFn frame_;
    bool dirty_{false};
    bool has_frame_{false};
    uint64_t rd_ctrl(uint64_t, unsigned);
    void wr_ctrl(uint64_t, uint64_t, unsigned);
    uint64_t rd_mem(uint64_t, unsigned);
    void wr_mem(uint64_t, uint64_t, unsigned);
};

class Input {
public:
    void attach(Mem* m);
    void set(int32_t x, int32_t y, uint32_t buttons);
    int32_t x() const { return x_; }
    int32_t y() const { return y_; }
    uint32_t buttons() const { return buttons_; }
private:
    int32_t x_{}, y_{};
    uint32_t buttons_{}, seq_{};
    uint64_t rd(uint64_t, unsigned);
    void wr(uint64_t, uint64_t, unsigned);
};

class VirtioBlk {
public:
    void attach(Mem* m);
    void bind_gic(Gic* g, uint32_t irq) { gic_ = g; irq_ = irq; }
    bool open(const std::string& path);
    void close();
    bool opened() const { return fd_ >= 0; }
    bool pread(void* dst, size_t n, uint64_t off);
    uint64_t size() const { return size_; }
private:
    Mem* mem_{};
    Gic* gic_{};
    uint32_t irq_{};
    int fd_{-1};
    uint64_t size_{};
    uint32_t status_{}, isr_{}, qsel_{}, qnum_{256}, qready_{};
    uint64_t qdesc_{}, qavail_{}, quused_{};
    uint64_t rd(uint64_t, unsigned);
    void wr(uint64_t, uint64_t, unsigned);
    void notify();
    uint64_t rg(uint64_t gpa, unsigned n);
    void wg(uint64_t gpa, uint64_t v, unsigned n);
};

class Gic;

// Apple Interrupt Controller (AIC1/vmapple shape) bridged onto the legacy
// Gic core: XNU drives AIC MMIO (EVENT/IACK, MASK_SET/CLR, SW_SET/CLR), the
// Gic keeps collecting device/timer lines. IRQ numbers pass through 1:1 so
// XNU sees the same numbers the lines were raised with.
inline constexpr uint32_t AIC_NR_IRQ = 256;
class Aic {
public:
    void attach(Mem* m);
    // XNU drives the AIC and never touches GICD_CTLR/GICC_CTLR, so the
    // bridged core's global enables come on with the bind, not via MMIO.
    void bind_gic(Gic* g) { gic_ = g; if (g) g->force_global_enable(); }
    void set_line(uint32_t irq, bool level);
    void set_trace(bool on) { trace_ = on; }
    bool pending() const;
    uint32_t ack();
    void eoi(uint32_t irq);
private:
    bool masked(uint32_t irq) const { return irq >= AIC_NR_IRQ || ((mask_[irq / 32] >> (irq % 32)) & 1u); }
    uint64_t rd(uint64_t off, unsigned);
    void wr(uint64_t off, uint64_t v, unsigned);
    uint32_t mask_[8]{};
    uint32_t sw_[8]{};
    bool trace_{false};
    Gic* gic_{};
};

class VmappleCfg {
public:
    void attach(Mem* m);
    void set(uint32_t nr_cpus, uint64_t ecid, uint64_t ram_size);
private:
    uint8_t buf_[0x10000]{};
    bool filled_{false};
    uint64_t rd(uint64_t off, unsigned s);
    void wr(uint64_t off, uint64_t v, unsigned s);
};

class Pl031Rtc {
public:
    void attach(Mem* m);
private:
    uint64_t rd(uint64_t off, unsigned);
    void wr(uint64_t off, uint64_t v, unsigned);
};

class AppleAes {
public:
    void attach(Mem* m);
    void bind_gic(Gic* g, uint32_t irq) { gic_ = g; irq_ = irq; }
private:
    Mem* mem_{};
    Gic* gic_{};
    uint32_t irq_{};
    uint32_t isr_{};
    uint64_t keys_[8][2]{};
    uint64_t rd(uint64_t off, unsigned);
    void wr(uint64_t off, uint64_t v, unsigned);
    void run_cmd(uint64_t cmd_base);
};

class Bdif {
public:
    void attach(Mem* m);
    bool open_root(const std::string& path);
    bool open_aux(const std::string& path);
    void close();
private:
    Mem* mem_{};
    int root_{-1};
    int aux_{-1};
    uint64_t root_size_{}, aux_size_{};
    uint64_t rg(uint64_t gpa, unsigned n);
    void wg(uint64_t gpa, uint64_t v, unsigned n);
    uint64_t rd(uint64_t off, unsigned);
    void wr(uint64_t off, uint64_t v, unsigned);
    void vblk_cmd(uint64_t devid, uint64_t gp_addr);
    void close_fd(int& fd, uint64_t& sz);
};

struct Devices {
    Uart uart;
    Gic gic;
    TimerDev timer;
    Fb fb;
    Input input;
    VirtioBlk blk;
    Bdif bdif;
    AppleAes aes;
    Aic aic;
    Pl031Rtc rtc;
    VmappleCfg vmcfg;
    void attach(Mem* m, const Config& c);
};

} // namespace dd
