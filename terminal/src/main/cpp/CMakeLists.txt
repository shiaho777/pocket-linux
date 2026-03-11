cmake_minimum_required(VERSION 3.22.1)

project("terminal-jni")

add_library(terminal-jni SHARED
    terminal-jni.c
)

target_link_libraries(terminal-jni
    android
    log
)
