package com.bilipnp.app.feature.roam

import android.view.View
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「移除 up主的推荐」的**视图层**实现（2026-12-03 05:10）。
 *
 * protobuf 层查不到商品区块（`ModuleAdditional` 全是 ITEM_NOT_SET，`ModuleDynamic` 只有正文类型），
 * 说明「UP主的推荐」是卡片 UI 渲染出来的固定区块。这里直接 hook `TextView#setText(CharSequence)`：
 * 文本等于「UP主的推荐」时，往上找两层父容器（标题行 → 商品区块）并置 GONE。
 *
 * 不依赖服务端字段名，换字段也照样能抓；只在开关开启时动作，其他 TextView 直通。
 */
internal object DynGoodsViewFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 217
    private const val SIG = "roam.dyn_goods_view(hide UP主的推荐 block)"
    private const val LABEL = "UP主的推荐"

    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val setText = runCatching {
            TextView::class.java.getMethod("setText", CharSequence::class.java)
        }.getOrNull()
        if (setText == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "TextView#setText(CharSequence) not found")
            return
        }
        val armed = runCatching {
            xp.hook(setText)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val r = chain.proceed()
                    if (Prefs.bool(Prefs.K_ROAM_DYN_HIDE_UP_RECOMMEND, false)) {
                        runCatching {
                            val tv = chain.thisObject as? TextView ?: return@runCatching
                            val text = tv.text?.toString() ?: return@runCatching
                            // 只认「去看看」按钮（商品区块独有）；标题是图片抓不到。
                            if (text != "去看看") return@runCatching
                            if (seen.add("t:$text")) {
                                Logger.i("roam", "dyn goods view: text=[$text] cls=${tv.javaClass.simpleName}")
                            }
                            // 整条拦截：藏商品 item + 它前面那条正文 item（同一条动态被拆成两个 item）。
                            tv.post {
                                runCatching {
                                    var p: View? = tv
                                    var depth = 0
                                    while (depth < 12) {
                                        val parent = p?.parent as? View ?: break
                                        if (parent.javaClass.simpleName.contains("RecyclerView")) break
                                        p = parent
                                        depth++
                                    }
                                    val card = p ?: return@runCatching
                                    if (card === tv) return@runCatching
                                    // 隐藏商品区块，并把高度压到 0（避免留空白）。
                                    card.visibility = View.GONE
                                    runCatching {
                                        val lp = card.layoutParams
                                        if (lp != null && lp.height != 0) {
                                            lp.height = 0
                                            card.layoutParams = lp
                                        }
                                    }
                                    if (seen.add("hid")) {
                                        Logger.i(
                                            "roam",
                                            "dyn goods view: hid card ${card.javaClass.simpleName} depth=$depth",
                                        )
                                    }
                                    card.visibility = View.GONE
                                    if (seen.add("hid")) {
                                        Logger.i(
                                            "roam",
                                            "dyn goods view: hid card ${card.javaClass.simpleName} depth=$depth prev=yes",
                                        )
                                    }
                                }
                            }
                        }
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.d("roam", "dyn_goods_view arm failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "TextView#setText hook armed (hide UP主的推荐 block when toggle on)"
            else "hook() rejected",
        )
        Logger.i("roam", "dyn_goods_view armed=$armed")
    }
}
