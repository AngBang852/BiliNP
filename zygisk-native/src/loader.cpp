// 哔哩NP · Zygisk 模式加载器（arm64-v8a）。
//
// 流水线：
//   1. zygisk_module_entry 注册模块（API v5 头文件，registerModule 由框架回调）
//   2. preAppSpecialize（zygote 权限）：
//        · 读 nice_name / app_data_dir
//        · 只保留模块目录 fd（getModuleDir），此时不读文件
//        · 用 fd 路径 dlopen 预编译的 liblsplant.so
//   3. postAppSpecialize（app 沙箱）：
//        · 复制 module.apk 到宿主私有目录 → 读出 classes*.dex
//        · InMemoryDexClassLoader（父 = 系统 ClassLoader）
//        · LSPlant 初始化 + 信任内存 DexFile（必须在跑任何模块 Java 代码之前）
//        · RegisterNatives(ZygiskEntry / ArtHookBridge) → ZygiskEntry.init(...)
//   4. 之后全部逻辑在 Kotlin：XposedInterface 垫片 + 现有 Module

#include <jni.h>
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>
#include <string>
#include <vector>

#include <zygisk-api.hpp>

#include "art.h"
#include "elf_symbols.h"
#include "log.h"
#include "payload.h"

namespace {

constexpr const char *kHostPackage = "tv.danmaku.bili";
constexpr const char *kEntryClass = "com.bilipnp.app.zygisk.ZygiskEntry";
constexpr const char *kBridgeClass = "com.bilipnp.app.zygisk.ArtHookBridge";

struct State {
    zygisk::internal::api_table *table = nullptr;
    JNIEnv *env = nullptr;
    int module_dir_fd = -1;
    int apk_fd = -1;
    /** 当前进程所属用户（uid / 100000）；companion 读模块 prefs 时优先该用户目录。 */
    int user_id = 0;
    std::string process_name;
    std::string data_dir;
    bool target = false;
    bilinp::payload::Published published;
    std::string module_prefs;     // bilipnp.xml（功能开关）
    std::string module_ui_prefs;  // bilipnp_ui.xml（外观/主题）
    jobject module_loader = nullptr;  // global ref
};

State g_state;

std::string jstring_to_std(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars != nullptr ? chars : "";
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return out;
}

// 用 InMemoryDexClassLoader 的 loadClass 找类（FindClass 在这个阶段不可用）。
jclass load_class(JNIEnv *env, jobject loader, const char *dot_name) {
    jclass loader_cls = env->GetObjectClass(loader);
    jmethodID load = env->GetMethodID(loader_cls, "loadClass",
                                      "(Ljava/lang/String;)Ljava/lang/Class;");
    jclass result = nullptr;
    if (load != nullptr) {
        jstring name = env->NewStringUTF(dot_name);
        result = static_cast<jclass>(env->CallObjectMethod(loader, load, name));
        env->DeleteLocalRef(name);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        result = nullptr;
    }
    env->DeleteLocalRef(loader_cls);
    return result;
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

bool register_bridge_natives(JNIEnv *env, jobject loader) {
    jclass bridge = load_class(env, loader, kBridgeClass);
    if (bridge == nullptr) {
        LOGE("class %s not found in module dex", kBridgeClass);
        return false;
    }
    JNINativeMethod methods[] = {
        {const_cast<char *>("nativeHookMethod"), const_cast<char *>("(Ljava/lang/reflect/Executable;Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/reflect/Method;"),
         reinterpret_cast<void *>(jni_hook_method)},
        {const_cast<char *>("nativeDeoptimize"), const_cast<char *>("(Ljava/lang/reflect/Executable;)Z"),
         reinterpret_cast<void *>(jni_deoptimize)},
        {const_cast<char *>("nativeAllocateInstance"), const_cast<char *>("(Ljava/lang/Class;)Ljava/lang/Object;"),
         reinterpret_cast<void *>(jni_allocate_instance)},
    };
    const int ret = env->RegisterNatives(bridge, methods, sizeof(methods) / sizeof(methods[0]));
    env->DeleteLocalRef(bridge);
    if (ret != 0) {
        env->ExceptionClear();
        LOGE("RegisterNatives(ArtHookBridge) failed: %d", ret);
        return false;
    }
    LOGI("ArtHookBridge natives registered");
    return true;
}

bool register_entry_natives(JNIEnv *env, jobject loader) {
    jclass entry = load_class(env, loader, kEntryClass);
    if (entry == nullptr) {
        LOGE("class %s not found in module dex", kEntryClass);
        return false;
    }
    JNINativeMethod methods[] = {
        {const_cast<char *>("nativeTrustClassLoader"), const_cast<char *>("(Ljava/lang/ClassLoader;)Z"),
         reinterpret_cast<void *>(+[](JNIEnv *e, jclass, jobject cl) {
             return bilinp::art::trust_class_loader(e, cl) ? JNI_TRUE : JNI_FALSE;
         })},
    };
    const int ret = env->RegisterNatives(entry, methods, sizeof(methods) / sizeof(methods[0]));
    if (ret != 0) {
        // 把 JNI 异常原样打出来：只报 "-1" 无法定位（2026-12-14 真机踩过）。
        env->ExceptionDescribe();
        env->ExceptionClear();
        LOGE("RegisterNatives(ZygiskEntry) failed: %d", ret);
        env->DeleteLocalRef(entry);
        return false;
    }
    env->DeleteLocalRef(entry);
    LOGI("ZygiskEntry natives registered");
    return true;
}

void call_entry_init(JNIEnv *env, jobject loader) {
    jclass entry = load_class(env, loader, kEntryClass);
    if (entry == nullptr) return;
    jmethodID init = env->GetStaticMethodID(
        entry, "init",
        "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/ClassLoader;[B[B)V");
    if (init == nullptr) {
        env->ExceptionClear();
        LOGE("ZygiskEntry.init(...,byte[],byte[]) missing");
        env->DeleteLocalRef(entry);
        return;
    }
    jstring process = env->NewStringUTF(g_state.process_name.c_str());
    jstring data_dir = env->NewStringUTF(g_state.data_dir.c_str());
    jstring apk_path = env->NewStringUTF(g_state.published.apk_path.c_str());
    // 模块配置直接作为参数传进去：不走额外的 JNI 方法注册（那条路在宿主里会失败）。
    auto to_array = [env](const std::string &data) -> jbyteArray {
        if (data.empty()) return nullptr;
        auto array = env->NewByteArray(static_cast<jsize>(data.size()));
        if (array != nullptr) {
            env->SetByteArrayRegion(array, 0, static_cast<jsize>(data.size()),
                                    reinterpret_cast<const jbyte *>(data.data()));
        }
        return array;
    };
    jbyteArray prefs = to_array(g_state.module_prefs);
    jbyteArray ui_prefs = to_array(g_state.module_ui_prefs);
    env->CallStaticVoidMethod(entry, init, process, data_dir, apk_path, loader, prefs, ui_prefs);
    if (ui_prefs != nullptr) env->DeleteLocalRef(ui_prefs);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        LOGE("ZygiskEntry.init threw");
    } else {
        LOGI("ZygiskEntry.init completed for %s (prefs=%zu bytes)",
             g_state.process_name.c_str(), g_state.module_prefs.size());
    }
    if (prefs != nullptr) env->DeleteLocalRef(prefs);
    env->DeleteLocalRef(apk_path);
    env->DeleteLocalRef(data_dir);
    env->DeleteLocalRef(process);
    env->DeleteLocalRef(entry);
}

// 直接用 api_table 的 C 函数指针，不构造 zygisk::Api：
// 注册版本要自己定（见文件末尾），而 Api 的构造是私有的、且绑定头文件的版本号。
void set_option(zygisk::Option option) {
    if (g_state.table != nullptr && g_state.table->setOption != nullptr) {
        g_state.table->setOption(g_state.table->impl, option);
    }
}

int get_module_dir() {
    if (g_state.table == nullptr || g_state.table->getModuleDir == nullptr) return -1;
    return g_state.table->getModuleDir(g_state.table->impl);
}

// ---- 模块配置桥（Zygisk root companion）------------------------------------
//
// zygote 域读不了 app 私有目录（SELinux），但 Zygisk 的 companion 进程是 root 域。
// 协议极简：client 发 1 字节 op，server 回 u32 长度 + 原始字节。
constexpr uint8_t kOpReadPrefs = 1;
constexpr uint8_t kOpReadUiPrefs = 2;
constexpr size_t kMaxPrefsBytes = 1u << 20;

bool read_full(int fd, void *buf, size_t len) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        const ssize_t n = read(fd, p + done, len - done);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool write_full(int fd, const void *buf, size_t len) {
    const auto *p = static_cast<const uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        const ssize_t n = write(fd, p + done, len - done);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

// Open every component below a trusted directory fd without following symlinks.
// The old code called open() on /data/user/<id>/.../shared_prefs/bilipnp.xml as root.
// shared_prefs is writable by the module app, so a symlinked directory or file could
// redirect the root companion to any root-readable path. Keep the read bounded to a
// regular file owned by the module app itself and never scan unrelated profiles.
bool read_regular_prefs_at(int dirfd, const char *name, uid_t expected_uid, std::string *out) {
    const int fd = openat(dirfd, name, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return false;
    struct stat st {};
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_uid != expected_uid ||
        st.st_size <= 0 || static_cast<size_t>(st.st_size) > kMaxPrefsBytes) {
        close(fd);
        LOGW("companion: rejected non-regular or untrusted prefs file");
        return false;
    }
    std::string data;
    data.reserve(static_cast<size_t>(st.st_size));
    char buffer[8192];
    while (data.size() < kMaxPrefsBytes) {
        size_t want = sizeof(buffer);
        if (want > kMaxPrefsBytes - data.size()) want = kMaxPrefsBytes - data.size();
        const ssize_t n = read(fd, buffer, want);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) {
            close(fd);
            return false;
        }
        if (n == 0) break;
        data.append(buffer, static_cast<size_t>(n));
    }
    char extra = 0;
    ssize_t tail = 0;
    do {
        tail = read(fd, &extra, 1);
    } while (tail < 0 && errno == EINTR);
    close(fd);
    if (tail != 0 || data.size() != static_cast<size_t>(st.st_size) || data.empty()) return false;
    out->swap(data);
    return true;
}

// 两个 SP 文件都要带过来：功能开关在 bilipnp.xml，外观/主题在 bilipnp_ui.xml。
std::string load_module_prefs(uint8_t op) {
    const char *name = op == kOpReadUiPrefs ? "bilipnp_ui.xml" : "bilipnp.xml";
    const int users_root = open("/data/user", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (users_root < 0) {
        LOGW("companion: /data/user unavailable");
        return {};
    }
    // Current user first, then owner user 0 for the work-profile case where the module app
    // is only installed for the owner. Do not scan unrelated profiles.
    int users[2] = {g_state.user_id, 0};
    for (int i = 0; i < 2; ++i) {
        const int user = users[i];
        if (user < 0 || (i == 1 && user == users[0])) continue;
        const std::string user_dir = std::to_string(user);
        const int user_fd = openat(users_root, user_dir.c_str(),
                                   O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (user_fd < 0) continue;
        const int pkg_fd = openat(user_fd, "com.bilipnp.app",
                                  O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        close(user_fd);
        if (pkg_fd < 0) continue;
        struct stat pkg_st {};
        if (fstat(pkg_fd, &pkg_st) != 0 || !S_ISDIR(pkg_st.st_mode) || pkg_st.st_uid < 10000) {
            close(pkg_fd);
            continue;
        }
        const int prefs_fd = openat(pkg_fd, "shared_prefs",
                                    O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        close(pkg_fd);
        if (prefs_fd < 0) continue;
        struct stat prefs_st {};
        const bool same_owner = fstat(prefs_fd, &prefs_st) == 0 &&
                                S_ISDIR(prefs_st.st_mode) && prefs_st.st_uid == pkg_st.st_uid;
        std::string data;
        const bool ok = same_owner && read_regular_prefs_at(prefs_fd, name, pkg_st.st_uid, &data);
        close(prefs_fd);
        if (ok) {
            LOGI("companion: user=%d %s -> %zu bytes", user, name, data.size());
            close(users_root);
            return data;
        }
    }
    close(users_root);
    LOGW("companion: %s not found", name);
    return {};
}

void companion_main(int fd) {
    uint8_t op = 0;
    if (!read_full(fd, &op, 1) || (op != kOpReadPrefs && op != kOpReadUiPrefs)) {
        close(fd);
        return;
    }
    const std::string data = load_module_prefs(op);
    const uint32_t length = static_cast<uint32_t>(data.size());
    if (write_full(fd, &length, sizeof(length))) {
        if (length > 0) write_full(fd, data.data(), data.size());
    }
    close(fd);
}

std::string fetch_via_companion(uint8_t op) {
    if (g_state.table == nullptr || g_state.table->connectCompanion == nullptr) return {};
    const int fd = g_state.table->connectCompanion(g_state.table->impl);
    if (fd < 0) return {};
    std::string out;
    bool ok = write_full(fd, &op, 1);
    uint32_t length = 0;
    if (ok) ok = read_full(fd, &length, sizeof(length));
    if (ok && length > 0 && length <= (1u << 20)) {
        out.resize(length);
        if (!read_full(fd, out.data(), length)) out.clear();
    }
    close(fd);
    return out;
}

void fetch_module_prefs() {
    g_state.module_prefs = fetch_via_companion(kOpReadPrefs);
    g_state.module_ui_prefs = fetch_via_companion(kOpReadUiPrefs);
    if (g_state.module_prefs.empty()) {
        LOGW("pre: module prefs empty, features will use defaults");
    } else {
        LOGI("pre: module prefs %zu bytes, ui prefs %zu bytes via companion",
             g_state.module_prefs.size(), g_state.module_ui_prefs.size());
    }
}

class BiliNpZygisk : public zygisk::ModuleBase {
public:
    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        JNIEnv *env = g_state.env;
        g_state.process_name = jstring_to_std(env, args->nice_name);
        g_state.data_dir = jstring_to_std(env, args->app_data_dir);
        // 2026-12-21：记录当前用户（多用户/工作资料），companion 读 prefs 时优先该用户目录。
        g_state.user_id = args->uid >= 0 ? args->uid / 100000 : 0;
        // 2026-12-21：原前缀比较过宽（tv.danmaku.bili2 等任意同前缀包也会被注入）。
        // 只认精确包名，或「包名:」开头的子进程；:xxx 子进程仍由下面的 :web 过滤与 Kotlin 侧兜底。
        const std::string host_prefix = std::string(kHostPackage) + ":";
        g_state.target = g_state.process_name == kHostPackage ||
                         g_state.process_name.compare(0, host_prefix.size(), host_prefix) == 0;
        // ★ 2026-12-14 性能修复：只注入主进程与 :web。
        //   ProcessPolicy 里只有 MAIN / WEB 会装业务钩子，其余子进程（:download、
        //   pushservice、:widgetProvider…）装了也全部 reject，却要付完整代价
        //   （APK 落盘 + dex 解析 + LSPlant init），实测比 LSPosed 卡明显。
        if (g_state.target) {
            const size_t colon = g_state.process_name.find(':');
            if (colon != std::string::npos && g_state.process_name.substr(colon + 1) != "web") {
                g_state.target = false;
            }
        }
        if (!g_state.target) {
            // 非目标进程：别把自己留在内存里。
            set_option(zygisk::DLCLOSE_MODULE_LIBRARY);
            return;
        }
        g_state.module_dir_fd = get_module_dir();
        if (g_state.module_dir_fd < 0) {
            FLOGE("getModuleDir failed");
            g_state.target = false;
            return;
        }
        const std::string lsplant_path =
            "/proc/self/fd/" + std::to_string(g_state.module_dir_fd) + "/lib/liblsplant.so";
        if (!bilinp::art::load(lsplant_path.c_str())) {
            FLOGE("load lsplant failed, injection aborted");
            g_state.target = false;
            return;
        }
        // APK 必须现在（root/zygote 权限）打开：post 阶段降权后 openat 模块目录会 EACCES。
        g_state.apk_fd = openat(g_state.module_dir_fd, "module.apk", O_RDONLY | O_CLOEXEC);
        if (g_state.apk_fd < 0) {
            FLOGE("openat module.apk failed in pre stage");
            g_state.target = false;
            return;
        }
        // 符号表在这里（zygote/root 权限）预热：post 阶段读 /apex 受 SELinux 影响，
        // 而且同一进程 fork 出来的 libart 映射地址不变，预热结果在 post 直接可用。
        std::string symbol_err;
        if (!bilinp::prepare_art_symbols(&symbol_err)) {
            FLOGE("prepare art symbols failed: %s", symbol_err.c_str());
        }

        // 模块 App 的配置：宿主进程读不到（包可见性），zygote 域也读不了 app 私有目录
        // （2026-12-14 真机：`pre: module prefs not readable`，SELinux 拦的）。
        // ⇒ 走 Zygisk 的 root companion：那个进程是 root 域，能读 /data/user/0/<模块包>/。
        fetch_module_prefs();
        FLOG("pre: process=%s data=%s", g_state.process_name.c_str(), g_state.data_dir.c_str());
    }

    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (!g_state.target) return;
        JNIEnv *env = g_state.env;
        // ★ 2026-12-21：native 日志从外部存储（/storage/emulated/0/Android/data/...）改为宿主
        //   应用私有目录 files/bilipnp_native.log。
        //   理由：外部存储那份虽然 adb 好读，但会出现在用户可见的 Android/data 里、且不受模块
        //   调试开关控制；私有目录只有 app 自己（和 root）能读，配合 Java 侧日志目录口径一致。
        //   排查时用 `adb shell run-as <pkg> cat files/bilipnp_native.log`（debug 包）或 root 读。
        const std::string log_path = g_state.data_dir + "/files/bilipnp_native.log";
        bilinp::set_log_path(log_path.c_str());
        std::string err;
        if (!bilinp::payload::publish(g_state.apk_fd, g_state.data_dir, &g_state.published,
                                      &err)) {
            FLOGE("publish payload failed: %s", err.c_str());
            return;
        }
        // 顺序不能换：LSPlant 必须在模块 Java 代码第一次执行前初始化。
        if (!bilinp::art::init(env)) {
            FLOGE("lsplant init failed");
            return;
        }
        jobject loader = bilinp::payload::make_loader(env, g_state.published, &err);
        if (loader == nullptr) {
            FLOGE("InMemoryDexClassLoader failed: %s", err.c_str());
            return;
        }
        bilinp::art::trust_class_loader(env, loader);
        if (!register_bridge_natives(env, loader) || !register_entry_natives(env, loader)) {
            env->DeleteLocalRef(loader);
            return;
        }
        call_entry_init(env, loader);
        g_state.module_loader = env->NewGlobalRef(loader);
        env->DeleteLocalRef(loader);
        FLOG("post complete for %s", g_state.process_name.c_str());
    }

    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        set_option(zygisk::DLCLOSE_MODULE_LIBRARY);
    }
};

}  // namespace

// 自定义入口（不用 REGISTER_ZYGISK_MODULE 宏）：
//   ① 先打一条日志 —— 只要这条出现，就证明 .so 已被 Zygisk 加载，问题在注册/生命周期；
//   ② 注册版本优先 4：本机 Zygisk Next 实测只保证到 v4，
//      而 Magisk master 头文件是 v5 —— 直接用宏会注册 5，被框架拒绝后**没有任何日志**。
extern "C" [[gnu::visibility("default"), maybe_unused]]
void zygisk_module_entry(zygisk::internal::api_table *table, JNIEnv *env) {
    FLOG("entry invoked (header api v%d)", ZYGISK_API_VERSION);
    if (table == nullptr || table->registerModule == nullptr) {
        FLOGE("entry: invalid api table");
        return;
    }
    static BiliNpZygisk module;
    static zygisk::internal::module_abi abi(&module);
    bool registered = false;
    for (long version : {4L, 5L}) {
        abi.api_version = version;
        if (table->registerModule(table, &abi)) {
            registered = true;
            FLOG("registered api_version=%ld", version);
            break;
        }
        LOGW("registerModule rejected api_version=%ld", version);
    }
    if (!registered) {
        FLOGE("entry: registerModule failed for every api version");
        return;
    }
    g_state.table = table;
    g_state.env = env;
}

// Zygisk root companion：只有它读得到模块 App 的私有 prefs。
extern "C" [[gnu::visibility("default"), maybe_unused]]
void zygisk_companion_entry(int fd) {
    companion_main(fd);
}