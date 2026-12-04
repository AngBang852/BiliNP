package com.bilipnp.app.ui.nativeui

/**
 * dock 的四个 tab 定义。
 *
 * ## ★★ 2026-12-04：这里原来还有三个 `List<UiNode>` 生产者，全部是死代码
 *
 * 原文件 328 行，其中 `home()` / `log()` / `settings()`（约 290 行）**全仓无调用点** ——
 * 实际页面早在改成原生 View 时就换掉了：
 *
 * | tab | 实际渲染 | 出处 |
 * | --- | --- | --- |
 * | HOME | `OverviewScreen.build` | `ShellView:225` / `SettingsActivity:134` |
 * | FEATURE | `ModuleMenu`（宿主侧）/ 占位卡（App 侧） | `ShellView` / `SettingsActivity:143` |
 * | LOG | `NativeLogPage` | `ShellView:239` |
 * | SETTING | `AppearanceScreen` | `ShellView:231` |
 *
 * 那三个函数里的 `UiNode.Section` / `UiNode.Info` 条目从来没被渲染过，唯一的痕迹是
 * `Tabs.home()` 里那段「版本闸门」——它按 `ModuleInfo.HOST_VERSION_LABEL.substringBefore(' ')`
 * 做字符串比较，看起来像 bug，但实际上永远不会执行。真正的闸门展示在
 * `OverviewScreen`（直接调 `HostVersion.resolve`），不需要这条重复路径。
 *
 * 因此把整块删掉，只留 [Tab]：`DockBar` 用它的 `label` 画底栏，`ShellView` /
 * `SettingsActivity` 用 `entries` / `ordinal` 做翻页顺序。
 */
internal object Tabs {
    enum class Tab(val label: String) {
        HOME("主页"),
        FEATURE("功能"),
        LOG("日志"),
        SETTING("设置"),
    }
}
