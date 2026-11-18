/* PocketLinux Android shim: mesa's os_misc.c includes <log/log.h> and
 * <cutils/properties.h>, which are AOSP platform headers not present in
 * the NDK. Provide the minimal subset it actually uses. */
#ifndef POCKETLINUX_SHIM_LOG_H
#define POCKETLINUX_SHIM_LOG_H
#include <android/log.h>
#ifndef LOG_PRI
#define LOG_PRI(prio, tag, ...) __android_log_print(prio, tag, __VA_ARGS__)
#endif
#endif
