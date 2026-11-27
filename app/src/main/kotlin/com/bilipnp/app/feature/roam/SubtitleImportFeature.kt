package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.io.File

/**
 * 「导入及保存字幕」装钩层（批次31，site 125..127）。
 *
 * 三条腿：
 * 1. **供料**（site 125）：宿主拿 `…?zh_converter=import&import_index=N` 来要字幕正文时，
 *    直接用 `Prefs` 里存的第 N 份正文顶掉响应（`armTransform` 能拿到完整 URL，`arm` 只看 path）；
 * 2. **注入**（site 126）：`DMMoss#dmView` 响应里已有字幕轨时，把导入字幕作为额外 `SubtitleItem`
 *    追加进 `reply.subtitle`（宿主随后就会按 `subtitleUrl` 去取第 1 条正文）；
 * 3. **保存**（site 127）：只看不改，把宿主自己请求到的字幕体（路径含 `/bfs/subtitle/`）落盘到
 *    `…/files/bilipnp/subtitles/`，方便二次导入或离线查看。
 */
internal object SubtitleImportFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "subtitle_import"
    private const val GATE_OFF = OkHttpJsonRewrite.GATE_OFF

    private const val DM_MOSS = "com.bapis.bilibili.community.service.dm.v1.DMMoss"
    private const val DM_VIEW = "dmView"

    private val statuses = linkedMapOf<Int, String>()

    @Volatile
    private var importGate = false

    @Volatile
    private var exportGate = false

    @Volatile
    private var servedCount = 0

    @Volatile
    private var savedCount = 0

    @Volatile
    private var dir: File? = null

    fun install(xp: XposedInterface, cl: ClassLoader, ctx: Context) {
        statuses.clear()
        importGate = enabled(SubtitleImportPolicy.KEY_IMPORT)
        exportGate = Prefs.bool(SubtitleImportPolicy.KEY_EXPORT, false) &&
            RoamFeature.enabled()
        dir = subtitleDir(ctx)
        armServe(xp, cl)
        armInject(xp, cl)
        armSave(xp, cl)
        Logger.i(
            "roam",
            "$TAG batch31: " + statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site125 zh_converter=import, 126 dmView add item, 127 subtitle body save]" +
                " imported=${importedCount()} served=$servedCount saved=$savedCount",
        )
        Logger.i("roam", HookRegistry.report())
    }

    /** 扫描字幕目录并把 `.bcc`/`.json`/`.srt` 灌进 `Prefs`，返回 (成功, 跳过) 计数。 */
    internal fun refresh(): Pair<Int, Int> {
        val base = dir ?: return 0 to 0
        if (!base.isDirectory) base.mkdirs()
        val files = base.listFiles()?.filter { it.isFile && SubtitleImportPolicy.isSupportedFileName(it.name) }
            ?.sortedBy { it.name } ?: emptyList()
        var ok = 0
        var skipped = 0
        var index = 0
        for (file in files) {
            if (!SubtitleImportPolicy.acceptsIndex(index)) {
                skipped++
                continue
            }
            val raw = runCatching { file.readText() }.getOrNull()
            val body = when {
                SubtitleImportPolicy.looksLikeBcc(raw) -> raw
                file.name.lowercase().endsWith(".srt") -> SubtitleImportPolicy.srtToBcc(raw)
                else -> null
            }
            if (body.isNullOrBlank()) {
                skipped++
                continue
            }
            Prefs.putLocal(SubtitleImportPolicy.itemKey(index), body)
            index++
            ok++
        }
        // 清掉越界的旧条目
        for (stale in index until SubtitleImportPolicy.MAX_IMPORTED) {
            val key = SubtitleImportPolicy.itemKey(stale)
            if (Prefs.string(key).isNotEmpty()) Prefs.putLocal(key, "")
        }
        Logger.i("roam", "$TAG: refreshed imported=$ok skipped=$skipped dir=${base.absolutePath}")
        return ok to skipped
    }

    internal fun importedCount(): Int {
        var count = 0
        for (i in 0 until SubtitleImportPolicy.MAX_IMPORTED) {
            if (Prefs.string(SubtitleImportPolicy.itemKey(i)).isNotEmpty()) count++
        }
        return count
    }

    internal fun directory(): String = dir?.absolutePath ?: ""

    private fun enabled(key: String): Boolean = RoamFeature.enabled() && Prefs.bool(key, false)

    private fun subtitleDir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(File(base, "bilipnp"), SubtitleImportPolicy.DIR_NAME)
    }

    private fun armServe(xp: XposedInterface, cl: ClassLoader) {
        val site = SubtitleImportPolicy.SITE_SERVE
        val sig = SubtitleImportPolicy.SIG_SERVE
        val outcome = OkHttpJsonRewrite.armTransform(
            xp = xp,
            cl = cl,
            feature = F,
            site = site,
            sig = sig,
            on = importGate,
            path = "zh_converter=import -> local body",
            tag = TAG,
            isTargetUrl = { SubtitleImportPolicy.isImportRequest(it) },
            transformUrl = { null },
            rewrite = { url, _ -> serveBody(url) },
        )
        register(site, sig, outcome)
    }

    private fun serveBody(url: String?): String? {
        val index = SubtitleImportPolicy.importIndexOf(url) ?: return null
        val body = Prefs.string(SubtitleImportPolicy.itemKey(index))
        if (body.isEmpty()) return null
        servedCount++
        Logger.i("roam", "$TAG: served import_index=$index (${body.length} chars)")
        return body
    }

    private fun armInject(xp: XposedInterface, cl: ClassLoader) {
        val site = SubtitleImportPolicy.SITE_INJECT
        val sig = SubtitleImportPolicy.SIG_INJECT
        if (!importGate) {
            register(site, sig, OkHttpJsonRewrite.Outcome(false, false, GATE_OFF))
            return
        }
        val cls = runCatching { Class.forName(DM_MOSS, false, cl) }.getOrNull()
        val m = cls?.declaredMethods?.firstOrNull {
            it.name == DM_VIEW && it.parameterCount == 1 && !it.returnType.isPrimitive
        }
        if (m == null) {
            register(site, sig, OkHttpJsonRewrite.Outcome(false, false, "$DM_MOSS#$DM_VIEW not resolvable"))
            return
        }
        val failure = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sig))
                .intercept { chain ->
                    val reply = chain.proceed()
                    runCatching { inject(reply, cl) }
                    reply
                }
        }.exceptionOrNull()
        register(
            site,
            sig,
            OkHttpJsonRewrite.Outcome(
                true,
                failure == null,
                if (failure == null) "armed on $DM_MOSS#$DM_VIEW" else "hook() failed: ${failure.javaClass.simpleName}",
            ),
        )
    }

    /** 把导入字幕追加进 `reply.subtitle.subtitlesList`；任何一步失败都静默放弃。 */
    private fun inject(reply: Any?, cl: ClassLoader) {
        if (reply == null || importedCount() == 0) return
        val subtitle = CompatReflect.callMethod(reply, "getSubtitle") ?: return
        val existing = CompatReflect.callMethod(subtitle, "getSubtitlesList") as? List<*> ?: return
        if (existing.isEmpty()) return
        val typeCls = runCatching { Class.forName(SubtitleImportPolicy.SUB_TYPE_CLASS, false, cl) }.getOrNull()
        val ccType = typeCls?.getField(SubtitleImportPolicy.SUB_TYPE_CC)?.get(null)
        for (index in 0 until SubtitleImportPolicy.MAX_IMPORTED) {
            if (Prefs.string(SubtitleImportPolicy.itemKey(index)).isEmpty()) continue
            val item = buildItem(index, ccType, cl) ?: continue
            CompatReflect.invokeVoid(subtitle, "addSubtitles", item)
        }
    }

    private fun buildItem(index: Int, ccType: Any?, cl: ClassLoader): Any? {
        val itemCls = runCatching { Class.forName(SubtitleImportPolicy.SUB_ITEM_CLASS, false, cl) }.getOrNull()
            ?: return null
        val builder = CompatReflect.callStatic(itemCls, "newBuilder") ?: return null
        CompatReflect.invokeVoid(builder, "setLan", SubtitleImportPolicy.LAN_HANS)
        CompatReflect.invokeVoid(builder, "setLanDoc", SubtitleImportPolicy.lanDocOf(index))
        CompatReflect.invokeVoid(builder, "setSubtitleUrl", SubtitleImportPolicy.importUrl(index))
        CompatReflect.invokeVoid(builder, "setId", SubtitleImportPolicy.itemIdOf(index))
        if (ccType != null) CompatReflect.invokeVoid(builder, "setType", ccType)
        return CompatReflect.callMethod(builder, "build")
    }

    private fun armSave(xp: XposedInterface, cl: ClassLoader) {
        val site = SubtitleImportPolicy.SITE_OBSERVE
        val sig = SubtitleImportPolicy.SIG_OBSERVE
        val outcome = OkHttpJsonRewrite.armObserve(
            xp = xp,
            cl = cl,
            feature = F,
            site = site,
            sig = sig,
            on = exportGate,
            path = "subtitle body -> ${SubtitleImportPolicy.DIR_NAME}/",
            tag = TAG,
            isTarget = { SubtitleImportPolicy.isSubtitleBody(it) },
            observe = { _, text -> saveBody(text) },
        )
        register(site, sig, outcome)
    }

    private fun saveBody(text: String?) {
        if (text.isNullOrBlank()) return
        val base = dir ?: return
        runCatching {
            if (!base.isDirectory) base.mkdirs()
            val file = File(base, "subtitle-${System.currentTimeMillis()}.bcc")
            file.writeText(text)
            savedCount++
            Logger.i("roam", "$TAG: saved ${file.name} (${text.length} chars)")
        }
    }

    private fun register(site: Int, sig: String, outcome: OkHttpJsonRewrite.Outcome) {
        val ok = HookRegistry.register(F, site, sig, outcome.resolved, outcome.armed, outcome.reason)
        statuses[site] = when {
            !ok -> "DUP"
            outcome.armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
