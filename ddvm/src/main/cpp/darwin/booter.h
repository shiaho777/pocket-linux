#ifndef DARWIN_BOOTER_H
#define DARWIN_BOOTER_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define DARWIN_DT_MAGIC     0x54444141u
#define DARWIN_DT_SIZE_MAX  (2u << 20)
#define DARWIN_CMDLINE_MAX  1024
#define DARWIN_MEM_BASE     0x80000000ULL
#define DARWIN_DT_LOAD_OFF  0x02000000ULL
#define DARWIN_BOOTARGS_OFF 0x02800000ULL

struct darwin_boot_in {
    const uint8_t *cache;
    size_t cache_len;
    uint64_t ram_base;
    uint64_t ram_size;
    uint32_t width;
    uint32_t height;
    uint32_t depth_bpp;
    uint32_t stride;
    uint64_t fb_addr;
    const char *cmdline;
    uint64_t ecid;
    void *ram_host;
};

struct darwin_boot_out {
    uint64_t kernel_entry;
    uint64_t boot_args_pa;
    uint64_t dt_pa;
    uint32_t dt_size;
    char error[256];
};

int darwin_boot(const struct darwin_boot_in *in, struct darwin_boot_out *out);

#ifdef __cplusplus
}
#endif

#endif
