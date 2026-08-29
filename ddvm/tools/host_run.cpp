#include "vm.h"
#include <cstdio>
#include <string>

using namespace dd;

int main(int argc, char** argv) {
    if (argc < 2) return 2;
    bool use_jit = true, idmap = false, bootdisk = false, idmap16k = false;
    uint32_t smp = 1;
    std::string expect = "Hello VM!";
    std::string disk;
    std::string uart_in;
    int inject_at = 1000;
    for (int i = 2; i < argc; i++) {
        std::string a = argv[i];
        if (a == "--interp") use_jit = false;
        else if (a == "--idmap") idmap = true;
        else if (a == "--idmap16k") idmap16k = true;
        else if (a == "--boot-disk") bootdisk = true;
        else if (a == "--smp" && i + 1 < argc) smp = uint32_t(std::stoul(argv[++i]));
        else if (a == "--expect" && i + 1 < argc) expect = argv[++i];
        else if (a == "--disk" && i + 1 < argc) disk = argv[++i];
        else if (a == "--uart-in" && i + 1 < argc) uart_in = argv[++i];
        else if (a == "--inject-at" && i + 1 < argc) inject_at = std::stoi(argv[++i]);
    }
    if (smp < 1) smp = 1;
    if (smp > 8) smp = 8;

    Config cfg;
    cfg.ram_bytes = 32ull << 20;
    cfg.width = 64;
    cfg.height = 64;
    cfg.jit = use_jit;
    cfg.smp = smp;
    if (!disk.empty()) cfg.disk = disk;

    Vm vm;
    if (!vm.create(cfg)) return 3;
    std::string uart;
    vm.on_uart([&](char c) { uart.push_back(c); });
    vm.set_jit(use_jit);

    if (bootdisk) {
        if (disk.empty() || !vm.attach_disk(disk) || !vm.boot_disk(1u << 20)) return 4;
    } else {
        if (!vm.load_kernel_file(argv[1])) return 4;
        if (!disk.empty() && !vm.attach_disk(disk)) return 4;
    }
    if (idmap) vm.install_idmap();
    if (idmap16k) vm.install_idmap16k();

    for (int step = 0; step < 800000; step++) {
        if (!uart_in.empty() && step == inject_at) {
            vm.uart_in(uart_in.data(), uart_in.size());
        }
        auto e = vm.tick(32);
        if (e.reason == Exit::Hlt || e.reason == Exit::Shutdown) break;
        if (e.reason == Exit::Inval || e.reason == Exit::Fault) {
            std::printf("fail reason=%d uart=%s\n", int(e.reason), uart.c_str());
            return 1;
        }
        if (uart.find(expect) != std::string::npos) break;
    }

    std::printf("uart=%s insns=%llu jit_hits=%llu mode=%s mmu=%d smp=%u\n",
                uart.c_str(),
                (unsigned long long)vm.insns(),
                (unsigned long long)vm.jit_hits(),
                use_jit ? "jit" : "interp",
                int(vm.mmu_on()),
                vm.smp());
    return uart.find(expect) == std::string::npos;
}
