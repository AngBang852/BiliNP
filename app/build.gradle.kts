import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.TimeZone

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Reproducible BUILD_TIME: honour SOURCE_DATE_EPOCH, otherwise use the checked-out commit time.
// A clean rebuild of the same commit no longer changes BuildConfig/APK hashes just because the
// clock advanced; CI can still override the timestamp explicitly.
val reproducibleEpoch: Long? = System.getenv("SOURCE_DATE_EPOCH")?.toLongOrNull()
    ?: runCatching {
        providers.exec {
            commandLine("git", "-C", rootDir.absolutePath, "log", "-1", "--format=%ct")
        }.standardOutput.asText.get().trim().toLongOrNull()
    }.getOrNull()
val reproducibleBuildTime: String = if (reproducibleEpoch != null && reproducibleEpoch > 0L) {
    SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(reproducibleEpoch * 1000L))
} else {
    "unknown"
}

android {
    namespace = "com.bilipnp.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.bilipnp.app"
        // ★ minSdk 27：按所用库与 ABI 要求取最高下限。
        //   取最高值是诚实的下限 —— 写 24 会让 API 26 设备装上但 compat 功能不可用。
        minSdk = 27
        targetSdk = 35
        versionCode = 16
        versionName = "1.7.2"
        //   运行期靠 PackageManager / ClassLoader 找模块 APK，在宿主进程里都不可靠
        //   （模块装在另一个 Android 用户下；dexElements 是注入后的形态）。
        //   构建时间本来就是**构建期已知的事实**，没有理由在运行期去猜 → 编译期写死，
        //   两端（宿主菜单 / 模块 App）都能直接读到，且必然一致。
        buildConfigField(
            "String", "BUILD_TIME",
            "\"" + reproducibleBuildTime + "\"",
        )
        // ★ ABI：宿主 7.4.0 仅 armeabi-v7a + x86（无 arm64-v8a）。
        //   实测 dexkit-2.2.0.aar 内含 4 个 ABI：
        //     arm64-v8a/libdexkit.so  381024
        //     armeabi-v7a/libdexkit.so 252900
        //     x86/libdexkit.so         414728
        //     x86_64/libdexkit.so      402640
        //
        //   ⚠️ 不要把 abiFilters 限成只留 "arm64-v8a"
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
        // 2026-12-16：ARSCLib 自带 14 个 frameworks/android-*.apk（框架资源表，解包后 2.28 MB），
        // 我们只用到它的 AndroidManifestBlock（读写二进制 manifest），不解析框架资源。
        // 不排除的话这些表会被打进模块 APK（release 里占 2.28 MB），纯属死重量。
        // 已用 tools/patch-cli/PatchCli 跑完整注入链路验证：manifest 补丁、重打包、签名都不受影响。
        resources {
            excludes += "frameworks/**"
        }
        // 2026-10-29：字体源文件已移到 tools/fonts/（只用于生成子集，不参与打包）。
        // 运行期资源只有 assets/fonts/LXGWWenKai-Subset.ttf（3.5MB）。
    }
    // 签名密钥出库：从 local.properties 读取，keystore 缺失时产出 unsigned APK
    //（不因路径失效直接报错）。使用独立的 bilipnp.* 前缀，密钥文件单独管理。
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
    // 发布构建 fail-closed：没有可用签名配置时直接拒绝 assembleRelease/bundleRelease，
    // 不再静默产出不可安装的 unsigned release APK。debug/unit-test 任务不受影响。
    // 2026-12-30 审核修复：原守卫只匹配 `assemblerelease` / `bundlerelease` 两个任务名，
    //   `./gradlew assemble` / `build` / `:app:assemble`（都会连带 release 变体）能绕过 fail-closed。
    //   这里把「会构建 release 变体的任务」都算进来：名字含 release，或裸的 assemble/build/bundle。
    val wantsRelease = gradle.startParameter.taskNames.any { raw ->
        val n = raw.lowercase().substringAfterLast(':')
        if (n.contains("test")) return@any false
        n.contains("release") || n == "assemble" || n == "build" || n == "bundle"
    }
    if (wantsRelease && signingConfigs.getByName("release").storeFile == null) {
        throw org.gradle.api.GradleException(
            "release signing missing: set bilipnp.storeFile/storePassword/keyAlias/keyPassword in local.properties",
        )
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
    kotlinOptions {
        jvmTarget = "17"
        // ★ 2026-12-20：免 root 打包模式下模块 dex 与宿主共用 ClassLoader，
        //   `kotlin.jvm.internal.Intrinsics` 会解析到**宿主自带的 Kotlin**（R8 裁过，
        //   缺少 checkNotNullParameter 等新方法）→ NoSuchMethodError: bootstrap failed。
        //   关掉参数/调用断言后不再生成这些调用，patch 模式即可启动。
        freeCompilerArgs = freeCompilerArgs + listOf(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
        )
    }
    // BUILD_TIME 走 buildConfigField，必须开 buildConfig（AGP 8 默认关闭）
    buildFeatures {
        buildConfig = true
        // 2026-12-16：关闭 Compose。全项目 @Composable 0 处、setContent 0 处（那些命中都是
    // Dialog#setContentView 与宿主类名字符串），Compose 依赖纯属死重量。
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
    // libxposed Modern API 102。三个 jar 已放在 app/libs/（离线环境无法从
    // Maven Central 取 io.github.libxposed:api:102.0.0）。
    //   api       → compileOnly（由 LSPosed 运行时注入）
    //   interface → 随 APK 打包
    //   service   → 随 APK 打包，XposedProvider 走反射，必须 keep
    // ★★ 2026-12-15 单包双模式依赖约定：
    //     compileOnly(libs.legacyxposed.api)
    //     compileOnly(libs.libxposed.api)
    //     implementation(libs.libxposed.service)
    //   api / interface 必须 compileOnly —— 打进 APK 会被 LSPosed 直接拒绝：
    //     "The Xposed API classes are compiled into the module's APK / Cannot load module"
    //   service 保留 implementation：它是模块设置页（SettingsActivity）用的，不是 api 包，
    //   不会触发那条检查。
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
    //   · apksig-only —— Android SDK 官方签名库，打包产物 v1+v2+v3 重签名。
    implementation("io.github.reandroid:ARSCLib:1.4.0")
    implementation(files("libs/apksig-only.jar"))

    // DexKit 结构发现：按稳定字符串/方法特征定位混淆类，抗混淆与宿主更新
    implementation("org.luckypray:dexkit:2.2.0")

    implementation("androidx.core:core-ktx:1.13.1")
    // 2026-12-16：appcompat 只作为 material 的传递依赖存在（全项目 0 处 import；
    // AdblockFeature 里那个 "androidx.appcompat.app.AppCompatActivity" 是**宿主类名字符串**）。
    // 显式声明已删，需要时由 material 带入。

    // ★ 2026-12-16 删除 media3（原 `UnlockOverlay.playWithExo()` 早已下线，
    //   全项目 androidx.media3 / ExoPlayer 0 处引用；release dex 里只剩 1 个残类）。
    //   2026-12-18 音乐播放器恢复：只引 media3-exoplayer 及其传递依赖（不引 ui/session）。
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    //
    // ★★ 2026-12-04 删除 gsyvideoplayer：带进约 40 MB 的 .so，全项目 0 命中。
    //   删除后 APK 从 76.7 MB 降到 36.6 MB（历史记录，供参考）。
    // implementation("androidx.media3:media3-ui:1.4.1")
    // implementation("io.github.carguo:gsyvideoplayer:14.0.0")

    // recyclerview 经实测不能移除：material:1.12.0 传递依赖
    // androidx.recyclerview:1.0.0 + androidx.viewpager2:1.0.0，
    // 移除后离线构建 checkReleaseAarMetadata 无法解析这两个传递依赖。
    // 另有真实使用：MineChrome921.kt 直接 import RecyclerView。
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 2026-12-16：webkit 全项目 0 处引用（原「跨窗模糊 / WebMessageListener」注释已过期），删除。
    implementation("com.google.android.material:material:1.12.0")

    // 2026-12-23：Material 3 Expressive LoadingIndicator（Android 16 波浪/扭动形状加载动画）。
    // 只引官方形状库（与 material3 1.5.0 依赖的同一版本），动画在原生 View 上复刻；
    // 不引 Compose，避免把整套 runtime/ui/foundation 打进模块 dex（patch 模式会被注入宿主）。
    implementation("androidx.graphics:graphics-shapes:1.0.1")


    // ★ 2026-12-16 删除整条 Compose 依赖链（activity-compose / ui / foundation / material3）。
    //   证据：全项目 `@Composable` 0 处、`setContent` 0 处（`dialog.setContentView` 与
    //   宿主类名字符串不算）；原生菜单全是 View/LinearLayout 手写。
    //   `buildFeatures.compose` 与 kotlin compose 插件也一并关闭（见上）。
    //   要恢复时把下面四行放开并重新打开 buildFeatures.compose。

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

// 2026-12-18：离线缓存里 collection 1.2.0 只有 pom/module（没有 jar），
// 强制用缓存齐全的 1.4.4（collection-jvm 1.4.4 jar 已缓存）。
configurations.all {
    resolutionStrategy.force("androidx.collection:collection:1.4.4")
}

// ★ 2026-12-21：Gradle test worker 在非 ASCII 工程路径（F:\文档\...\哔哩NP）下会读坏 @argfile 里的
//   中文路径：worker 启动时 junit 的 RunListener 找不到（NoClassDefFoundError），test-classes 也加载不到。
//   这里把测试类 / 主类 / 测试 jar 拷到 ASCII 临时目录，并让 Test 任务只用 ASCII 路径
//   （Gradle 缓存本身在 C:\Users\... 是 ASCII，保留不动）。
val asciiTestRoot = File(System.getProperty("java.io.tmpdir"), "bilinp-gradle-test-ascii")
val stageTestInputs = tasks.register<Copy>("stageTestInputs") {
    dependsOn(
        "compileDebugKotlin", "compileDebugJavaWithJavac",
        "compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac",
    )
    from(layout.buildDirectory.dir("tmp/kotlin-classes/debugUnitTest")) { into("test-classes") }
    from(layout.buildDirectory.dir("tmp/kotlin-classes/debug")) { into("main-classes") }
    from(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")) { into("main-java-classes") }
    from(layout.projectDirectory.dir("libs")) {
        include("junit-*.jar", "hamcrest-*.jar", "json-*.jar")
        into("libs")
    }
    into(asciiTestRoot)
}
// AGP 会在自己的 afterEvaluate 里重设 Test 任务 classpath，所以这里必须放到 afterEvaluate 里覆盖。
afterEvaluate {
    tasks.withType<Test>().configureEach {
        dependsOn(stageTestInputs)
        val testClasses = File(asciiTestRoot, "test-classes")
        val extraDirs = listOf("main-classes", "main-java-classes").map { File(asciiTestRoot, it) }.filter { it.exists() }
        testClassesDirs = files(testClasses)
        classpath = files(listOf(testClasses) + extraDirs) +
            fileTree(File(asciiTestRoot, "libs")) { include("*.jar") } +
            classpath.filter { f -> f.absolutePath.all { it.code < 128 } }
    }
}




