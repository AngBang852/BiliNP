#pragma once

#include <android/log.h>
#include <fcntl.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdio>
#include <cstring>

#ifndef BILINP_TAG
#define BILINP_TAG "BiliNPZ"
#endif

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, BILINP_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, BILINP_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, BILINP_TAG, __VA_ARGS__)

namespace bilinp {

// 日志同时落一份文件，方便 adb shell 直接看（logcat 早期易被冲掉）。
//   pre 阶段（zygote 权限）写 /data/local/tmp；
//   post 阶段（app 权限）写宿主外部存储 files 目录（adb 可读，无需 root）。
void set_log_path(const char *path);
const char *log_path();

// inline 函数里的 static 局部变量在所有 TU 间共享同一个实体，
// 这样 set_log_path 与 file_log 能共用同一个缓冲（跨 .cpp 一致）。
inline char *log_path_storage() {
    static char storage[256] = "/data/local/tmp/bilipnp_native.log";
    return storage;
}

inline void set_log_path(const char *path) {
    char *storage = log_path_storage();
    std::strncpy(storage, path, sizeof(storage) - 1);
    storage[sizeof(storage) - 1] = '\0';
}

inline const char *log_path() { return log_path_storage(); }

inline void file_log(const char *fmt, ...) {
    char buffer[512];
    va_list args;
    va_start(args, fmt);
    const int n = vsnprintf(buffer, sizeof(buffer), fmt, args);
    va_end(args);
    if (n <= 0) return;
    const size_t len = static_cast<size_t>(n) < sizeof(buffer) ? static_cast<size_t>(n)
                                                               : sizeof(buffer) - 1;

    const int fd = open(log_path(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0666);
    if (fd < 0) return;
    (void)write(fd, buffer, len);
    (void)write(fd, "\n", 1);
    close(fd);
}

}  // namespace bilinp

#define FLOG(...)                     \
    do {                              \
        LOGI(__VA_ARGS__);            \
        ::bilinp::file_log(__VA_ARGS__); \
    } while (0)

#define FLOGE(...)                    \
    do {                              \
        LOGE(__VA_ARGS__);            \
        ::bilinp::file_log(__VA_ARGS__); \
    } while (0)