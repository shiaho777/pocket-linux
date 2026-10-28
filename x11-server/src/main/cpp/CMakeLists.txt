cmake_minimum_required(VERSION 3.22.1)

project("x11-renderer")

add_library(x11-renderer SHARED
    x11_jni.c
    renderer.c
    connection.c
    input.c
)

target_include_directories(x11-renderer PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_link_libraries(x11-renderer
    android
    log
    dl
    EGL

    GLESv3
)

if(ANDROID_NATIVE_API_LEVEL GREATER_EQUAL 26)
    target_link_libraries(x11-renderer nativewindow)
endif()
