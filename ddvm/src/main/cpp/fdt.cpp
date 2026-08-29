#include "fdt.h"
#include <cstring>

namespace dd {
namespace {

constexpr uint32_t FDT_BEGIN_NODE = 1, FDT_END_NODE = 2, FDT_PROP = 3, FDT_END = 9;

struct W {
    std::vector<uint8_t> st, strs;
    std::vector<std::pair<std::string, uint32_t>> map;
    void align() { while (st.size() % 4) st.push_back(0); }
    void u32(uint32_t v) {
        st.push_back(uint8_t(v >> 24)); st.push_back(uint8_t(v >> 16));
        st.push_back(uint8_t(v >> 8)); st.push_back(uint8_t(v));
    }
    uint32_t intern(const std::string& name) {
        for (auto& p : map) if (p.first == name) return p.second;
        uint32_t off = uint32_t(strs.size());
        map.push_back({name, off});
        strs.insert(strs.end(), name.begin(), name.end());
        strs.push_back(0);
        return off;
    }
    void begin(const std::string& name) {
        u32(FDT_BEGIN_NODE);
        st.insert(st.end(), name.begin(), name.end());
        st.push_back(0);
        align();
    }
    void end() { u32(FDT_END_NODE); }
    void prop(const std::string& name, const uint8_t* data, uint32_t n) {
        u32(FDT_PROP); u32(n); u32(intern(name));
        if (n && data) st.insert(st.end(), data, data + n);
        align();
    }
    void prop_u32s(const std::string& name, const uint32_t* v, size_t n) {
        std::vector<uint8_t> b(n * 4);
        for (size_t i = 0; i < n; i++) {
            b[i * 4] = uint8_t(v[i] >> 24); b[i * 4 + 1] = uint8_t(v[i] >> 16);
            b[i * 4 + 2] = uint8_t(v[i] >> 8); b[i * 4 + 3] = uint8_t(v[i]);
        }
        prop(name, b.data(), uint32_t(b.size()));
    }
    void prop_u64s(const std::string& name, const uint64_t* v, size_t n) {
        std::vector<uint8_t> b(n * 8);
        for (size_t i = 0; i < n; i++) {
            for (int k = 0; k < 8; k++) b[i * 8 + k] = uint8_t(v[i] >> (8 * (7 - k)));
        }
        prop(name, b.data(), uint32_t(b.size()));
    }
    void prop_str(const std::string& name, const std::string& v) {
        prop(name, reinterpret_cast<const uint8_t*>(v.c_str()), uint32_t(v.size() + 1));
    }
    void prop_empty(const std::string& name) { prop(name, nullptr, 0); }
};

} // namespace

std::vector<uint8_t> build_fdt(const FdtBuild& b) {
    W w;
    w.begin("");
    uint32_t ac2[] = {2}; w.prop_u32s("#address-cells", ac2, 1);
    uint32_t sc2[] = {2}; w.prop_u32s("#size-cells", sc2, 1);
    w.prop_str("compatible", "linux,dummy-virt");
    w.prop_str("model", "DarwinDroid");
    uint32_t iparent[] = {1}; w.prop_u32s("interrupt-parent", iparent, 1);

    w.begin("chosen");
    w.prop_str("bootargs", b.bootargs);
    w.prop_str("stdout-path", "/pl011@9000000");
    if (b.initrd_end > b.initrd_start) {
        uint64_t ir[] = {b.initrd_start, b.initrd_end};
        w.prop_u64s("linux,initrd-start", ir, 1);
        w.prop_u64s("linux,initrd-end", ir + 1, 1);
    }
    w.end();

    w.begin("memory@80000000");
    w.prop_str("device_type", "memory");
    uint64_t mem[] = {b.ram_base, b.ram_size};
    w.prop_u64s("reg", mem, 2);
    w.end();

    w.begin("cpus");
    uint32_t ac1[] = {1}; w.prop_u32s("#address-cells", ac1, 1);
    uint32_t sc0[] = {0}; w.prop_u32s("#size-cells", sc0, 1);
    w.begin("cpu@0");
    w.prop_str("device_type", "cpu");
    w.prop_str("compatible", "arm,cortex-a57");
    uint32_t reg0[] = {0}; w.prop_u32s("reg", reg0, 1);
    w.prop_str("enable-method", "psci");
    w.end();
    w.end();

    w.begin("psci");
    w.prop_str("compatible", "arm,psci-0.2");
    w.prop_str("method", "smc");
    w.end();

    w.begin("timer");
    w.prop_str("compatible", "arm,armv8-timer");
    uint32_t tirq[] = {1, 13, 0xf08, 1, 14, 0xf08, 1, 11, 0xf08, 1, 10, 0xf08};
    w.prop_u32s("interrupts", tirq, 12);
    w.prop_empty("always-on");
    w.end();

    w.begin("intc@8000000");
    {
        static const uint8_t comp[] = {
            'a','r','m',',','c','o','r','t','e','x','-','a','1','5','-','g','i','c',0,
            'a','r','m',',','g','i','c','-','4','0','0',0
        };
        w.prop("compatible", comp, sizeof(comp));
    }
    uint32_t ic[] = {3}; w.prop_u32s("#interrupt-cells", ic, 1);
    w.prop_empty("interrupt-controller");
    uint32_t ph[] = {1}; w.prop_u32s("phandle", ph, 1);
    w.prop_u32s("linux,phandle", ph, 1);
    uint64_t greg[] = {0x08000000ULL, 0x10000ULL, 0x08010000ULL, 0x10000ULL};
    w.prop_u64s("reg", greg, 4);
    w.end();

    w.begin("pl011@9000000");
    {
        const char comp[] = "arm,pl011\0arm,primecell";
        w.prop("compatible", reinterpret_cast<const uint8_t*>(comp), sizeof(comp));
    }
    uint64_t ureg[] = {0x09000000ULL, 0x1000ULL};
    w.prop_u64s("reg", ureg, 2);
    uint32_t uirq[] = {0, 1, 4};
    w.prop_u32s("interrupts", uirq, 3);
    uint32_t clk[] = {24000000};
    w.prop_u32s("clock-frequency", clk, 1);
    w.end();

    if (b.fb_w && b.fb_h) {
        w.begin("simplefb@10000000");
        w.prop_str("compatible", "simple-framebuffer");
        uint64_t freg[] = {0x10000000ULL, uint64_t(b.fb_w) * b.fb_h * 4};
        w.prop_u64s("reg", freg, 2);
        uint32_t wh[] = {b.fb_w, b.fb_h, b.fb_w * 4};
        w.prop_u32s("width", wh, 1);
        w.prop_u32s("height", wh + 1, 1);
        w.prop_u32s("stride", wh + 2, 1);
        w.prop_str("format", "a8r8g8b8");
        w.end();
    }

    w.end();
    w.u32(FDT_END);

    std::vector<uint8_t> rsv;
    auto rsv_u64 = [&](uint64_t v) {
        for (int k = 7; k >= 0; k--) rsv.push_back(uint8_t(v >> (8 * k)));
    };
    if (b.reserve_size) {
        rsv_u64(b.reserve_base);
        rsv_u64(b.reserve_size);
    }
    rsv_u64(0);
    rsv_u64(0);
    uint32_t off_rsv = 40;
    uint32_t off_struct = off_rsv + uint32_t(rsv.size());
    uint32_t off_strings = off_struct + uint32_t(w.st.size());
    uint32_t totalsize = off_strings + uint32_t(w.strs.size());
    auto be = [](uint32_t v) {
        return std::vector<uint8_t>{uint8_t(v >> 24), uint8_t(v >> 16), uint8_t(v >> 8), uint8_t(v)};
    };
    std::vector<uint8_t> out;
    auto app = [&](const std::vector<uint8_t>& x) { out.insert(out.end(), x.begin(), x.end()); };
    app(be(0xd00dfeed));
    app(be(totalsize));
    app(be(off_struct));
    app(be(off_strings));
    app(be(off_rsv));
    app(be(17));
    app(be(17));
    app(be(0));
    app(be(uint32_t(w.strs.size())));
    app(be(uint32_t(w.st.size())));
    app(rsv);
    app(w.st);
    app(w.strs);
    while (out.size() & 7) out.push_back(0);
    uint32_t ts = uint32_t(out.size());
    out[4] = uint8_t(ts >> 24); out[5] = uint8_t(ts >> 16);
    out[6] = uint8_t(ts >> 8); out[7] = uint8_t(ts);
    return out;
}

} // namespace dd
