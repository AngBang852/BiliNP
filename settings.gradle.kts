pluginManagement {
    repositories { gradlePluginPortal(); google(); mavenCentral() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral(); maven("https://api.xposed.info/"); maven("https://jitpack.io") }
}
rootProject.name = "BiliNP"
include(":app")
// 2026-12-04: include(":testhost") 已移除（目录改名为 testhost.removed-20261204）。
// testhost 的 MainActivity 引用的 UnlockPlayerActivity / PlayerCommandReceiver 早在
// 2026-11-08 就删了（包名也还是旧的 io.github.angbang852），整个模块编译不过 ——
// 留着会让 :app 之外的任何构建命令直接失败。
