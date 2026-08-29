#include "vm.h"
#include <android/native_window_jni.h>
#include <jni.h>
#include <memory>
#include <cstring>
#include <mutex>
#include <exception>
#include <vector>
#include <string>

namespace {
std::mutex gmu;
JavaVM* jvm{};
jobject gcb{};
jclass gcb_cls{};
jmethodID m_uart{};
jmethodID m_state{};
std::unique_ptr<dd::Vm> gvm;

JNIEnv* env_of() {
    JNIEnv* e{};
    if (jvm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6) == JNI_EDETACHED)
        jvm->AttachCurrentThread(&e, nullptr);
    return e;
}

void clear_cb(JNIEnv* env) {
    if (gcb) { env->DeleteGlobalRef(gcb); gcb = nullptr; }
    if (gcb_cls) { env->DeleteGlobalRef(gcb_cls); gcb_cls = nullptr; }
    m_uart = m_state = nullptr;
}

void bind_cb(JNIEnv* env, jobject cb) {
    clear_cb(env);
    if (!cb) return;
    gcb = env->NewGlobalRef(cb);
    jclass local = env->GetObjectClass(cb);
    gcb_cls = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    m_uart = env->GetMethodID(gcb_cls, "onUart", "(B)V");
    m_state = env->GetMethodID(gcb_cls, "onState", "(I)V");
}

void call_uart(char c) {
    if (!jvm) return;
    jobject cb{};
    jmethodID m{};
    {
        std::lock_guard<std::mutex> g(gmu);
        cb = gcb;
        m = m_uart;
        if (!cb || !m) return;
    }
    JNIEnv* e = env_of();
    jobject local = e->NewLocalRef(cb);
    if (!local) return;
    e->CallVoidMethod(local, m, jbyte(c));
    if (e->ExceptionCheck()) e->ExceptionClear();
    e->DeleteLocalRef(local);
}

void call_state(dd::State s) {
    if (!jvm) return;
    jobject cb{};
    jmethodID m{};
    {
        std::lock_guard<std::mutex> g(gmu);
        cb = gcb;
        m = m_state;
        if (!cb || !m) return;
    }
    JNIEnv* e = env_of();
    jobject local = e->NewLocalRef(cb);
    if (!local) return;
    e->CallVoidMethod(local, m, jint(s));
    if (e->ExceptionCheck()) e->ExceptionClear();
    e->DeleteLocalRef(local);
}

