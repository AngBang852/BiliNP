#pragma once

#include <jni.h>

#include <cstdint>
#include <string>
#include <vector>

namespace bilinp::payload {

struct Published {
    std::string apk_path;                    // 宿主私有目录里的模块 APK 副本
    std::vector<std::vector<uint8_t>> dex;   // classes*.dex（仅在回落路径按需解压）
    off_t cd_offset = 0;                     // zip 中央目录位置，load_dex 用
    uint32_t cd_size = 0;
};

// pre 阶段（zygote 权限）打开模块 APK 后调用：把 APK 复制进宿主私有目录。
// 传的是**已打开的 APK fd**，不是模块目录 fd —— post 阶段已降权，openat 模块目录会 EACCES。
// 注意：不再在这里解 dex（2026-12-14 性能修复：17 个 dex 约 38MB，解压进内存是
// 冷启动卡顿的主因之一）。只有 PathClassLoader 不可用时才由 make_loader 按需解压。
bool publish(int apk_fd, const std::string &data_dir, Published *out, std::string *err);

// post 阶段调用：优先 PathClassLoader(落盘 APK)，失败才回落到内存 dex。
jobject make_loader(JNIEnv *env, Published &published, std::string *err);

}  // namespace bilinp::payload