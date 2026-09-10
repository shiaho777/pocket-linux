#include "dev.h"
#include <ctime>
#include <cstdio>
#include <fcntl.h>
#include <unistd.h>

namespace dd {

void Uart::attach(Mem* m) {
    m->mmio(UART_BASE, 0x1000,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "uart");
    m->mmio(0x20010000ULL, 0x1000,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "uart-vmapple");
}
uint64_t Uart::rd(uint64_t off, unsigned) {
    if (off == 0x00) {
        std::lock_guard<std::mutex> g(mu_);
        bool was = !rx_.empty();
        if (rx_.empty()) return 0;
        char c = rx_.front(); rx_.pop_front();
        if (was && rx_.empty() && gic_ && rx_irq_) gic_->set(rx_irq_, false);
        return uint8_t(c);
    }
    if (off == 0x18) {
        std::lock_guard<std::mutex> g(mu_);
        return rx_.empty() ? 0x90u | 0x10u : 0x90u;
    }
    return 0;
}
void Uart::wr(uint64_t off, uint64_t v, unsigned) {
if (off != 0x00) return;
    char c = char(v & 0xFF);
    { std::lock_guard<std::mutex> g(mu_); log_.push_back(c); }
    if (out_) out_(c);
}
void Uart::push(char c) {
    bool now;
    { std::lock_guard<std::mutex> g(mu_); rx_.push_back(c); now = true; }
    if (gic_ && rx_irq_) gic_->set(rx_irq_, true);
}
std::string Uart::take() {
    std::lock_guard<std::mutex> g(mu_);
    std::string s = std::move(log_);
    log_.clear();
    return s;
}

void Gic::attach(Mem* m) {
    m->mmio(GIC_DIST, 0x10000,
            [this](uint64_t o, unsigned s) { return rd_d(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr_d(o, v, s); }, "gicd");
    m->mmio(GIC_REDIST, 0x20000,
            [this](uint64_t o, unsigned s) { return rd_r(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr_r(o, v, s); }, "gicr");
    m->mmio(0x08010000ULL, 0x10000,
            [this](uint64_t o, unsigned s) { return rd_c(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr_c(o, v, s); }, "gicc");
}
void Gic::set(uint32_t irq, bool level) {
    uint32_t w = irq / 32, b = irq % 32;
    if (w >= 32) return;
    if (level) pend_[w] |= 1u << b; else pend_[w] &= ~(1u << b);
}
bool Gic::pending() const {
    if (!(ctlr_ & 1u) && !(ctlr_ & 2u)) return false;
    if (!(cctlr_ & 1u) && !(cctlr_ & 2u)) return false;
    for (uint32_t irq = 0; irq < 1024; irq++) {
        uint32_t w = irq / 32, b = irq % 32;
        if (!((pend_[w] & en_[w]) & (1u << b))) continue;
        if (irq >= 32) {
            uint32_t tg = tgt_[irq] ? tgt_[irq] : 0x01u;
            if (!(tg & 1u)) continue;
        }
        if (pri_[irq] > icc_pmr_like_) continue;
        return true;
    }
    return false;
}
uint32_t Gic::ack() {
    for (uint32_t irq = 0; irq < 1024; irq++) {
        uint32_t w = irq / 32, b = irq % 32;
        if (w >= 32) break;
        if (!((pend_[w] & en_[w]) & (1u << b))) continue;
        if (irq >= 32) {
            uint32_t tg = tgt_[irq] ? tgt_[irq] : 0x01u;
            if (!(tg & 1u)) continue;
        }
        if (pri_[irq] > icc_pmr_like_) continue;
        pend_[w] &= ~(1u << b);
        act_[w] |= 1u << b;
        return irq;
    }
    return 1023;
}
void Gic::eoi(uint32_t irq) {
    if (irq >= 1024) return;
    uint32_t w = irq / 32, b = irq % 32;
    act_[w] &= ~(1u << b);
}
uint64_t Gic::rd_d(uint64_t off, unsigned) {
    if (off == 0x000) return ctlr_;
    if (off == 0x004) return 0x0000001F;
    if (off == 0x008) return 0x0200043B;
    if (off >= 0x100 && off < 0x180) return en_[(off - 0x100) / 4];
    if (off >= 0x180 && off < 0x200) return 0;
    if (off >= 0x200 && off < 0x280) return pend_[(off - 0x200) / 4];
    if (off >= 0x280 && off < 0x300) return 0;
    if (off >= 0x300 && off < 0x380) return act_[(off - 0x300) / 4];
    if (off >= 0x400 && off < 0x800) {
        uint32_t i = uint32_t((off - 0x400) & ~3ull);
        uint32_t b = 0;
        for (int k = 0; k < 4; k++) b |= uint32_t(pri_[i + k] & 0xFF) << (8 * k);
        return b;
    }
    if (off >= 0x800 && off < 0xC00) {
        uint32_t i = uint32_t((off - 0x800) & ~3ull);
        uint32_t b = 0;
        for (int k = 0; k < 4; k++) {
            uint32_t t = tgt_[i + k] ? tgt_[i + k] : (i + k < 32 ? 0x01u : 0u);
            b |= (t & 0xFF) << (8 * k);
        }
        return b;
    }
    if (off >= 0xC00 && off < 0xD00) return 0;
    if (off == 0xFFE0) return 0x44;
    if (off == 0xFFE4) return 0x00;
    if (off == 0xFFE8) return 0x2B;
    if (off == 0xFFEC) return 0x00;
    if (off == 0xFFF0) return 0x0D;
    if (off == 0xFFF4) return 0xF0;
    if (off == 0xFFF8) return 0x05;
    if (off == 0xFFFC) return 0xB1;
    return 0;
}
void Gic::wr_d(uint64_t off, uint64_t v, unsigned) {
    if (off == 0x000) { ctlr_ = uint32_t(v); return; }
    if (off >= 0x100 && off < 0x180) en_[(off - 0x100) / 4] |= uint32_t(v);
    if (off >= 0x180 && off < 0x200) en_[(off - 0x180) / 4] &= ~uint32_t(v);
    if (off >= 0x200 && off < 0x280) pend_[(off - 0x200) / 4] |= uint32_t(v);
    if (off >= 0x280 && off < 0x300) pend_[(off - 0x280) / 4] &= ~uint32_t(v);
    if (off >= 0x400 && off < 0x800) {
        uint32_t i = uint32_t((off - 0x400) & ~3ull);
        for (int k = 0; k < 4; k++) pri_[i + k] = (uint32_t(v) >> (8 * k)) & 0xFF;
        return;
    }
    if (off >= 0x800 && off < 0xC00) {
        uint32_t i = uint32_t((off - 0x800) & ~3ull);
        for (int k = 0; k < 4; k++) {
            if (i + k >= 32) tgt_[i + k] = (uint32_t(v) >> (8 * k)) & 0xFF;
        }
        return;
    }
    if (off == 0xF00) {
        uint32_t sgi = uint32_t(v) & 0xF;
        uint32_t tgt = (uint32_t(v) >> 16) & 0xFF;
        uint32_t filt = (uint32_t(v) >> 24) & 3;
        if (filt == 0 && !(tgt & 1)) return;
        if (filt == 1) return;
        pend_[0] |= 1u << sgi;
        return;
    }
}
uint64_t Gic::rd_r(uint64_t off, unsigned) {
    if (off == 0x000) return rctlr_;
    if (off == 0x004) return 0x00000000;
    if (off == 0x008) return 0x00000001;
    if (off == 0x014) return (waker_ & 0x4) ? 0x4 : 0;
    if (off == 0xFFE8) return 0x30;
    if (off == 0xFFE0) return 0x44;
    if (off == 0xFFF0) return 0x0D;
    if (off == 0xFFF4) return 0xF0;
    if (off == 0xFFF8) return 0x05;
    if (off == 0xFFFC) return 0xB1;
    if (off >= 0x10000) return rd_r(off - 0x10000, 0);
    return 0;
}
void Gic::wr_r(uint64_t off, uint64_t v, unsigned) {
    if (off == 0x000) { rctlr_ = uint32_t(v); return; }
    if (off == 0x014) {
        waker_ = uint32_t(v);
        if (!(waker_ & 0x2)) waker_ &= ~0x4u;
        else waker_ |= 0x4u;
        return;
    }
    if (off >= 0x10100 && off < 0x10120) {
        // SGI/PPI frame ISENABLER0 — write-1-to-set. XNU's pe_init_fiq
        // enables PPI 27 (vTimer) here; without it the timer interrupt
        // never reaches pending().
        en_[(off - 0x10100) / 4] |= uint32_t(v);
        return;
    }
    if (off >= 0x10000) wr_r(off - 0x10000, v, 0);
}

uint64_t Gic::rd_c(uint64_t off, unsigned) {
    if (off == 0x00) return cctlr_;
    if (off == 0x04) return icc_pmr_like_;
    if (off == 0x0C) return ack();
    if (off == 0x10) return ack();
    if (off == 0x14) return 0xFF;
    if (off == 0x18) return 0;
    if (off == 0x1C) return pending() ? 0x80u : 0;
    return 0;
}
void Gic::wr_c(uint64_t off, uint64_t v, unsigned) {
    if (off == 0x00) { cctlr_ = uint32_t(v); return; }
    if (off == 0x04) { icc_pmr_like_ = uint32_t(v) & 0xFF; return; }
    if (off == 0x10) { eoi(uint32_t(v)); return; }
    if (off == 0x1000) return;
}
void TimerDev::attach(Mem* m) {
    m->mmio(TIMER_BASE, 0x1000,
            [](uint64_t off, unsigned) {
                if (std::getenv("DD_TIMER_TRACE"))
                    std::fprintf(stderr, "[timer-read] off=%llx\n", (unsigned long long)off);
                return 0;
            },
            [](uint64_t off, uint64_t val, unsigned sz) {
                if (std::getenv("DD_TIMER_TRACE"))
                    std::fprintf(stderr, "[timer-write] off=%llx val=%llx sz=%u\n",
                        (unsigned long long)off, (unsigned long long)val, sz);
            }, "timer");
}
void TimerDev::tick(Regs& r, Gic* gic) {
    if (r.cntpct > cnt_) cnt_ = r.cntpct;
    // Do NOT push cntpct forward here — Cpu owns the clock (lazy per-instruction
    // advance); this tick only recomputes line levels from the current time.
    if (!gic) return;
    bool pen = (r.cntp_ctl_el0 & 1) != 0;
    bool pmask = (r.cntp_ctl_el0 & 2) != 0;
    bool pfire = pen && !pmask && r.cntpct >= r.cntp_cval_el0;
    gic->set(30, pfire);
    gic->set(29, pfire);
    bool ven = (r.cntv_ctl_el0 & 1) != 0;
    bool vmask = (r.cntv_ctl_el0 & 2) != 0;
    bool vfire = ven && !vmask && r.cntpct >= r.cntv_cval_el0;
    gic->set(27, vfire);
}

void Fb::attach(Mem* m, uint32_t w, uint32_t h) {
    w_ = w; h_ = h;
    pix_.assign(size_t(w_) * h_ * 4, 0x12);
    dirty_ = false;
    has_frame_ = false;
    m->mmio(FB_CTRL, 0x1000,
            [this](uint64_t o, unsigned s) { return rd_ctrl(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr_ctrl(o, v, s); }, "fb");
    m->mmio(FB_MEM, pix_.size(),
            [this](uint64_t o, unsigned s) { return rd_mem(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr_mem(o, v, s); }, "fbmem");
}
uint64_t Fb::rd_ctrl(uint64_t off, unsigned) {
    switch (off) {
    case 0: return w_; case 4: return h_; case 8: return stride(); case 0xC: return FB_MEM;
    default: return 0;
    }
}
void Fb::wr_ctrl(uint64_t off, uint64_t v, unsigned) { if (off == 0x10 && (v & 1)) present(); }
uint64_t Fb::rd_mem(uint64_t off, unsigned s) {
    if (off + s > pix_.size()) return 0;
    uint64_t v = 0; std::memcpy(&v, pix_.data() + off, s); return v;
}
void Fb::wr_mem(uint64_t off, uint64_t v, unsigned s) {
    if (off + s > pix_.size()) return;
    std::memcpy(pix_.data() + off, &v, s);
    dirty_ = true;
}
void Fb::present() {
    if (pix_.empty()) return;
    dirty_ = true;
    has_frame_ = true;
    if (frame_) frame_(pix_.data(), w_, h_, stride());
}

void VirtioBlk::attach(Mem* m) {
    mem_ = m;
    m->mmio(VIRTIO0, 0x200,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "virtio-blk");
}
bool VirtioBlk::open(const std::string& path) {
    close();
    if (path.empty()) return false;
    fd_ = ::open(path.c_str(), O_RDWR);
    if (fd_ < 0) fd_ = ::open(path.c_str(), O_RDONLY);
    if (fd_ < 0) return false;
    size_ = uint64_t(lseek(fd_, 0, SEEK_END));
    lseek(fd_, 0, SEEK_SET);
    return true;
}
void VirtioBlk::close() {
    if (fd_ >= 0) { ::close(fd_); fd_ = -1; }
    size_ = 0;
}
bool VirtioBlk::pread(void* dst, size_t n, uint64_t off) {
    if (fd_ < 0 || !dst || !n) return false;
    if (off >= size_) { std::memset(dst, 0, n); return true; }
    size_t got = 0;
    while (got < n) {
        auto r = ::pread(fd_, static_cast<uint8_t*>(dst) + got, n - got, off_t(off + got));
        if (r <= 0) { std::memset(static_cast<uint8_t*>(dst) + got, 0, n - got); break; }
        got += size_t(r);
    }
    return true;
}
uint64_t VirtioBlk::rg(uint64_t gpa, unsigned n) {
    uint64_t v = 0; if (mem_) mem_->read(gpa, &v, n); return v;
}
void VirtioBlk::wg(uint64_t gpa, uint64_t v, unsigned n) {
    if (mem_) mem_->write(gpa, &v, n);
}
uint64_t VirtioBlk::rd(uint64_t off, unsigned) {
    switch (off) {
    case 0x00: return 0x74726976;
    case 0x04: return 2;
    case 0x08: return 2;
    case 0x10: return 0x1;
    case 0x34: return qnum_;
    case 0x44: return qready_;
    case 0x60: return isr_;
    case 0x70: return status_;
    case 0x100: return size_ / 512;
    default: return 0;
    }
}
void VirtioBlk::wr(uint64_t off, uint64_t v, unsigned) {
    switch (off) {
    case 0x14: break;
    case 0x20: break;
    case 0x30: qsel_ = uint32_t(v); break;
    case 0x38: qnum_ = uint32_t(v); break;
    case 0x44: qready_ = uint32_t(v); break;
    case 0x50: notify(); break;
    case 0x64: isr_ &= ~uint32_t(v); if (!(isr_ & 1) && gic_ && irq_) gic_->set(irq_, false); break;
    case 0x70: status_ = uint32_t(v); break;
    case 0x80: qdesc_ = (qdesc_ & ~0xFFFFFFFFull) | (v & 0xFFFFFFFF); break;
    case 0x84: qdesc_ = (qdesc_ & 0xFFFFFFFF) | (v << 32); break;
    case 0x90: qavail_ = (qavail_ & ~0xFFFFFFFFull) | (v & 0xFFFFFFFF); break;
    case 0x94: qavail_ = (qavail_ & 0xFFFFFFFF) | (v << 32); break;
    case 0xA0: quused_ = (quused_ & ~0xFFFFFFFFull) | (v & 0xFFFFFFFF); break;
    case 0xA4: quused_ = (quused_ & 0xFFFFFFFF) | (v << 32); break;
    default: break;
    }
}
void VirtioBlk::notify() {
    if (!mem_ || fd_ < 0 || !qready_ || !qdesc_ || !qavail_ || !quused_) return;
    uint16_t avail_idx = uint16_t(rg(qavail_ + 2, 2));
    uint16_t used_idx = uint16_t(rg(quused_ + 2, 2));
    while (used_idx != avail_idx) {
        uint16_t slot = uint16_t(rg(qavail_ + 4 + (used_idx % qnum_) * 2, 2));
        uint64_t d0 = qdesc_ + uint64_t(slot) * 16;
        uint64_t addr0 = rg(d0, 8);
        uint32_t len0 = uint32_t(rg(d0 + 8, 4));
        uint16_t flags0 = uint16_t(rg(d0 + 12, 2));
        uint16_t next0 = uint16_t(rg(d0 + 14, 2));
        if (len0 < 16) break;
        uint32_t type = uint32_t(rg(addr0, 4));
        uint64_t sector = rg(addr0 + 8, 8);
        uint64_t d1 = qdesc_ + uint64_t(next0) * 16;
        uint64_t data = rg(d1, 8);
        uint32_t dlen = uint32_t(rg(d1 + 8, 4));
        uint16_t flags1 = uint16_t(rg(d1 + 12, 2));
        uint16_t next1 = uint16_t(rg(d1 + 14, 2));
        std::vector<uint8_t> buf(dlen);
        if (type == 0) {
            lseek(fd_, off_t(sector * 512), SEEK_SET);
            auto n = ::read(fd_, buf.data(), dlen);
            if (n < 0) n = 0;
            if (size_t(n) < dlen) std::memset(buf.data() + n, 0, dlen - size_t(n));
            mem_->write(data, buf.data(), dlen);
        } else if (type == 1) {
            mem_->read(data, buf.data(), dlen);
            lseek(fd_, off_t(sector * 512), SEEK_SET);
            ::write(fd_, buf.data(), dlen);
        }
        uint64_t d2 = qdesc_ + uint64_t(next1) * 16;
        uint64_t st = rg(d2, 8);
        uint8_t ok = 0;
        mem_->write(st, &ok, 1);
        uint64_t ue = quused_ + 4 + (used_idx % qnum_) * 8;
        wg(ue, slot, 4);
        wg(ue + 4, len0 + dlen + 1, 4);
        used_idx++;
        wg(quused_ + 2, used_idx, 2);
        isr_ |= 1;
        if (gic_ && irq_) gic_->set(irq_, true);
        (void)flags0; (void)flags1;
    }
}


void Input::attach(Mem* m) {
    m->mmio(INPUT_BASE, 0x1000,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "input");
}
void Input::set(int32_t x, int32_t y, uint32_t buttons) {
    x_ = x; y_ = y; buttons_ = buttons; seq_++;
}
uint64_t Input::rd(uint64_t off, unsigned) {
    switch (off) {
    case 0: return 0xDD01;
    case 4: return uint32_t(x_);
    case 8: return uint32_t(y_);
    case 0xC: return buttons_;
    case 0x10: return seq_;
    default: return 0;
    }
}
void Input::wr(uint64_t, uint64_t, unsigned) {}

static constexpr uint64_t BDIF_BASE = 0x0A100000ULL;
static constexpr uint64_t BDIF_SIZE = 0x200000ULL;
static constexpr uint64_t BDIF_DEVID_ROOT = 0x00000000ULL;
static constexpr uint64_t BDIF_DEVID_AUX = 0x00010000ULL;
static constexpr uint32_t BDIF_REG_STATUS = 0x0;
static constexpr uint32_t BDIF_REG_CFG = 0x4;
static constexpr uint32_t BDIF_REG_UNK1 = 0x8;
static constexpr uint32_t BDIF_REG_BUSY = 0x10;
static constexpr uint32_t BDIF_REG_UNK2 = 0x400;
static constexpr uint32_t BDIF_REG_CMD = 0x408;
static constexpr uint32_t BDIF_REG_NEXT_DEVICE = 0x420;
static constexpr uint32_t BDIF_REG_UNK3 = 0x434;

void Bdif::attach(Mem* m) {
    mem_ = m;
    m->mmio(BDIF_BASE, BDIF_SIZE,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "bdif");
}

void Bdif::close_fd(int& fd, uint64_t& sz) {
    if (fd >= 0) { ::close(fd); fd = -1; }
    sz = 0;
}

bool Bdif::open_root(const std::string& path) {
    close_fd(root_, root_size_);
    if (path.empty()) return false;
    root_ = ::open(path.c_str(), O_RDWR);
    if (root_ < 0) root_ = ::open(path.c_str(), O_RDONLY);
    if (root_ < 0) return false;
    root_size_ = uint64_t(lseek(root_, 0, SEEK_END));
    lseek(root_, 0, SEEK_SET);
    return true;
}

bool Bdif::open_aux(const std::string& path) {
    close_fd(aux_, aux_size_);
    if (path.empty()) return false;
    aux_ = ::open(path.c_str(), O_RDWR);
    if (aux_ < 0) aux_ = ::open(path.c_str(), O_RDONLY);
    if (aux_ < 0) return false;
    aux_size_ = uint64_t(lseek(aux_, 0, SEEK_END));
    lseek(aux_, 0, SEEK_SET);
    return true;
}

void Bdif::close() {
    close_fd(root_, root_size_);
    close_fd(aux_, aux_size_);
}

uint64_t Bdif::rg(uint64_t gpa, unsigned n) {
    uint64_t v = 0;
    if (mem_) mem_->read(gpa, &v, n);
    return v;
}

void Bdif::wg(uint64_t gpa, uint64_t v, unsigned n) {
    if (mem_) mem_->write(gpa, &v, n);
}

uint64_t Bdif::rd(uint64_t off, unsigned) {
    uint64_t devid = off & 0xFFFF0000ULL;
    switch (off & ~0xFFFF0000ULL) {
    case BDIF_REG_STATUS: return 1;
    case BDIF_REG_CFG: return 2;
    case BDIF_REG_UNK1: return 0x420;
    case BDIF_REG_BUSY: return 1;
    case BDIF_REG_UNK2: return 1;
    case BDIF_REG_UNK3: return 0;
    case BDIF_REG_NEXT_DEVICE:
        switch (devid) {
        case BDIF_DEVID_ROOT: return 0x8000000;
        case BDIF_DEVID_AUX: return 0x10000;
        default: return 0;
        }
    default: return uint64_t(-1);
    }
}

void Bdif::vblk_cmd(uint64_t devid, uint64_t gp_addr) {
    int fd = devid == BDIF_DEVID_ROOT ? root_ : aux_;
    uint64_t fsize = devid == BDIF_DEVID_ROOT ? root_size_ : aux_size_;
    if (fd < 0 || !mem_) return;
    struct Req { uint64_t addr; uint32_t len; uint32_t flags; } req{};
    if (fsize == 0) return;
    uint8_t rb[40];
    if (!mem_->read(gp_addr, rb, 40)) return;
    uint64_t p = 0;
    auto rd64 = [&](uint64_t a) { uint64_t v = 0; mem_->read(a, &v, 8); return v; };
    auto rd32 = [&](uint64_t a) { uint32_t v = 0; mem_->read(a, &v, 4); return v; };
    (void)req; (void)p; (void)rd64; (void)rd32;
    struct VblkReq {
        uint64_t s_addr; uint32_t s_len; uint32_t s_flags;
        uint64_t d_addr; uint32_t d_len; uint32_t d_flags;
        uint64_t r_addr; uint32_t r_len; uint32_t r_flags;
    };
    VblkReq vr{};
    mem_->read(gp_addr, &vr, sizeof(vr));
    if (vr.s_len != 16) return;
    uint32_t sector = 0;
    mem_->read(vr.s_addr + 8, &sector, 4);
    uint64_t off = uint64_t(sector) * 512ULL;
    if (vr.d_len > (128u << 20)) return;
    std::vector<uint8_t> buf(vr.d_len);
    if (vr.d_flags == 0x00030001) {
        if (off >= fsize) { std::memset(buf.data(), 0, vr.d_len); }
        else {
            size_t got = 0;
            while (got < vr.d_len) {
                auto r = ::pread(fd, buf.data() + got, vr.d_len - got, off_t(off + got));
                if (r <= 0) { std::memset(buf.data() + got, 0, vr.d_len - got); break; }
                got += size_t(r);
            }
        }
        mem_->write(vr.d_addr, buf.data(), vr.d_len);
        uint8_t ok = 0;
        mem_->write(vr.r_addr, &ok, 1);
    } else if (vr.d_flags == 0x00010001) {
        mem_->read(vr.d_addr, buf.data(), vr.d_len);
        size_t put = 0;
        while (put < vr.d_len && off + put < fsize) {
            auto r = ::pwrite(fd, buf.data() + put, vr.d_len - put, off_t(off + put));
            if (r <= 0) break;
            put += size_t(r);
        }
        uint8_t ok = 0;
        mem_->write(vr.r_addr, &ok, 1);
    }
}

void Bdif::wr(uint64_t off, uint64_t v, unsigned) {
    uint64_t devid = off & 0xFFFF0000ULL;
    switch (off & ~0xFFFF0000ULL) {
    case BDIF_REG_CMD:
        vblk_cmd(devid, v);
        break;
    default: break;
    }
}

static constexpr uint64_t AES1_BASE = 0x0A200000ULL;
static constexpr uint64_t AES2_BASE = 0x0A300000ULL;
static constexpr uint64_t AES_SIZE = 0x4000ULL;

void AppleAes::attach(Mem* m) {
    mem_ = m;
    m->mmio(AES1_BASE, AES_SIZE,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "aes1");
    m->mmio(AES2_BASE, AES_SIZE,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "aes2");
}

uint64_t AppleAes::rd(uint64_t off, unsigned) {
    if (off == 0x8) return uint64_t(isr_);
    return 0;
}

void AppleAes::run_cmd(uint64_t cmd_base) {
    (void)cmd_base;
    isr_ |= 1;
    if (gic_ && irq_) gic_->set(irq_, true);
}

void AppleAes::wr(uint64_t off, uint64_t v, unsigned) {
    if (off >= 0x800 && off < 0x840) {
        uint32_t slot = uint32_t((off - 0x800) / 16);
        uint32_t part = uint32_t((off - 0x800) % 16) / 8;
        if (slot < 8) keys_[slot][part] = v;
        return;
    }
    if (off == 0x1000) run_cmd(v);
}

static constexpr uint64_t AIC_BASE = 0x090A0000ULL;
static constexpr uint64_t AIC_SIZE = 0x10000ULL;

// Apple Interrupt Controller (AIC1/vmapple shape), register offsets per the
// Asahi aic_regs.h layout used by XNU's AIC driver.
#define AIC_REG_INFO        0x0004
#define AIC_REG_WHOAMI      0x2000
#define AIC_REG_EVENT       0x2004
#define AIC_REG_IPI_SEND    0x2008
#define AIC_REG_IPI_ACK     0x200C
#define AIC_REG_IPI_MASK_SET 0x2024
#define AIC_REG_IPI_MASK_CLR 0x2028
#define AIC_REG_TARGET_CPU  0x3000
#define AIC_REG_SW_SET      0x4000
#define AIC_REG_SW_CLR      0x4080
#define AIC_REG_MASK_SET    0x4100
#define AIC_REG_MASK_CLR    0x4180

// IRQ numbers handed out by the AIC are XNU-visible hardware numbers. Device
// lines (from TimerDev / Virtio / AppleAes / Pl031Rtc) use the vmapple map:
//   32+ = shared peripheral IRQs; timer PPIs arrive as 32 (cntp) / 30 (cntv).
// XNU's MASK_SET/MASK_CLR writes are the ONLY delivery gate it programs, so
// they drive the shared core's enable state directly — GICD ISENABLER is part
// of the PL390 model that virtual XNU never touches. AIC_NR_IRQ (dev.h) bounds
// the hardware to 256 lines.

void Aic::attach(Mem* m) {
    m->mmio(AIC_BASE, AIC_SIZE,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "aic");
}

void Aic::set_line(uint32_t irq, bool level) {
    if (gic_) gic_->set(irq, level);
}

bool Aic::pending() const { return gic_ && gic_->pending(); }

uint32_t Aic::ack() {
    if (!gic_) return 0xFFFFFFFFu;
    // Only unmasked lines are deliverable; the bridge must not ack past XNU's
    // MASK_SET state (the shared Gic core itself has no mask knowledge).
    for (uint32_t irq = 0; irq < AIC_NR_IRQ; irq++) {
        if (!masked(irq) && gic_->enabled(irq) && gic_->pending(irq)) {
            uint32_t v = gic_->ack();
            sw_[v / 32] &= ~(1u << (v % 32));  // SW-sourced lines deassert on ack
            return v;
        }
    }
    return 0xFFFFFFFFu;
}

void Aic::eoi(uint32_t irq) {
    if (gic_ && !masked(irq)) gic_->eoi(irq);
}

uint64_t Aic::rd(uint64_t off, unsigned) {
    switch (off) {
    case AIC_REG_INFO:      // version/capability: AIC1, 256 IRQs
        return 0x1;
    case AIC_REG_WHOAMI:
        return 0;
    case AIC_REG_EVENT: {   // IACK: pops the highest-priority pending IRQ
        uint32_t v = ack();
        if (trace_ && v != 0xFFFFFFFFu)
            std::fprintf(stderr, "[aic] event -> %u\n", v);
        return v;
    }
    default:
        if (off >= AIC_REG_TARGET_CPU && off < AIC_REG_TARGET_CPU + 256 * 4)
            return 0;  // every IRQ targets CPU0
        if (off >= AIC_REG_SW_SET && off < AIC_REG_SW_SET + 0x80)
            return sw_[(off - AIC_REG_SW_SET) / 4];
        if (off >= AIC_REG_MASK_SET && off < AIC_REG_MASK_SET + 0x80)
            return mask_[(off - AIC_REG_MASK_SET) / 4];
        return 0;
    }
}

void Aic::wr(uint64_t off, uint64_t v, unsigned) {
    switch (off) {
    case AIC_REG_IPI_SEND:
    case AIC_REG_IPI_ACK:
    case AIC_REG_IPI_MASK_SET:
    case AIC_REG_IPI_MASK_CLR:
        return;  // single CPU: IPI paths are no-ops
    default:
        if (off >= AIC_REG_SW_SET && off < AIC_REG_SW_SET + 0x80) {
            uint32_t w = uint32_t(off - AIC_REG_SW_SET) / 4;
            sw_[w] |= uint32_t(v);
            if (gic_) gic_->set(w * 32, true);  // raise the line into the core
            return;
        }
        if (off >= AIC_REG_SW_CLR && off < AIC_REG_SW_CLR + 0x80) {
            uint32_t w = uint32_t(off - AIC_REG_SW_CLR) / 4;
            sw_[w] &= ~uint32_t(v);
            return;
        }
        if (off >= AIC_REG_MASK_SET && off < AIC_REG_MASK_SET + 0x80) {
            uint32_t w = uint32_t(off - AIC_REG_MASK_SET) / 4;
            uint32_t newbits = uint32_t(v) & ~mask_[w];
            mask_[w] |= uint32_t(v);
            if (gic_)
                for (int b = 0; b < 32; b++)
                    if ((newbits >> b) & 1u) gic_->disable(w * 32 + b);
            return;
        }
        if (off >= AIC_REG_MASK_CLR && off < AIC_REG_MASK_CLR + 0x80) {
            uint32_t w = uint32_t(off - AIC_REG_MASK_CLR) / 4;
            uint32_t newbits = uint32_t(v) & mask_[w];
            mask_[w] &= ~uint32_t(v);
            if (gic_)
                for (int b = 0; b < 32; b++)
                    if ((newbits >> b) & 1u) gic_->enable(w * 32 + b);
            if (trace_ && newbits)
                std::fprintf(stderr, "[aic] unmask w%u=%08x\n", w, newbits);
            return;
        }
        return;
    }
}

static constexpr uint64_t VMCFG_BASE = 0x00400000ULL;

void VmappleCfg::attach(Mem* m) {
    m->mmio(VMCFG_BASE, 0x10000,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "vmcfg");
}

void VmappleCfg::set(uint32_t nr_cpus, uint64_t ecid, uint64_t ram_size) {
    memset(buf_, 0, sizeof(buf_));
    auto wr32 = [&](uint32_t off, uint32_t v) {
        buf_[off] = uint8_t(v); buf_[off+1] = uint8_t(v >> 8);
        buf_[off+2] = uint8_t(v >> 16); buf_[off+3] = uint8_t(v >> 24);
    };
    auto wr64 = [&](uint32_t off, uint64_t v) {
        for (int k = 0; k < 8; k++) buf_[off+k] = uint8_t(v >> (8*k));
    };
    wr32(0x000, 2);
    wr32(0x004, nr_cpus);
    wr32(0x008, 1);
    wr32(0x00c, 1);
    wr32(0x010, 0x20);
    wr32(0x014, 0);
    wr64(0x018, ecid);
    wr64(0x020, ram_size);
    wr32(0x028, 0);
    wr32(0x02c, 1);
    wr32(0x030, 1);
    wr32(0x034, 0);
    wr32(0x038, 0x1234567);
    wr32(0x03c, 0);
    const uint8_t mac[6] = {0x52, 0x54, 0x00, 0x12, 0x34, 0x56};
    memcpy(buf_ + 0x040, mac, 6);
    memcpy(buf_ + 0x048, mac, 6);
    memcpy(buf_ + 0x050, mac, 6);
    memcpy(buf_ + 0x058, mac, 6);
    for (uint32_t i = 0; i < nr_cpus && i < 0x80; i++) wr32(0x100 + i * 4, i);
    strncpy((char*)(buf_ + 0x380), "1234", 31);
    strncpy((char*)(buf_ + 0x3a0), "D/A", 31);
    strncpy((char*)(buf_ + 0x3c0), "VM0001", 31);
    strncpy((char*)(buf_ + 0x404), "Apple M1 (Virtual)", 31);
    wr32(0x400, 1);
    filled_ = true;
}

uint64_t VmappleCfg::rd(uint64_t off, unsigned s) {
    if (off + s > sizeof(buf_)) return 0;
    uint64_t v = 0;
    for (unsigned k = 0; k < s; k++) v |= uint64_t(buf_[off + k]) << (8 * k);
    return v;
}

void VmappleCfg::wr(uint64_t off, uint64_t v, unsigned s) {
    (void)off; (void)v; (void)s;
}

static constexpr uint64_t RTC_BASE = 0x090B0000ULL;

void Pl031Rtc::attach(Mem* m) {
    m->mmio(RTC_BASE, 0x1000,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "pl031");
}

uint64_t Pl031Rtc::rd(uint64_t off, unsigned) {
    if (off == 0) return uint64_t(time(nullptr));
    return 0;
}

void Pl031Rtc::wr(uint64_t, uint64_t, unsigned) {}

void Devices::attach(Mem* m, const Config& c) {
    uart.attach(m);
    gic.attach(m);
    timer.attach(m);
    fb.attach(m, c.width, c.height);
    input.attach(m);
    blk.attach(m);
    bdif.attach(m);
    aes.attach(m);
    aic.attach(m);
    rtc.attach(m);
    vmcfg.attach(m);
    vmcfg.set(c.smp, 0x1122334455667788ULL, c.ram_bytes);
    uart.bind_gic(&gic, kUartRxIrq);
    blk.bind_gic(&gic, kVirtioBlkIrq);
    aes.bind_gic(&gic, 0x12);
    aic.bind_gic(&gic);
    if (!c.disk.empty()) blk.open(c.disk);
}

} // namespace dd
