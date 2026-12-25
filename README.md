<div align="center">

<!-- 图标走 jsDelivr（国内可直连）；本地真身仍在 assets/readme-icon.png，GitHub raw 与 camo 在国内常被墙，故不用相对路径 -->
<img src="https://gcore.jsdelivr.net/gh/AngBang852/BiliNP@main/assets/readme-icon.png" alt="哔哩NP 模块图标" width="132" height="132">

# 哔哩NP

**哔哩哔哩 Android 客户端增强模块**

![Android](https://img.shields.io/badge/Android-8.1%2B-3DDC84?logo=android&logoColor=white&style=flat-square)
![libxposed](https://img.shields.io/badge/libxposed-Modern%20API%20102-8E44AD?style=flat-square)
[![Releases](https://img.shields.io/github/v/release/AngBang852/BiliNP?style=flat-square&label=Releases&color=2C3E50)](https://github.com/AngBang852/BiliNP/releases)
[![Telegram](https://img.shields.io/badge/Telegram-BiliNP__APP-26A5E4?logo=telegram&logoColor=white&style=flat-square)](https://t.me/BiliNP_APP)
![License](https://img.shields.io/badge/License-MIT-2C3E50?style=flat-square)

支持 **LSPosed / Zygisk / 免 root 打包** 三种注入方式

</div>

---

## 特性一览

- **视频播放**：视频超分（源帧重采样，档位可选）与视频补帧（光流 / 帧混合）
- **界面净化**：去广告、首页过滤、搜索页 / 视频详情页 / 直播间 / 我的页净化
- **底栏与美化**：液态玻璃底栏、底栏净化、主题皮肤、头像挂件、启动图替换
- **音乐播放器**：收藏夹歌单、后台播放、多源歌词
- **空降助手**：自动跳过赞助片段，进度条分类标记
- **杂项工具**：长按自由复制、缓存视频导出、开屏净化等
- **注入与模块**：LSPosed / Zygisk / 免 root 打包；模块 App 设置、备份恢复、在线更新

## 状态

| 项目 | 内容 |
| --- | --- |
| 宿主包名 | `tv.danmaku.bili` |
| 模块包名 | `com.bilipnp.app` |
| 模块版本 | 随发布变化，以安装包与模块 App「设置 → 关于」显示的版本为准（源码里见 `ModuleInfo.VERSION` 与 `app/build.gradle.kts` 的 `versionCode`） |
| 框架 | libxposed Modern API 102 |
| SDK | minSdk 27 / targetSdk 35 / compileSdk 36 |
| 许可 | MIT |

## 适配版本

| 版本 | versionCode | 架构 |
| --- | --- | --- |
| 9.25.0 | 9250300 | arm64-v8a |
| 9.24.0 | 9240300 | arm64-v8a |
| 9.21.0 | 9210300 | arm64-v8a |

**历史版本下载**：[APKMirror](https://www.apkmirror.com/apk/bilibili-inc/bilibili-%E5%93%94%E5%93%A9%E5%93%94%E5%93%A9/) · [APKCombo 旧版本](https://apkcombo.com/zh/bilibili/tv.danmaku.bili/old-versions/) · [APKPure 版本历史](https://apkpure.com/zh/bilibili/tv.danmaku.bili/versions) · [7723 历史版本](https://www.7723.cn/en/apps/52863/history-2367512)

适配新的宿主版本时更新此表（模块 App 首页「版本支持」页列出当前构建实际支持的版本）。

## 三种注入方式

| 方式 | 使用步骤 | 是否需要 Root |
| --- | --- | --- |
| LSPosed | 安装模块 APK → 在 LSPosed 中启用 → 勾选哔哩哔哩作用域 | 是（需 LSPosed） |
| Zygisk | 将 `out/bilipnp-zygisk.apk` 改后缀为 `.zip`，用 KernelSU 刷入 → 重启 | 是 |
| 免 root 打包 | 模块 App「功能」页 → 选择受支持的官方 APK → 开始打包 → 安装补丁版 | 否 |

> **注意**
> - 同一台设备**不要同时启用多种注入方式**。使用 LSPosed 时先移除模块作用域再刷 Zygisk 包。
> - 安装打包版前需卸载官方客户端（签名不同）。

### 免 root 打包流程

1. 在模块 App「功能」页选择受支持的官方哔哩哔哩 APK（版本与架构以该页的适配目标下拉为准，签名校验通过后放行）。
2. 模块将自身 `classes*.dex` 追加进目标 APK，并把 `libbilipnp_patch.so`、`liblsplant.so`、`libdexkit.so` 放入目标 ABI 对应的 `lib/<abi>/` 目录（以适配目标为准），同时在 manifest 中注入启动用 ContentProvider。
3. 使用本机随机自签证书（首次生成，存于模块私有目录）完成 v1/v2/v3 重签名，产物写入下载目录的 `BiliNP/` 子目录，功能页可一键拉起系统安装器。

免 root 打包模式复用同一套 `IHookBridge` / `ArtHookBridge`，业务代码保持一致。

## 模块入口

- **宿主内**：哔哩哔哩「我的」页与设置页中的「哔哩NP」入口。
- **模块 App**：主页（状态与设备信息）、功能（注入设置与版本支持）、设置（外观与备份恢复）。

## 构建

**环境要求**：JDK 17+、Android SDK（compileSdk 36）。

```powershell
Copy-Item local.properties.example local.properties
.\gradlew.bat :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

**运行 JVM 单元测试：**

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

**Zygisk 模块包（含双格式产物）：**

```powershell
powershell -ExecutionPolicy Bypass -File tools\build_zygisk.ps1
```

| 产物 | 用法 |
| --- | --- |
| `out/bilipnp-zygisk.apk` | 改后缀为 `.zip`，用 KernelSU 刷入后重启 |
| `out/bilipnp-zygisk.zip` | 已打包好的刷写包，也可用 KernelSU 直接刷入 |

- `-SkipApk`：仅用于纯 native 改动（loader 与 `module.apk` 需同批构建）。
- `-SkipNative`：复用已有 `.so`，仅 Kotlin 改动时使用。
- 构建脚本保持纯 ASCII（PowerShell 5.1 按 ANSI 读取无 BOM 的 `.ps1`）。

## 目录结构

```
app/                 Android 应用（Kotlin / Java）
  src/main/kotlin   模块入口、Hook 框架、业务功能、原生 UI
  src/main/java     APK 注入与重打包工具
  src/test           纯逻辑 JVM 单测
patch-native/        免 root 打包的 JNI 原生代码
zygisk/              Zygisk 模块脚本与 WebUI
zygisk-native/       Zygisk loader 与 ART Hook 桥
anchors/             宿主版本锚点数据
data/                本地装扮/收藏集数据与索引
patches/             原生 Hook 补丁源码
```

## 许可

MIT
