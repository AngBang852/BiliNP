plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.angbang852.testhost"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.angbang852.testhost"
        minSdk = 27
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // 极简测试宿主：不需要任何 AndroidX 依赖（离线构建也不缺库）
}
