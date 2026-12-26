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
| `out/bilipnp-zygisk.apk`（默认 debug）或 `out/BiliNP-<version>.apk`（`-Release`） | 二合一模块包，改后缀为 `.zip` 用 KernelSU 刷入，或直接作为模块 APK 安装 |
| `out/bilipnp-zygisk.zip` | 由同批构建的 `$apk` 打出的标准刷写包，可用 KernelSU 直接刷入 |

- `-Release` 会启用 release 签名配置并要求 `local.properties` 中存在完整签名参数，同时刷新 `out/BiliNP-<version>.apk` 与 `out/bilipnp-zygisk.zip`；发布前须核对两个包内嵌的模块版本一致。
- `-SkipApk`：仅用于纯 native 改动（loader 与 `module.apk` 需同批构建）。
- `-SkipNative`：复用已有 `.so`，仅 Kotlin 改动时使用。
- 构建脚本保持纯 ASCII（PowerShell 5.1 按 ANSI 读取无 BOM 的 `.ps1`）。
- 重建原生库还需要 Android NDK r29 与 `third_party/` 源码：先运行 `tools\fetch_native_sources.ps1` 按固定提交检出 LSPlant / Dobby / xz-embedded 并应用 `patches/lsplant-master` overlay，再运行 `zygisk-native\fetch-prebuilt.ps1` 校验 Dobby 与 libcxx n30 prefab，最后运行 `tools\build_lsplant.ps1` 重建 LSPlant master。
- `BUILD_TIME` 默认取 `SOURCE_DATE_EPOCH` 或当前 Git 提交时间，同提交可复现；发布构建缺少签名配置会直接失败。
- 仅 debug 构建包含 `com.bilipnp.app.ui.DebugBridgeActivity` / `SelfTestReceiver`，两者由 `android.permission.DUMP` 保护，普通第三方应用不能调用。

## 更新清单签名

`update/update.json` 与 `update/announcement.json` 都必须同时发布同目录的 detached 签名（对应 `.sig`）。客户端固定 P-256 公钥，缺少签名或验签失败会拒绝该更新/公告源。

```powershell
# 私钥必须保存在仓库之外、仅当前用户可读的目录，禁止提交或打包。
python tools\sign_update.py sign --key <PRIVATE_KEY.pem> --manifest update\update.json --out update\update.json.sig
python tools\sign_update.py sign --key <PRIVATE_KEY.pem> --manifest update\announcement.json --out update\announcement.json.sig
```

三个更新源（GitHub / GitLab / Codeberg）都要同时更新 JSON 与对应 `.sig`。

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

项目自身代码采用 [MIT License](LICENSE)。随包分发的原生库和第三方组件适用各自许可证，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 与 `licenses/`；其中 LSPlant 为 LGPL-3.0，不能按 MIT 单独再分发。
