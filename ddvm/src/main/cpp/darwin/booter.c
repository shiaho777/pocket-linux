#include "booter.h"
#include "lzvn_decode_base.h"
#include <string.h>
#include <stdio.h>

#define FOURCC(a, b, c, d) ((uint32_t)(a) | ((uint32_t)(b) << 8) | ((uint32_t)(c) << 16) | ((uint32_t)(d) << 24))

static uint32_t rd32(const uint8_t *p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return v;
}

static uint64_t rd64(const uint8_t *p) {
    uint64_t v;
    memcpy(&v, p, 8);
    return v;
}

static const uint8_t *find_fourcc(const uint8_t *buf, size_t len, uint32_t magic) {
    if (len < 4) return NULL;
    for (size_t i = 0; i + 4 <= len; i++) {
        if (rd32(buf + i) == magic) return buf + i;
    }
    return NULL;
}

static size_t lzvn_decompress(const uint8_t *src, size_t src_len, uint8_t *dst, size_t dst_cap) {
    lzvn_decoder_state st;
    memset(&st, 0, sizeof(st));
    st.src = src;
    st.src_end = src + src_len;
    st.dst = dst;
    st.dst_begin = dst;
    st.dst_end = dst + dst_cap - 1;
    st.dst_current = dst;
    lzvn_decode(&st);
    return (size_t)(st.dst - dst);
}

struct dt_writer {
    uint8_t *buf;
    size_t cap;
    size_t off;
    int ok;
    int depth;
    uint32_t node_off[64];
    uint32_t nprops[64];
    uint32_t nchildren[64];
};

static void dt_u32(struct dt_writer *w, uint32_t v) {
    /* XNU reads nProperties/nChildren/length as native (little-endian) struct
     * fields on arm64 — no swapping anywhere in pexpert/gen/device_tree.c. */
    if (w->off + 4 > w->cap) { w->ok = 0; return; }
    w->buf[w->off++] = (uint8_t)v;
    w->buf[w->off++] = (uint8_t)(v >> 8);
    w->buf[w->off++] = (uint8_t)(v >> 16);
    w->buf[w->off++] = (uint8_t)(v >> 24);
}

static void dt_align(struct dt_writer *w) {
    while (w->off & 3) {
        if (w->off + 1 > w->cap) { w->ok = 0; return; }
        w->buf[w->off++] = 0;
    }
}

static void dt_prop(struct dt_writer *w, const char *name, const void *data, uint32_t n) {
    if (w->depth <= 0) { w->ok = 0; return; }
    char nm[32];
    memset(nm, 0, sizeof(nm));
    strncpy(nm, name, 31);
    if (w->off + 36 + n > w->cap) { w->ok = 0; return; }
    memcpy(w->buf + w->off, nm, 32);
    w->off += 32;
    dt_u32(w, n);
    if (n) memcpy(w->buf + w->off, data, n);
    w->off += n;
    dt_align(w);
    w->nprops[w->depth - 1]++;
}

static void dt_begin_node(struct dt_writer *w, const char *name) {
    if (w->depth >= 63) { w->ok = 0; return; }
    if (w->depth > 0) w->nchildren[w->depth - 1]++;
    w->node_off[w->depth] = (uint32_t)w->off;
    w->nprops[w->depth] = 0;
    w->nchildren[w->depth] = 0;
    w->depth++;
    dt_u32(w, 0);
    dt_u32(w, 0);
    dt_prop(w, "name", name, (uint32_t)strlen(name) + 1);
}

static void dt_end_node(struct dt_writer *w) {
    if (w->depth <= 0) { w->ok = 0; return; }
    w->depth--;
    uint32_t fix = w->node_off[w->depth];
    uint32_t np = w->nprops[w->depth];
    uint32_t nc = w->nchildren[w->depth];
    w->buf[fix] = (uint8_t)np;
    w->buf[fix + 1] = (uint8_t)(np >> 8);
    w->buf[fix + 2] = (uint8_t)(np >> 16);
    w->buf[fix + 3] = (uint8_t)(np >> 24);
    w->buf[fix + 4] = (uint8_t)nc;
    w->buf[fix + 5] = (uint8_t)(nc >> 8);
    w->buf[fix + 6] = (uint8_t)(nc >> 16);
    w->buf[fix + 7] = (uint8_t)(nc >> 24);
}

