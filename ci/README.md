# CI 配置

## check_file_size.py（Kotlin 大文件守卫，2026-12-31）

八轮拆分（FrameBlender / AdblockSites / UiRenderer / SponsorUi / HostSettingsEntry / PendantLayer /
NativeHostLiquidDock）之后加的防回涨脚本，已挂在 `android.yml` 的 JVM 单测之前：

- 只扫 `app/src/main/kotlin/**/*.kt`；
- 行数 > 800 → **WARN**（只提示，不失败）；
- 行数 > 1200 → **ERROR**（退出码 1），除非文件头 40 行内写了理由标记：
  `// size-ok: <为什么可以这么大>`（例：Prefs.kt 的配置表、SponsorControls.kt 的单一域状态机）。

本地用法：

```
python ci/check_file_size.py                # 默认 800 / 1200，打印 top 10
python ci/check_file_size.py --all          # 列出全部 WARN
python ci/check_file_size.py --warn 800 --error 1200 --top 20
```

## android.yml

GitHub Actions 的构建流程：**JDK 17 → 单元测试 → assembleDebug → 校验 APK 内的原生库 → 上传产物**。

当前 GitHub 推送凭据仍缺少 `workflow` scope，因此工作流只保留在 `ci/android.yml`，**尚未激活**；不要在未获授权时把它提交到 `.github/workflows/`。

### 历史说明：为什么曾放在 `ci/` 而不是 `.github/workflows/`

本机的 GitHub token 只有 `repo` 权限，**没有 `workflow` scope**。GitHub 拒绝任何通过 OAuth App token 创建或修改 `.github/workflows/*` 的推送：

```
! [remote rejected] main -> main
  (refusing to allow an OAuth App to create or update workflow
   `.github/workflows/android.yml` without `workflow` scope)
```

放在 `ci/` 下不受这条限制，文件能正常入库、能 review、能改。

待推送凭据具备 `workflow` scope 后，再把 `ci/android.yml` 复制到 `.github/workflows/android.yml` 并提交；当前先保持草稿状态。

## 原生库依赖

CI 能产出可用的 APK，前提是 `app/src/main/jniLibs/arm64-v8a/` 下的 4 个 `.so` 在仓库里：

```
libbilipnp_patch.so    1.17 MB
libbilipnp_zygisk.so   3.56 MB
libc++_shared.so       1.31 MB
liblsplant.so          0.74 MB
```

这些是 `tools/build_zygisk.ps1` + `patch-native` 的产物，**不在 gradle 的构建图里**，不会被 `assembleDebug` 自动生成。

`android.yml` 里有两道校验，缺了就直接失败，避免产出「能装但 Zygisk/patch 全废」的假包：

- `Verify native libs present` —— jniLibs 下少于 4 个 `.so` 就报错
- `Verify APK contains native libs` —— 产物 APK 里没有 `lib/arm64-v8a/*.so` 就报错

另外 4 个 `libdexkit.so`（arm64 / armv7 / x86 / x86_64）由 DexKit 依赖自带，不需要入库。
