# 哔哩NP

哔哩哔哩 Android 客户端的模块（LSPosed / Zygisk 双模式，同一份 APK）。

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

## 双模式

同一份 APK 可被 LSPosed 或 Zygisk 加载：业务代码只依赖自研 `IHookBridge`，
两种模式各一套桥接实现；`libxposed-api` / `libxposed-interface` 为 `compileOnly`（不打包），
`libxposed-service` 为 `implementation`。

- 同一台机器**不要同时启用**两种模式：刷 Zygisk 包前先把「哔哩NP」移出 LSPosed 作用域。
- `-SkipApk` 只能用于纯 native 改动（loader 与 module.apk 必须同批构建）。
- 构建脚本保持纯 ASCII（PowerShell 5.1 按 ANSI 读无 BOM 的 `.ps1`）。

## 许可

MIT
