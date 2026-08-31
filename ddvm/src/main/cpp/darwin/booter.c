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
    uint8_t *strings;
    size_t strings_cap;
    size_t strings_off;
    int ok;
};

static void dt_u32(struct dt_writer *w, uint32_t v) {
    if (w->off + 4 > w->cap) { w->ok = 0; return; }
    w->buf[w->off++] = (uint8_t)(v >> 24);
    w->buf[w->off++] = (uint8_t)(v >> 16);
    w->buf[w->off++] = (uint8_t)(v >> 8);
    w->buf[w->off++] = (uint8_t)v;
}

static void dt_align(struct dt_writer *w) {
    while (w->off & 3) {
        if (w->off + 1 > w->cap) { w->ok = 0; return; }
        w->buf[w->off++] = 0;
    }
}

static uint32_t dt_intern(struct dt_writer *w, const char *name) {
    size_t nlen = strlen(name);
    for (size_t i = 0; i < w->strings_off; ) {
        size_t l = strlen((const char *)w->strings + i);
        if (l == nlen && memcmp(w->strings + i, name, nlen) == 0) return (uint32_t)i;
        i += l + 1;
    }
    if (w->strings_off + nlen + 1 > w->strings_cap) { w->ok = 0; return 0; }
    memcpy(w->strings + w->strings_off, name, nlen + 1);
    uint32_t off = (uint32_t)w->strings_off;
    w->strings_off += nlen + 1;
    return off;
}

static void dt_begin_node(struct dt_writer *w, const char *name) {
    dt_u32(w, 1);
    size_t nlen = strlen(name);
    if (w->off + nlen + 1 > w->cap) { w->ok = 0; return; }
    memcpy(w->buf + w->off, name, nlen + 1);
    w->off += nlen + 1;
    dt_align(w);
}

static void dt_end_node(struct dt_writer *w) {
    dt_u32(w, 2);
}

static void dt_prop(struct dt_writer *w, const char *name, const void *data, uint32_t n) {
    dt_u32(w, 3);
    dt_u32(w, n);
    dt_u32(w, dt_intern(w, name));
    if (n) {
        if (w->off + n > w->cap) { w->ok = 0; return; }
        memcpy(w->buf + w->off, data, n);
        w->off += n;
    }
    dt_align(w);
}

static void dt_prop_u32(struct dt_writer *w, const char *name, uint32_t v) {
    uint8_t b[4] = { (uint8_t)(v >> 24), (uint8_t)(v >> 16), (uint8_t)(v >> 8), (uint8_t)v };
    dt_prop(w, name, b, 4);
}

static void dt_prop_str(struct dt_writer *w, const char *name, const char *s) {
    dt_prop(w, name, s, (uint32_t)strlen(s) + 1);
}

static void dt_prop_u32_list(struct dt_writer *w, const char *name, const uint32_t *v, size_t n) {
    uint8_t b[64];
    for (size_t i = 0; i < n && i < 16; i++) {
        b[i * 4] = (uint8_t)(v[i] >> 24);
        b[i * 4 + 1] = (uint8_t)(v[i] >> 16);
        b[i * 4 + 2] = (uint8_t)(v[i] >> 8);
        b[i * 4 + 3] = (uint8_t)v[i];
    }
    dt_prop(w, name, b, (uint32_t)(n * 4));
}

static void dt_prop_u64_list(struct dt_writer *w, const char *name, const uint64_t *v, size_t n) {
    uint8_t b[128];
    for (size_t i = 0; i < n && i < 16; i++) {
        for (int k = 0; k < 8; k++) b[i * 8 + k] = (uint8_t)(v[i] >> (8 * (7 - k)));
    }
    dt_prop(w, name, b, (uint32_t)(n * 8));
}

#define DT_BUF_CAP   (256 * 1024)
#define DT_STR_CAP   (32 * 1024)

static uint8_t g_dt_buf[DT_BUF_CAP];
static uint8_t g_dt_strings[DT_STR_CAP];

static void fdt_header_set(uint8_t* p, uint32_t total, uint32_t struct_off,
                           uint32_t strings_off, uint32_t rsv_off,
                           uint32_t strings_len, uint32_t struct_len) {
    uint32_t vals[9] = { total, struct_off, strings_off, rsv_off, 17, 17, 0, strings_len, struct_len };
    for (int i = 0; i < 9; i++) {
        uint32_t v = vals[i];
        p[4 + i * 4] = (uint8_t)(v >> 24);
        p[5 + i * 4] = (uint8_t)(v >> 16);
        p[6 + i * 4] = (uint8_t)(v >> 8);
        p[7 + i * 4] = (uint8_t)v;
    }
}