static void dt_prop_u32(struct dt_writer *w, const char *name, uint32_t v) {
    uint8_t b[4] = { (uint8_t)v, (uint8_t)(v >> 8), (uint8_t)(v >> 16), (uint8_t)(v >> 24) };
    dt_prop(w, name, b, 4);
}

static void dt_prop_str(struct dt_writer *w, const char *name, const char *s) {
    dt_prop(w, name, s, (uint32_t)strlen(s) + 1);
}

static void dt_prop_u32_list(struct dt_writer *w, const char *name, const uint32_t *v, size_t n) {
    uint8_t b[64];
    for (size_t i = 0; i < n && i < 16; i++) {
        b[i * 4] = (uint8_t)v[i];
        b[i * 4 + 1] = (uint8_t)(v[i] >> 8);
        b[i * 4 + 2] = (uint8_t)(v[i] >> 16);
        b[i * 4 + 3] = (uint8_t)(v[i] >> 24);
    }
    dt_prop(w, name, b, (uint32_t)(n * 4));
}

static void dt_prop_u64_list(struct dt_writer *w, const char *name, const uint64_t *v, size_t n) {
    uint8_t b[128];
    for (size_t i = 0; i < n && i < 16; i++) {
        for (int k = 0; k < 8; k++) b[i * 8 + k] = (uint8_t)(v[i] >> (8 * k));
    }
    dt_prop(w, name, b, (uint32_t)(n * 8));
}

#define DT_BUF_CAP   (256 * 1024)

static uint8_t g_dt_buf[DT_BUF_CAP];


