# 哔哩NP

哔哩哔哩 Android 客户端的 LSPosed 模块。

## 状态

| 项目 | 内容 |
| --- | --- |
| 宿主包名 | `tv.danmaku.bili` |
| 模块包名 | `com.bilipnp.app` |
| 模块版本 | 1.4（versionCode 11） |
| 框架 | libxposed Modern API 102 |
| Android | minSdk 27 · targetSdk 35 · compileSdk 36 |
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
