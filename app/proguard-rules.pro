# Xposed 入口：META-INF/xposed/java_init.list 按类名反射加载，
# R8 静态分析看不到该引用，必须显式保留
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
