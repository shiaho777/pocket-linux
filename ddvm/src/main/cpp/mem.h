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

private:
    Mmio* find(uint64_t gpa);
    uint8_t* ptr_{};
    uint64_t ram_{};
    std::vector<Mmio> mmio_;
    std::mutex mu_;
};

} // namespace dd