static size_t build_adt(const struct darwin_boot_in *in, uint64_t fb_pa,
                        uint64_t ba_pa, uint64_t dt_pa, uint64_t dt_top) {
    struct dt_writer w;
    memset(&w, 0, sizeof(w));
    w.buf = g_dt_buf;
    w.cap = DT_BUF_CAP;
    w.ok = 1;

    dt_begin_node(&w, "device-tree");
    dt_prop_str(&w, "compatible", "AppleVM,Virtualization");
    dt_prop_u32(&w, "#address-cells", 2);
    dt_prop_u32(&w, "#size-cells", 2);

    dt_begin_node(&w, "cpus");
    dt_begin_node(&w, "cpu0");
    dt_prop_str(&w, "compatible", "apple,arm,virtual");
    dt_prop_str(&w, "state", "running");
    uint32_t cpu_reg[] = { 0, 0 };
    dt_prop_u32_list(&w, "reg", cpu_reg, 2);
    dt_prop_u32(&w, "clock-frequency", 24000000);
    dt_prop_u32(&w, "timebase-frequency", 24000000);
    dt_prop_u32(&w, "bus-frequency", 24000000);
    dt_prop_u32(&w, "performance-state", 1);
    dt_end_node(&w);
    dt_end_node(&w);
    dt_begin_node(&w, "arm-io");
    dt_prop_str(&w, "device_type", "s5i3000-io");
    dt_prop_str(&w, "compatible", "arm-io,vmapple1");
    {
        uint64_t ranges[] = { 0x09000000ULL, 0x09000000ULL, 0x00100000ULL };
        dt_prop_u64_list(&w, "ranges", ranges, 3);
    }

    dt_begin_node(&w, "uart0");
    dt_prop_str(&w, "compatible", "arm,pl011");
    uint64_t uart_reg[] = { 0x20010000ULL, 0x1000 };
    dt_prop_u64_list(&w, "reg", uart_reg, 2);
    dt_prop_u32(&w, "clock-frequency", 24000000);
    dt_end_node(&w);

    /* pe_init_fiq: SecureDTLookupEntry("/arm-io/gic") then reg[0..3] =
     * gicd_base/size + gicr_base/size, each added to pe_arm_get_soc_base_phys()
     * (= arm-io ranges[1] = 0x09000000). Our GIC lives below the soc window,
     * so the reg values wrap — uint64 arithmetic in ml_io_map handles it.
     * GICR must cover at least one GICR_PE_SIZE (0x20000) frame whose
     * GICR_TYPER affinity matches CPU 0. */
    dt_begin_node(&w, "gic");
    dt_prop_str(&w, "compatible", "arm,gic-v3");
    {
        uint64_t soc = 0x09000000ULL;
        uint64_t gic_reg[] = {
            0x08000000ULL - soc, 0x10000ULL,
            0x080A0000ULL - soc, 0x20000ULL,
        };
        dt_prop_u64_list(&w, "reg", gic_reg, 4);
    }
    dt_end_node(&w);
    dt_end_node(&w);  // arm-io
    /* IODTGetDefault looks up /defaults for boot-time tunables; iBoot
     * always provides the node (keys optional — missing key returns -1
     * without panic, but a missing NODE panics the boot). */
    dt_begin_node(&w, "defaults");
    dt_end_node(&w);

    dt_begin_node(&w, "chosen");
    dt_prop_str(&w, "bootargs", in->cmdline ? in->cmdline : "");
    /* arm_init_sptm.c requires dram-base/dram-size (actual DRAM geometry as
     * reported by iBoot) in /chosen — panics without them. */
    uint64_t dram_base_v = in->ram_base;
    uint64_t dram_size_v = in->ram_size;
    dt_prop_u64_list(&w, "dram-base", &dram_base_v, 1);
    dt_prop_u64_list(&w, "dram-size", &dram_size_v, 1);
    /* prng_random.c reads a random seed from /chosen/random-seed before
     * early_random(); bootseed_init_bootloader panics with "Expected %u seed
     * bytes from bootloader, but got %u" unless the property carries at
     * least SEED_SIZE bytes. Supply more than any known SEED_SIZE —
     * PE_get_random_seed caps at its request size. All-zero bytes are
     * treated as no seed, so use a fixed nonzero pattern. */
    uint8_t seed[256];
    for (int i = 0; i < 256; i++) seed[i] = (uint8_t)(0x9d + i * 7);
    dt_prop(&w, "random-seed", seed, sizeof(seed));
    dt_end_node(&w);

    dt_begin_node(&w, "memory-map");
    dt_begin_node(&w, "BootArgs");
    uint64_t ba[] = { ba_pa, 0x1000 };
    dt_prop_u64_list(&w, "reg", ba, 2);
    dt_end_node(&w);
    dt_begin_node(&w, "DeviceTree");
    uint64_t dtv[] = { dt_pa, dt_top - dt_pa };
    dt_prop_u64_list(&w, "reg", dtv, 2);
    dt_end_node(&w);
    dt_end_node(&w);


    dt_begin_node(&w, "memory");
    uint64_t mem_reg[] = { in->ram_base, in->ram_size };
    dt_prop_u64_list(&w, "reg", mem_reg, 2);
    dt_end_node(&w);


    dt_begin_node(&w, "rtc0");
    dt_prop_str(&w, "compatible", "arm,pl031");
    uint64_t rtc_reg[] = { 0x090B0000ULL, 0x1000 };
    dt_prop_u64_list(&w, "reg", rtc_reg, 2);
    dt_end_node(&w);

    dt_begin_node(&w, "psci");
    dt_prop_str(&w, "compatible", "arm,psci-0.2");
    dt_prop_str(&w, "method", "hvc");
    dt_end_node(&w);

    dt_begin_node(&w, "aic");
    dt_prop_str(&w, "compatible", "apple,virtual-aic");
    dt_prop_u32(&w, "#interrupt-cells", 3);
    uint64_t aic_reg[] = { 0x090A0000ULL, 0x10000 };
    dt_prop_u64_list(&w, "reg", aic_reg, 2);
    dt_end_node(&w);

    dt_begin_node(&w, "framebuffer");
    uint64_t fb_reg[] = { fb_pa, (uint64_t)in->width * in->height * 4 };
    dt_prop_u64_list(&w, "reg", fb_reg, 2);
    dt_prop_u32(&w, "width", in->width);
    dt_prop_u32(&w, "height", in->height);
    dt_prop_u32(&w, "stride", in->stride);
    dt_prop_u32(&w, "format", FOURCC('R', 'G', 'B', 'A'));
    dt_end_node(&w);

    dt_begin_node(&w, "virtio");
    dt_prop_str(&w, "compatible", "apple,virtio");
    uint64_t vreg[] = { 0x0A000000ULL, 0x1000 };
    dt_prop_u64_list(&w, "reg", vreg, 2);
    dt_end_node(&w);

    dt_end_node(&w);  // device-tree

    if (!w.ok) return 0;
    dt_align(&w);
    return w.off;
}

