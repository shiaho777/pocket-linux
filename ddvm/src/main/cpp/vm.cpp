#include "vm.h"
#include "idmap.h"
#include "fdt.h"
#include "darwin/booter.h"
#include <algorithm>
#include <chrono>
#include <fstream>
#if defined(__ANDROID__)
#include <android/native_window.h>
#endif

namespace dd {

Vm::Vm() = default;
Vm::~Vm() { destroy(); }

void Vm::set_state(State s) {
    State prev = state_.exchange(s);
    if (prev != s && on_state_) on_state_(s);
}

uint64_t Vm::insns() const {
    uint64_t n = 0;
    for (auto& c : cpus_) if (c) n += c->insns();
    return n;
}

bool Vm::mmu_on() const {
    return !cpus_.empty() && (cpus_[0]->regs().sctlr_el1 & 1);
}

bool Vm::create(const Config& cfg) {
    destroy();
    cfg_ = cfg;
    if (cfg_.smp < 1) cfg_.smp = 1;
    if (cfg_.smp > 8) cfg_.smp = 8;
    mem_ = std::make_unique<Mem>();
    if (!mem_->init(cfg_.ram_bytes)) return false;
    if (cfg_.jit) {
        jit_ = std::make_unique<Jit>(mem_.get());
        if (!jit_->init()) jit_.reset();
    }
    dev_.attach(mem_.get(), cfg_);
    for (uint32_t i = 0; i < cfg_.smp; i++) {
        auto mmu = std::make_unique<Mmu>(mem_.get());
        auto cpu = std::make_unique<Cpu>(int(i), mem_.get(), mmu.get());
        if (jit_) {
            cpu->set_jit(jit_.get());
            cpu->force_interp(false);
        } else {
            cpu->force_interp(true);
        }
        cpu->set_gic(&dev_.gic);
        mmus_.push_back(std::move(mmu));
        cpus_.push_back(std::move(cpu));
    }
    dev_.fb.on_frame([this](const uint8_t*, uint32_t, uint32_t, uint32_t) { blit_surface(); });
    set_state(State::Idle);
    return true;
}

void Vm::destroy() {
    stop();
    set_surface(nullptr);
    dev_.blk.close();
    dev_.bdif.close();
    cpus_.clear();
    mmus_.clear();
    jit_.reset();
    if (mem_) mem_->shutdown();
    mem_.reset();
    set_state(State::Idle);
}

void Vm::park_secondaries() {
    uint32_t park[2] = { 0xD503207F, 0x17FFFFFF };
    mem_->write(PARK, park, sizeof(park));
    for (size_t i = 1; i < cpus_.size(); i++) {
        cpus_[i]->reset(PARK);
        cpus_[i]->regs().x[0] = i;
        uint64_t zero = 0;
        mem_->write(MAILBOX + i * 8, &zero, 8);
    }
}

void Vm::wake_secondaries() {
    for (size_t i = 1; i < cpus_.size(); i++) {
        uint64_t entry = 0;
        mem_->read(MAILBOX + i * 8, &entry, 8);
        if (entry && cpus_[i]->regs().pc == PARK) {
            cpus_[i]->regs().pc = entry;
            uint64_t z = 0;
            mem_->write(MAILBOX + i * 8, &z, 8);
        }
    }
}

bool Vm::load_kernel(const void* data, size_t n, uint64_t entry) {
    if (!mem_ || cpus_.empty() || !data || !n) return false;
    if (!mem_->load(RAM_BASE, data, n)) return false;
    if (jit_) jit_->flush();
    uint64_t e = entry;
    if (!e && n >= 0x40) {
        const auto* p = static_cast<const uint8_t*>(data);
        uint32_t magic = uint32_t(p[0x38]) | (uint32_t(p[0x39]) << 8) |
                         (uint32_t(p[0x3A]) << 16) | (uint32_t(p[0x3B]) << 24);
        if (magic == 0x644d5241u) {
            uint64_t text_off = 0;
            for (int i = 0; i < 8; i++) text_off |= uint64_t(p[0x08 + i]) << (8 * i);
            e = RAM_BASE + text_off;
        }
    }
    if (!e) e = RAM_BASE;
    cpus_[0]->reset(e);
    park_secondaries();
    set_state(State::Idle);
    return true;
}

bool Vm::load_kernel_file(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return false;
    std::vector<uint8_t> buf((std::istreambuf_iterator<char>(f)), {});
    return load_kernel(buf.data(), buf.size(), 0);
}

bool Vm::attach_disk(const std::string& path) { return dev_.blk.open(path); }

bool Vm::attach_bdif(const std::string& root, const std::string& aux) {
    bool ok = true;
    if (!root.empty()) ok = dev_.bdif.open_root(root) && ok;
    if (!aux.empty()) ok = dev_.bdif.open_aux(aux) && ok;
    return ok;
}

bool Vm::boot_disk(size_t max_bytes) {
    if (!mem_ || cpus_.empty() || !dev_.blk.opened()) return false;
    size_t n = max_bytes;
    if (dev_.blk.size() && dev_.blk.size() < n) n = size_t(dev_.blk.size());
    if (!n) return false;
    std::vector<uint8_t> buf(n);
    if (!dev_.blk.pread(buf.data(), n, 0)) return false;
    if (!mem_->load(RAM_BASE, buf.data(), n)) return false;
    if (jit_) jit_->flush();
    cpus_[0]->reset(RAM_BASE);
    park_secondaries();
    set_state(State::Idle);
    return true;
}

bool Vm::install_idmap() {
    if (!mem_ || cpus_.empty()) return false;
    dd::install_idmap(mem_.get());
    auto& r = cpus_[0]->regs();
    r.ttbr0_el1 = IDMAP_TTBR;
    r.tcr_el1 = IDMAP_TCR;
    r.mair_el1 = IDMAP_MAIR;
    mmus_[0]->flush();
    return true;
}

bool Vm::install_idmap16k() {
    if (!mem_ || cpus_.empty()) return false;
    dd::install_idmap16k(mem_.get());
    auto& r = cpus_[0]->regs();
    r.ttbr0_el1 = IDMAP16K_L0;
    r.tcr_el1 = IDMAP16K_TCR;
    r.mair_el1 = IDMAP_MAIR;
    mmus_[0]->flush();
    return true;
}

void Vm::pointer(int32_t x, int32_t y, uint32_t buttons) {
    dev_.input.set(x, y, buttons);
}

bool Vm::load_blob(uint64_t addr, const void* data, size_t n) {
    if (!mem_ || !data || !n) return false;
    return mem_->load(addr, data, n);
}

void Vm::set_reg(int i, uint64_t v) {
    if (cpus_.empty()) return;
    if (i >= 0 && i < 31) cpus_[0]->regs().x[i] = v;
}

uint64_t Vm::reg(int i) const {
    if (cpus_.empty() || i < 0 || i >= 31) return 0;
    return cpus_[0]->regs().x[i];
}

void Vm::set_watch(uint64_t pc, uint64_t n) {
    if (!cpus_.empty()) cpus_[0]->set_watch(pc, n);
}

void Vm::set_watch2(uint64_t pc, uint64_t n) {
    if (!cpus_.empty()) cpus_[0]->set_watch2(pc, n);
}

bool Vm::watch_stop() const {
    return !cpus_.empty() && cpus_[0]->watch_stop();
}

uint64_t Vm::dbg_translate(uint64_t va) const {
    if (cpus_.empty() || mmus_.empty()) return ~0ULL;
    auto w = mmus_[0]->translate(va, Acc::Load, 1);
    return (w.ok && !w.mmio) ? w.gpa : ~0ULL;
}

void Vm::set_mem_watch(uint64_t addr, uint64_t n) {
    if (!mem_) return;
    mem_->set_write_watch(addr, size_t(n), [this](uint64_t gpa, uint64_t val, unsigned sz) {
        if (!cpus_.empty()) {
            auto& r = cpus_[0]->regs();
            std::fprintf(stderr, "[mem-write] addr=%llx val=%llx sz=%u pc=%llx sp=%llx "
                "x0=%llx x1=%llx x2=%llx x16=%llx x17=%llx x29=%llx x30=%llx\n",
                (unsigned long long)gpa, (unsigned long long)val, sz,
                (unsigned long long)r.pc, (unsigned long long)r.sp,
                (unsigned long long)r.x[0], (unsigned long long)r.x[1],
                (unsigned long long)r.x[2], (unsigned long long)r.x[16],
                (unsigned long long)r.x[17], (unsigned long long)r.x[29],
                (unsigned long long)r.x[30]);
        } else {
            std::fprintf(stderr, "[mem-write] addr=%llx val=%llx sz=%u\n",
                (unsigned long long)gpa, (unsigned long long)val, sz);
        }
        std::fflush(stderr);
    });
}

void Vm::set_trace_x29(bool v) {
    for (auto& c : cpus_) c->set_trace_x29(v);
}

void Vm::set_aic_trace(bool v) {
    dev_.aic.set_trace(v);
}

void Vm::dump_trace() const {
    if (!cpus_.empty()) cpus_[0]->dump_lr();
    if (!cpus_.empty()) cpus_[0]->dump_sp();
    if (!cpus_.empty()) cpus_[0]->dump_trace();
}

uint64_t Vm::pc() const {
    if (cpus_.empty()) return 0;
    return cpus_[0]->regs().pc;
}

bool Vm::peek(uint64_t addr, void* dst, size_t n) const {
    if (!mem_ || !dst || !n) return false;
    return const_cast<Mem*>(mem_.get())->read(addr, dst, n);
}

void Vm::set_jit(bool on) {
    for (auto& c : cpus_)
        if (c) c->force_interp(!on || !jit_ || !jit_->enabled());
}

void Vm::on_uart(UartFn fn) { dev_.uart.on_out(std::move(fn)); }
void Vm::on_frame(FrameFn fn) {
    on_frame_ = std::move(fn);
    dev_.fb.on_frame([this](const uint8_t* p, uint32_t w, uint32_t h, uint32_t st) {
        blit_surface();
        if (on_frame_) on_frame_(p, w, h, st);
    });
}
void Vm::on_state(StateFn fn) { on_state_ = std::move(fn); }
void Vm::uart_in(const char* s, size_t n) { for (size_t i = 0; i < n; i++) dev_.uart.push(s[i]); }
std::string Vm::uart_take() { return dev_.uart.take(); }
void Vm::set_surface(void* win) {
    std::lock_guard<std::mutex> g(surf_mu_);
#if defined(__ANDROID__)
    if (window_ && window_ != win) {
        ANativeWindow_release(static_cast<ANativeWindow*>(window_));
        window_ = nullptr;
    }
#endif
    window_ = win;
}

bool Vm::start() {
    if (cpus_.empty() || state_.load() == State::Running) return false;
    if (thr_.joinable()) thr_.join();
    run_ = true;
    pause_ = false;
    set_state(State::Running);
    thr_ = std::thread([this] { loop(); });
    return true;
}
void Vm::pause() {
    if (state_.load() != State::Running) return;
    pause_ = true;
    set_state(State::Paused);
}
void Vm::resume() {
    if (state_.load() != State::Paused) return;
    pause_ = false;
    set_state(State::Running);
}
void Vm::stop() {
    run_ = false;
    pause_ = false;
    if (thr_.joinable()) thr_.join();
    auto s = state_.load();
    if (s == State::Running || s == State::Paused) set_state(State::Halted);
}

ExitInfo Vm::tick(uint32_t budget) {
    ExitInfo primary{};
    if (cpus_.empty() || !mem_) {
        primary.reason = Exit::Inval;
        return primary;
    }
    wake_secondaries();
    for (size_t i = 0; i < cpus_.size(); i++) {
        auto& cpu = cpus_[i];
        dev_.timer.tick(cpu->regs(), &dev_.gic);
        cpu->take_irq();
        auto e = cpu->run(budget);
        if (i == 0) primary = e;
    }
    return primary;
}

void Vm::loop() {
    while (run_) {
        if (pause_) {
            std::this_thread::sleep_for(std::chrono::milliseconds(4));
            continue;
        }
        auto e = tick(1024);
        if (dev_.fb.consume_dirty()) blit_surface();
        if (e.reason == Exit::Hlt || e.reason == Exit::Shutdown) {
            set_state(State::Halted);
            run_ = false;
            break;
        }
        if (e.reason == Exit::Fault || e.reason == Exit::Inval) {
            set_state(State::Error);
            run_ = false;
            break;
        }
    }
}

void Vm::pump_frame() {
    if (dev_.fb.consume_dirty() || dev_.fb.has_frame()) blit_surface();
}

void Vm::blit_surface() {
#if defined(__ANDROID__)
    std::lock_guard<std::mutex> g(surf_mu_);
    if (!window_ || !mem_) return;
    if (!dev_.fb.has_frame()) return;
    auto* win = static_cast<ANativeWindow*>(window_);
    const uint32_t w = dev_.fb.w(), h = dev_.fb.h();
    if (!w || !h || !dev_.fb.pixels()) return;
    ANativeWindow_setBuffersGeometry(win, int(w), int(h), WINDOW_FORMAT_RGBA_8888);
    ANativeWindow_Buffer buf{};
    if (ANativeWindow_lock(win, &buf, nullptr) != 0) return;
    const uint8_t* src = dev_.fb.pixels();
    auto* dst = static_cast<uint8_t*>(buf.bits);
    const uint32_t cw = std::min(w, uint32_t(buf.width));
    const uint32_t ch = std::min(h, uint32_t(buf.height));
    const int dst_stride = buf.stride * 4;
    const uint32_t src_stride = w * 4;
    for (uint32_t y = 0; y < ch; y++) {
        std::memcpy(dst + size_t(y) * size_t(dst_stride),
                    src + size_t(y) * size_t(src_stride),
                    size_t(cw) * 4);
    }
    ANativeWindow_unlockAndPost(win);
#else
    (void)window_;
#endif
}

bool Vm::snapshot(const std::string& path) {
    if (!mem_ || cpus_.empty()) return false;
    std::ofstream f(path, std::ios::binary);
    if (!f) return false;
    auto ram = mem_->ram_size();
    uint32_t n = uint32_t(cpus_.size());
    f.write(reinterpret_cast<const char*>(&ram), sizeof(ram));
    f.write(reinterpret_cast<const char*>(&n), sizeof(n));
    for (auto& c : cpus_) f.write(reinterpret_cast<const char*>(&c->regs()), sizeof(Regs));
    f.write(reinterpret_cast<const char*>(mem_->ram()), std::streamsize(ram));
    return bool(f);
}

bool Vm::restore(const std::string& path) {
    if (!mem_ || cpus_.empty()) return false;
    std::ifstream f(path, std::ios::binary);
    if (!f) return false;
    uint64_t ram = 0; uint32_t n = 0;
    f.read(reinterpret_cast<char*>(&ram), sizeof(ram));
    f.read(reinterpret_cast<char*>(&n), sizeof(n));
    if (ram != mem_->ram_size() || n != cpus_.size()) return false;
    for (auto& c : cpus_) f.read(reinterpret_cast<char*>(&c->regs()), sizeof(Regs));
    f.read(reinterpret_cast<char*>(mem_->ram()), std::streamsize(ram));
    for (size_t i = 0; i < cpus_.size(); i++) {
        mmus_[i]->bind(&cpus_[i]->regs());
        mmus_[i]->flush();
    }
    if (jit_) jit_->flush();
    set_state(State::Idle);
    return bool(f);
}

uint64_t Vm::dbg_sys(int which) const {
    if (cpus_.empty()) return 0;
    const auto& r = cpus_[0]->regs();
    switch (which) {
    case 0: return r.sctlr_el1;
    case 1: return r.tcr_el1;
    case 2: return r.ttbr0_el1;
    case 3: return r.ttbr1_el1;
    case 4: return r.vbar_el1;
    case 5: return r.x[30];
    case 6: return r.pc;
    case 7: return r.esr_el1;
    case 8: return r.far_el1;
    case 9: return r.elr_el1;
    case 10: return r.cntv_ctl_el0;
    case 11: return r.cntv_cval_el0;
    case 12: return r.cntpct;
    case 13: return r.cntp_ctl_el0;
    case 14: return r.tpidr_el1;
    case 15: return r.cntp_cval_el0;
    case 16: return r.p.spsr();
    case 17: return r.sp;
    default: return 0;
    }
}

uint32_t Vm::dbg_gic(int which) const {
    switch (which) {
    case 0: return dev_.gic.dbg_pend_word();   // pend[0..31]
    case 1: return dev_.gic.dbg_en_word();     // enable[0..31]
    case 2: return dev_.gic.dbg_ctlr();       // ctlr | cctlr<<8 | waker<<16
    case 3: return dev_.gic.dbg_pmr();        // icc_pmr-like
    default: return 0;
    }
}

bool Vm::darwin_setup(const void* kernelcache, size_t n, const char* cmdline,
                      uint32_t width, uint32_t height, uint64_t fb_addr) {
    boot_error_.clear();
    if (!mem_ || cpus_.empty() || !kernelcache || !n) return false;
    darwin_boot_in in{};
    in.cache = static_cast<const uint8_t*>(kernelcache);
    in.cache_len = n;
    in.ram_base = RAM_BASE;
    in.ram_size = cfg_.ram_bytes;
    in.width = width ? width : cfg_.width;
    in.height = height ? height : cfg_.height;
    in.depth_bpp = 32;
    in.stride = (width ? width : cfg_.width) * 4;
    in.fb_addr = fb_addr ? fb_addr : FB_MEM;
    in.cmdline = cmdline;
    in.ram_host = mem_->ram();
    darwin_boot_out out{};
    if (darwin_boot(&in, &out) != 0) {
        boot_error_ = out.error;
        return false;
    }
    if (jit_) jit_->flush();
    for (auto& m : mmus_) m->set_darwin_strict(true);
    cpus_[0]->reset(out.kernel_entry);
    cpus_[0]->regs().x[0] = out.boot_args_pa;
    cpus_[0]->regs().x[30] = PARK;
    park_secondaries();
    set_state(State::Idle);
    return true;
}

bool Vm::linux_setup(const void* initrd, size_t initrd_n) {
    if (!mem_ || cpus_.empty()) return false;
    FdtBuild b;
    b.ram_base = RAM_BASE;
    b.ram_size = cfg_.ram_bytes;
    b.fb_w = cfg_.width;
    b.fb_h = cfg_.height;
    b.reserve_size = 8ull << 20;
    b.reserve_base = RAM_BASE + cfg_.ram_bytes - b.reserve_size;
    uint64_t initrd_s = 0, initrd_e = 0;
    if (initrd && initrd_n) {
        initrd_s = RAM_BASE + (64ull << 20);
        initrd_s &= ~0xFFFULL;
        if (initrd_s + initrd_n > b.reserve_base) return false;
        if (!mem_->load(initrd_s, initrd, initrd_n)) return false;
        initrd_e = initrd_s + initrd_n;
        b.initrd_start = initrd_s;
        b.initrd_end = initrd_e;
    }
    auto dtb = build_fdt(b);
    uint64_t dtb_addr = RAM_BASE + (48ull << 20);
    dtb_addr &= ~0xFFFULL;
    if (initrd_e && dtb_addr < initrd_e) dtb_addr = (initrd_e + 0xFFFF) & ~0xFFFULL;
    if (dtb_addr + dtb.size() > b.reserve_base) return false;
    if (!mem_->load(dtb_addr, dtb.data(), dtb.size())) return false;
    auto& r = cpus_[0]->regs();
    r.x[0] = dtb_addr;
    r.x[1] = 0;
    r.x[2] = 0;
    r.x[3] = 0;
    return true;
}

} // namespace dd
