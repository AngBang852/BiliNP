// 哔哩NP · 免 root 打包模式的原生入口（arm64-v8a，libbilipnp_patch.so）。
//
// 与 Zygisk 加载器（zygisk-native/src/loader.cpp）的区别只在启动方式：
//   · Zygisk 加载器由框架 fork 进宿主进程，用 InMemoryDexClassLoader 加载模块 dex；
//   · 本库被注入进宿主 APK 的 lib/arm64-v8a/，模块 dex 已经作为 classesN.dex 在宿主
//     PathClassLoader 里 —— 由 PatchInitProvider 调 PatchNative.nativeInit 启动。
// 装钩引擎（art.cpp / LSPlant / elf_symbols）是同一份代码，零业务改动。

#include <dlfcn.h>
#include <jni.h>
#include <unistd.h>
#include <unwind.h>

#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>

#include "art.h"
#include "dobby.h"
#include "log.h"

namespace {

constexpr const char *kBridgeClass = "com/bilipnp/app/zygisk/ArtHookBridge";

std::string jstring_to_std(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars != nullptr ? chars : "";
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return out;
}

jobject jni_hook_method(JNIEnv *env, jclass, jobject target, jobject hooker, jobject callback) {
    return bilinp::art::hook(env, target, hooker, callback);
}

jboolean jni_deoptimize(JNIEnv *env, jclass, jobject target) {
    return bilinp::art::deoptimize(env, target) ? JNI_TRUE : JNI_FALSE;
}

jobject jni_allocate_instance(JNIEnv *env, jclass, jclass clazz) {
    return bilinp::art::allocate_instance(env, clazz);
}

// 给 ArtHookBridge 注册 native 方法。必须在任何业务 Hook 之前完成。
bool register_bridge_natives(JNIEnv *env) {
    // 在 PatchNative.nativeInit 这个 native 方法调用的上下文里，FindClass 用的是
    // PatchNative 所在宿主的 PathClassLoader —— ArtHookBridge 在同一个 dex 列表里，可见。
    jclass bridge = env->FindClass(kBridgeClass);
    if (bridge == nullptr) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        LOGE("class %s not found in host classloader", kBridgeClass);
        return false;
    }
    JNINativeMethod methods[] = {
        {const_cast<char *>("nativeHookMethod"),
         const_cast<char *>(
             "(Ljava/lang/reflect/Executable;Ljava/lang/Object;Ljava/lang/reflect/Method;)"
             "Ljava/lang/reflect/Method;"),
         reinterpret_cast<void *>(jni_hook_method)},
        {const_cast<char *>("nativeDeoptimize"),
         const_cast<char *>("(Ljava/lang/reflect/Executable;)Z"),
         reinterpret_cast<void *>(jni_deoptimize)},
        {const_cast<char *>("nativeAllocateInstance"),
         const_cast<char *>("(Ljava/lang/Class;)Ljava/lang/Object;"),
         reinterpret_cast<void *>(jni_allocate_instance)},
    };
    const int ret = env->RegisterNatives(bridge, methods, sizeof(methods) / sizeof(methods[0]));
    env->DeleteLocalRef(bridge);
    if (ret != 0) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        LOGE("RegisterNatives(ArtHookBridge) failed: %d", ret);
        return false;
    }
    LOGI("ArtHookBridge natives registered");
    return true;
}

bool load_lsplant(JNIEnv *env, const std::string &lib_dir) {
    // 优先用补丁 APK 自己的原生库目录（System.loadLibrary("bilipnp_patch") 后该目录已在
    // linker 的搜索路径里，这里用绝对路径只是让行为可观测）。
    if (!lib_dir.empty()) {
        const std::string path = lib_dir + "/liblsplant.so";
        if (bilinp::art::load(path.c_str())) return true;
    }
    if (bilinp::art::load("liblsplant.so")) return true;
    LOGE("liblsplant.so load failed, dir=%s", lib_dir.c_str());
    return false;
}

}  // namespace

