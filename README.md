# 哔哩NP

哔哩NP 是一个面向哔哩哔哩 Android 客户端的 LSPosed 模块。当前 **9.21.0（9210300）为入口 + 我的页先行适配**（我的页样式/净化/隐藏可用，其它业务功能待逐项放开），9.20.0（9200300）仍完整支持。项目把漫游、空降助手、播放器兼容、界面净化等能力集中在一个模块中，并使用模块自己的原生设置界面管理开关。

## 当前状态

| 项目 | 内容 |
| --- | --- |
| 宿主 | `tv.danmaku.bili` 9.21.0（9210300，入口+我的页先行）/ 9.20.0（9200300） |
| 模块包名 | `com.bilipnp.app` |
| 模块版本 | 1.4（versionCode 11） |
| 框架 | libxposed Modern API 102 |
| Android | minSdk 27，targetSdk 35，compileSdk 36 |
| 语言 | Kotlin |
| 源码许可 | MIT（第三方依赖与参考项目见下文） |

当前设置界面为原生 Android View 实现，支持 Material / MIUIX 两种界面风格、液态玻璃底栏、日志页筛选和配置导入导出。原 WebUI 源码曾保留在 `webui-src/`，该目录已于 2026-12-04 随 WebUI 链路一并移除；模块运行时以原生界面为主。

> 这是开发阶段的私有仓库。功能状态以代码和 `docs/` 中的阶段记录为准，不在 README 里承诺尚未在目标宿主上验证的行为。

## 目录结构

```text
app/                   模块源码与单元测试
  src/main/kotlin/      Kotlin 源码（入口、Hook、原生 UI、配置）
  src/main/res/         图标、颜色、字符串、主题（无 assets 目录，见下）
  src/test/            JVM 单元测试（141 个类 / 1437 个用例）
  src/debug/           仅调试包使用的界面预览壳
data/                  本地装扮库 / 收藏集的元数据与索引（媒体本体不入库）
tools/                 构建、验证、真机验收与数据脚本
docs/                  设计、评审、阶段记录、回退备份与适配说明（Markdown）
gradle/                Gradle wrapper
```

> 2026-12-12 核对：`testhost/`、`webui-src/` 已于 2026-12-04 移除（`settings.gradle.kts` 有记录），
> `app/src/main/assets/` 当前**不存在** —— 内置背景、字体、WebView 播放页与 hls.js 均已随对应功能下线。
> 代码里的资源白名单（`ModuleAssets` / `AssetProvider`）保留原路径只为兼容旧配置，读不到会走降级分支。

构建产物（`**/build/`、APK、AAB）、签名文件、`local.properties`、临时取证目录、回退备份、上游镜像和本机日志均不入库。

## 构建

环境要求：

- JDK 21（Gradle 8.12）
- Android SDK Platform 36、Build Tools 36
- 可访问 Gradle 依赖仓库；本机也可使用已缓存的离线依赖

首次构建：

```powershell
Copy-Item local.properties.example local.properties
# 按本机 SDK 路径修改 local.properties（该文件已被 .gitignore 忽略）
.\gradlew.bat :app:assembleDebug
```

产物：

```text
app/build/outputs/apk/debug/app-debug.apk
```

单元测试：

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

如果工程路径包含非 ASCII 字符，请使用 `tools\Run-Tests.ps1`，它会把最小测试镜像到 ASCII 路径后运行。

## 安装与使用

1. 在支持 libxposed API 102 的 LSPosed 中安装模块 APK。
2. 在 LSPosed 中启用模块，作用域选择 `tv.danmaku.bili`。
3. 强制停止并重新打开哔哩哔哩。
4. 从宿主侧入口打开模块菜单；普通功能设置和配置备份都在该菜单中完成。

模块只申请自身需要的设置/同步权限。不要把宿主账号、令牌、`local.properties`、签名文件或设备私有日志提交到仓库。

## 开发约定

- `app/src/main/kotlin` 下的 Hook 和 UI 代码与 `app/src/main/assets` 的资源必须一起修改；资源缺失时模块应回退到可用状态，不能崩溃。
- 新增设置项时，同时更新 `Prefs` / `UiPrefs` 的键白名单、备份协议和对应 UI；设置项不能在未接线的情况下显示为可操作。
- 任何涉及签名、令牌、设备路径或用户数据的实验，只放在本地工作区，不进入 Git。
- 构建前先确认 `local.properties` 指向本机 SDK；该文件不会也不应该被上传。

## 参考与许可

本项目源码采用 MIT 许可。功能语义和部分适配思路参考以下项目，但未复制其受 GPL 约束的源码：

- [BiliRoaming](https://github.com/yujincheng08/BiliRoaming) / [BiliRoamingX](https://github.com/BiliRoamingX/BiliRoamingX)
- [BiliSponsorSkip](https://github.com/makabaka11/BiliSponsorSkip)
- [WeKit](https://github.com/Ujhhgtg/WeKit)（界面交互参考）
- [AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)（光学数学参考，Apache-2.0）

依赖库的许可证以其各自发布页为准。
