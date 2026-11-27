# 哔哩NP

哔哩NP 是面向哔哩哔哩 Android 客户端的模块，当前目标宿主为 **哔哩哔哩 9.20.0（9200300）**。项目提供漫游、空降助手、播放器兼容、界面净化等能力，并使用模块自己的原生设置界面管理开关。

## 当前状态

| 项目 | 内容 |
| --- | --- |
| 宿主 | `tv.danmaku.bili` 9.20.0（9200300） |
| 模块包名 | `com.bilipnp.app` |
| 模块版本 | 1.4（versionCode 10） |
| 框架 API | libxposed Modern API 102 |
| Android | minSdk 27，targetSdk 35，compileSdk 36 |
| 语言 | Kotlin |
| 源码许可 | MIT |

设置界面使用原生 Android View，支持 Material / MIUIX 两种界面风格、液态玻璃底栏、日志筛选和配置导入导出。`webui-src/` 仅保留历史 WebUI 资源，模块运行时以原生界面为主。

## 目录结构

```text
app/                   模块源码、资源和单元测试
  src/main/kotlin/      Kotlin 源码（入口、Hook、原生 UI、配置）
  src/main/assets/     内置背景、字体和 WebUI 资源
  src/test/            JVM 单元测试
testhost/              本地极简宿主，用于最小化安装/启动验证
webui-src/             WebUI 样式与脚本源（历史参考）
tools/                 构建、验证和资源处理脚本
gradle/                Gradle wrapper
```

构建产物、APK、AAB、签名文件、`local.properties`、临时取证、备份、上游镜像和本机日志均不入库；本仓库只保留可复现的源码与构建配置。

## 构建

环境要求：

- JDK 21（Gradle 8.12）
- Android SDK Platform 36、Build Tools 36
- 可访问 Gradle 依赖仓库；也可使用本机缓存的离线依赖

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

1. 在支持 libxposed API 102 的模块框架中安装模块 APK。
2. 启用模块，作用域选择 `tv.danmaku.bili`。
3. 强制停止并重新打开哔哩哔哩。
4. 从宿主侧入口打开模块菜单；功能设置和配置备份都在该菜单中完成。

模块只申请自身需要的设置同步权限。不要把宿主账号、令牌、`local.properties`、签名文件或设备私有日志提交到仓库。

## 开发约定

- `app/src/main/kotlin` 下的 Hook 与 `app/src/main/assets` 的资源必须同步修改；资源缺失时模块应回退到可用状态，不能崩溃。
- 新增设置项时，同时更新 `Prefs` / `UiPrefs` 键白名单、备份协议和对应 UI；未接线的设置项不能显示为可操作。
- 涉及签名、令牌、设备路径或用户数据的实验只放在本地工作区，不进入 Git。
- 构建前确认 `local.properties` 指向本机 SDK；该文件不会也不应该被上传。
- 提交前检查差异，确保不包含构建产物、日志、截图、个人路径和第三方私有配置。

## 许可

本项目源码采用 MIT 许可。依赖库的许可证以其各自发布页为准。
