package com.bilipnp.app.patch

import androidx.annotation.Keep

/**
 * 免 root 打包模式的 JNI 入口（libbilipnp_patch.so）。
 *
 * 原生库只做两件事（见 patch-native/src/patch_jni.cpp）：
 *   1. 给 [com.bilipnp.app.zygisk.ArtHookBridge] 注册 3 个 native 方法
 *      （与 Zygisk 加载器加载的 libbilipnp_zygisk.so 共用同一份 art.cpp）；</br>
 *   2. dlopen 同目录的 liblsplant.so 并完成 LSPlant 初始化——必须在任何业务 Hook 之前。
 */
@Keep
internal object PatchNative {

    /** @param nativeLibraryDir ApplicationInfo.nativeLibraryDir（APK 原生库解出目录） */
    @JvmStatic
    external fun nativeInit(nativeLibraryDir: String): Boolean
}
