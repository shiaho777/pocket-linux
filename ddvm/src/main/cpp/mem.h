#pragma once
#include "dd.h"
#include <mutex>

namespace dd {

struct Mmio {
    uint64_t base{}, size{};
    std::function<uint64_t(uint64_t, unsigned)> rd;
    std::function<void(uint64_t, uint64_t, unsigned)> wr;
    const char* name{};
};

class Mem {
public:
    ~Mem();
    bool init(uint64_t ram);
    void shutdown();
    uint8_t* host(uint64_t gpa);
    bool is_ram(uint64_t gpa) const;
    bool read(uint64_t gpa, void* dst, size_t n);
    bool write(uint64_t gpa, const void* src, size_t n);
    bool load(uint64_t gpa, const void* src, size_t n);
    void mmio(uint64_t base, uint64_t size,
              std::function<uint64_t(uint64_t, unsigned)> rd,
              std::function<void(uint64_t, uint64_t, unsigned)> wr,
              const char* name);
    uint64_t ram_size() const { return ram_; }
    uint8_t* ram() const { return ptr_; }

    // Memory-write watch: fires the callback whenever a store touches
    // [addr, addr+n). Debug-only; installed from host tooling. Called from
    // both Mem::write and the MMU TLB RAM store fast path, which bypasses
    // Mem::write entirely.
    void set_write_watch(uint64_t addr, size_t n,
                         std::function<void(uint64_t, uint64_t, unsigned)> cb) {
        watch_addr_ = addr; watch_n_ = n; watch_cb_ = std::move(cb);
    }
    void note_store(uint64_t gpa, const void* src, size_t n) {
        if (!watch_n_) return;
        if (gpa < watch_addr_ + watch_n_ && gpa + n > watch_addr_ && watch_cb_) {
            uint64_t val = 0;
            std::memcpy(&val, src, n < 8 ? n : 8);
            watch_cb_(gpa, val, unsigned(n));
        }
    }
    bool watched(uint64_t gpa, size_t n) const {
        return watch_n_ && gpa < watch_addr_ + watch_n_ && gpa + n > watch_addr_;
    }

private:
    void check_watch(uint64_t gpa, size_t n, uint64_t val);

    Mmio* find(uint64_t gpa);
    uint8_t* ptr_{};
    uint64_t ram_{};
    std::vector<Mmio> mmio_;
    std::mutex mu_;
    uint64_t watch_addr_{}, watch_n_{};
    std::function<void(uint64_t, uint64_t, unsigned)> watch_cb_;
};

} // namespace dd
