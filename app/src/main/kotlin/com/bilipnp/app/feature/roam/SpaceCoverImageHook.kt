package com.bilipnp.app.feature.roam

import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field

/**
 * **空间头图替换（原生版）** —— 只对仍走 `SpaceHeaderFragment2` 的宿主版本生效。
 *
 * ## 锚点（反编译实证，`_scratch/pendant/spacehdr2/`）
 *
 * ```java
 * // SpaceHeaderFragment2.java:3457
 * public void qv(BiliSpace biliSpace) {
 *     ...
 *     String bgHeader = biliSpace.getBgHeader(getContext());
 *     ...
 *     BiliImageLoader.INSTANCE.with(...).url(bgHeader)...into(this.f21080q);
 * }
 * ```
 *
 * `getBgHeader()` 的优先级是 `header.archive.imageUrl` → `header.imageUrl` /
 * `nightImageUrl`（见 `BiliSpace#getBgHeader`），所以三处都要改。
 *
 * ## 2026-12-07：删掉「头图下拉全屏」
 *
 * 用户明确不要这个功能了。原来的 `openFullScreen` / `installPullHook` /
 * `installBehaviorProbe` / `installCoordinatorProbe` / `forcePullFlag` / `bindHelper`
 * 全部移除，只保留「换头图 URL」与「装扮名称编号」两件事。
 *
 * ## 9.21 说明
 *
 * 9.21 的空间页已改成 H5（`LocalAuthorSpaceActivity` + `HiloWebView`），
 * 本类锚定的 `SpaceHeaderFragment2` 在 9.21 不存在 ⇒ 本钩子不会武装。
 * 9.21 的头图替换见 [SpaceHeaderWebHook]。
 */
internal object SpaceCoverImageHook {

    private const val TAG = "roam"
    private const val FEATURE = "roam.space_cover_img"
    private const val SITE = 152
    private const val SIG = "roam.space_cover(SpaceHeaderFragment2#qv)"

    private const val FRAGMENT = "com.bilibili.app.authorspace.ui.SpaceHeaderFragment2"
    private const val SPACE_MODEL = "com.bilibili.app.authorspace.api.BiliSpace"

    @Volatile
    private var headerField: Field? = null

    @Volatile
    private var imgField: Field? = null

    @Volatile
    private var nightField: Field? = null

    @Volatile
    private var archiveField: Field? = null

    @Volatile
    private var archiveImgField: Field? = null

    @Volatile
    private var garbField: Field? = null

    /** Fragment 里的字段：`j` 装扮名、`k` 编号、`m` 名称整块容器。 */
    @Volatile
    private var nameField: Field? = null

    @Volatile
    private var numberField: Field? = null

    @Volatile
    private var nameBoxField: Field? = null

    /**
     * `SpaceHeaderFragment2#Nu()` —— 宿主自己的「恢复普通装扮按钮」方法：
     * 隐藏粉丝名称块（`m`/`l`）并把「更换装扮」按钮的 layout/背景换回普通样式
     * （`authorspace.l.s0`）。关掉粉丝名称编号时直接调它，按钮就跟普通头图一致了。
     */
    @Volatile
    private var nuMethod: java.lang.reflect.Method? = null

    /** 2026-11-13 新增功能的配置键（都在 roam. 前缀下，Prefs 白名单自动放行）。 */
    const val K_NAME_OFF = "roam.space_cover_name_off"
    const val K_NAME_CUSTOM = "roam.space_cover_name_custom"
    const val K_NAME = "roam.space_cover_name"
    const val K_NUMBER = "roam.space_cover_number"

