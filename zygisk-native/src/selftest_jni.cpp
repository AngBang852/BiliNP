// 仅 debug 用：在模块 App 自己的进程里跑一遍「符号解析 → Dobby → LSPlant Init」，
// 用来在不重启、不刷模块的情况下验证原生链路（App 进程同样是 ART 进程）。
//
//   adb shell am broadcast -n com.bilipnp.app/com.bilipnp.app.zygisk.SelfTestReceiver \
//       -a com.bilipnp.app.SELFTEST
//   adb logcat -s BiliNPSelfTest

#include <jni.h>

#include <string>

#include "art.h"
#include "dobby.h"
#include "elf_symbols.h"
#include "log.h"

namespace {

std::string hex(void *p) {
    if (p == nullptr) return "null";
    char buffer[32];
    snprintf(buffer, sizeof(buffer), "%p", p);
    return buffer;
}

void dobby_stub() {}

}  // namespace

// 复刻 loader.cpp 里 register_entry_natives 的注册过程，并把 JNI 异常打出来。
// 用于定位 `RegisterNatives(ZygiskEntry) failed: -1`（2026-12-14 真机事故）。
extern "C" JNIEXPORT jstring JNICALL
Java_com_bilipnp_app_zygisk_ZygiskSelfTest_nativeProbeEntryNatives(JNIEnv *env, jclass) {
    std::string report;
    jclass entry = env->FindClass("com/bilipnp/app/zygisk/ZygiskEntry");
    if (entry == nullptr) {
        env->ExceptionClear();
        return env->NewStringUTF("FindClass(ZygiskEntry) failed");
    }
    const auto method_count = static_cast<jint>(env->GetMethodID(entry, "hashCode", "()I") == nullptr
                                                    ? 0
                                                    : 1);
    if (env->ExceptionCheck()) env->ExceptionClear();

    JNINativeMethod methods[] = {
        {const_cast<char *>("nativeTrustClassLoader"),
         const_cast<char *>("(Ljava/lang/ClassLoader;)Z"),
         reinterpret_cast<void *>(+[](JNIEnv *e, jclass, jobject cl) {
             return bilinp::art::trust_class_loader(e, cl) ? JNI_TRUE : JNI_FALSE;
         })},
    };
    const int rc = env->RegisterNatives(entry, methods, 1);
    report += "RegisterNatives rc=" + std::to_string(rc);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        report += " (exception logged above)";
    }
    // 逐个方法自查：确认签名能对上，便于分辨是哪一个不匹配。
    for (const auto &m : methods) {
        jmethodID id = env->GetMethodID(entry, m.name, m.signature);
        const bool ok = id != nullptr;
        if (!ok) env->ExceptionClear();
        report += std::string("\n  ") + m.name + " " + m.signature + " -> " +
                  (ok ? "found" : "MISSING");
    }
    (void)method_count;
    env->DeleteLocalRef(entry);
    return env->NewStringUTF(report.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_bilipnp_app_zygisk_ZygiskSelfTest_nativeRegisterBridge(JNIEnv *env, jclass) {
    // 生产路径由 loader.cpp 的 RegisterNatives 完成；这里给自测补一份同样的注册。
    jclass bridge = env->FindClass("com/bilipnp/app/zygisk/ArtHookBridge");
    if (bridge == nullptr) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    JNINativeMethod methods[] = {
        {const_cast<char *>("nativeHookMethod"),
         const_cast<char *>("(Ljava/lang/reflect/Executable;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;"),
         reinterpret_cast<void *>(+[](JNIEnv *e, jclass, jobject target, jobject hooker,
                                      jobject callback) {
             return bilinp::art::hook(e, target, hooker, callback);
         })},
        {const_cast<char *>("nativeDeoptimize"),
         const_cast<char *>("(Ljava/lang/reflect/Executable;)Z"),
         reinterpret_cast<void *>(+[](JNIEnv *e, jclass, jobject target) {
             return bilinp::art::deoptimize(e, target) ? JNI_TRUE : JNI_FALSE;
         })},
        {const_cast<char *>("nativeAllocateInstance"),
         const_cast<char *>("(Ljava/lang/Class;)Ljava/lang/Object;"),
         reinterpret_cast<void *>(+[](JNIEnv *e, jclass, jclass clazz) {
             return bilinp::art::allocate_instance(e, clazz);
         })},
    };
    const int rc = env->RegisterNatives(bridge, methods, 3);
    env->DeleteLocalRef(bridge);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_bilipnp_app_zygisk_ZygiskSelfTest_nativeHookProbe(JNIEnv *env, jclass, jobject target,
                                                           jobject hooker, jobject callback) {
    return bilinp::art::hook(env, target, hooker, callback);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_bilipnp_app_zygisk_ZygiskSelfTest_nativeRun(JNIEnv *env, jclass, jstring lsplant_path) {
    std::string out;
    std::string err;

    const bool symbols_ok = bilinp::prepare_art_symbols(&err);
    out += "symbols ok=" + std::string(symbols_ok ? "true" : "false") +
           " count=" + std::to_string(bilinp::symbol_count()) + " err=" + err + "\n";

    const char *probes[] = {
        "_ZN3art9ArtMethod15SetNotIntrinsicEv",
        "_ZN3art3jit12JitCodeCache12DoCollectionEPNS_6ThreadE",
        "_ZN3art3jit12JitCodeCache19GarbageCollectCacheEPNS_6ThreadE",
        "_ZN3art9ArtMethod18GetDeclaringClassEv",
    };
    for (const char *probe : probes) {
        out += std::string("resolve ") + probe + " -> " +
               hex(bilinp::resolve_art_symbol(probe, false)) + "\n";
    }

    void *target =
        bilinp::resolve_art_symbol("_ZN3art3jit12JitCodeCache12DoCollectionEPNS_6ThreadE", false);
    void *origin = nullptr;
    const int rc = target != nullptr
                       ? DobbyHook(target, reinterpret_cast<void *>(&dobby_stub), &origin)
                       : -1;
    out += "dobby DoCollection rc=" + std::to_string(rc) + " origin=" + hex(origin) + "\n";

    const char *path = env->GetStringUTFChars(lsplant_path, nullptr);
    const bool loaded = path != nullptr && bilinp::art::load(path);
    if (path != nullptr) env->ReleaseStringUTFChars(lsplant_path, path);
    out += std::string("lsplant loaded=") + (loaded ? "true" : "false") + "\n";

    const bool inited = loaded && bilinp::art::init(env);
    out += std::string("lsplant init=") + (inited ? "true" : "false") + "\n";

    return env->NewStringUTF(out.c_str());
}