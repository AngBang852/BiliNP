import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.bilipnp.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.bilipnp.app"
        // ★ minSdk 27 而非 24：参考模块里要求最高的是 27（另两个 26 / 24，参考实现 24）。
        //   取最高值是诚实的下限 —— 写 24 会让 API 26 设备装上但 compat 功能不可用。
        minSdk = 27
        targetSdk = 35
        versionCode = 11
        versionName = "1.4"
        // ★ 2026-10-29 用户：「模块端没显示构建时间」。
        //   运行期靠 PackageManager / ClassLoader 找模块 APK，在宿主进程里都不可靠
        //   （模块装在另一个 Android 用户下；dexElements 是注入后的形态）。
        //   构建时间本来就是**构建期已知的事实**，没有理由在运行期去猜 → 编译期写死，
        //   两端（宿主菜单 / 模块 App）都能直接读到，且必然一致。
        buildConfigField(
            "String", "BUILD_TIME",
            "\"" + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()) + "\"",
        )
        // ★ ABI：宿主 7.4.0 仅 armeabi-v7a + x86（无 arm64-v8a）。
        //   实测 dexkit-2.2.0.aar 内含 4 个 ABI：
        //     arm64-v8a/libdexkit.so  381024
        //     armeabi-v7a/libdexkit.so 252900
        //     x86/libdexkit.so         414728
        //     x86_64/libdexkit.so      402640
        //
        //   ⚠️ 绝对不能照抄参考工程的 app/build.gradle.kts:17 的
        //      abiFilters += listOf("arm64-v8a")
        //   —— 那会让 APK 只带 arm64-v8a 的 libdexkit.so，而宿主是 32 位进程，
        //      原生加载器找不到匹配 ABI ⇒ 所有 DexKit 解析器失败 ⇒
        //      空降助手与漫游功能全部静默失效，而宿主表现完全正常，
        //      验收时会被误判成"锚点没找到"。
        //
        //   这里四个全留，而不是只留宿主那两个：
        //   宿主进程是 32 位（需要 armeabi-v7a/x86），但**模块自身的
        //   SettingsActivity 跑在自己的进程里，64 位设备上该进程是 64 位**，
        //   同样要加载 libdexkit.so。只留 32 位会让模块界面在 64 位机上崩。
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        }
    }
    // 现代打包方式：native 库不做旧版解压兼容（libdexkit.so 保持页对齐、不压缩）。
    // DexKit README 明确要求 .so 未压缩且页对齐，否则原生加载失败。
    // 注意 jniLibs 属于 packaging 块，不能直接写在 defaultConfig 里。
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        // 2026-10-29：字体源文件已移到 tools/fonts/（只用于生成子集，不参与打包）。
        // 运行期资源只有 assets/fonts/LXGWWenKai-Subset.ttf（3.5MB）。
    }
    // 签名密钥出库：从 local.properties 读取，keystore 缺失时产出 unsigned APK
    //（不因路径失效直接报错）。使用独立的 bilipnp.* 前缀，不复用参考工程的密钥。
    val signingProps = Properties().apply {
        val f = rootProject.file("local.properties")
        // UTF-8 Reader：storeFile 路径可能含中文，Properties.load(InputStream)
        // 默认 ISO-8859-1 会乱码导致 exists() 恒 false
        if (f.exists()) f.reader(Charsets.UTF_8).use { load(it) }
    }
    signingConfigs {
        create("release") {
            val sf = signingProps.getProperty("bilipnp.storeFile") ?: ""
            if (sf.isNotEmpty() && file(sf).exists()) {
                storeFile = file(sf)
                storePassword = signingProps.getProperty("bilipnp.storePassword") ?: ""
                keyAlias = signingProps.getProperty("bilipnp.keyAlias") ?: "bilipnp"
                keyPassword = signingProps.getProperty("bilipnp.keyPassword") ?: ""
            }
        }
    }
    buildTypes {
        release {
            // ★ R8 开启：Xposed 模块按名反射点由 proguard-rules.pro 保护
            //（Module 入口 / libxposed API / XposedProvider）
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (signingConfigs.getByName("release").storeFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // BUILD_TIME 走 buildConfigField，必须开 buildConfig（AGP 8 默认关闭）
    buildFeatures {
        buildConfig = true
        compose = true
    }
    testOptions {
        // 单测里若意外碰到 android.util.Log 之类的桩方法，返回默认值而不是抛
        // "not mocked"。纯逻辑单测本不该依赖 Android 运行时，这里只是兜底，
        // 避免一条无关的调用把整批测试打挂。
        unitTests.isReturnDefaultValues = true
    }
    // 2026-12-13：TopActivityFeatureTest / AvatarToMineFeatureTest 已随功能下线移入
    // docs/回退/20261213-只适配9.21/，对应的 exclude 块一并删除。
}

dependencies {
    // libxposed Modern API 102。三个 jar 从参考实现 libs/ 复制（离线环境无法从
    // Maven Central 取 io.github.libxposed:api:102.0.0）。
    //   api       → compileOnly（由 LSPosed 运行时注入）
    //   interface → 随 APK 打包
    //   service   → 随 APK 打包，XposedProvider 走反射，必须 keep
    // ★★ 2026-12-15 单包双模式（对齐蓝本 WeKit 的 app/build.gradle.kts）：
    //     compileOnly(libs.legacyxposed.api)
    //     compileOnly(libs.libxposed.api)
    //     implementation(libs.libxposed.service)
    //   api / interface 必须 compileOnly —— 打进 APK 会被 LSPosed 直接拒绝：
    //     "The Xposed API classes are compiled into the module's APK / Cannot load module"
    //   service 保留 implementation：它是模块设置页（SettingsActivity）用的，不是 api 包，
    //   不会触发那条检查（WeKit 同样 implementation）。
    //   业务代码已改走自研 IHookBridge（core/hook/IHookBridge.kt）：
    //     LSPosed 实现 = LsposedHookBridge（引用框架，只在 Module 入口实例化）
    //     Zygisk  实现 = ZygiskHookBridge（零框架类型引用，ArtHookBridge/LSPlant 支撑）
    //   Zygisk 模式下只加载 Zygisk 那半，Java 懒解析 ⇒ 不会解析框架类型。
    // ★ 2026-12-15 修复「LSPosed 启用后模块 App 首页显示未激活/未连接」：
    //   libxposed-service 的 XposedServiceHelper 在收到框架 binder 时要调用
    //   `IXposedService.Stub.asInterface`，这些 AIDL 类在 interface jar 的 service 包里。
    //   之前 interface 也是 compileOnly ⇒ 模块 APK 里没有 IXposedService$Stub ⇒
    //   XposedProvider 收到 binder 后抛 ClassNotFoundException（logcat: XposedServiceHelper），
    //   模块 App 永远绑不上服务。interface 只含 io.github.libxposed.service.*（不含 api 包），
    //   打包不会触发 LSPosed 的 "Xposed API classes are compiled into the module's APK" 检查。
    compileOnly(files("libs/libxposed-api-102.0.0.jar"))
    implementation(files("libs/libxposed-interface-102.0.0.jar"))
    implementation(files("libs/libxposed-service-102.0.0.jar"))

    // 免 root 打包（第三注入方案）：
    //   · ARSCLib —— 读写二进制 AndroidManifest.xml（插入补丁入口 provider，只改 manifest 不碰宿主 dex）；
    //   · apksig-only —— Android SDK 官方签名库，打包产物 v1+v2+v3 重签名（来自 SBPlus 已验证版本）。
    implementation("io.github.reandroid:ARSCLib:1.4.0")
    implementation(files("libs/apksig-only.jar"))

    // DexKit 结构发现：按稳定字符串/方法特征定位混淆类，抗混淆与宿主更新
    implementation("org.luckypray:dexkit:2.2.0")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")

    // ★ 2026-11-07 用户：「播放器的 UI 及操作都做得不行，不行用开源的播放器」。
    //   WebView + hls.js 这套自绘播放器在 UI/手势/全屏/层级上反复出问题，
    //   改用 Media3 (ExoPlayer)：HLS 纯 Java 实现 + 系统 MediaCodec 硬解。
    //   注意：宿主 7.4.0 自身也可能带 ExoPlayer 类，这里靠模块 ClassLoader 隔离。
    //
    // ★ 2026-11-08 播放器收口（用户：「现在有几个播放器啊，没用的该删就删」）：
    //   - `UnlockExoPlayer.kt`（独立 Dialog + PlayerView 控制栏）已删 → 不再需要 `media3-ui`；
    //   - `UnlockPlayerActivity.kt`（GSY）已删 → 不再需要 GSYVideoPlayer。
    //   保留的 media3-exoplayer / -hls 只服务 `UnlockOverlay.playWithExo()`
    //   （HEVC 线路在 WebView MSE 里必然黑屏，必须走 MediaCodec 硬解）。
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    // ★★ 2026-12-04 删除（原注释：2026-11-08 实测「删掉后**离线构建**在解析阶段失败，
    //   因此先保留声明让离线构建可复现；等有网时再删并重新缓存」）。
    //
    //   现在有网了，实测删掉后 `:app:assembleDebug` 通过。这两行的真实代价：
    //   - `gsyvideoplayer` 带进 **约 40 MB 的 .so**：
    //       libijkffmpeg.so  arm64 11.5 MB / x86_64 15.5 MB / armeabi-v7a 10.4 MB
    //       libijkplayer.so × 3 ≈ 1.5 MB、libijksdl.so × 3 ≈ 1.1 MB、librtmp-jni.so × 4 ≈ 0.4 MB
    //   - 代码侧 `com.shuyu` / `media3.ui` 全库 0 命中（`ijkplayer.p2p_*` 那些是**宿主的**
    //     配置键，走 AbConfig 覆盖，与本库无关）
    //   删除后 APK 从 76.7 MB 降到 36.6 MB。
    // implementation("androidx.media3:media3-ui:1.4.1")
    // implementation("io.github.carguo:gsyvideoplayer:14.0.0")
    // recyclerview 经实测不能移除：material:1.12.0 传递依赖
    // androidx.recyclerview:1.0.0 + androidx.viewpager2:1.0.0，
    // 移除后离线构建 checkReleaseAarMetadata 无法解析这两个传递依赖。
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 跨窗模糊 / WebMessageListener 需要；androidx.webkit 提供 WebViewCompat
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.google.android.material:material:1.12.0")

    // 原生菜单（无 WebView）：与本机缓存一致的 Compose 1.7.6 系列。
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.compose.ui:ui:1.7.6")
    implementation("androidx.compose.foundation:foundation:1.7.6")
    implementation("androidx.compose.material3:material3:1.3.1")

    // JVM 单测：纯逻辑（aid⇄bvid 换算、接口响应解析、分类状态机）不依赖 Android
    // 运行时，必须在无设备环境下可跑 —— 对应验收要求「不需真机即可判定的项要自动化」。
    //
    // ⚠️ 用本地 jar 而不是 testImplementation("junit:junit:4.13.2")：
    //   离线缓存里 junit-4.13.2.jar/.pom 与 descriptors 都在，但 Gradle 仍报
    //   "No cached version of junit:junit:4.13.2 available for offline mode"
    //   （缓存条目不认当前仓库）。与 libxposed 三个 jar 同一处理方式，
    //   放 app/libs 直接引用，离线可复现。
    testImplementation(files("libs/junit-4.13.2.jar"))
    testImplementation(files("libs/hamcrest-core-1.3.jar"))
    // 真 org.json：Android 的 org.json 在 JVM 单测里是 mockable-android.jar 里的桩，
    // 即使 isReturnDefaultValues=true 也只会返回 null/0 ⇒ JSON 解析逻辑根本无法测。
    // 只在 test 配置加真实实现，运行期仍用宿主框架自带的 org.json，不进 APK。
    testImplementation(files("libs/json-20240303.jar"))

    // ⚠️ 官方 libxposed lint（io.github.libxposed:lint:1.0.0）当前不可用，未接入。
    //   实测：规则包要求 lint-api 31.13.0（ApiKt.CURRENT_API=16），
    //   而 AGP 8.5.2 带 lint-api:31.5.2（CURRENT_API=14）⇒ 规则被静默跳过，
    //   XposedNewApi / InternalApi 一条都不跑。
    //   宁可不接：一个"声明了却在静默跳过"的检查比没有检查更糟 —— 它制造已受保护的假象。
    //   要真正启用需把 AGP 升到 8.13+（独立的一次升级动作）。
}
