#define _GNU_SOURCE
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <linux/ashmem.h>

#define LOG_TAG ScmHook
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#define LORIE_SHARED_STATE_SIZE 1050008
#define LORIE_SHARED_OFF_SURFACE 1353
#define LORIE_SHARED_OFF_WAITFRAME 1354

typedef ssize_t (*sendmsg_fn)(int, const struct msghdr *, int);
static sendmsg_fn real_sendmsg;
static int hook_installed;

static int fix_cmsg_space(struct msghdr *msg) {
    if (!msg || !msg->msg_control || msg->msg_controllen == 0)
        return 0;
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(msg);
    if (!cmsg)
        return 0;
    if (cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS)
        return 0;
    size_t need = CMSG_SPACE(sizeof(int));
    if (msg->msg_controllen >= need && cmsg->cmsg_len == CMSG_LEN(sizeof(int)))
        return 0;
    int fd = -1;
    if (cmsg->cmsg_len >= CMSG_LEN(sizeof(int)))
        memcpy(&fd, CMSG_DATA(cmsg), sizeof(fd));
    else if (msg->msg_controllen >= sizeof(struct cmsghdr) + sizeof(int))
        memcpy(&fd, (char *)msg->msg_control + sizeof(struct cmsghdr), sizeof(fd));
    if (fd < 0)
        return 0;

    static __thread char fixed_buf[CMSG_SPACE(sizeof(int))];
    struct iovec *iov = msg->msg_iov;
    int iovlen = (int)msg->msg_iovlen;
    struct msghdr fixed;
    memset(&fixed, 0, sizeof(fixed));
    fixed.msg_name = msg->msg_name;
    fixed.msg_namelen = msg->msg_namelen;
    fixed.msg_iov = iov;
    fixed.msg_iovlen = (size_t)iovlen;
    fixed.msg_control = fixed_buf;
    fixed.msg_controllen = sizeof(fixed_buf);
    fixed.msg_flags = msg->msg_flags;
    struct cmsghdr *fc = CMSG_FIRSTHDR(&fixed);
    fc->cmsg_len = CMSG_LEN(sizeof(int));
    fc->cmsg_level = SOL_SOCKET;
    fc->cmsg_type = SCM_RIGHTS;
    memcpy(CMSG_DATA(fc), &fd, sizeof(fd));
    *msg = fixed;
    return 1;
}

static ssize_t hooked_sendmsg(int sockfd, const struct msghdr *msg, int flags) {
    if (!real_sendmsg)
        real_sendmsg = (sendmsg_fn)dlsym(RTLD_NEXT, sendmsg);
    if (!real_sendmsg)
        return -1;
    if (!msg)
        return real_sendmsg(sockfd, msg, flags);
    struct msghdr local = *msg;
    int patched = fix_cmsg_space(&local);
    ssize_t n = real_sendmsg(sockfd, patched ? &local : msg, flags);
    if (patched && n >= 0) {
        static int once;
        if (!once) {
            once = 1;
            LOGI(sendmsg SCM_RIGHTS rewritten to CMSG_SPACE);
        }
    }
    return n;
}

static int mprotect_ptr(void *addr, int prot) {
    long ps = sysconf(_SC_PAGESIZE);
    if (ps <= 0) ps = 16384;
    uintptr_t start = (uintptr_t)addr & ~((uintptr_t)ps - 1);
    return mprotect((void *)start, (size_t)ps, prot);
}

static int patch_got_in_module(const char *modpath, void *base, ElfW(Dyn) *dyn) {
    if (!base || !dyn) return 0;
    ElfW(Addr) load_bias = (ElfW(Addr))base;
    ElfW(Sym) *symtab = NULL;
    const char *strtab = NULL;
    ElfW(Rela) *rela = NULL;
    ElfW(Rela) *plt = NULL;
    size_t relasz = 0, pltrelsz = 0;
    for (ElfW(Dyn) *d = dyn; d->d_tag != DT_NULL; d++) {
        switch (d->d_tag) {
            case DT_SYMTAB: symtab = (ElfW(Sym) *)(load_bias + d->d_un.d_ptr); break;
            case DT_STRTAB: strtab = (const char *)(load_bias + d->d_un.d_ptr); break;
            case DT_RELA: rela = (ElfW(Rela) *)(load_bias + d->d_un.d_ptr); break;
            case DT_RELASZ: relasz = d->d_un.d_val; break;
            case DT_JMPREL: plt = (ElfW(Rela) *)(load_bias + d->d_un.d_ptr); break;
            case DT_PLTRELSZ: pltrelsz = d->d_un.d_val; break;
            default: break;
        }
    }
    if (!symtab || !strtab) return 0;

    int patched = 0;
    ElfW(Rela) *tables[2] = { rela, plt };
    size_t sizes[2] = { relasz, pltrelsz };
    for (int t = 0; t < 2; t++) {
        if (!tables[t] || sizes[t] == 0) continue;
        size_t n = sizes[t] / sizeof(ElfW(Rela));
        for (size_t i = 0; i < n; i++) {
            ElfW(Rela) *r = &tables[t][i];
            #if __SIZEOF_POINTER__ == 8
            uint32_t type = (uint32_t)ELF64_R_TYPE(r->r_info);
            uint32_t symi = (uint32_t)(r->r_info >> 32);
#else
            uint32_t type = (uint32_t)ELF32_R_TYPE(r->r_info);
            uint32_t symi = (uint32_t)ELF32_R_SYM(r->r_info);
#endif
            if (type != R_AARCH64_JUMP_SLOT && type != R_AARCH64_GLOB_DAT)
                continue;
            const char *name = strtab + symtab[symi].st_name;
            if (strcmp(name, sendmsg) != 0)
                continue;
            void **got = (void **)(load_bias + r->r_offset);
            if (mprotect_ptr(got, PROT_READ | PROT_WRITE) != 0) {
                LOGW(mprotect GOT failed: %s, strerror(errno));
                continue;
            }
            if (!real_sendmsg) {
                real_sendmsg = (sendmsg_fn)(*got);
                if (!real_sendmsg || real_sendmsg == (sendmsg_fn)hooked_sendmsg)
                    real_sendmsg = (sendmsg_fn)dlsym(RTLD_DEFAULT, sendmsg);
            }
            *got = (void *)hooked_sendmsg;
            mprotect_ptr(got, PROT_READ);
            LOGI(patched sendmsg GOT in %s @ %p, modpath ? modpath : ?, (void *)got);
            patched = 1;
        }
    }
    return patched;
}