// ───────────────────────── libbili.so 自退出守卫（反重打包 / 反重签名） ─────────────────────────
//
// 2026-12-15 真机取证结论：
//   官方 9.21.0 被「重签名 + 重打包」（不改 dex / 不注入模块的 resign-only 对照包同样命中）后，
//   libbili.so 里的受保护代码（OLLVM 控制流平坦化 + 数据混淆）会启动后台线程，约 6 秒后
//   调用 JNI_OnUnload 桩里的 exit(0) 让整个进程「干净自杀」(ApplicationExitInfo EXIT_SELF/0)：
//     EXITTRACE libc exit caller=.../lib/arm64/libbili.so+0x8f20 (JNI_OnUnload)
//     #3 libbili.so+0xd23c <- libc __pthread_start
//   这就是「打包版闪退」的主因（vR/P0 全部 ~8s 干净退出，logcat 先出现资源 ID 报错与
//   BLog/Bind 引擎互斥量被销毁的 FORTIFY 噪声，都是 exit() 走析构后的副作用）。
//
// 对策（只作用于 libbili.so 自己发出的退出，不干扰正常退出）：
//   Dobby inline hook libc 的 exit / _exit / syscall(exit_group|exit)。
//   命中且调用者位于 libbili.so 时 → 只结束当前线程（SYS_exit=93），进程与其他线程继续存活。
//   实测：拦截后进程前台稳定存活 70s+、首页滑动/数据/模块 Hook 均正常，crash buffer 0 条。
// 注意：若杀手指令直接用内联 svc 发 exit_group（不经过 libc），这里捕获不到，需改用 seccomp；
//       9.21.0 当前观察到的路径走的是 libc exit()。

namespace {

thread_local bool g_in_exit_trace = false;

struct UnwindState {
    int depth;
};

_Unwind_Reason_Code unwind_cb(struct _Unwind_Context *ctx, void *arg) {
    auto *st = static_cast<UnwindState *>(arg);
    const uintptr_t ip = _Unwind_GetIP(ctx);
    if (ip != 0) {
        Dl_info info{};
        if (dladdr(reinterpret_cast<void *>(ip), &info) != 0 && info.dli_fname != nullptr) {
            const auto off = static_cast<size_t>(ip - reinterpret_cast<uintptr_t>(info.dli_fbase));
            LOGI("EXITTRACE #%d %s+0x%zx (%s)", st->depth, info.dli_fname, off,
                 info.dli_sname != nullptr ? info.dli_sname : "?");
        } else {
            LOGI("EXITTRACE #%d pc=%p", st->depth, reinterpret_cast<void *>(ip));
        }
    }
    st->depth++;
    return st->depth > 28 ? _URC_END_OF_STACK : _URC_NO_REASON;
}

[[noreturn]] void terminate_current_thread() {
    // 只用线程级 exit(93)，不触发 exit_group；内联 svc 绕开 libc 符号（避免再次进入 hook）。
    register long x0 __asm__("x0") = 0;
    register long x8 __asm__("x8") = 93;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8) : "memory");
    for (;;) pause();
}

bool is_libbili_caller(void *callsite) {
    Dl_info info{};
    if (dladdr(callsite, &info) == 0 || info.dli_fname == nullptr) return false;
    return strstr(info.dli_fname, "/libbili.so") != nullptr;
}

void log_blocked_trace(const char *what, void *callsite) {
    if (g_in_exit_trace) return;
    g_in_exit_trace = true;
    Dl_info info{};
    if (dladdr(callsite, &info) != 0 && info.dli_fname != nullptr) {
        const auto off = static_cast<size_t>(reinterpret_cast<uintptr_t>(callsite) -
                                             reinterpret_cast<uintptr_t>(info.dli_fbase));
        LOGI("EXITTRACE blocked %s caller=%s+0x%zx", what, info.dli_fname, off);
    } else {
        LOGI("EXITTRACE blocked %s caller=%p", what, callsite);
    }
    UnwindState st{0};
    _Unwind_Backtrace(unwind_cb, &st);
    g_in_exit_trace = false;
}

using exit_fn = void (*)(int);
using syscall_fn = long (*)(long, ...);

exit_fn g_exit_orig = nullptr;
exit_fn g_underscore_exit_orig = nullptr;
syscall_fn g_syscall_orig = nullptr;

