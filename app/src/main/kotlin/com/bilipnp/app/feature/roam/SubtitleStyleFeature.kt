package com.bilipnp.app.feature.roam

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Typeface
import android.os.SystemClock
import android.util.DisplayMetrics
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.ui.nativeui.UiNode
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.lang.reflect.Modifier
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * 自定义字幕样式的装钩层（site48）。
 *
 * 挂 5 个点，全部落在 `com.bilibili.cron.Canvas` 与 chronos 的 `SubtitleConfig` 上
 * （锚点与上游语义见 [SubtitleStylePolicy] 文件头）：
 *
 * | 钩子 | 时机 | 干什么 |
 * |---|---|---|
 * | `Canvas.setPaint(14 参)` | **proceed 之后** | 宿主方法体第一件事是 `TextPaint.reset()` 再按自己的参数配 paint，所以必须等它配完再盖样式 |
 * | `Canvas.measureTextImpl(String)` | proceed 之前 | 盖 paint + 样式指纹变了就清一次 `staticLayout` 强制重建 |
 * | `Canvas.drawText(String,FFZ)` | proceed 之前 | 同 measureTextImpl（宿主 drawText 里有「文本没变就复用旧布局」的捷径，会整体跳过 measureTextImpl）+ 写 `fillColor`/`strokeColor` |
 * | `Canvas.drawPath(Path,Z)` | 短路 | 去背景：**不调 proceed**（返回 null = 整段跳过） |
 * | `…$SubtitleConfig.setBottomMargin(Float)` ×2 | 改实参 | 位置偏移：`proceed(arrayOf(原值 + offsetDp × density))` |
 *
 * ## 为什么 paint 要在两个地方各盖一次
 *
 * 宿主 `drawText` 的捷径（`staticLayout != null && staticLayout.getText().equals(text)`
 * → 直接用旧布局绘制）会让 `measureTextImpl` 整帧不跑；只挂 measureTextImpl 的话，
 * 字幕停在同一条时字号/描边/粗体/字体四项会不生效。所以 drawText 里也盖一次 paint，
 * 并在样式指纹变化时先清 `staticLayout`，让宿主自己走重建分支。
 *
 * ## 与上游的差异（刻意的）
 *
 * 上游是 ReVanced 静态补丁：把 `measureTextImpl` 的**方法体整体替换**成自己的实现。
 * 本模块是运行期钩子，只**改 paint 与颜色字段**，宿主原本的「量文本 → 建 StaticLayout」
 * 逻辑照旧跑（它本来就会用被我们改过的 paint）。少一次字节码替换，也就少一处
 * 「上游实现与 7.4.0 内部结构不同步」的风险。
 *
 * ## 已知副作用（与上游同款，不是缺陷）
 *
 * - 用户把「描边宽度」设成 > 0 后，宿主 `drawPath` 里那句
 *   `if (paint.getStrokeWidth() == 0 && stroke) return` 不再短路，字幕**背景框**
 *   会跟着被描一层边（上游设置同一个 paint，行为一致）。要背景干净就打开「去背景」。
 * - 填充色/描边色是写在画布字段上的，而背景框（`drawPath`）也读同一对字段 ⇒
 *   改色会**同时**改掉背景框的填充与描边。想只留字幕文字就配合「去背景」使用。
 */
