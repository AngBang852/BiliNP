# 哔哩NP

哔哩哔哩 Android 客户端的模块（LSPosed / Zygisk / 免 root 打包 三种注入方式）。

## 状态

| 项目 | 内容 |
| --- | --- |
| 宿主包名 | `tv.danmaku.bili` |
| 模块包名 | `com.bilipnp.app` |
| 框架 | libxposed Modern API 102 |
| 许可 | MIT |

## 适配版本

| 版本 | versionCode | 架构 |
| --- | --- | --- |
| 9.21.0 | 9210300 | arm64-v8a（64 位） |

## 构建

```powershell
Copy-Item local.properties.example local.properties
.\gradlew.bat :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

Zygisk 模块包（含双格式 APK）：

```powershell
powershell -ExecutionPolicy Bypass -File tools\build_zygisk.ps1
```

| 产物 | 用法 |
| --- | --- |
| `out/bilipnp-zygisk.zip` | Root 管理器刷入 → 重启 |
| `out/bilipnp-zygisk.apk` | 直接安装当模块 App；改名 `.zip` 也可刷入做 Zygisk 模块 |

## 三种注入方式

| 方式 | 怎么用 | 是否需要 root |
| --- | --- | --- |
| LSPosed | 装模块 APK，在 LSPosed 里启用并勾选 B 站作用域 | 否（需 LSPosed） |
| Zygisk | Root 管理器刷 `out/bilipnp-zygisk.zip` 后重启 | 是 |
| 免 root 打包 | 模块 App「功能」页 → 选择官方 9.21.0 APK → 开始打包 → 安装补丁版 | 否 |

同一台机器**不要同时启用**多种注入方式：用 LSPosed 时把「哔哩NP」从作用域里移除再刷 Zygisk 包；
装了打包版 B 站就不要再把 B 站勾进 LSPosed 作用域。打包版与官方版签名不同，安装前必须先卸载官方 B 站。

### 版本支持

模块 App 首页与模块菜单首页的「查看支持的版本」会列出三种注入方式（LSPosed / Zygisk / 免 root 打包）
各自支持的目标版本，每个版本行尾提供下载链接（APKMirror 对应版本页）；页面底部列出收录全版本的
第三方站点（APKMirror / APKCombo / APKPure / 7723 历史版本）与官方下载中心。

### 免 root 打包（第三种注入方式）

参考 Morphe / ReVanced 的「把运行时整包注入 APK」路线，并沿用 SBPlus 已验证的
「ARSCLib 改 manifest + 自拼 ZIP 重打包 + apksig 签名」实现：

1. 在模块 App「功能」页选择官方哔哩哔哩 9.21.0 APK（arm64-v8a，官方签名校验通过才会放行）；
2. 模块把自己的 `classes*.dex` 追加为 `classesN.dex`，把 `libbilipnp_patch.so` /
   `liblsplant.so` / `libdexkit.so` 放进 `lib/arm64-v8a/`，并在 manifest 注入启动用的
   ContentProvider（主进程 + `:web`）；
3. 用本机随机自签证书（首次打包生成，存模块私有目录）做 v1/v2/v3 重签名，产物在
   **下载目录的模块专属目录 `Download/BiliNP/`**（Android 10+ 通过 MediaStore 写入，
   Android 9 及以下直接写入），功能页可一键拉起系统安装器。

免 root 打包模式仍然使用同一套 `IHookBridge` / `ArtHookBridge`（LSPlant），业务代码零改动。
技术细节、验证与风险见 `docs/技术-免root打包注入.md`。

- 构建脚本保持纯 ASCII（PowerShell 5.1 按 ANSI 读无 BOM 的 `.ps1`）。
- `-SkipApk` 只能用于纯 native 改动（loader 与 module.apk 必须同批构建）。
- 原生库只在 `-SkipNative` 之外构建；只改 Kotlin 时 `-SkipNative` 复用已有 `.so`。

## 许可

MIT