dd::Vm* take_vm() {
    std::lock_guard<std::mutex> g(gmu);
    return gvm.get();
}
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    jvm = vm;
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeCreate(JNIEnv*, jobject, jlong ram, jint w, jint h, jboolean jit) {
    std::unique_ptr<dd::Vm> v = std::make_unique<dd::Vm>();
    dd::Config c;
    c.ram_bytes = uint64_t(ram);
    c.width = uint32_t(w);
    c.height = uint32_t(h);
    c.jit = jit;
    if (!v->create(c)) return JNI_FALSE;
    v->on_uart([](char ch) { call_uart(ch); });
    v->on_state([](dd::State s) { call_state(s); });
    std::unique_ptr<dd::Vm> old;
    {
        std::lock_guard<std::mutex> g(gmu);
        old = std::move(gvm);
        gvm = std::move(v);
    }
    if (old) { old->stop(); old->destroy(); }
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeDestroy(JNIEnv* env, jobject) {
    std::unique_ptr<dd::Vm> dead;
    {
        std::lock_guard<std::mutex> g(gmu);
        dead = std::move(gvm);
        clear_cb(env);
    }
    if (dead) { dead->stop(); dead->destroy(); }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeLoadKernelFile(JNIEnv* env, jobject, jstring path) {
    if (!path) return JNI_FALSE;
    const char* p = env->GetStringUTFChars(path, nullptr);
    std::string sp = p ? p : "";
    env->ReleaseStringUTFChars(path, p);
    dd::Vm* v = take_vm();
    if (!v) return JNI_FALSE;
    return v->load_kernel_file(sp) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeStart(JNIEnv*, jobject) {
    try {
        dd::Vm* v = take_vm();
        if (!v) return JNI_FALSE;
        return v->start() ? JNI_TRUE : JNI_FALSE;
    } catch (...) { return JNI_FALSE; }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativePause(JNIEnv*, jobject) {
    if (auto* v = take_vm()) v->pause();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeResume(JNIEnv*, jobject) {
    if (auto* v = take_vm()) v->resume();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeStop(JNIEnv*, jobject) {
    if (auto* v = take_vm()) v->stop();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeSetCallback(JNIEnv* env, jobject, jobject cb) {
    std::lock_guard<std::mutex> g(gmu);
    bind_cb(env, cb);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeUartIn(JNIEnv* env, jobject, jstring s) {
    if (!s) return;
    const char* p = env->GetStringUTFChars(s, nullptr);
    std::string sp = p ? p : "";
    env->ReleaseStringUTFChars(s, p);
    if (auto* v = take_vm()) v->uart_in(sp.c_str(), sp.size());
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeUartTake(JNIEnv* env, jobject) {
    dd::Vm* v = take_vm();
    std::string s = v ? v->uart_take() : "";
    return env->NewStringUTF(s.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeSetSurface(JNIEnv* env, jobject, jobject surface) {
    dd::Vm* v = take_vm();
    if (!v) return;
    if (!surface) { v->set_surface(nullptr); return; }
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    if (!win) return;
    v->set_surface(win);
    v->pump_frame();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativePumpFrame(JNIEnv*, jobject) {
    if (auto* v = take_vm()) v->pump_frame();
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeState(JNIEnv*, jobject) {
    dd::Vm* v = take_vm();
    return v ? jint(v->state()) : 0;
}

extern "C" JNIEXPORT jlong JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeInsns(JNIEnv*, jobject) {
    dd::Vm* v = take_vm();
    return v ? jlong(v->insns()) : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeAttachDisk(JNIEnv* env, jobject, jstring path) {
    if (!path) return JNI_FALSE;
    const char* p = env->GetStringUTFChars(path, nullptr);
    std::string sp = p ? p : "";
    env->ReleaseStringUTFChars(path, p);
    dd::Vm* v = take_vm();
    if (!v) return JNI_FALSE;
    return v->attach_disk(sp) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeAttachBdif(JNIEnv* env, jobject, jstring root, jstring aux) {
    dd::Vm* v = take_vm();
    if (!v) return JNI_FALSE;
    const char* r = root ? env->GetStringUTFChars(root, nullptr) : nullptr;
    const char* a = aux ? env->GetStringUTFChars(aux, nullptr) : nullptr;
    std::string rs = r ? r : "";
    std::string as = a ? a : "";
    if (r) env->ReleaseStringUTFChars(root, r);
    if (a) env->ReleaseStringUTFChars(aux, a);
    return v->attach_bdif(rs, as) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeSetJit(JNIEnv*, jobject, jboolean on) {
    if (auto* v = take_vm()) v->set_jit(on);
}

extern "C" JNIEXPORT void JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativePointer(JNIEnv*, jobject, jint x, jint y, jint buttons) {
    if (auto* v = take_vm()) v->pointer(int32_t(x), int32_t(y), uint32_t(buttons));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeLinuxSetup(JNIEnv* env, jobject, jbyteArray initrd) {
    dd::Vm* v = take_vm();
    if (!v) return JNI_FALSE;
    if (!initrd) return v->linux_setup(nullptr, 0) ? JNI_TRUE : JNI_FALSE;
    jsize n = env->GetArrayLength(initrd);
    jbyte* p = env->GetByteArrayElements(initrd, nullptr);
    if (!p) return JNI_FALSE;
    bool ok = v->linux_setup(p, size_t(n));
    env->ReleaseByteArrayElements(initrd, p, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeDarwinSetup(JNIEnv* env, jobject, jbyteArray cache, jstring cmdline) {
    dd::Vm* v = take_vm();
    if (!v || !cache) return JNI_FALSE;
    jsize n = env->GetArrayLength(cache);
    jbyte* p = env->GetByteArrayElements(cache, nullptr);
    if (!p) return JNI_FALSE;
    const char* cmd = cmdline ? env->GetStringUTFChars(cmdline, nullptr) : nullptr;
    std::string cmd_s = cmd ? cmd : "";
    if (cmd) env->ReleaseStringUTFChars(cmdline, cmd);
    uint32_t w = 0, h = 0;
    bool ok = v->darwin_setup(p, size_t(n), cmd_s.empty() ? nullptr : cmd_s.c_str(), w, h, 0);
    env->ReleaseByteArrayElements(cache, p, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_pocketlinux_ddvm_DdVm_nativeBootError(JNIEnv* env, jobject) {
    dd::Vm* v = take_vm();
    std::string s = v ? v->last_boot_error() : "";
    return env->NewStringUTF(s.c_str());
}
