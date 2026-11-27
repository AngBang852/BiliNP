package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 新式动态详情页评论请求修复（源自 bili-part-fix `DynamicCommentFix`，独立重写）。
 *
 * 症状：新式动态详情页评论区加载不出（descriptor 的 businessId 为 0）。
 * 修复：`DynamicDetailViewModel.D2(FragmentActivity)` after —
 *   描述符 `h()==11` 且 `f()==0L` 时，把 businessId（`l2().d().b()` 解析，
 *   有效区间 0 < v ≤ 999_999_999_999）写回 `viewModel.p` / `descriptor.f` /
 *   `descriptor.k = 11`。
 * 恢复：ComposeActivity resume 后按 300/900/2200ms 重试扫 `DynamicDetailFragment`：
 *   `viewModel.p = businessId` + `descriptor.o(businessId, 11)` + `fragment.tt()`。
 *
 * 7.4.0 锚点（classes18 实测，2026-10-14）：
 * - `DynamicDetailViewModel.D2(Landroidx/fragment/app/FragmentActivity;)Lcom/bilibili/bplus/followingcard/a;`
 * - `l2()→followinglist/model/u`、`u.d()→model/DynamicExtend`、`DynamicExtend.b()→String`
 * - descriptor（followingcard/a）：`h()I`、`f()J`、字段 `f:J`、字段 `k:I`、`o(JI)V`
 * - `DynamicDetailFragment`：字段 `m`=VM / 字段 `d`=descriptor / `tt()V`
 */
object DynamicCommentFix {

    private const val F = HookRegistry.FEATURE_COMPAT
    internal const val SITE = 1

    internal const val VM_CLASS = "com.bilibili.bplus.followinglist.detail.DynamicDetailViewModel"
    internal const val FRAGMENT_CLASS = "com.bilibili.bplus.followinglist.detail.DynamicDetailFragment"
    internal const val COMPOSE_ACTIVITY = "com.bilibili.lib.ui.ComposeActivity"
    internal const val MAX_BUSINESS_ID = 999_999_999_999L
    internal val RETRY_DELAYS_MS = longArrayOf(300L, 900L, 2200L)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$VM_CLASS#D2+resume"
        var armed = false
        val vmCls = runCatching { Class.forName(VM_CLASS, false, cl) }.getOrNull()
        if (vmCls == null) {
            HookRegistry.register(F, SITE, sig, resolved = false, armed = false,
                reason = "DynamicDetailViewModel not found in host")
            return
        }
        val d2 = CompatReflect.findMethod(vmCls, "D2", 1)
        if (d2 != null) {
            runCatching {
                val id = HookRegistry.makeId(F, SITE, "$VM_CLASS#D2")
                xp.hook(d2).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                    .intercept { chain ->
                        val result = chain.proceed()
                        runCatching { applyQuickFix(chain.thisObject, result) }
                        result
                    }
                armed = true
            }
        }
        // resume 恢复通道（ComposeActivity → DynamicDetailFragment）
        PartFixResumeHub.register(COMPOSE_ACTIVITY) { act ->
            PartFixResumeHub.scheduleRetry(act, RETRY_DELAYS_MS) { a -> retryOnce(a) }
        }
        HookRegistry.register(
            F, SITE, sig, resolved = true, armed = armed,
            reason = if (armed) "D2 hooked; resume retry registered ($FRAGMENT_CLASS)"
            else "D2 method not found; resume retry only",
        )
        Logger.i("compat", "dynamic-comment fix armed=$armed")
    }

    // ---- 纯逻辑（JVM 单测守护） -------------------------------------------------------

    /** 需要修复的形态：descriptor.h()==11 且 descriptor.f()==0。 */
    internal fun needsRepair(h: Int, f: Long): Boolean = h == 11 && f == 0L

    /** businessId 文本解析：trim 后 Long，有效区间 (0, 999_999_999_999]。 */
    internal fun parseBusinessId(raw: String?): Long =
        raw?.trim()?.toLongOrNull()?.takeIf { it in 1..MAX_BUSINESS_ID } ?: 0L

    // ---- 运行期 ----------------------------------------------------------------------

    /** D2 after：descriptor 形态命中时写回三字段。返回是否实际写入。 */
    private fun applyQuickFix(vm: Any?, desc: Any?): Boolean {
        vm ?: return false
        desc ?: return false
        if (!needsRepairRuntime(desc)) return false
        val bid = businessIdOf(vm)
        if (bid <= 0L) return false
        return writeBack(vm, desc, bid, useDescriptorSetter = false)
    }

    /** resume 重试一次：扫 Fragment 列表应用修复；返回 true = 已处理（终止重试）。 */
    internal fun retryOnce(activity: Any?): Boolean {
        activity ?: return false
        val fm = CompatReflect.callMethod(activity, "getSupportFragmentManager") ?: return false
        @Suppress("UNCHECKED_CAST")
        val fragments = CompatReflect.callMethod(fm, "getFragments") as? List<Any?> ?: return false
        for (frag in fragments) {
            frag ?: continue
            if (frag.javaClass.name != FRAGMENT_CLASS) continue
            val vm = CompatReflect.getField(frag, "m") ?: continue
            val desc = CompatReflect.getField(frag, "d") ?: continue
            if (!needsRepairRuntime(desc)) return true // 形态已正常，无需再试
            val bid = businessIdOf(vm)
            if (bid <= 0L) continue // businessId 未就绪，留给下一档重试
            if (writeBack(vm, desc, bid, useDescriptorSetter = true)) {
                CompatReflect.callMethod(frag, "tt")
                return true
            }
        }
        return false
    }

    private fun needsRepairRuntime(desc: Any): Boolean {
        val h = CompatReflect.callMethod(desc, "h") as? Int ?: return false
        val f = CompatReflect.callMethod(desc, "f") as? Long ?: return false
        return needsRepair(h, f)
    }

    private fun businessIdOf(vm: Any?): Long {
        val model = CompatReflect.callMethod(vm, "l2") ?: return 0L
        val extend = CompatReflect.callMethod(model, "d") ?: return 0L
        val raw = CompatReflect.callMethod(extend, "b") as? String ?: return 0L
        return parseBusinessId(raw)
    }

    private fun writeBack(vm: Any, desc: Any, bid: Long, useDescriptorSetter: Boolean): Boolean {
        CompatReflect.setLongField(vm, "p", bid)
        return if (useDescriptorSetter) {
            // resume 通道：descriptor.o(businessId, 11)（上游语义，内部同步刷新）
            CompatReflect.invokeVoid(desc, "o", bid, 11) || CompatReflect.setLongField(desc, "f", bid)
        } else {
            // D2 通道：字段直写 f / k
            CompatReflect.setLongField(desc, "f", bid)
            CompatReflect.setIntField(desc, "k", 11)
            true
        }
    }
}
