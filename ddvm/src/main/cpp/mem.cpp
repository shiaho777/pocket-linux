#include "mem.h"
#include <sys/mman.h>
#include <cstdio>
#include <cstring>
#include <cstdlib>

namespace dd {

static int mmio_trace() {
    static int v = -1;
    if (v < 0) v = std::getenv("DD_MMIO_TRACE") ? 1 : 0;
    return v;
}

// First-touch logging: report only the FIRST read/write each named device ever
// sees, so a single real-kernel run yields a clean "device X first touched"
// timeline instead of one line per byte (a single FB clear is 4608 accesses).
static bool mmio_first_touch(const char* name, bool is_write) {
    static char seen[64][40];
    static int n_seen = 0;
    char key[40];
    std::snprintf(key, sizeof key, "%s:%c", name, is_write ? 'W' : 'R');
    for (int i = 0; i < n_seen; i++)
        if (std::strcmp(seen[i], key) == 0) return false;
    if (n_seen < 64) {
        std::snprintf(seen[n_seen], sizeof seen[0], "%s", key);
        n_seen++;
    }
    return true;
}

Mem::~Mem() { shutdown(); }

bool Mem::init(uint64_t ram) {
    shutdown();
    ram_ = ram & ~kPageMask;
    if (ram_ < (16ull << 20)) return false;
    ptr_ = static_cast<uint8_t*>(mmap(nullptr, ram_, PROT_READ | PROT_WRITE,
                                      MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (ptr_ == MAP_FAILED) { ptr_ = nullptr; return false; }
    return true;
}

void Mem::shutdown() {
    if (ptr_) { munmap(ptr_, ram_); ptr_ = nullptr; ram_ = 0; }
    mmio_.clear();
}

bool Mem::is_ram(uint64_t gpa) const {
    return gpa >= RAM_BASE && gpa < RAM_BASE + ram_;
}

uint8_t* Mem::host(uint64_t gpa) {
    if (!is_ram(gpa)) return nullptr;
    return ptr_ + (gpa - RAM_BASE);
}

Mmio* Mem::find(uint64_t gpa) {
    for (auto& m : mmio_)
        if (gpa >= m.base && gpa < m.base + m.size) return &m;
    return nullptr;
}

bool Mem::read(uint64_t gpa, void* dst, size_t n) {
    if (auto* p = host(gpa)) {
        if (!is_ram(gpa + n - 1) && n) return false;
        std::memcpy(dst, p, n);
        return true;
    }
    auto* m = find(gpa);
    if (mmio_trace() && (!m || mmio_first_touch(m->name, false)))
        std::fprintf(stderr, "[mmio] RD %s %s+%llx n=%zu\n", m ? m->name : "UNMAPPED",
            m ? "" : "@", (unsigned long long)(gpa - (m ? m->base : 0)), n);
    if (!m || !m->rd) return false;
    uint8_t* out = static_cast<uint8_t*>(dst);
    size_t off = 0;
    while (off < n) {
        unsigned s = n - off >= 8 ? 8 : n - off >= 4 ? 4 : n - off >= 2 ? 2 : 1;
        uint64_t v = m->rd(gpa + off - m->base, s);
        std::memcpy(out + off, &v, s);
        off += s;
    }
    return true;
}

bool Mem::write(uint64_t gpa, const void* src, size_t n) {
    if (auto* p = host(gpa)) {
        if (!is_ram(gpa + n - 1) && n) return false;
        std::memcpy(p, src, n);
        if (watch_cb_) check_watch(gpa, n, *static_cast<const uint64_t*>(src));
        return true;
    }
    auto* m = find(gpa);
    if (!m || !m->wr) {
        if (mmio_trace())
            std::fprintf(stderr, "[mmio] WR-PROBE @%llx n=%zu\n", (unsigned long long)gpa, n);
        return false;
    }
    if (mmio_trace() && mmio_first_touch(m->name, true))
        std::fprintf(stderr, "[mmio] WR %s+%llx n=%zu\n", m->name,
            (unsigned long long)(gpa - m->base), n);
    const uint8_t* in = static_cast<const uint8_t*>(src);
    size_t off = 0;
    while (off < n) {
        unsigned s = n - off >= 8 ? 8 : n - off >= 4 ? 4 : n - off >= 2 ? 2 : 1;
        uint64_t v = 0;
        std::memcpy(&v, in + off, s);
        m->wr(gpa + off - m->base, v, s);
        off += s;
    }
    return true;
}

void Mem::check_watch(uint64_t gpa, size_t n, uint64_t val) {
    if (!watch_n_) return;
    if (gpa < watch_addr_ + watch_n_ && gpa + n > watch_addr_ && watch_cb_)
        watch_cb_(gpa, val, unsigned(n));
}

bool Mem::load(uint64_t gpa, const void* src, size_t n) {
    auto* p = host(gpa);
    if (!p || !is_ram(gpa + n - 1)) return false;
    std::memcpy(p, src, n);
    return true;
}

void Mem::mmio(uint64_t base, uint64_t size,
               std::function<uint64_t(uint64_t, unsigned)> rd,
               std::function<void(uint64_t, uint64_t, unsigned)> wr,
               const char* name) {
    std::lock_guard<std::mutex> g(mu_);
    mmio_.push_back(Mmio{base, size, std::move(rd), std::move(wr), name});
}

} // namespace dd