static int on_phdr(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    int *count = (int *)data;
    const char *name = info->dlpi_name ? info->dlpi_name : ;
    if (!strstr(name, libXlorie.so) && !strstr(name, Xlorie))
        return 0;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
        if (ph->p_type != PT_DYNAMIC) continue;
        ElfW(Dyn) *dyn = (ElfW(Dyn) *)(info->dlpi_addr + ph->p_vaddr);
        if (patch_got_in_module(name, (void *)info->dlpi_addr, dyn))
            (*count)++;
    }
    return 0;
}

int scm_hook_install(void) {
    if (hook_installed)
        return 1;
    if (!real_sendmsg)
        real_sendmsg = (sendmsg_fn)dlsym(RTLD_DEFAULT, sendmsg);
    int count = 0;
    dl_iterate_phdr(on_phdr, &count);
    if (count > 0) {
        hook_installed = 1;
        LOGI(scm sendmsg hook installed modules=%d pagesz=%ld, count, sysconf(_SC_PAGESIZE));
        return 1;
    }
    LOGW(scm sendmsg hook: libXlorie GOT not found yet);
    return 0;
}

void scm_hook_log_stats(void) {
    LOGI(scm: wire-fd + size-scan + sendmsg-hook=%d, hook_installed);
}

static off_t fd_region_size(int fd) {
    struct stat st;
    if (fstat(fd, &st) == 0 && st.st_size > 0)
        return st.st_size;
#ifdef ASHMEM_GET_SIZE
    int asz = ioctl(fd, ASHMEM_GET_SIZE, NULL);
    if (asz > 0) return (off_t)asz;
#endif
    off_t end = lseek(fd, 0, SEEK_END);
    lseek(fd, 0, SEEK_SET);
    if (end > 0) return end;
    return 0;
}

int scm_scan_shared_state(void **out_ptr, size_t *out_size, int *out_fd) {
    static int logged_miss;
    DIR *d = opendir(/proc/self/fd);
    if (!d) return 0;
    struct dirent *ent;
    int found = 0;
    while ((ent = readdir(d)) != NULL) {
        if (ent->d_name[0] == .) continue;
        int fd = atoi(ent->d_name);
        if (fd < 3) continue;
        off_t sz = fd_region_size(fd);
        if (sz != (off_t)LORIE_SHARED_STATE_SIZE)
            continue;
        void *ptr = mmap(NULL, LORIE_SHARED_STATE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (ptr == MAP_FAILED) continue;
        uint8_t *bytes = (uint8_t *)ptr;
        bytes[LORIE_SHARED_OFF_SURFACE] = 1;
        bytes[LORIE_SHARED_OFF_WAITFRAME] = 0;
        if (out_ptr) *out_ptr = ptr;
        if (out_size) *out_size = LORIE_SHARED_STATE_SIZE;
        if (out_fd) *out_fd = dup(fd);
        LOGI(shared state via fd=%d size=%lld, fd, (long long)sz);
        found = 1;
        logged_miss = 0;
        break;
    }
    closedir(d);
    if (!found && !logged_miss) {
        logged_miss = 1;
        LOGW(shared state scan: not found yet);
    }
    return found;
}

int scm_scan_buffer_fd(size_t want_size, int *out_fd) {
    DIR *d = opendir(/proc/self/fd);
    if (!d) return -1;
    struct dirent *ent;
    int best = -1;
    while ((ent = readdir(d)) != NULL) {
        if (ent->d_name[0] == .) continue;
        int fd = atoi(ent->d_name);
        if (fd < 3) continue;
        off_t sz = fd_region_size(fd);
        if (sz == (off_t)want_size) {
            best = dup(fd);
            break;
        }
    }
    closedir(d);
    if (out_fd) *out_fd = best;
    return best;
}
