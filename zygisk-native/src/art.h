#pragma once

#include <jni.h>

namespace bilinp::art {

// dlopen 预编译的 liblsplant.so（路径来自模块目录 fd），并解析其 C++ 导出符号。
bool load(const char *lsplant_path);

// LSPlant 初始化：必须在本进程还没跑过任何模块 Java 代码时调用。
bool init(JNIEnv *env);

jobject hook(JNIEnv *env, jobject target, jobject hooker, jobject callback);
bool deoptimize(JNIEnv *env, jobject target);
bool make_dex_trusted(JNIEnv *env, jobject cookie);
bool trust_class_loader(JNIEnv *env, jobject class_loader);
jobject allocate_instance(JNIEnv *env, jclass clazz);

}  // namespace bilinp::art