static size_t build_adt(const struct darwin_boot_in *in, uint64_t fb_pa) {
    struct dt_writer w;
    memset(&w, 0, sizeof(w));
    w.buf = g_dt_buf;
    w.cap = DT_BUF_CAP;
    w.strings = g_dt_strings;
    w.strings_cap = DT_STR_CAP;
    w.ok = 1;

    dt_begin_node(&w, "");
    dt_prop_str(&w, "compatible", "AppleVM,Virtualization");
    dt_prop_u32(&w, "#address-cells", 2);
    dt_prop_u32(&w, "#size-cells", 2);

    dt_begin_node(&w, "chosen");
    dt_prop_str(&w, "name", "chosen");
    dt_prop_str(&w, "bootargs", in->cmdline ? in->cmdline : "");
    dt_end_node(&w);

    dt_begin_node(&w, "memory-map");
    dt_begin_node(&w, "BootArgs");
    uint64_t ba[] = { DARWIN_BOOTARGS_OFF + in->ram_base, 0x1000 };
    dt_prop_u64_list(&w, "reg", ba, 2);
    dt_end_node(&w);
    dt_begin_node(&w, "DeviceTree");
    uint64_t dtv[] = { DARWIN_DT_LOAD_OFF + in->ram_base, 0x20000 };
    dt_prop_u64_list(&w, "reg", dtv, 2);
    dt_end_node(&w);
    dt_end_node(&w);

    dt_begin_node(&w, "cpus");
    dt_prop_str(&w, "name", "cpus");
    dt_begin_node(&w, "cpu0");
    dt_prop_str(&w, "name", "cpu");
    dt_prop_str(&w, "compatible", "apple,arm,virtual");
    dt_prop_u32(&w, "state", 3);
    uint32_t cpu_reg[] = { 0, 0 };
    dt_prop_u32_list(&w, "reg", cpu_reg, 2);
    dt_prop_u32(&w, "clock-frequency", 24000000);
    dt_prop_u32(&w, "timebase-frequency", 24000000);
    dt_prop_u32(&w, "bus-frequency", 24000000);
    dt_prop_u32(&w, "performance-state", 1);
    dt_end_node(&w);
    dt_end_node(&w);

    dt_begin_node(&w, "memory");
    dt_prop_str(&w, "name", "memory");
    uint64_t mem_reg[] = { in->ram_base, in->ram_size };
    dt_prop_u64_list(&w, "reg", mem_reg, 2);
    dt_end_node(&w);

    dt_begin_node(&w, "arm-io");
    dt_prop_str(&w, "name", "arm-io");

    dt_begin_node(&w, "uart0");
    dt_prop_str(&w, "name", "uart");
    dt_prop_str(&w, "compatible", "arm,pl011");
    uint64_t uart_reg[] = { 0x09000000ULL, 0x1000 };
    dt_prop_u64_list(&w, "reg", uart_reg, 2);
    dt_end_node(&w);

    dt_begin_node(&w, "aic");
    dt_prop_str(&w, "name", "aic");
    dt_prop_str(&w, "compatible", "apple,virtual-aic");
    dt_prop_u32(&w, "#interrupt-cells", 3);
    uint64_t aic_reg[] = { 0x090A0000ULL, 0x10000 };
    dt_prop_u64_list(&w, "reg", aic_reg, 2);
    dt_end_node(&w);

    dt_begin_node(&w, "framebuffer");
    dt_prop_str(&w, "name", "framebuffer");
    uint64_t fb_reg[] = { fb_pa, (uint64_t)in->width * in->height * 4 };
    dt_prop_u64_list(&w, "reg", fb_reg, 2);
    dt_prop_u32(&w, "width", in->width);
    dt_prop_u32(&w, "height", in->height);
    dt_prop_u32(&w, "stride", in->stride);
    dt_prop_u32(&w, "format", FOURCC('R', 'G', 'B', 'A'));
    dt_end_node(&w);

    dt_begin_node(&w, "virtio");
    dt_prop_str(&w, "name", "virtio");
    dt_prop_str(&w, "compatible", "apple,virtio");
    uint64_t vreg[] = { 0x0A000000ULL, 0x1000 };
    dt_prop_u64_list(&w, "reg", vreg, 2);
    dt_end_node(&w);

    dt_end_node(&w);

    dt_end_node(&w);
    dt_u32(&w, 9);

    if (!w.ok) return 0;

    size_t rsv_off = 40;
    size_t struct_off = rsv_off + 32;
    size_t strings_off = struct_off + w.off;
    size_t total = strings_off + w.strings_off;
    while (total & 7) total++;
    if (total > DT_BUF_CAP) return 0;

    uint8_t* out = g_dt_buf;
    memmove(out + strings_off, g_dt_strings, w.strings_off);
    memmove(out + struct_off, out, w.off);
    static const uint8_t kFdtHeader[40] = {
        0xd0, 0x0d, 0xfe, 0xed, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    };
    memcpy(out, kFdtHeader, 40);
    fdt_header_set(out, (uint32_t)total, (uint32_t)struct_off,
                   (uint32_t)strings_off, (uint32_t)rsv_off,
                   (uint32_t)w.strings_off, (uint32_t)w.off);
    return total;
}