// 轻量记录任意 exit 调用者（共存版调试：找出 libbili 之外的新自杀者）
void log_exit_caller(const char *what, void *callsite) {
    if (g_in_exit_trace) return;
    g_in_exit_trace = true;
    Dl_info info{};
    if (dladdr(callsite, &info) != 0 && info.dli_fname != nullptr) {
        const auto off = static_cast<size_t>(reinterpret_cast<uintptr_t>(callsite) -
                                             reinterpret_cast<uintptr_t>(info.dli_fbase));
        LOGI("EXITTRACE %s caller=%s+0x%zx", what, info.dli_fname, off);
    } else {
        LOGI("EXITTRACE %s caller=%p", what, callsite);
    }
    g_in_exit_trace = false;
}

void traced_exit(int code) {
    void *caller = __builtin_return_address(0);
    log_exit_caller("libc exit", caller);
    if (is_libbili_caller(caller)) {
        LOGI("EXITTRACE blocked libbili exit(%d): terminate thread only", code);
        log_blocked_trace("libc exit", caller);
        terminate_current_thread();
    }
    if (g_exit_orig != nullptr) g_exit_orig(code);
}

void traced_underscore_exit(int code) {
    void *caller = __builtin_return_address(0);
    log_exit_caller("libc _exit", caller);
    if (is_libbili_caller(caller)) {
        LOGI("EXITTRACE blocked libbili _exit(%d): terminate thread only", code);
        log_blocked_trace("libc _exit", caller);
        terminate_current_thread();
    }
    if (g_underscore_exit_orig != nullptr) g_underscore_exit_orig(code);
}

long traced_syscall(long number, ...) {
    va_list ap;
    va_start(ap, number);
    long a1 = va_arg(ap, long);
    long a2 = va_arg(ap, long);
    long a3 = va_arg(ap, long);
    long a4 = va_arg(ap, long);
    long a5 = va_arg(ap, long);
    long a6 = va_arg(ap, long);
    va_end(ap);
    if (number == 94 /* __NR_exit_group */ || number == 93 /* __NR_exit */) {
        void *caller = __builtin_return_address(0);
        log_exit_caller(number == 94 ? "libc syscall(exit_group)" : "libc syscall(exit)", caller);
        if (is_libbili_caller(caller)) {
            LOGI("EXITTRACE blocked libbili syscall(%ld): terminate thread only", number);
            log_blocked_trace("libc syscall(exit*)", caller);
            terminate_current_thread();
        }
    }
    if (g_syscall_orig == nullptr) return -1;
    return g_syscall_orig(number, a1, a2, a3, a4, a5, a6);
}

void install_exit_trace_hooks() {
    if (void *p = dlsym(RTLD_DEFAULT, "exit")) {
        if (DobbyHook(p, reinterpret_cast<void *>(traced_exit),
                      reinterpret_cast<void **>(&g_exit_orig)) != 0) {
            LOGE("DobbyHook(exit) failed");
        } else {
            LOGI("EXITTRACE hooked exit");
        }
    }
    if (void *p = dlsym(RTLD_DEFAULT, "_exit")) {
        if (DobbyHook(p, reinterpret_cast<void *>(traced_underscore_exit),
                      reinterpret_cast<void **>(&g_underscore_exit_orig)) != 0) {
            LOGE("DobbyHook(_exit) failed");
        } else {
            LOGI("EXITTRACE hooked _exit");
        }
    }
    if (void *p = dlsym(RTLD_DEFAULT, "syscall")) {
        if (DobbyHook(p, reinterpret_cast<void *>(traced_syscall),
                      reinterpret_cast<void **>(&g_syscall_orig)) != 0) {
            LOGE("DobbyHook(syscall) failed");
        } else {
            LOGI("EXITTRACE hooked syscall");
        }
    }
}

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_bilipnp_app_patch_PatchNative_nativeInit(JNIEnv *env, jclass, jstring lib_dir) {
    const std::string dir = jstring_to_std(env, lib_dir);
    if (!register_bridge_natives(env)) {
        return JNI_FALSE;
    }
    if (!load_lsplant(env, dir)) {
        return JNI_FALSE;
    }
    // LSPlant 初始化：失败后不得重试（LSPlant 要求）。
    if (!bilinp::art::init(env)) {
        LOGE("lsplant init failed");
        return JNI_FALSE;
    }
    LOGI("patch runtime native init done");
    install_exit_trace_hooks();
    return JNI_TRUE;
}
