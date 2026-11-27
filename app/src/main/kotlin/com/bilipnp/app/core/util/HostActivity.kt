package com.bilipnp.app.core.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper

/**
 * 宿主进程里取「当前可用的 Activity」——**尤其给 `startActivityForResult` 用**。
 *
 * ## 为什么必须单独有它（2026-11-07 真机定案）
 *
 * 用户报「宿主内菜单『本地图片』点了没反应」，日志断在：
 *
 * ```
 * [ui] pickLocalImage: enter (host) actOk=false
 * ```
 *
 * 根因不是 Intent、不是权限、也不是 `onActivityResult` 回收，而是**拿不到 Activity**：
 * `NativeMenuDialog` 继承 `android.app.Dialog`，`Dialog(context, themeResId)` 内部会走
 * `Dialog(context, themeResId, createContextThemeWrapper = true)`，把 context 重新包成
 * `ContextThemeWrapper`（`mContext = new ContextThemeWrapper(context, themeResId)`）。
 * 于是 `dialog.getContext() as? Activity` **恒为 null** —— 这一行之后所有代码都不执行，
 * 用户看到的就是「点了没反应」，连 Toast 都没有。
 *
 * ## 取值顺序
 *
 * 1. `ContextWrapper.baseContext` 逐层解包（Dialog / ContextThemeWrapper / 各种壳）；
 * 2. 反射 `ActivityThread`：`mResumedActivity` → `mActivities` 里未 finishing 的那条
 *    （Activity 已被换掉、或 context 是 Application 时兜底）。
 *
 * 只读宿主状态，不改宿主任何字段；失败返回 null，由调用方给出可见提示（绝不静默）。
 */
internal object HostActivity {

    private const val TAG = "ui"

    /** `ContextWrapper` 解包深度上限（防止病态包装链死循环）。 */
    private const val MAX_DEPTH = 24

    /** 可用 = 不是 null、没 finishing、没 destroyed。 */
    fun usable(act: Activity?): Activity? {
        if (act == null) return null
        if (act.isFinishing) return null
        if (act.isDestroyed) return null
        return act
    }

    /** 沿 `ContextWrapper.baseContext` 解包到 Activity（不解则 null）。 */
    fun unwrap(ctx: Context?): Activity? {
        var c = ctx
        var depth = 0
        while (c != null && depth < MAX_DEPTH) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    /**
     * 反射取当前前台 Activity（不改宿主状态，只读）。
     *
     * `mResumedActivity` 先试（多数 ROM 上有）；没有再遍历 `mActivities` 的
     * `ActivityRecord`（字段名 `activity`，`ActivityClientRecord`）。
     */
    fun current(): Activity? = runCatching {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null) ?: return@runCatching null

        val resumed = runCatching {
            val f = atCls.getDeclaredField("mResumedActivity").apply { isAccessible = true }
            f.get(at) as? Activity
        }.getOrNull()
        usable(resumed)?.let { return@runCatching it }

        val map = runCatching {
            val f = atCls.getDeclaredField("mActivities").apply { isAccessible = true }
            f.get(at) as? Map<*, *>
        }.getOrNull() ?: return@runCatching null

        for (v in map.values) {
            if (v == null) continue
            val act = runCatching {
                v.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(v) as? Activity
            }.getOrNull()
            usable(act)?.let { return@runCatching it }
        }
        null
    }.getOrNull()

    /**
     * 解析「本进程里能发起 `startActivityForResult` 的 Activity」。
     *
     * 解包失败才走反射，并**只在兜底时**打一行日志（正常路径零日志，不污染日志页）。
     */
    fun resolve(ctx: Context?): Activity? {
        val direct = unwrap(ctx)
        usable(direct)?.let { return it }
        val cur = current()
        Logger.i(
            TAG,
            "host activity fallback: ctx=" + (ctx?.javaClass?.name ?: "null") +
                " unwrap=" + (direct?.javaClass?.name ?: "null") +
                " current=" + (cur?.javaClass?.name ?: "null"),
        )
        return usable(cur)
    }
}
