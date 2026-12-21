# Xposed 入口：META-INF/xposed/java_init.list 按类名反射加载，
# R8 静态分析看不到该引用，必须显式保留。
# ★ 2026-11-28：清单里写的是 com.bilipnp.app.Module；旧行保留的
#   io.github.angbang852.bilipnp.Module 早已不存在，等于没保留 —— 9.21 入口
#   适配首次 release 构建就是因此把 Module 整类裁掉、LSPosed 静默不加载。
-keep class com.bilipnp.app.Module { *; }
-keep class io.github.angbang852.bilipnp.Module { *; }

# libxposed API：api 包由 LSPosed 运行时注入（compileOnly）；
# interface/service 包随 APK 打包，且被 Manifest / Service 反射使用 —— 全部保名
-keep class io.github.libxposed.api.** { *; }
-keep class io.github.libxposed.service.** { *; }
-dontwarn io.github.libxposed.**

# XposedProvider 由 Manifest authorities + 远程接口反射解析，被改名会静默失效
-keep class io.github.libxposed.service.XposedProvider { *; }

# minify 后保留行号便于排障
-keepattributes SourceFile,LineNumberTable

# DexKit：按方法特征/字符串做结构发现，注解与签名信息需保留
-keep class org.luckypray.dexkit.** { *; }
-dontwarn org.luckypray.dexkit.**

# 免 root 打包（第三注入方案）：PatchInitProvider / PatchWebInitProvider 只出现在
# 「补丁版宿主的 manifest」里（模块自身 manifest 没有它们），R8 看不到引用会裁掉/改名；
# 补丁运行时与 JNI 入口同样按名使用。整包保名。
-keep class com.bilipnp.app.patch.** { *; }
-keep class com.bilipnp.app.zygisk.ZygiskEntry { *; }
-keep class com.bilipnp.app.zygisk.ArtHookBridge { *; }
-keep class com.bilipnp.app.zygisk.ZygiskHookBridge { *; }


# ---- 2026-12-20：patch 模式第三方库整体保名 ----
# 模块 dex 在补丁版里由独立的子优先加载器加载；只要第三方库（androidx/material/kotlin）
# 被 R8 **部分**改名，就会出现「同一个类一半改名一半没改」的自相矛盾：
#   VerifyError: 'this' argument 'androidx.emoji2.text.b' not instance of 'i2.e'
# 整体保名后模块 dex 内的继承关系一致，子加载器再把它们整体优先于宿主副本即可。
-keep class androidx.** { *; }
-keep class com.google.android.material.** { *; }
-keep class com.google.android.flexbox.** { *; }
-keep class com.google.gson.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.** { *; }
-dontwarn androidx.**
-dontwarn com.google.android.**
-dontwarn kotlin.**
-dontwarn kotlinx.**