struct macho_out {
    uint64_t entry;
    uint64_t min_addr;
    uint64_t max_addr;
};


/* Smallest vmaddr across LC_SEGMENT_64 (pre-pass, no loading). */
static uint64_t macho_min_vmaddr(const uint8_t *img, size_t len) {
    if (len < 32) return 0;
    if (rd32(img) != 0xFEEDFACF) return 0;
    uint32_t ncmds = rd32(img + 16);
    uint32_t sizeofcmds = rd32(img + 20);
    if (32 + (size_t)sizeofcmds > len) return 0;
    const uint8_t *p = img + 32;
    const uint8_t *end = img + 32 + sizeofcmds;
    uint64_t min_a = ~0ULL;
    for (uint32_t i = 0; i < ncmds && p + 8 <= end; i++) {
        uint32_t cmd = rd32(p);
        uint32_t cmdsize = rd32(p + 4);
        if (cmdsize < 8 || p + cmdsize > end) break;
        if (cmd == 0x19 && cmdsize >= 72) {
            uint64_t vmaddr = rd64(p + 24);
            uint64_t vmsize = rd64(p + 32);
            if (vmsize && vmaddr && vmaddr < min_a) min_a = vmaddr;
        }
        p += cmdsize;
    }
    return min_a == ~0ULL ? 0 : min_a;
}

/* The kernel's cold-start boot tables map [virtBase,..) -> [physBase,..) with
 * 32MB L2 blocks whose PA base is masked to 32MB alignment, so the linear map
 * is only exact when load_base shares its offset-in-32MB-block with the linked
 * min_addr. iBoot loads the kernel block-symmetrically; mirror that. */
static uint64_t block_symmetric_base(uint64_t ram_base, uint64_t min_addr) {
    uint64_t off = min_addr & 0x1FFFFFFULL;
    uint64_t base = ram_base + off;
    if (base + 0x1000ULL > ram_base + 0x2000000ULL) base -= 0x2000000ULL; /* keep in first 32MB */
    return base;
}

