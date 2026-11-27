package com.bilipnp.app.core.util

import android.content.Context

/**
 * 本模块所有对话框统一的主题解析（F19：此前 `CopyGuardFeature` / `CustomLinkAction` /
 * `VideoExportAction` 三处各抄了一份，改一处忘两处）。
 *
 * 策略刻意分两层：
 * 1. 先试**宿主自己**的对话框主题 `AppTheme.Dialog.Alert`（宿主进程里能不能拿到取决于宿主资源是否
 *    可见；`getIdentifier` 在拿不到时返回 0，不抛异常，所以是安全的试探）；
 * 2. 拿不到再退系统主题 `Theme_DeviceDefault_Light_Dialog_Alert`。
 *
 * 为什么不硬编码宿主资源 id：宿主的主题 id 每个版本都可能变（7.4.0 的 `AppTheme.Dialog.Alert`
 * 在 resources.arsc 里，不在 dex 里，我们无法静态锚定），按名字探测 + 系统主题兜底更稳。
 */
internal fun dialogThemeOf(ctx: Context): Int = ctx.resources
    .getIdentifier("AppTheme.Dialog.Alert", "style", ctx.packageName)
    .takeIf { it != 0 }
    ?: android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
