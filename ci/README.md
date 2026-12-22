# CI 配置

## android.yml

GitHub Actions 的构建流程草稿：**JDK 17 → 单元测试 → assembleDebug → 校验 APK 内的原生库 → 上传产物**。

### 为什么放在 `ci/` 而不是 `.github/workflows/`

本机的 GitHub token 只有 `repo` 权限，**没有 `workflow` scope**。GitHub 拒绝任何通过 OAuth App token 创建或修改 `.github/workflows/*` 的推送：

```
! [remote rejected] main -> main
  (refusing to allow an OAuth App to create or update workflow
   `.github/workflows/android.yml` without `workflow` scope)
```

放在 `ci/` 下不受这条限制，文件能正常入库、能 review、能改。

### 怎么启用

任选一种：

**方式一：给 token 加 `workflow` scope（推荐，之后 CI 完全自动化）**

```bash
gh auth refresh -s workflow -h github.com
# 或者：GitHub → Settings → Developer settings → Tokens → 勾选 workflow
```

授权后：

```bash
mkdir -p .github/workflows
git mv ci/android.yml .github/workflows/android.yml
git commit -m "ci: 启用 GitHub Actions 构建"
git push
```

**方式二：网页端手动创建**

1. 打开 `https://github.com/AngBang852/BiliNP/new/main/.github/workflows`
2. 文件名填 `android.yml`
3. 把 `ci/android.yml` 的内容整段粘进去
4. Commit

网页端用的是登录态，不受 token scope 限制。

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