static int load_macho(const uint8_t *img, size_t len, uint64_t load_base, uint8_t *ram, uint64_t ram_base, uint64_t ram_size, struct macho_out *out, char *err, size_t err_sz) {
    if (len < 32) { snprintf(err, err_sz, "mach-o too small"); return -1; }
    uint32_t magic = rd32(img);
    if (magic != 0xFEEDFACF) {
        snprintf(err, err_sz, "not 64-bit mach-o (magic %08x)", magic);
        return -1;
    }
    uint32_t ncmds = rd32(img + 16);
    uint32_t sizeofcmds = rd32(img + 20);
    if (32 + (size_t)sizeofcmds > len) { snprintf(err, err_sz, "mach-o truncated"); return -1; }
    out->entry = 0;
    out->min_addr = ~0ULL;
    out->max_addr = 0;
    const uint8_t *p = img + 32;
    const uint8_t *end = img + 32 + sizeofcmds;
    for (uint32_t i = 0; i < ncmds && p + 8 <= end; i++) {
        uint32_t cmd = rd32(p);
        uint32_t cmdsize = rd32(p + 4);
        if (cmdsize < 8 || p + cmdsize > end) break;
        if (cmd == 0x19 && cmdsize >= 72) {
            uint64_t vmaddr = rd64(p + 24);
            uint64_t vmsize = rd64(p + 32);
            if (vmaddr < out->min_addr) out->min_addr = vmaddr;
            if (vmaddr + vmsize > out->max_addr) out->max_addr = vmaddr + vmsize;
        } else if ((cmd == 0x5 || cmd == 0x80000028) && cmdsize >= 32) {
            uint32_t flavor = rd32(p + 8);
            uint32_t count = rd32(p + 12);
            if (flavor == 6 && count >= 33) {
                out->entry = rd64(p + 16 + 32 * 8);
            } else {
                out->entry = rd64(p + 16);
            }
        }
        p += cmdsize;
    }
    if (out->min_addr == ~0ULL) { snprintf(err, err_sz, "no segments in mach-o"); return -1; }
    if (out->max_addr <= out->min_addr) { snprintf(err, err_sz, "empty mach-o segments"); return -1; }
    uint64_t span = out->max_addr - out->min_addr;
    if (span > ram_size) { snprintf(err, err_sz, "kernel larger than RAM"); return -1; }
    if (load_base + span > ram_base + ram_size) {
        snprintf(err, err_sz, "kernel load range out of RAM");
        return -1;
    }
    memset(ram + (load_base - ram_base), 0, (size_t)span);
    p = img + 32;
    for (uint32_t i = 0; i < ncmds && p + 8 <= end; i++) {
        uint32_t cmd = rd32(p);
        uint32_t cmdsize = rd32(p + 4);
        if (cmdsize < 8 || p + cmdsize > end) break;
        if (cmd == 0x19 && cmdsize >= 72) {
            uint64_t vmaddr = rd64(p + 24);
            uint64_t vmsize = rd64(p + 32);
            uint64_t fileoff = rd64(p + 40);
            uint64_t filesize = rd64(p + 48);
            uint32_t nsects = rd32(p + 64);
            if (nsects == 0) {
                if (fileoff < len && filesize > 0) {
                    uint64_t off_in = vmaddr - out->min_addr;
                    size_t n = (size_t)filesize;
                    if (fileoff + n > len) n = len - (size_t)fileoff;
                    if (off_in + n <= span) {
                        memcpy(ram + (load_base - ram_base) + off_in, img + fileoff, n);
                    }
                }
            }
            const uint8_t *sp = p + 72;
            for (uint32_t s = 0; s < nsects && sp + 80 <= p + cmdsize; s++) {
                uint64_t saddr = rd64(sp + 32);
                uint64_t ssize = rd64(sp + 40);
                uint64_t soff = rd32(sp + 48);
                if (ssize > 0 && soff < len) {
                    uint64_t off_in = saddr - out->min_addr;
                    size_t n = (size_t)ssize;
                    if (soff + n > len) n = len - (size_t)soff;
                    if (off_in + n <= span) {
                        memcpy(ram + (load_base - ram_base) + off_in, img + soff, n);
                    }
                }
                sp += 80;
            }
        }
        p += cmdsize;
    }
    return 0;
}

static uint8_t g_kernel_buf[64u << 20];

