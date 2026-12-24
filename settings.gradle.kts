pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        gradlePluginPortal(); google(); mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // 2026-12-24：Compose 1.12 / material3 1.5.0 及 Kotlin 2.2 依赖走国内镜像，google()/central() 作兜底。
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google(); mavenCentral(); maven("https://api.xposed.info/"); maven("https://jitpack.io")
    }
}
rootProject.name = "BiliNP"
include(":app")
