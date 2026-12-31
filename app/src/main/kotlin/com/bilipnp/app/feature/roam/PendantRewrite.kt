package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * 头像挂件 · 「模型改写 / 诊断」簇（2026-12-31 第八轮：从 1123 行的 PendantLayer 搬出，约 170 行）。
 *
 * 内容：rewriteLayerModel（LayerAvatarView#show 命中后统计模型里的挂件图层数，诊断用）、
 * walkLayerGroup / layerIsPendant（模型遍历与 PENDENT_LAYER 标签判定）、rewrite（旧入口：改 gdb 字段
 * 里的挂件图 URL —— 现只作兼容保留）、isAvatarUrl（头像 URL 判定，防止误改头像字段）。
 *
 * 状态仍在 [PendantLayer]：Plan / plan / hitCount / missCount / enabled() 与常量（已 internal）。
 */
internal object PendantRewrite {

    internal fun rewriteLayerModel(model: Any) {
        // ★ 诊断钩（2026-12-07 起不再负责换图）：确认 `show()` 真的被调到、模型里到底有没有
        //   图层、有没有 `PENDENT_LAYER` 标签。换图本身改由 [installLayerDraw] 的 `onDraw`
        //   叠画完成，这里只统计「模型里有几个挂件图层」用于日志核对。
        val on = PendantLayer.enabled()
        val url = GarbImageKeys.normalize(Prefs.string(PendantLayer.K_PENDANT_URL))
        val n = PendantLayer.hitCount.incrementAndGet()
        if (n <= 8 || n % 200 == 0) {
            Logger.i(
                PendantLayer.TAG,
                "pendant: layer show() called enabled=$on urlLen=" + url.length +
                    " model=" + model.javaClass.name,
            )
        }
        if (!on) return
        if (!url.startsWith("http")) return

        // ★ 2026-12-07：本钩只保留**诊断**——统计模型里有几个挂件图层。
        //   换图本身改由 `onDraw` 叠画完成（见 [drawPendantOverlay]），不再尝试改图层资源 URL：
        //   挂件图层的 `bo8.a`（fst0）是空占位，且 `defpackage.k0x2` 的 Class 在 LSPosed 下拿不到。
        val gdbCls = model.javaClass
        // gdb 里按类型找：List 字段 = layers，zv01 字段 = fallback
        val layersField = gdbCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
        }?.also { runCatching { it.isAccessible = true } }
        val fallbackField = gdbCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                (it.type.simpleName == "z431" || it.type.simpleName == "cw21" || it.type.simpleName == "dnb" || it.type.simpleName == "zv01")
        }?.also { runCatching { it.isAccessible = true } }

        var groups = 0
        var layers = 0
        var pendantLayers = 0
        runCatching {
            val groupsList = layersField?.get(model) as? List<*> ?: emptyList<Any?>()
            for (g in groupsList) {
                if (g == null) continue
                groups++
                walkLayerGroup(g) { total, pd -> layers += total; pendantLayers += pd }
            }
            val fb = fallbackField?.get(model)
            if (fb != null) {
                groups++
                walkLayerGroup(fb) { total, pd -> layers += total; pendantLayers += pd }
            }
        }
        if (n <= 8 || n % 200 == 0) {
            Logger.i(
                PendantLayer.TAG,
                "pendant: layer scan groups=$groups layers=$layers pendant=$pendantLayers",
            )
        }
    }


    /** 遍历一个 `zv01` 图层组，统计挂件图层个数（仅诊断，不做替换）。 */
    private fun walkLayerGroup(
        group: Any,
        onCount: (total: Int, pendant: Int) -> Unit,
    ) {
        var total = 0
        var pendant = 0
        val zvCls = group.javaClass
        val layersField = zvCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == List::class.java
        }?.also { runCatching { it.isAccessible = true } } ?: return
        val list = runCatching { layersField.get(group) as? List<*> }.getOrNull() ?: return

        for (layer in list) {
            if (layer == null) continue
            total++
            if (layerIsPendant(layer)) pendant++
        }
        onCount(total, pendant)
    }


    /** 该图层是不是挂件层：`tv01.tags` 里含 `"PENDENT_LAYER"`。 */
    internal fun layerIsPendant(layer: Any): Boolean {
        val rvCls = layer.javaClass
        // rv01：config 字段类型是 tv01（LinkedHashMap 的 tags 是 Map）
        val configField = rvCls.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                (it.type.simpleName == "s431" || it.type.simpleName == "wv21" || it.type.simpleName == "nv11" || it.type.simpleName == "tv01")
        }?.also { runCatching { it.isAccessible = true } } ?: return false
        val tv01 = runCatching { configField.get(layer) }.getOrNull() ?: return false
        // tv01：tags 字段是 Map
        // ★ 注意：声明类型是 `LinkedHashMap<String, LayerTagConfig>`，擦除后是
        //   `java.util.LinkedHashMap`，**不等于** `Map::class.java`。
        //   旧实现用 `==` 比较，永远不匹配 → 标签永远查不到 → `pendant=0`，
        //   表现就是「模型里明明有挂件层，扫描却全 0」。这里用 `isAssignableFrom`。
        val tagsField = tv01.javaClass.declaredFields.firstOrNull {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                Map::class.java.isAssignableFrom(it.type)
        }?.also { runCatching { it.isAccessible = true } } ?: return false
        val tags = runCatching { tagsField.get(tv01) as? Map<*, *> }.getOrNull() ?: return false
        return tags.keys.any { it == PendantLayer.LAYER_TAG_PENDANT }
    }


    /**
     * 把 ShowParam 里的挂件字段换成配置的挂件图，并把形态拉成 2（见类注释）。
     *
     * ★ 2026-12-30 起**不再被调用**：9.21+ 的 `PendantAvatarFrameLayout` 只用于信息流里别人的头像
     *   （ShowParams 无 mid，无法判归属），无条件改写会把我的头像框套到每个 UP 头像上。
     *   保留此函数仅作 7.4 旧布局的参考实现。
     */
    @Suppress("unused")
    internal fun rewrite(param: Any) {
        val p = PendantLayer.plan ?: return
        if (!PendantLayer.enabled()) {
            if (PendantLayer.missCount.incrementAndGet() % 400 == 1) {
                Logger.i(
                    PendantLayer.TAG,
                    "pendant: skip enabled=false url.len=" + Prefs.string(PendantLayer.K_PENDANT_URL).length +
                        " on=" + Prefs.bool(PendantLayer.K_PENDANT_ON) + "/" + Prefs.bool(PendantLayer.K_LEGACY_ON),
                )
            }
            return
        }
        val url = GarbImageKeys.normalize(Prefs.string(PendantLayer.K_PENDANT_URL))
        if (!url.startsWith("http")) return

        var replaced = 0
        for (f in p.urlFields) {
            val old = runCatching { f.get(param) as? String }.getOrNull()
            if (old == url) {
                replaced++
                continue
            }
            // 头像字段永不动：宿主给的头像可能是 /bfs/face/…、avatar… 或 /bfs/user/…
            if (old != null && isAvatarUrl(old)) continue
            if (runCatching { f.set(param, url) }.isSuccess) replaced++
        }
        if (replaced == 0) return

        var oldForm = -1
        val formField = p.formField
        if (formField != null) {
            oldForm = runCatching { formField.getInt(param) }.getOrDefault(-1)
            // A() 只在 o == 2 渲染大挂件；1/3 都会把 b 隐藏
            if (oldForm != 2) runCatching { formField.setInt(param, 2) }
        }
        if (p.smallFlag != null && oldForm == 2) {
            runCatching { p.smallFlag.set(param, true) }
        }
        // 动态挂件（APNG/GIF）素材要 autoPlayPendantAnimation=true 才会播；
        // 静态素材开这个开关没有副作用。
        p.autoPlay?.let { runCatching { it.set(param, true) } }

        if (PendantLayer.hitCount.incrementAndGet() <= 5 || PendantLayer.hitCount.get() % 300 == 0) {
            Logger.i(
                PendantLayer.TAG,
                "pendant: hit form=$oldForm->2 fields=$replaced img=" + url.take(96),
            )
        }
    }


    /** 头像 URL 判定（挂件图通常在 `/bfs/garb/…`，不能因为含 avatar 就误判）。 */
    internal fun isAvatarUrl(v: String): Boolean {
        val l = v.lowercase()
        if (l.contains("/garb/")) return false
        return l.contains("/bfs/face") || l.contains("/face/") ||
            l.contains("/bfs/user") || l.contains("avatar")
    }
}
