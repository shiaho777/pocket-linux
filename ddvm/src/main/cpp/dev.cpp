#include "dev.h"
#include <cstdio>
#include <fcntl.h>
#include <unistd.h>

namespace dd {

void Uart::attach(Mem* m) {
    m->mmio(UART_BASE, 0x1000,
            [this](uint64_t o, unsigned s) { return rd(o, s); },
            [this](uint64_t o, uint64_t v, unsigned s) { wr(o, v, s); }, "uart");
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
    m->mmio(TIMER_BASE, 0x1000, [](uint64_t, unsigned) { return 0; },
            [](uint64_t, uint64_t, unsigned) {}, "timer");
}
void TimerDev::tick(Regs& r, Gic* gic) {
    if (r.cntpct > cnt_) cnt_ = r.cntpct;
    else {
        cnt_ += 64;
        r.cntpct = cnt_;
    }
    cnt_ = r.cntpct;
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

void Devices::attach(Mem* m, const Config& c) {
    uart.attach(m);
    gic.attach(m);
    timer.attach(m);
    fb.attach(m, c.width, c.height);
    input.attach(m);
    blk.attach(m);
    uart.bind_gic(&gic, kUartRxIrq);
    blk.bind_gic(&gic, kVirtioBlkIrq);
    if (!c.disk.empty()) blk.open(c.disk);
}

} // namespace dd
