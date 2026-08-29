cmake_minimum_required(VERSION 3.22.1)
project(pocketddvm LANGUAGES C CXX ASM)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(pocketddvm SHARED
    jni.cpp
    mem.cpp
    mmu.cpp
    cpu.cpp
    jit.cpp
    dev.cpp
    vm.cpp
    fdt.cpp
    darwin/lzvn_decode.c
    darwin/booter.c
    trampoline.S
)

target_include_directories(pocketddvm PRIVATE ${CMAKE_CURRENT_SOURCE_DIR} ${CMAKE_CURRENT_SOURCE_DIR}/darwin)
target_compile_options(pocketddvm PRIVATE -O3 -fvisibility=hidden -Wall -Wextra -Wno-unused-parameter)
find_library(log-lib log)
find_library(android-lib android)
target_link_libraries(pocketddvm ${log-lib} ${android-lib})

target_link_options(pocketddvm PRIVATE "-Wl,-z,max-page-size=16384")