internal object SubtitleStyleFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = SubtitleStylePolicy.SITE

    /**
     * 样式快照的缓存时长。
     *
     * 画布是逐帧热路径，每次 `style()` 要读 10 个 SP 键；设置改动是人的操作尺度，
     * 缓存 500ms 让热路径退化成一次时间戳比较。
     */
    private const val STYLE_CACHE_MS = 500L

    /** 自定义字体 Typeface 缓存上限（超过就整体清空，避免无界增长）。 */
    private const val TYPEFACE_CACHE_MAX = 4

    /** 安装期抓的宿主 DisplayMetrics（不长期持有 Context；density 随旋转/缩放会变，所以每次现读字段）。 */
    @Volatile
    private var appMetrics: DisplayMetrics? = null

    /** 安装期抓的宿主 Resources（只用于读 orientation；Resources 不持有 Activity）。 */
    @Volatile
    private var appResources: Resources? = null

    @Volatile
    private var cachedStyleAtMs: Long = 0L

    @Volatile
    private var cachedStyle: SubtitleStylePolicy.Style? = null

    /** 上次应用过的样式指纹（用于「样式变了就清一次 StaticLayout」）。 */
    @Volatile
    private var appliedToken: String = ""

    private val typefaceCache = ConcurrentHashMap<String, Optional<Typeface>>()

    internal fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_ENABLED)

    /** 当前样式快照（带 [STYLE_CACHE_MS] 缓存）。 */
    internal fun style(): SubtitleStylePolicy.Style {
        val now = SystemClock.uptimeMillis()
        val cached = cachedStyle
        if (cached != null && now - cachedStyleAtMs in 0 until STYLE_CACHE_MS) return cached
        val fresh = resolveStyle()
        cachedStyle = fresh
        cachedStyleAtMs = now
        return fresh
    }

    /** 绕过缓存重新解析（菜单摘要用，保证用户改完设置立刻看到新文案）。 */
    internal fun resolveStyle(): SubtitleStylePolicy.Style = SubtitleStylePolicy.resolve(
        enabled = enabled(),
        fontSizeSp = Prefs.int(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE, 0),
        fontSizeLandscapeSp = Prefs.int(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND, 0),
        strokeWidthRaw = Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH),
        bold = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_BOLD),
        fillColorRaw = Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_FILL_COLOR),
        strokeColorRaw = Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_COLOR),
        removeBackground = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_REMOVE_BG),
        offsetDp = Prefs.int(Prefs.K_ROAM_SUBTITLE_STYLE_OFFSET_DP, 0),
        fontPathRaw = Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_TYPEFACE),
        // ★ 2026-10-31：字号/描边/偏移/颜色改成「开关 + 拖动条（或色盘）」，开关在这里折进
        //   「是否覆盖」语义；阴影是新增项。
        fontOn = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_ON),
        fontLandOn = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_FONT_LAND_ON),
        strokeOn = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_ON),
        fillOn = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_FILL_ON),
        strokeColorOn = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_STROKE_COLOR_ON),
        offsetOn = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_OFFSET_ON),
        shadow = Prefs.bool(Prefs.K_ROAM_SUBTITLE_STYLE_SHADOW),
        shadowRadiusRaw = Prefs.string(Prefs.K_ROAM_SUBTITLE_STYLE_SHADOW_RADIUS),
    )

    internal fun summary(): String = SubtitleStylePolicy.describe(resolveStyle())

    /**
     * 字幕预览用的纯数据快照（2026-10-31 用户：「字幕样式里加上字幕预览」）。
     *
     * 直接把 [SubtitleStylePolicy.Style] 转成 `UiNode.PreviewSpec` ——
     * 后者属于渲染层，前者属于业务层，两边都不互相依赖。
     *
     * 总开关关着时返回全默认值（= 宿主原样式），这样预览显示的就是「不改会是什么样」。
     */
    internal fun previewSpec(): UiNode.PreviewSpec {
        val st = resolveStyle()
        if (!st.enabled) return UiNode.PreviewSpec()
        return UiNode.PreviewSpec(
            fontSizeSp = st.fontSizeFor(isLandscape()),
            strokeWidth = st.strokeWidth,
            bold = st.bold,
            fillColorArgb = st.fillColorArgb,
            strokeColorArgb = st.strokeColorArgb,
            removeBackground = st.removeBackground,
            offsetDp = st.offsetDp,
            shadow = st.shadow,
            shadowRadius = st.shadowRadius,
            fontPath = st.fontPath,
        )
    }

    internal fun install(xp: XposedInterface, cl: ClassLoader, appContext: Context) {
        appMetrics = runCatching { appContext.resources.displayMetrics }.getOrNull()
        appResources = runCatching { appContext.resources }.getOrNull()

        val st = style()
        if (!RoamFeature.enabled() || !st.enabled ||
            (!st.touchesCanvas && !st.skipsBackground && !st.touchesOffset)
        ) {
            // resolved=false 而不是 true：门控时我们**没去找过**锚点，报 true 会谎报
            // 「锚点在、只是没装」，把真出问题（类名变了）的情况藏起来。
            for (sig in ALL_SIGS) {
                HookRegistry.register(
                    F, SITE, sig,
                    resolved = false, armed = false,
                    reason = "gate: roam master/feature off or subtitle style not configured",
                )
            }
            return
        }

        val canvasClass = runCatching { Class.forName(SubtitleStylePolicy.CANVAS_CLASS, false, cl) }
            .getOrNull()
        if (canvasClass == null) {
            for (sig in ALL_SIGS) {
                HookRegistry.register(
                    F, SITE, sig,
                    resolved = false, armed = false,
                    reason = "${SubtitleStylePolicy.CANVAS_CLASS} not found",
                )
            }
            Logger.i("roam", HookRegistry.report())
            return
        }

        var armed = 0

        // ---- setPaint：宿主配完 paint 之后再把样式盖上去 -------------------------
        // 取参数最多的那个同名非静态方法：7.4.0 只有 14 参这一个（dexsql 实证），
        // 但按「最多参数」挑比写死 14 更抗宿主小改版。
        val setPaint = canvasClass.declaredMethods
            .filter {
                it.name == SubtitleStylePolicy.METHOD_SET_PAINT && !Modifier.isStatic(it.modifiers)
            }
            .maxByOrNull { it.parameterCount }
        armed += arm(xp, setPaint, SubtitleStylePolicy.SIG_SET_PAINT) { chain ->
            val result = chain.proceed()
            val s = style()
            if (s.touchesCanvas) applyPaint(chain.thisObject, s)
            result
        }

        // ---- measureTextImpl：盖 paint + 指纹变了清 staticLayout ------------------
        val measure = canvasClass.declaredMethods.firstOrNull {
            it.name == SubtitleStylePolicy.METHOD_MEASURE_TEXT_IMPL &&
                it.parameterCount == 1 && !Modifier.isStatic(it.modifiers)
        }
        armed += arm(xp, measure, SubtitleStylePolicy.SIG_MEASURE) { chain ->
            val s = style()
            if (s.touchesCanvas) {
                invalidateLayoutOnStyleChange(chain.thisObject, s)
                applyPaint(chain.thisObject, s)
            }
            chain.proceed()
        }

        // ---- drawText：捷径可能整帧跳过 measureTextImpl，这里再盖一次 + 写颜色 ----
        val drawText = canvasClass.declaredMethods.firstOrNull {
            it.name == SubtitleStylePolicy.METHOD_DRAW_TEXT && it.parameterCount == 4 &&
                !Modifier.isStatic(it.modifiers)
        }
        armed += arm(xp, drawText, SubtitleStylePolicy.SIG_DRAW_TEXT) { chain ->
            val s = style()
            if (s.touchesCanvas) {
                invalidateLayoutOnStyleChange(chain.thisObject, s)
                applyPaint(chain.thisObject, s)
                applyColors(chain.thisObject, s)
            } else {
                applyColors(chain.thisObject, s)
            }
            chain.proceed()
        }

        // ---- drawPath：去背景（短路 = 不调 proceed） ----------------------------
        val drawPath = canvasClass.declaredMethods.firstOrNull {
            it.name == SubtitleStylePolicy.METHOD_DRAW_PATH && it.parameterCount == 2 &&
                !Modifier.isStatic(it.modifiers)
        }
        armed += arm(xp, drawPath, SubtitleStylePolicy.SIG_DRAW_PATH) { chain ->
            if (style().skipsBackground) null else chain.proceed()
        }

        // ---- 位置偏移：两个 chronos SubtitleConfig -----------------------------
        armed += armOffset(xp, cl, SubtitleStylePolicy.CONFIG_CLASS_RECEIVE,
            SubtitleStylePolicy.SIG_OFFSET_RECEIVE)
        armed += armOffset(xp, cl, SubtitleStylePolicy.CONFIG_CLASS_SEND,
            SubtitleStylePolicy.SIG_OFFSET_SEND)

        Logger.i("roam", "subtitle_style armed $armed/${ALL_SIGS.size}")
        Logger.i("roam", HookRegistry.report())
    }

    // ---- 应用样式 ---------------------------------------------------------------

    /**
     * 把样式写进画布的 `paint` 字段。
     *
     * 每个 setter 都是 `invokeVoid`（找不到方法/抛异常都只返回 false，不影响宿主绘制）——
     * 画布是每帧都在跑的热路径，任何异常都不该让字幕消失。
     */
    private fun applyPaint(canvas: Any?, st: SubtitleStylePolicy.Style) {
        val paint = CompatReflect.getField(canvas, SubtitleStylePolicy.FIELD_PAINT) ?: return
        val sizeSp = st.fontSizeFor(isLandscape())
        if (sizeSp > 0) {
            CompatReflect.invokeVoid(paint, "setTextSize", sizeSp * scaledDensityPx())
        }
        if (st.strokeWidth > 0f) {
            CompatReflect.invokeVoid(paint, "setStrokeWidth", st.strokeWidth)
        }
        if (st.bold) {
            CompatReflect.invokeVoid(paint, "setFakeBoldText", true)
        }
        val tf = typefaceFor(st.fontPath)
        if (tf != null) {
            CompatReflect.invokeVoid(paint, "setTypeface", tf)
        }
        // ★ 2026-10-31 新增：阴影效果。走 `setShadowLayer(radius, dx, dy, color)`，
        //   颜色固定为半透明黑（白字在浅色画面上才看得清），半径由用户拖动条给。
        //   `setShadowLayer` 对硬件加速图层上的文字可能不生效，但字幕画布本身是软件绘制路径，
        //   上游同样在 paint 侧做修饰，这里跟随。
        if (st.shadow && st.shadowRadius > 0f) {
            CompatReflect.invokeVoid(
                paint, "setShadowLayer", st.shadowRadius, 0f, st.shadowRadius * 0.5f,
                SHADOW_COLOR,
            )
        }
    }

    /** 阴影颜色：半透明黑（`0x99000000`）。 */
    private const val SHADOW_COLOR = 0x99000000.toInt()

    /** 写 `fillColor` / `strokeColor` 两个 int 字段（宿主 `drawTextDirectly` 直接读）。 */
    private fun applyColors(canvas: Any?, st: SubtitleStylePolicy.Style) {
        st.fillColorArgb?.let {
            CompatReflect.setIntField(canvas, SubtitleStylePolicy.FIELD_FILL_COLOR, it)
        }
        st.strokeColorArgb?.let {
            CompatReflect.setIntField(canvas, SubtitleStylePolicy.FIELD_STROKE_COLOR, it)
        }
    }

    /**
     * 样式指纹变化时清一次 `staticLayout`。
     *
     * 宿主 `measureTextImpl` / `drawText` 都有「文本没变就复用旧布局」的捷径，样式改了
     * 而文本没改（字幕还停在同一条上）时那条捷径会继续用旧字号；清掉字段即强制重建。
     * 只对**当前这个画布**生效，属于尽力而为：下一条字幕必然用上新样式。
     *
     * 指纹只在真的清成功（字段存在）后才更新 —— 否则会把「清失败」记成「已应用」，
     * 之后再也不重试。
     */
    private fun invalidateLayoutOnStyleChange(canvas: Any?, st: SubtitleStylePolicy.Style) {
        val token = st.token
        if (token == appliedToken) return
        if (CompatReflect.setField(canvas, SubtitleStylePolicy.FIELD_STATIC_LAYOUT, null)) {
            appliedToken = token
        }
    }

    /**
     * 自定义字体的 Typeface。
     *
     * 按路径缓存（含**失败**缓存：路径错就一次尝试，不再逐帧读磁盘）。超过
     * [TYPEFACE_CACHE_MAX] 条整体清空 —— 字幕字体最多一两条，这里只是防呆。
     */
    private fun typefaceFor(path: String): Typeface? {
        if (path.isEmpty()) return null
        typefaceCache[path]?.let { return it.orElse(null) }
        val tf = runCatching {
            CompatReflect.callStatic(Typeface::class.java, "createFromFile", File(path)) as? Typeface
        }.getOrNull()
        if (tf == null) {
            Logger.w("roam", "subtitle font load failed: ${File(path).name}")
        }
        if (typefaceCache.size >= TYPEFACE_CACHE_MAX) typefaceCache.clear()
        typefaceCache[path] = Optional.ofNullable(tf)
        return tf
    }

    /** 每帧现读 density（旋转/系统字体缩放都会变），抓不到就退化成 1。 */
    private fun scaledDensityPx(): Float = appMetrics?.scaledDensity ?: 1f

    private fun densityPx(): Float = appMetrics?.density ?: 1f

    /**
     * 横竖屏：优先用**宿主** Resources（与 density 同源，避免系统资源与宿主资源不同步），
     * 抓不到再退到系统资源。
     */
    private fun isLandscape(): Boolean =
        runCatching {
            (appResources ?: Resources.getSystem()).configuration.orientation ==
                Configuration.ORIENTATION_LANDSCAPE
        }.getOrDefault(false)

    // ---- 装钩工具 ---------------------------------------------------------------

    private inline fun arm(
        xp: XposedInterface,
        method: java.lang.reflect.Method?,
        sig: String,
        crossinline body: (XposedInterface.Chain) -> Any?,
    ): Int {
        if (method == null) {
            HookRegistry.register(
                F, SITE, sig,
                resolved = false, armed = false,
                reason = "method not found on ${SubtitleStylePolicy.CANVAS_CLASS}",
            )
            return 0
        }
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, sig))
                .intercept { chain -> body(chain) }
        }.exceptionOrNull()
        val ok = failure == null
        HookRegistry.register(
            F, SITE, sig,
            resolved = true, armed = ok,
            reason = if (ok) "armed on ${method.name}" else "hook() failed: ${failure?.javaClass?.simpleName}",
        )
        return if (ok) 1 else 0
    }

    private fun armOffset(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        sig: String,
    ): Int {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(
                F, SITE, sig,
                resolved = false, armed = false,
                reason = "$className not found",
            )
            return 0
        }
        val m = cls.declaredMethods.firstOrNull {
            it.name == SubtitleStylePolicy.METHOD_SET_BOTTOM_MARGIN &&
                it.parameterCount == 1 && !Modifier.isStatic(it.modifiers)
        }
        if (m == null) {
            HookRegistry.register(
                F, SITE, sig,
                resolved = false, armed = false,
                reason = "$className#setBottomMargin(Float) not found",
            )
            return 0
        }
        val failure = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, sig))
                .intercept { chain ->
                    val s = style()
                    val original = chain.getArg(0) as? Float
                    if (!s.touchesOffset || original == null) {
                        chain.proceed()
                    } else {
                        chain.proceed(arrayOf(original + s.offsetDp * densityPx()))
                    }
                }
        }.exceptionOrNull()
        val ok = failure == null
        HookRegistry.register(
            F, SITE, sig,
            resolved = true, armed = ok,
            reason = if (ok) "armed on $className#setBottomMargin" else "hook() failed: ${failure?.javaClass?.simpleName}",
        )
        return if (ok) 1 else 0
    }

    private val ALL_SIGS = arrayOf(
        SubtitleStylePolicy.SIG_SET_PAINT,
        SubtitleStylePolicy.SIG_MEASURE,
        SubtitleStylePolicy.SIG_DRAW_TEXT,
        SubtitleStylePolicy.SIG_DRAW_PATH,
        SubtitleStylePolicy.SIG_OFFSET_RECEIVE,
        SubtitleStylePolicy.SIG_OFFSET_SEND,
    )
}