static int boot_macho(const struct darwin_boot_in *in, struct darwin_boot_out *out) {
    uint8_t *ram = (uint8_t *)(uintptr_t)in->ram_host;
    if (!ram) {
        snprintf(out->error, sizeof(out->error), "no ram pointer");
        return -1;
    }
    struct macho_out mo;
    uint64_t load_base = block_symmetric_base(in->ram_base, macho_min_vmaddr(in->cache, in->cache_len));
    if (load_macho(in->cache, in->cache_len, load_base, ram, in->ram_base, in->ram_size, &mo, out->error, sizeof(out->error)) != 0) {
        return -1;
    }
    uint64_t ktop = load_base + (mo.max_addr - mo.min_addr);
    uint64_t dt_base = (ktop + 0x100000ULL + 0xFFFFULL) & ~0xFFFFULL;
    uint64_t dt_pa = dt_base;
    uint64_t ba_pa = dt_base + 0x20000ULL;
    size_t dt_size = build_adt(in, in->fb_addr, ba_pa, dt_pa, dt_pa + 0x20000ULL);
    if (dt_size == 0) {
        snprintf(out->error, sizeof(out->error), "adt build failed");
        return -1;
    }
    if (dt_size > 0x20000) {
        snprintf(out->error, sizeof(out->error), "adt too large: %zu", dt_size);
        return -1;
    }
    memcpy(ram + (dt_pa - in->ram_base), g_dt_buf, dt_size);
    // Layout MUST match XNU pexpert/arm64/boot.h boot_args + Boot_Video exactly
    // (LP64: unsigned long == 8 bytes). Offsets are load-bearing: previously the
    // Video fields were ordered display/rowbytes/width/height/depth/rotate/base
    // with the framebuffer address LAST (offset 64), so XNU read v_baseAddr at
    // offset 40 = garbage (rowbytes<<32|display) and v_rowBytes=0 — vc_attach
    // got a wild framebuffer and the console never initialized (M9a root cause).
    struct boot_args_v {
        uint16_t revision;            // @0
        uint16_t version;             // @2
        uint32_t pad0;                // @4   (implicit pad)
        uint64_t virt_base;           // @8
        uint64_t phys_base;           // @16
        uint64_t mem_size;            // @24
        uint64_t top_of_kernel_data;  // @32
        uint64_t video_base;          // @40  Video.v_baseAddr  <- FB addr FIRST
        uint64_t video_display;       // @48  Video.v_display
        uint64_t video_rowbytes;      // @56  Video.v_rowBytes
        uint64_t video_width;         // @64  Video.v_width
        uint64_t video_height;        // @72  Video.v_height
        uint64_t video_depth;         // @80  Video.v_depth
        uint32_t machine_type;        // @88
        uint32_t pad1;                // @92  (align deviceTreeP)
        uint64_t device_tree_p;       // @96  deviceTreeP
        uint32_t device_tree_len;     // @104 deviceTreeLength
        uint32_t pad2;                // @108 (align CommandLine)
        char cmdline[DARWIN_CMDLINE_MAX];  // @112 CommandLine[1024]
        uint64_t boot_flags;          // @1136 bootFlags
        uint64_t mem_size_actual;     // @1144 memSizeActual
    } ba;
    _Static_assert(offsetof(struct boot_args_v, video_base) == 40, "boot_args video_base off");
    _Static_assert(offsetof(struct boot_args_v, device_tree_p) == 96, "boot_args deviceTreeP off");
    _Static_assert(offsetof(struct boot_args_v, cmdline) == 112, "boot_args CommandLine off");
    memset(&ba, 0, sizeof(ba));
    ba.revision = 2;
    ba.version = 2;
    /* XNU cold start: slide = virtBase - physBase; TTBR0 identity +
     * TTBR1 linear [virtBase,..)->[physBase,..). iBoot passes virtBase =
     * the kernelcache LINKED base (high half on arm64e) so the kernel runs
     * in the HIGH half (TTBR1) and survives arm_vm_init's TTBR0->invalid
     * switch (the M9b SPTM wall). slide=0 made it run low — the switch
     * killed its own mapping. */
    ba.virt_base = mo.min_addr;
    ba.phys_base = load_base;
    ba.mem_size = in->ram_base + in->ram_size - load_base;
    ba.top_of_kernel_data = ba_pa + 0x1000;
    ba.video_base = in->fb_addr - load_base + mo.min_addr;
    ba.video_display = 1;
    ba.video_rowbytes = in->stride;
    ba.video_width = in->width;
    ba.video_height = in->height;
    ba.video_depth = in->depth_bpp ? in->depth_bpp : 32;
    ba.device_tree_p = dt_pa - load_base + mo.min_addr;
    ba.device_tree_len = (uint32_t)dt_size;
    if (in->cmdline) {
        strncpy(ba.cmdline, in->cmdline, DARWIN_CMDLINE_MAX - 1);
    }
    ba.boot_flags = 0;
    ba.mem_size_actual = in->ram_size;
    ba_pa = dt_base + 0x20000ULL;
    memcpy(ram + (ba_pa - in->ram_base), &ba, sizeof(ba));
    out->kernel_entry = load_base + (mo.entry - mo.min_addr);
    out->boot_args_pa = ba_pa;
    out->dt_pa = dt_pa;
    out->dt_size = (uint32_t)dt_size;
    return 0;
}