struct macho_out {
    uint64_t entry;
    uint64_t min_addr;
    uint64_t max_addr;
};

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
    uint64_t load_base = in->ram_base + 0x40000ULL;
    if (load_macho(in->cache, in->cache_len, load_base, ram, in->ram_base, in->ram_size, &mo, out->error, sizeof(out->error)) != 0) {
        return -1;
    }
    uint64_t dt_pa = in->ram_base + DARWIN_DT_LOAD_OFF;
    size_t dt_size = build_adt(in, in->fb_addr);
    if (dt_size == 0) {
        snprintf(out->error, sizeof(out->error), "adt build failed");
        return -1;
    }
    if (dt_size > 0x20000) {
        snprintf(out->error, sizeof(out->error), "adt too large: %zu", dt_size);
        return -1;
    }
    memcpy(ram + (dt_pa - in->ram_base), g_dt_buf, dt_size);
    struct boot_args_v {
        uint16_t revision;
        uint16_t version;
        uint64_t virt_base;
        uint64_t phys_base;
        uint64_t mem_size;
        uint64_t top_of_kernel_data;
        uint64_t video_base;
        uint32_t video_display;
        uint32_t video_rowbytes;
        uint32_t video_width;
        uint32_t video_height;
        uint32_t video_depth;
        uint32_t machine_type;
        uint64_t device_tree_p;
        uint32_t device_tree_len;
        char cmdline[DARWIN_CMDLINE_MAX];
        uint64_t boot_flags;
        uint64_t mem_size_actual;
    } ba;
    memset(&ba, 0, sizeof(ba));
    ba.revision = 2;
    ba.version = 2;
    ba.virt_base = in->ram_base;
    ba.phys_base = in->ram_base;
    ba.mem_size = in->ram_size;
    ba.top_of_kernel_data = load_base + (mo.max_addr - mo.min_addr) + 0x100000ULL;
    ba.video_base = in->fb_addr;
    ba.video_display = 0;
    ba.video_rowbytes = in->stride;
    ba.video_width = in->width;
    ba.video_height = in->height;
    ba.video_depth = in->depth_bpp ? in->depth_bpp : 32;
    ba.machine_type = 2;
    ba.device_tree_p = dt_pa;
    ba.device_tree_len = (uint32_t)dt_size;
    if (in->cmdline) {
        strncpy(ba.cmdline, in->cmdline, DARWIN_CMDLINE_MAX - 1);
    }
    ba.boot_flags = 0;
    ba.mem_size_actual = in->ram_size;
    uint64_t ba_pa = in->ram_base + DARWIN_BOOTARGS_OFF;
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
    uint64_t load_base = in->ram_base + 0x40000ULL;
    if (load_macho(kernel, kernel_len, load_base, ram, in->ram_base, in->ram_size, &mo, out->error, sizeof(out->error)) != 0) {
        return -1;
    }

    uint64_t dt_pa = in->ram_base + DARWIN_DT_LOAD_OFF;
    size_t dt_size = build_adt(in, in->fb_addr);
    if (dt_size == 0) {
        snprintf(out->error, sizeof(out->error), "adt build failed");
        return -1;
    }
    if (dt_size > 0x20000) {
        snprintf(out->error, sizeof(out->error), "adt too large: %zu", dt_size);
        return -1;
    }
    memcpy(ram + (dt_pa - in->ram_base), g_dt_buf, dt_size);

    struct boot_args_v {
        uint16_t revision;
        uint16_t version;
        uint64_t virt_base;
        uint64_t phys_base;
        uint64_t mem_size;
        uint64_t top_of_kernel_data;
        uint64_t video_base;
        uint32_t video_display;
        uint32_t video_rowbytes;
        uint32_t video_width;
        uint32_t video_height;
        uint32_t video_depth;
        uint32_t machine_type;
        uint64_t device_tree_p;
        uint32_t device_tree_len;
        char cmdline[DARWIN_CMDLINE_MAX];
        uint64_t boot_flags;
        uint64_t mem_size_actual;
    } ba;
    memset(&ba, 0, sizeof(ba));
    ba.revision = 2;
    ba.version = 2;
    ba.virt_base = in->ram_base;
    ba.phys_base = in->ram_base;
    ba.mem_size = in->ram_size;
    ba.top_of_kernel_data = load_base + (mo.max_addr - mo.min_addr) + 0x100000ULL;
    ba.video_base = in->fb_addr;
    ba.video_display = 0;
    ba.video_rowbytes = in->stride;
    ba.video_width = in->width;
    ba.video_height = in->height;
    ba.video_depth = in->depth_bpp ? in->depth_bpp : 32;
    ba.machine_type = 2;
    ba.device_tree_p = dt_pa;
    ba.device_tree_len = (uint32_t)dt_size;
    if (in->cmdline) {
        strncpy(ba.cmdline, in->cmdline, DARWIN_CMDLINE_MAX - 1);
    }
    ba.boot_flags = 0;
    ba.mem_size_actual = in->ram_size;

    uint64_t ba_pa = in->ram_base + DARWIN_BOOTARGS_OFF;
    memcpy(ram + (ba_pa - in->ram_base), &ba, sizeof(ba));

    out->kernel_entry = load_base + (mo.entry - mo.min_addr);
    out->boot_args_pa = ba_pa;
    out->dt_pa = dt_pa;
    out->dt_size = (uint32_t)dt_size;
    return 0;
}
