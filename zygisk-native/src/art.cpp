// LSPlant 桥。
//
// 为什么用 dlopen 而不是 DT_NEEDED：
//   Zygisk 只把我们自己的 .so 从模块目录映射进来，模块目录（/data/adb/...）对 app 进程
//   不可达；如果用 DT_NEEDED + $ORIGIN，一旦 Zygisk 实现改了映射方式就会整套失效。
//   这里在 preAppSpecialize（zygote 权限）阶段用 /proc/self/fd/<dirfd>/liblsplant.so
//   显式 dlopen，路径由我们自己决定，行为可观测。

#include "art.h"

#include <dlfcn.h>
#include <jni.h>

#include <cstring>
#include <string>

#include <lsplant.hpp>

#include "dobby.h"
#include "elf_symbols.h"
#include "log.h"

namespace bilinp::art {
namespace {

using InitFn = bool (*)(JNIEnv *, const lsplant::InitInfo &);
using HookFn = jobject (*)(JNIEnv *, jobject, jobject, jobject);
using IsHookedFn = bool (*)(JNIEnv *, jobject);
using DeoptFn = bool (*)(JNIEnv *, jobject);
using MakeTrustedFn = bool (*)(JNIEnv *, jobject);

// 固定为 prefab lsplant-standalone 6.4（inline namespace v2）的导出符号。
// 版本升级时这里必须一起改；load() 会把每个符号单独打日志，缺一个就整体失败。
constexpr const char *kSymInit = "_ZN7lsplant2v24InitEP7_JNIEnvRKNS0_8InitInfoE";
constexpr const char *kSymHook = "_ZN7lsplant2v24HookEP7_JNIEnvP8_jobjectS4_S4_";
constexpr const char *kSymIsHooked = "_ZN7lsplant2v28IsHookedEP7_JNIEnvP8_jobject";
constexpr const char *kSymDeopt = "_ZN7lsplant2v210DeoptimizeEP7_JNIEnvP8_jobject";
constexpr const char *kSymTrust = "_ZN7lsplant2v218MakeDexFileTrustedEP7_JNIEnvP8_jobject";

struct Api {
    void *handle = nullptr;
    InitFn init = nullptr;
    HookFn hook = nullptr;
    IsHookedFn is_hooked = nullptr;
    DeoptFn deopt = nullptr;
    MakeTrustedFn make_trusted = nullptr;
};

Api g_api;
bool g_inited = false;
bool g_init_failed = false;

void *inline_hook(void *target, void *hooker) {
    if (target == nullptr) return nullptr;
    // prefab Dobby 1.2 的签名是 void* 版本：int DobbyHook(void*, void*, void**)
    void *origin = nullptr;
    if (DobbyHook(target, hooker, &origin) != 0) {
        LOGE("dobby: hook %p failed", target);
        return nullptr;
    }
    return origin;
}

bool inline_unhook(void *func) {
    return func != nullptr && DobbyDestroy(func) == 0;
}

}  // namespace

bool load(const char *lsplant_path) {
    if (g_api.handle != nullptr) return true;
    void *handle = dlopen(lsplant_path, RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        LOGE("dlopen %s failed: %s", lsplant_path, dlerror());
        return false;
    }
    auto sym = [handle](const char *name) -> void * {
        void *p = dlsym(handle, name);
        if (p == nullptr) LOGE("dlsym %s failed: %s", name, dlerror());
        return p;
    };
    Api api;
    api.handle = handle;
    api.init = reinterpret_cast<InitFn>(sym(kSymInit));
    api.hook = reinterpret_cast<HookFn>(sym(kSymHook));
    api.is_hooked = reinterpret_cast<IsHookedFn>(sym(kSymIsHooked));
    api.deopt = reinterpret_cast<DeoptFn>(sym(kSymDeopt));
    api.make_trusted = reinterpret_cast<MakeTrustedFn>(sym(kSymTrust));
    if (api.init == nullptr || api.hook == nullptr || api.deopt == nullptr ||
        api.make_trusted == nullptr) {
        LOGE("lsplant API incomplete, abort");
        dlclose(handle);
        return false;
    }
    g_api = api;
    LOGI("lsplant loaded: %s", lsplant_path);
    return true;
}

bool init(JNIEnv *env) {
    if (g_inited) return true;
    if (g_init_failed) return false;  // LSPlant 明确要求失败后不得重试
    if (g_api.init == nullptr) {
        g_init_failed = true;
        return false;
    }
    std::string err;
    if (!prepare_art_symbols(&err)) {
        LOGE("art symbols unavailable: %s", err.c_str());
        g_init_failed = true;
        return false;
    }
    lsplant::InitInfo info{
        .inline_hooker = +[](void *target, void *hooker) { return inline_hook(target, hooker); },
        .inline_unhooker = +[](void *func) { return inline_unhook(func); },
        .art_symbol_resolver =
            +[](std::string_view name) { return resolve_art_symbol(name, false); },
        .art_symbol_prefix_resolver =
            +[](std::string_view name) { return resolve_art_symbol(name, true); },
    };
    if (!g_api.init(env, info)) {
        LOGE("lsplant Init failed");
        g_init_failed = true;
        return false;
    }
    g_inited = true;
    LOGI("lsplant initialized");
    return true;
}

jobject hook(JNIEnv *env, jobject target, jobject hooker, jobject callback) {
    if (!g_inited || g_api.hook == nullptr) return nullptr;
    jobject backup = g_api.hook(env, target, hooker, callback);
    if (backup == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("lsplant Hook returned null");
    }
    return backup;
}

bool deoptimize(JNIEnv *env, jobject target) {
    if (!g_inited || g_api.deopt == nullptr) return false;
    return g_api.deopt(env, target);
}

bool make_dex_trusted(JNIEnv *env, jobject cookie) {
    if (!g_inited || g_api.make_trusted == nullptr) return false;
    return g_api.make_trusted(env, cookie);
}

bool trust_class_loader(JNIEnv *env, jobject class_loader) {
    if (class_loader == nullptr) return false;
    jclass loader_cls = env->FindClass("dalvik/system/BaseDexClassLoader");
    if (loader_cls == nullptr) {
        env->ExceptionClear();
        LOGE("BaseDexClassLoader not found");
        return false;
    }
    jfieldID path_list_fid = env->GetFieldID(loader_cls, "pathList", "Ldalvik/system/DexPathList;");
    if (path_list_fid == nullptr) {
        env->ExceptionClear();
        LOGE("pathList field missing");
        env->DeleteLocalRef(loader_cls);
        return false;
    }
    jobject path_list = env->GetObjectField(class_loader, path_list_fid);
    if (path_list == nullptr) {
        env->ExceptionClear();
        LOGE("pathList null");
        env->DeleteLocalRef(loader_cls);
        return false;
    }
    jclass path_list_cls = env->GetObjectClass(path_list);
    jfieldID elements_fid =
        env->GetFieldID(path_list_cls, "dexElements", "[Ldalvik/system/DexPathList$Element;");
    if (elements_fid == nullptr) {
        env->ExceptionClear();
        LOGE("dexElements field missing");
        env->DeleteLocalRef(path_list_cls);
        env->DeleteLocalRef(path_list);
        env->DeleteLocalRef(loader_cls);
        return false;
    }
    auto elements = static_cast<jobjectArray>(env->GetObjectField(path_list, elements_fid));
    bool success = elements != nullptr;
    int trusted = 0;
    const jsize count = elements != nullptr ? env->GetArrayLength(elements) : 0;
    for (jsize i = 0; i < count && success; ++i) {
        jobject element = env->GetObjectArrayElement(elements, i);
        if (element == nullptr) {
            env->ExceptionClear();
            success = false;
            break;
        }
        jclass element_cls = env->GetObjectClass(element);
        jfieldID dex_file_fid =
            env->GetFieldID(element_cls, "dexFile", "Ldalvik/system/DexFile;");
        jobject dex_file = dex_file_fid != nullptr ? env->GetObjectField(element, dex_file_fid)
                                                  : nullptr;
        if (dex_file != nullptr) {
            jclass dex_file_cls = env->GetObjectClass(dex_file);
            jfieldID cookie_fid = env->GetFieldID(dex_file_cls, "mCookie", "Ljava/lang/Object;");
            if (cookie_fid != nullptr) {
                jobject cookie = env->GetObjectField(dex_file, cookie_fid);
                if (cookie != nullptr) {
                    if (make_dex_trusted(env, cookie)) {
                        ++trusted;
                    } else {
                        success = false;
                    }
                    env->DeleteLocalRef(cookie);
                }
            }
            env->DeleteLocalRef(dex_file_cls);
            env->DeleteLocalRef(dex_file);
        }
        env->DeleteLocalRef(element_cls);
        env->DeleteLocalRef(element);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            success = false;
        }
    }
    if (elements != nullptr) env->DeleteLocalRef(elements);
    env->DeleteLocalRef(path_list_cls);
    env->DeleteLocalRef(path_list);
    env->DeleteLocalRef(loader_cls);
    LOGI("trusted %d DexFile(s) in classloader", trusted);
    return success && trusted > 0;
}

jobject allocate_instance(JNIEnv *env, jclass clazz) {
    if (clazz == nullptr) return nullptr;
    return env->AllocObject(clazz);
}

}  // namespace bilinp::art