    /**
     * **最近一次应用的头图名称**（2026-11-13 用户：「怎么应用换图片都是一个名字」）。
     *
     * 原来名称只从 `roam.list.space_bg` 的第一条取，而从列表里点「应用」时那条记录
     * 早就在列表里了（`rememberCat` 遇到同 URL 直接 return），列表顺序不变 ⇒
     * 第一条永远是同一张图 ⇒ 名字永远一样。现在应用时把名字单独记在这里。
     */
    const val K_APPLIED_NAME = "roam.space_bg_name"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(FRAGMENT, false, cl) }.getOrNull()
        val model = runCatching { Class.forName(SPACE_MODEL, false, cl) }.getOrNull()
        if (cls == null || model == null) {
            HookRegistry.register(FEATURE, SITE, SIG, false, false, "class not found")
            Logger.w(TAG, "space_cover_img: class not found")
            return
        }
        // 解析模型字段：BiliSpace.header -> BiliSpaceHeader.imageUrl / nightImageUrl / archive
        headerField = runCatching {
            model.getField("header").also { it.isAccessible = true }
        }.getOrNull()
        val headerCls = runCatching {
            Class.forName("com.bilibili.app.authorspace.api.BiliSpaceHeader", false, cl)
        }.getOrNull()
        imgField = runCatching {
            headerCls?.getField("imageUrl")?.also { it.isAccessible = true }
        }.getOrNull()
        nightField = runCatching {
            headerCls?.getField("nightImageUrl")?.also { it.isAccessible = true }
        }.getOrNull()
        // `header.archive.imageUrl` 是 getBgHeader() 的**第一优先级**，不改这里等于没换。
        archiveField = runCatching {
            headerCls?.getField("archive")?.also { it.isAccessible = true }
        }.getOrNull()
        archiveImgField = runCatching {
            archiveField?.type?.getField("imageUrl")?.also { it.isAccessible = true }
        }.getOrNull()
        // `header.garb`：粉丝装扮块（名称/编号/换装扮按钮）的入口。
        garbField = runCatching {
            headerCls?.getField("garb")?.also { it.isAccessible = true }
        }.getOrNull()
        // Fragment 侧字段（反编译名 = 单字母源名）：j 装扮名、k 编号、m 名称容器
        nameField = runCatching { cls.getDeclaredField("j").apply { isAccessible = true } }.getOrNull()
        numberField = runCatching { cls.getDeclaredField("k").apply { isAccessible = true } }.getOrNull()
        nameBoxField = runCatching { cls.getDeclaredField("m").apply { isAccessible = true } }.getOrNull()
        nuMethod = runCatching { cls.getMethod("Nu") }.getOrNull()

        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == "qv" && it.parameterCount == 1 && it.parameterTypes[0] == model
            }?.also { runCatching { it.isAccessible = true } }
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(FEATURE, SITE, SIG, false, false, "method not found: qv(BiliSpace)")
            Logger.w(TAG, "space_cover_img: qv() not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG))
                .intercept { chain ->
                    val frag = chain.getThisObject()
                    val space = chain.getArg(0)
                    if (SpaceCoverOverride.enabled()) {
                        runCatching { rewrite(space) }
                            .onFailure { Logger.w(TAG, "space_cover_img: rewrite failed " + it.javaClass.simpleName) }
                    }
                    // garb 必须在 proceed 前塞好：qv 内部按 `header.garb != null` 决定
                    // 是否显示「更换头图装扮」入口与名称块。
                    runCatching { prepareGarb(space) }
                    val ret = chain.proceed()
                    runCatching { applyNameAndNumber(frag, space) }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            FEATURE, SITE, SIG, true, ok,
            if (ok) "armed on $FRAGMENT#qv (header=${headerField?.name ?: "-"})" else "hook() failed",
        )
        Logger.i(
            TAG,
            "space_cover_img: armed=" + ok +
                " header=" + (headerField?.name ?: "-") +
                " img=" + (imgField?.name ?: "-") +
                " archive=" + (archiveImgField?.name ?: "-"),
        )
    }

    /** 把 `header.imageUrl / nightImageUrl / archive.imageUrl` 换成本地文件。 */
    private fun rewrite(space: Any?) {
        if (space == null) return
        val local = SpaceCoverOverride.localUrl() ?: return
        val hf = headerField ?: return
        if (hf.declaringClass != space.javaClass) return
        val header = runCatching { hf.get(space) }.getOrNull() ?: return

        var changed = false
        for (f in listOfNotNull(imgField, nightField)) {
            val old = runCatching { f.get(header) as? String }.getOrNull()
            if (old.isNullOrBlank()) continue
            if (runCatching { f.set(header, local) }.isSuccess) changed = true
        }
        // `archive.imageUrl` 优先于 `imageUrl`，必须一起换。
        val archive = runCatching { archiveField?.get(header) }.getOrNull()
        if (archive != null) {
            val old = runCatching { archiveImgField?.get(archive) as? String }.getOrNull()
            if (!old.isNullOrBlank()) {
                if (runCatching { archiveImgField?.set(archive, local) }.isSuccess) changed = true
            }
        }
        if (changed) Logger.i(TAG, "space_cover_img: header -> local")
    }

    /**
     * `qv()` 之前把 `header.garb` 准备成"粉丝装扮"的样子：
     *
     * - 开了「增加装扮名称编号」→ 造一个 Garb，`fansLabel/fansNumber` 用你填的值
     *   （qv() 会像真粉丝装扮那样把它显示到头图右上角、连同按钮样式一起）；
     * - 开了「关闭装扮名称编号」→ 置 null（qv() 走 `Nu()`，就是"没有粉丝装扮"的样子）；
     * - 两个都没开 → 不动。
     *
     * 这不是"自绘"：显示的每一个像素都是宿主自己的控件与逻辑。
     */
    private fun prepareGarb(space: Any?) {
        if (space == null) return
        val hf = headerField ?: return
        val gf = garbField ?: return
        val header = runCatching { hf.get(space) }.getOrNull() ?: return
        val custom = Prefs.bool(K_NAME_CUSTOM)
        val off = Prefs.bool(K_NAME_OFF)
        if (!custom && !off) return

        val existing = runCatching { gf.get(header) }.getOrNull()
        val garb = existing ?: runCatching {
            gf.type.getDeclaredConstructor().newInstance()
        }.getOrNull() ?: return

        if (off && !custom) {
            runCatching { gf.set(header, null) }
            Logger.i(TAG, "space_cover_img: garb cleared (name off)")
            return
        }
        if (custom) {
            // 名称/编号用输入框的值；**名称留空时回落到当前头图来源名**
            // （收藏集/装扮名 —— 应用头图时记在 `roam.list.space_bg` 第一条里）。
            // ★ 2026-11-13 用户：「应用头图列表的收藏集图片怎么名字还显示本地图片」——
            //   之前选本地图片时把 `roam.space_cover_name` 自动写成了「本地图片」，
            //   之后应用收藏集图也沿用了它。现在「本地图片」当作**未填写**处理，
            //   仍旧回落到记录名（收藏集那张图自己的名字）。
            val typedName = Prefs.string(K_NAME)
                .takeIf { it.isNotBlank() && it != "本地图片" }
                ?: Prefs.string(K_APPLIED_NAME)
                    .ifBlank { runCatching {
                        val arr = org.json.JSONArray(Prefs.string("roam.list.space_bg"))
                        arr.optJSONObject(0)?.optString("name").orEmpty()
                    }.getOrDefault("") }
                    .ifBlank { "装扮名称" }
            // 编号留空 → 随机生成一个并**存回配置**（否则每次进空间页都变一个数）
            val typedNumber = Prefs.string(K_NUMBER).ifBlank {
                val rnd = "NO." + (100000..999999).random()
                runCatching { Prefs.putLocal(K_NUMBER, rnd) }
                rnd
            }
            runCatching { garb.javaClass.getField("fansLabel").set(garb, typedName) }
            runCatching { garb.javaClass.getField("fansNumber").set(garb, typedNumber) }
        }
        if (existing == null) runCatching { gf.set(header, garb) }
        Logger.i(
            TAG,
            "space_cover_img: garb ready custom=" + custom + " off=" + off +
                " name=" + runCatching { Prefs.string(K_NAME) }.getOrDefault("") +
                " num=" + runCatching { Prefs.string(K_NUMBER) }.getOrDefault(""),
        )
    }

    /** **功能2/3：关闭 或 自定义 装扮名称+编号**（页面 TextView + 模型里的 fansLabel/fansNumber）。 */
    private fun applyNameAndNumber(frag: Any?, space: Any?) {
        if (frag == null) return
        val off = Prefs.bool(K_NAME_OFF)
        val custom = Prefs.bool(K_NAME_CUSTOM)
        if (off || custom) {
            Logger.i(
                TAG,
                "space_cover_img: name pass off=" + off + " custom=" + custom +
                    " j=" + (nameField != null) + " k=" + (numberField != null) +
                    " box=" + (nameBoxField != null),
            )
        }
        val j = runCatching { nameField?.get(frag) }.getOrNull() as? TextView
        val k = runCatching { numberField?.get(frag) }.getOrNull() as? TextView
        val box = runCatching { nameBoxField?.get(frag) }.getOrNull() as? android.view.View

        // 模型里的 garb.fansLabel / fansNumber 也要一起改，否则别处读模型仍显示。
        val garb = runCatching {
            headerField?.let { hf ->
                val header = hf.get(space)
                garbField?.get(header)
            }
        }.getOrNull()

        if (off) {
            // 用户：「粉丝装扮和普通装扮的更换装扮按钮不一样，去掉粉丝装扮名称编号就要
            // 换成普通更换装扮按钮」。直接调宿主的 Nu()：它把名称块隐藏、按钮 layout 与
            // 背景换回普通样式（authorspace.l.s0），和没挂粉丝装扮时完全一致。
            runCatching { nuMethod?.invoke(frag) }
            j?.visibility = android.view.View.GONE
            k?.visibility = android.view.View.GONE
            box?.visibility = android.view.View.GONE
            setGarbText(garb, "", "")
            Logger.i(TAG, "space_cover_img: name hidden")
            return
        }
        if (!custom) return

        // 自定义名称编号：**显示全部交给宿主**。
        // `prepareGarb()` 已经在 qv() 之前把 `garb.fansLabel / fansNumber` 设成你填的值，
        // qv() 里那段粉丝装扮逻辑会自己把名称块显示出来（字体、位置、按钮样式都是原生的）。
        Logger.i(TAG, "space_cover_img: name custom (by host)")
    }

    private fun setGarbText(garb: Any?, label: String, number: String) {
        if (garb == null) return
        runCatching {
            garb.javaClass.getField("fansLabel").apply { isAccessible = true }.set(garb, label)
        }
        runCatching {
            garb.javaClass.getField("fansNumber").apply { isAccessible = true }.set(garb, number)
        }
    }
}