int darwin_boot(const struct darwin_boot_in *in, struct darwin_boot_out *out) {
    memset(out, 0, sizeof(*out));
    if (!in->cache || in->cache_len < 64) {
        snprintf(out->error, sizeof(out->error), "kernelcache missing");
        return -1;
    }
    uint8_t *ram = (uint8_t *)(uintptr_t)in->ram_host;
    if (!ram) {
        snprintf(out->error, sizeof(out->error), "no ram pointer");
        return -1;
    }
    if (in->cache_len > 32 && rd32(in->cache) == 0xFEEDFACF) {
        return boot_macho(in, out);
    }
    const uint8_t *im4p = find_fourcc(in->cache, in->cache_len, FOURCC('I', 'M', '4', 'P'));
    if (!im4p) {
        snprintf(out->error, sizeof(out->error), "IM4P magic not found");
        return -1;
    }
    if (im4p + 20 > in->cache + in->cache_len) {
        snprintf(out->error, sizeof(out->error), "IM4P truncated");
        return -1;
    }
    uint32_t type = rd32(im4p + 4);
    if (type != FOURCC('k', 'r', 'n', 'l')) {
        snprintf(out->error, sizeof(out->error), "IM4P type is not krnl: %08x", type);
        return -1;
    }
    uint32_t desc_len = rd32(im4p + 12);
    const uint8_t *p = im4p + 16 + desc_len;
    if (p + 8 > in->cache + in->cache_len) {
        snprintf(out->error, sizeof(out->error), "IM4P header truncated");
        return -1;
    }
    uint64_t total = rd64(p);
    p += 8;
    const uint8_t *pend = im4p + 16 + total;
    if (pend > in->cache + in->cache_len) pend = in->cache + in->cache_len;
    if (p >= pend) {
        snprintf(out->error, sizeof(out->error), "IM4P empty payload");
        return -1;
    }
    uint32_t comp_magic = rd32(p);

    static uint8_t kernel[64u << 20];
    size_t kernel_len = 0;
    if (comp_magic == FOURCC('b', 'v', 'x', 'n')) {
        const uint8_t *stream = p + 4;
        size_t stream_len = (size_t)(pend - stream);
        if (stream_len >= 8 && rd32(stream) == FOURCC('B', 'V', 'X', 'N')) {
            uint32_t declared = rd32(stream + 4);
            stream += 8;
            stream_len = (size_t)(pend - stream);
            if (declared && declared < stream_len) stream_len = declared;
        }
        kernel_len = lzvn_decompress(stream, stream_len, kernel, sizeof(kernel));
        if (kernel_len == 0) {
            snprintf(out->error, sizeof(out->error), "lzvn stream failed");
            return -1;
        }
    } else if (comp_magic == FOURCC('b', 'v', 'x', '4')) {
        snprintf(out->error, sizeof(out->error), "bvx4 blocks not supported");
        return -1;
    } else {
        kernel_len = (size_t)(pend - p);
        if (kernel_len > sizeof(kernel)) kernel_len = sizeof(kernel);
        memcpy(kernel, p, kernel_len);
    }

    struct macho_out mo;
    uint64_t load_base = block_symmetric_base(in->ram_base, macho_min_vmaddr(kernel, kernel_len));
    if (load_macho(kernel, kernel_len, load_base, ram, in->ram_base, in->ram_size, &mo, out->error, sizeof(out->error)) != 0) {
        return -1;
    }

    uint64_t ktop = load_base + (mo.max_addr - mo.min_addr);
    uint64_t dt_base = (ktop + 0x100000ULL + 0xFFFFULL) & ~0xFFFFULL;
    uint64_t dt_pa = dt_base;
    uint64_t ba_pa = dt_base + 0x20000ULL;
    size_t dt_size = build_adt(in, in->fb_addr, ba_pa, dt_pa, dt_pa + 0x20000ULL);
    if (dt_size == 0) {
        snprintf(out->error, sizeof(out->error), "adt build failed");
        return -1;
    }
    if (dt_size > 0x20000) {
        snprintf(out->error, sizeof(out->error), "adt too large: %zu", dt_size);
        return -1;
    }
    memcpy(ram + (dt_pa - in->ram_base), g_dt_buf, dt_size);

    // Layout MUST match XNU pexpert/arm64/boot.h boot_args + Boot_Video exactly
    // (LP64: unsigned long == 8 bytes). Offsets are load-bearing: previously the
    // Video fields were ordered display/rowbytes/width/height/depth/rotate/base
    // with the framebuffer address LAST (offset 64), so XNU read v_baseAddr at
    // offset 40 = garbage (rowbytes<<32|display) and v_rowBytes=0 — vc_attach
    // got a wild framebuffer and the console never initialized (M9a root cause).
    struct boot_args_v {
        uint16_t revision;            // @0
        uint16_t version;             // @2
        uint32_t pad0;                // @4   (implicit pad)
        uint64_t virt_base;           // @8
        uint64_t phys_base;           // @16
        uint64_t mem_size;            // @24
        uint64_t top_of_kernel_data;  // @32
        uint64_t video_base;          // @40  Video.v_baseAddr  <- FB addr FIRST
        uint64_t video_display;       // @48  Video.v_display
        uint64_t video_rowbytes;      // @56  Video.v_rowBytes
        uint64_t video_width;         // @64  Video.v_width
        uint64_t video_height;        // @72  Video.v_height
        uint64_t video_depth;         // @80  Video.v_depth
        uint32_t machine_type;        // @88
        uint32_t pad1;                // @92  (align deviceTreeP)
        uint64_t device_tree_p;       // @96  deviceTreeP
        uint32_t device_tree_len;     // @104 deviceTreeLength
        uint32_t pad2;                // @108 (align CommandLine)
        char cmdline[DARWIN_CMDLINE_MAX];  // @112 CommandLine[1024]
        uint64_t boot_flags;          // @1136 bootFlags
        uint64_t mem_size_actual;     // @1144 memSizeActual
    } ba;
    _Static_assert(offsetof(struct boot_args_v, video_base) == 40, "boot_args video_base off");
    _Static_assert(offsetof(struct boot_args_v, device_tree_p) == 96, "boot_args deviceTreeP off");
    _Static_assert(offsetof(struct boot_args_v, cmdline) == 112, "boot_args CommandLine off");
    memset(&ba, 0, sizeof(ba));
    ba.revision = 2;
    ba.version = 2;
    /* XNU cold start: slide = virtBase - physBase; TTBR0 identity +
     * TTBR1 linear [virtBase,..)->[physBase,..). iBoot passes virtBase =
     * the kernelcache LINKED base (high half on arm64e) so the kernel runs
     * in the HIGH half (TTBR1) and survives arm_vm_init's TTBR0->invalid
     * switch (the M9b SPTM wall). slide=0 made it run low — the switch
     * killed its own mapping. */
    ba.virt_base = mo.min_addr;
    ba.phys_base = load_base;
    ba.mem_size = in->ram_base + in->ram_size - load_base;
    ba.top_of_kernel_data = ba_pa + 0x1000;
    ba.video_base = in->fb_addr - load_base + mo.min_addr;
    ba.video_display = 1;
    ba.video_rowbytes = in->stride;
    ba.video_width = in->width;
    ba.video_height = in->height;
    ba.video_depth = in->depth_bpp ? in->depth_bpp : 32;
    ba.device_tree_p = dt_pa - load_base + mo.min_addr;
    ba.device_tree_len = (uint32_t)dt_size;
    if (in->cmdline) {
        strncpy(ba.cmdline, in->cmdline, DARWIN_CMDLINE_MAX - 1);
    }
    ba.boot_flags = 0;
    ba.mem_size_actual = in->ram_size;

    ba_pa = dt_base + 0x20000ULL;
    memcpy(ram + (ba_pa - in->ram_base), &ba, sizeof(ba));

    out->kernel_entry = load_base + (mo.entry - mo.min_addr);
    out->boot_args_pa = ba_pa;
    out->dt_pa = dt_pa;
    out->dt_size = (uint32_t)dt_size;
    return 0;
}
