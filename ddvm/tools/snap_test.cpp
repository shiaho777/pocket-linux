#include "vm.h"
#include <cstdio>
#include <string>

using namespace dd;

int main(int argc, char** argv) {
    if (argc < 2) return 2;
    const char* bin = argv[1];
    const char* snap = argc > 2 ? argv[2] : "/tmp/dd_snap.bin";

    Config cfg;
    cfg.ram_bytes = 32ull << 20;
    cfg.width = 64;
    cfg.height = 64;
    cfg.jit = false;

    Vm vm;
    if (!vm.create(cfg)) return 3;
    std::string uart;
    vm.on_uart([&](char c) { uart.push_back(c); });
    vm.set_jit(false);
    if (!vm.load_kernel_file(bin)) return 4;
    if (!vm.snapshot(snap)) {
        std::printf("snap fail\n");
        return 5;
    }

    uint8_t junk[8] = { 0xD4, 0x00, 0x00, 0x00, 0xD4, 0x00, 0x00, 0x00 };
    if (!vm.load_kernel(junk, sizeof(junk))) return 6;
    uart.clear();
    if (!vm.restore(snap)) {
        std::printf("restore fail\n");
        return 7;
    }

    for (int i = 0; i < 200000; i++) {
        auto e = vm.tick(32);
        if (e.reason == Exit::Hlt || e.reason == Exit::Shutdown) break;
        if (e.reason == Exit::Inval || e.reason == Exit::Fault) {
            std::printf("fail after restore uart=%s\n", uart.c_str());
            return 1;
        }
        if (uart.find("Hello VM!") != std::string::npos) break;
    }
    std::printf("snap ok uart=%s\n", uart.c_str());
    return uart.find("Hello VM!") == std::string::npos;
}
