package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.JsonHookFeature
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 9.20.0 的「我的」页数据层净化（`AccountMineV2` / `MenuGroupV2`）。
 *
 * ## 为什么需要这一层
 *
 * 9.20.0 的「我的」页换成了 Compose + **`AccountMineV2`**（`tv.danmaku.bili.ui.main2.api`）
 * 与 **`MenuGroupV2`**（`com.bilibili.lib.homepage.mine`）。两者都是
 * **kotlinx.serialization** 的 `@Serializable` 数据类 —— 不走 fastjson。
 *
 * 于是老的 site139/140（`AccountMine` + `MenuGroup`，fastjson 面）在 9.20 上全程空转：
 * 数据改得再对，页面读的是另一套对象。真机日志证据（2026-11-27）：
 * - `mine_style ... patched=5 sections=5`（老对象解析成功、也确实被改了）；
 * - 但页面上「游戏中心」右侧的活动条与已勾选的隐藏项一个都没消失；
 * - `mine_v2 group hook` / `mine_v2 projector hit` 一次都没出现（Compose 里那些方法没被调用）。
 *
 * ## 钩点
 *
 * `AccountMineV2` 是 45 参数的 public 构造器（`@Serializable` 数据类，反序列化时 new），
 * 每次数据刷新都会重建一次实例。构造完成后立刻原地净化：
 *
 * 1. **屏蔽活动条**（`Prefs.K_ROAM_BLOCK_TIPS`）
 *    - 每个 `MenuGroupV2`：`button` / `tipTitle` / `tipIcon` / `clickBarTips` / `clickLink` 清空，
 *      `menuItemTips` 清空；
 *    - `AccountMineV2` 里 `List<MenuItemTipV2>` 的字段清空（顶部 tip 列表）。
 * 2. **需要隐藏的项目**（`Prefs.K_ROAM_MINE_HIDE`，按标题）
 *    - `MenuGroupV2.itemList` 里标题命中的条目移除（受保护标题 `设置` / `哔哩NP` 永不隐藏）；
 *    - 分区标题命中 → 整个 group 从 sections 列表移除。
 * 3. **我的页样式**（`Prefs.K_ROAM_DRAWER_STYLE`）
 *    - `MenuGroupV2.style` / `moduleType` 改写（与老 `MenuGroup` 同一套取值）。
 *
 * 另外顺带把分区/条目标题补进 `JsonHookFeature.lastMineEntries()` 的快照，
 * 让「需要隐藏的项目」子页的候选来自**真实渲染的数据**（而不是只来自 fastjson 老对象）。
 *
 * ## 红线
 *
 * - 三个开关都关 = 一个字段都不动（BLOCKER-3）；
 * - 全反射、全 runCatching，字段名/类型变了只跳过，绝不抛到宿主；
 * - 只改内容，不重建对象（`itemList` 等是 final 引用，但 `List` 内容可变）。
 */
internal object MineV2Purify {

    private const val F = HookRegistry.FEATURE_ROAM

    /** site 号：156（139/140 是老 AccountMine 面，152 是入口序列化面，这里单独占一行便于读日志）。 */
    internal const val SITE = 156
    internal const val SIG = "roam.mine_v2(9.20 AccountMineV2 净化/隐藏)"

    internal const val ACCOUNT_MINE_V2 = "tv.danmaku.bili.ui.main2.api.AccountMineV2"
    internal const val MENU_GROUP_V2 = "com.bilibili.lib.homepage.mine.MenuGroupV2"
    internal const val MENU_ITEM_TIP_V2 = "com.bilibili.lib.homepage.mine.MenuItemTipV2"

    /** `MenuGroupV2` 的字段名（9.20.0 反编译实证，未混淆：这些类带 `@Serializable`/`@Keep`）。 */
    internal const val GROUP_ITEMS = "itemList"
    internal const val GROUP_BUTTON = "button"
    internal const val GROUP_MENU_TIPS = "menuItemTips"
    internal const val GROUP_STYLE = "style"
    internal const val GROUP_MODULE_TYPE = "moduleType"

    /** 分区头上的「活动条」字符串载体（同 9.20.0 `MenuGroupV2` 字段表）。 */
    internal val GROUP_TIP_FIELDS = listOf("tipTitle", "tipIcon", "clickBarTips", "clickLink")

    private val installed = AtomicBoolean(false)
    private val hits = java.util.concurrent.atomic.AtomicInteger(0)
    private val logged = AtomicBoolean(false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val cls = runCatching { Class.forName(ACCOUNT_MINE_V2, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false, reason = "$ACCOUNT_MINE_V2 not found")
            Logger.w("roam", "mine_v2: $ACCOUNT_MINE_V2 not found (host is not 9.20?)")
            return
        }
        // 45 参数 public 构造器：字段全是 private final，必须原地写实例字段。
        // 反序列化走 kotlinx.serialization 的合成构造器（多一个 SerializationConstructorMarker），
        // 真实路径命中的是它；所以我们把所有含 AccountMineV2 参数形态的构造器都挂上。
        val ctors = cls.declaredConstructors.filter { it.parameterCount >= 40 }
        if (ctors.isEmpty()) {
            HookRegistry.register(F, SITE, SIG, resolved = true, armed = false, reason = "no large constructor")
            return
        }
        var armedCount = 0
        for (ctor in ctors) {
            ctor.isAccessible = true
            val ok = runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$ACCOUNT_MINE_V2#<init>${ctor.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val self = chain.thisObject ?: return@runCatching
                            val n = hits.incrementAndGet()
                            val changed = purify(self)
                            Logger.i("roam", "mine_v2 purify#$n changed=$changed p=${ctor.parameterCount}")
                        }
                        r
                    }
                true
            }.getOrElse {
                Logger.w("roam", "mine_v2 ctor hook failed p=${ctor.parameterCount}: ${it.javaClass.simpleName}")
                false
            }
            if (ok) armedCount++
        }
        val armed = armedCount > 0
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "AccountMineV2 ctor observed ($armedCount/${ctors.size}); tips/hide/style applied on every refresh"
            else "hook() rejected by framework",
        )
        Logger.i("roam", "mine_v2 purify armed=$armed ctors=${ctors.map { it.parameterCount }}")
        hookSw0(xp, cl)
        hookAv5(xp, cl)
    }

    /**
     * 一次净化（幂等；返回实际改动次数）。
     *
     * 三个开关都由 [Prefs] 现读 —— 菜单改完下一次刷新即生效，不必重启宿主。
     */
    internal fun purify(mine: Any?): Int {
        if (mine == null) return 0
        val tips = MinePurifyFeature.tipsOn()
        val redDot = MinePurifyFeature.redDotOn()
        val hidden = MineHideAction.selected()
        val styleMode = Prefs.string(Prefs.K_ROAM_DRAWER_STYLE)
        val styleValue = JsonHookFeature.drawerStyleValue(styleMode)
        if (!tips && !redDot && hidden.isEmpty() && styleValue == null) return 0

        val cl = mine.javaClass.classLoader
        val groupCls = runCatching { Class.forName(MENU_GROUP_V2, false, cl) }.getOrNull()
        val tipCls = runCatching { Class.forName(MENU_ITEM_TIP_V2, false, cl) }.getOrNull()

        var changed = 0
        var groups = 0
        if (logged.compareAndSet(false, true)) {
            val names = allFields(mine.javaClass).filter { !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type) }
                .joinToString { f -> "${f.name}:${elementClass(f)?.simpleName}/${(readField(mine,f) as? List<*>)?.size}" }
            Logger.i("roam", "mine_v2 lists: $names")
        }
        maybeRepairCache(mine)
        for (f in allFields(mine.javaClass)) {
            if (Modifier.isStatic(f.modifiers)) continue
            if (!List::class.java.isAssignableFrom(f.type)) continue
            val elem = elementClass(f)
            val value = readField(mine, f) ?: continue
            @Suppress("UNCHECKED_CAST")
            val list = value as? MutableList<Any?> ?: continue
            if (groupCls != null && elem == groupCls) {
                groups++
                changed += purifyGroups(list, tips, hidden, styleValue, styleMode)
            } else if (tipCls != null && elem == tipCls) {
                if (tips && list.isNotEmpty()) {
                    if (runCatching { list.clear() }.isSuccess) changed++
                }
            } else if (groupCls != null && elem == null && list.isNotEmpty()) {
                // generic erased or wildcard - peek first element
                val first = list.firstOrNull()
                if (first != null && groupCls.isInstance(first)) {
                    groups++
                    changed += purifyGroups(list, tips, hidden, styleValue, styleMode)
                } else if (tipCls != null && first != null && tipCls.isInstance(first)) {
                    if (tips && list.isNotEmpty()) { if (runCatching { list.clear() }.isSuccess) changed++ }
                }
            }
        }
        if (changed > 0) {
            Logger.i("roam", "mine_v2 changed=$changed groups=$groups tips=$tips hidden=${hidden.size} style=$styleMode set=$hidden")
        }
        return changed
    }

    /**
     * ★ 2026-11-28 缓存自愈：早期版本从 `D`（sections_v2）remove 组，宿主把净化后的
     *   列表写进了自己的缓存文件 `<filesDir>/account_mine_2.data`，之后每次冷启动
     *   反序列化的 D 都缺组（「我的服务/更多服务」永久消失）。9.20 数据源
     *   `tv.danmaku.bili.mineV2.a`：`b()` 读缓存 → 缺省时 `D.addAll(本地默认)`；
     *   `c(app, force)` 网络刷新 → `gx0.saveAsync` 落缓存。
     *
     * 自愈判定：D 非空但 **不含「我的服务」或「更多服务」**（宿主 9.20 固定本地装配的
     * 两个分区，正常数据必含其一）且本次净化没有删它们（不在隐藏集）→ 判定为污染残留，
     * 删除缓存文件；VM 拿到 null 后走网络刷新，服务端全量数据重新落缓存。
     * 每进程只做一次，删除失败不影响数据流（PROTECTIVE）。
     */
    private val cacheRepairDone = AtomicBoolean(false)

    private fun maybeRepairCache(mine: Any) {
        if (!cacheRepairDone.compareAndSet(false, true)) return
        runCatching {
            val tips = MinePurifyFeature.tipsOn()
            val hidden = MineHideAction.selected()
            val groups = readField(mine, findField(mine.javaClass, "D") ?: return) as? List<*> ?: return
            val titles = groups.mapNotNull { text(it, "title") }
            // ★ 判定口径（2026-11-28 二次修正）：不能拿 hidden 判断「是不是我们删的」——
            //   hidden 是**当前意图**，污染是**历史残留**，两者无关。正常 9.20 的 D
            //   至少含 4 组（顶部 null 组 + 推荐服务 + 其他设置 + 我的服务/更多服务其一），
            //   title=null 的组不计入 titles。D 分区数 < 3（不含 null 组）即判污染残留。
            val nonNull = titles.filter { it != "null" && it.isNotBlank() }
            // 9.21 的本地装配组叫「推荐服务 / 其他设置」，不再固定有「我的服务 / 更多服务」；
            // 只要出现任一已知分区就视为正常，避免把新版的正常缓存误删。
            val known = listOf("我的服务", "更多服务", "推荐服务", "其他设置")
            val missingKnown = known.filter { it !in nonNull }
            if (nonNull.any { it in known } || nonNull.size >= 4) {
                Logger.i("roam", "mine_v2 cache ok titles=$titles")
                return
            }
            val ctx = Prefs.appContext ?: return
            val f = java.io.File(ctx.filesDir, "account_mine_2.data")
            val gone = if (f.exists()) f.delete() else true
            Logger.i("roam", "mine_v2 cache repair: missing=$missingKnown file=${f.name} deleted=$gone")
        }
    }

    /** 逐组净化（分区标题隐藏 / 条目隐藏 / 活动条 / 样式 / 候选快照）。 */
    private fun purifyGroups(
        groups: MutableList<Any?>,
        tips: Boolean,
        hidden: Set<String>,
        styleValue: Int?,
        styleMode: String,
    ): Int {
        var changed = 0
        val snapshot = groups.toList()

        // ★ 2026-11-28 两遍式保护：被隐藏分区里的 设置/哔哩NP 并入最近的存活分区，
        //   然后整组移除（宿主侧唯一模块入口必须在屏上存活；与老 applyMineHide 口径一致）。
        val hiddenGroups = HashSet<Any>()
        for (g in snapshot) {
            if (g == null) continue
            val title = text(g, "title")
            val hit = (tips && (title?.contains("活动") == true || title?.contains("福利") == true)) ||
                shouldHideTitle(title, hidden)
            if (hit) {
                hiddenGroups.add(g)
                Logger.i("roam", "mine_v2 grp hide title=$title items=${(getField(g, GROUP_ITEMS) as? List<*>)?.size ?: 0}")
            }
        }
        for (g in snapshot) {
            if (g == null || g !in hiddenGroups) continue
            val itemsH = getField(g, GROUP_ITEMS) as? MutableList<Any?> ?: continue
            val protectedItems = itemsH.filter { isProtectedItem(it) }
            if (protectedItems.isEmpty()) continue
            val gIdx = snapshot.indexOf(g)
            var target: Any? = null
            for (d in 1 until snapshot.size) {
                val prev = snapshot.getOrNull(gIdx - d)
                if (prev != null && prev !in hiddenGroups) { target = prev; break }
                val next = snapshot.getOrNull(gIdx + d)
                if (next != null && next !in hiddenGroups) { target = next; break }
            }
            val targetItems = target?.let { getField(it, GROUP_ITEMS) as? MutableList<Any?> }
            if (targetItems != null) {
                val exist = targetItems.mapNotNull { text(it, "title") }.toHashSet()
                var merged = 0
                for (pItem in protectedItems) {
                    val t = text(pItem, "title")
                    if (t == null || t !in exist) {
                        runCatching { targetItems.add(pItem) }
                        merged++
                    }
                }
                Logger.i("roam", "mine_v2 protected merged=$merged/${protectedItems.size}")
                changed += merged
            }
        }

        var gi = -1
        // ★ 2026-11-28 最终架构定案：
        //   - 服务器下发的 D（本路径）每次刷新重建，**在此处做组/条目隐藏是安全的**——
        //     下一轮网络数据会带回全量；此前「持久缺组」的真正源头是 adapter 路径
        //     把删过的列表写回宿主字段（已改软操作+备份），不是这里。
        for (group in snapshot) {
            if (group == null) continue
            var title = text(group, "title")
            if (tips) changed += clearGroupTips(group)
            if (MinePurifyFeature.redDotOn()) changed += clearGroupRedDots(group)
            val items = getField(group, GROUP_ITEMS) as? MutableList<Any?>
            if (items != null) {
                // ★ 数据层只做条目过滤（按标题），不再整组 clear/置空标题 ——
                //   置 null 的 title/条目会让宿主渲染出「无字图标」残相。
                //   分区块的整块隐藏由视图层 leaves+strip 完成（MineV2Compat）。
                if (items.isNotEmpty()) {
                    val before = items.size
                    runCatching {
                        items.removeAll { item ->
                            item == null || shouldHideItem(item, hidden) ||
                                // ★ 2026-11-28 污染清理：title 为空的 item 是旧版置空标题的
                                //   残留（宿主正常数据不会下发无标题条目），渲染出来就是
                                //   「无字图标」——一律移除。
                                text(item, "title").isNullOrBlank()
                        }
                    }
                    changed += before - items.size
                }
                if (MinePurifyFeature.redDotOn()) {
                    for (item in items) changed += clearItemRedDots(item)
                }
                runCatching {
                    JsonHookFeature.observeMineEntries(title, items.map { text(it, "title") })
                }
            }
            if (styleValue != null) {
                if (setInt(group, GROUP_STYLE, styleValue)) changed++
                val moduleType = if (styleMode == JsonHookFeature.DRAWER_STYLE_BUTTON) {
                    JsonHookFeature.gridModuleType
                } else {
                    0
                }
                if (moduleType != 0 && setInt(group, GROUP_MODULE_TYPE, moduleType)) changed++
            }
        }
        return changed
    }

    /** 分区头上的活动条：右上角按钮 + 提示文案/图标 + 点击条。 */
    private fun clearGroupTips(group: Any): Int {
        var n = 0
        if (getField(group, GROUP_BUTTON) != null && setField(group, GROUP_BUTTON, null)) n++
        for (name in GROUP_TIP_FIELDS) {
            val cur = getField(group, name) as? String
            if (!cur.isNullOrEmpty() && setField(group, name, null)) n++
        }
        val tips = getField(group, GROUP_MENU_TIPS) as? MutableList<Any?>
        if (tips != null && tips.isNotEmpty() && runCatching { tips.clear() }.isSuccess) n++
        return n
    }

    /** 9.21 我的页红点：`MenuGroupV2$Item` 的三个 int + 两个 bool。 */
    internal fun clearItemRedDots(item: Any?): Int {
        if (item == null) return 0
        var n = 0
        for (f in listOf("redDot", "localRedDot", "globalRedDot")) {
            val cur = (getField(item, f) as? Number)?.toInt() ?: 0
            if (cur != 0 && setInt(item, f, 0)) n++
        }
        for (f in listOf("dismissRedDotOnClicked", "redDotRorNew")) {
            if (getField(item, f) == true && setField(item, f, false)) n++
        }
        return n
    }

    /** 分区级红点（组头 / 右上角角标）。 */
    internal fun clearGroupRedDots(group: Any?): Int {
        if (group == null) return 0
        var n = 0
        for (f in listOf("globalRedDot", "localRedDot")) {
            val cur = (getField(group, f) as? Number)?.toInt() ?: 0
            if (cur != 0 && setInt(group, f, 0)) n++
        }
        if (getField(group, "redDotSecond") != null && setField(group, "redDotSecond", null)) n++
        if (getField(group, "dismissRedDotOnClicked") == true &&
            setField(group, "dismissRedDotOnClicked", false)
        ) n++
        return n
    }

    /** 标题是否该隐藏（受保护标题永不隐藏 —— 与老 `applyMineHide` 同一口径）。 */
    internal fun shouldHideTitle(title: String?, hidden: Set<String>): Boolean =
        title != null && hidden.isNotEmpty() &&
            title in hidden && title !in JsonHookFeature.PROTECTED_MINE_TITLES

    /** 条目是否该隐藏：按 `title` 命中；取不到标题一律保留（宁漏勿误杀）。 */
    internal fun shouldHideItem(item: Any?, hidden: Set<String>): Boolean {
        if (item == null) return false
        val title = text(item, "title")
        return title != null && shouldHideTitle(title, hidden)
    }

    /** 受保护条目（设置/哔哩NP）：分区清理时永不移除。 */
    internal fun isProtectedItem(item: Any?): Boolean {
        if (item == null) return false
        val t = text(item, "title") ?: return false
        return t in JsonHookFeature.PROTECTED_MINE_TITLES
    }

    // ---- 反射工具（final 字段用 Unsafe 兜底） ---------------------------------------

    private fun allFields(cls: Class<*>): List<Field> {
        val out = ArrayList<Field>(48)
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) out.add(f)
            c = c.superclass
        }
        return out
    }

    private fun findField(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        while (c != null) {
            val cur: Class<*> = c
            val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return f
            }
            c = cur.superclass
        }
        return null
    }

    private fun readField(obj: Any, f: Field): Any? = runCatching {
        f.isAccessible = true
        f.get(obj)
    }.getOrNull()

    private fun getField(obj: Any?, name: String): Any? {
        obj ?: return null
        val f = findField(obj.javaClass, name) ?: return null
        return readField(obj, f)
    }

    private fun text(obj: Any?, name: String): String? = getField(obj, name)?.toString()

    /** 写字段：先按普通反射，失败再走 Unsafe（`MenuGroupV2` 的 tip 字段是 private final）。 */
    private fun setField(obj: Any, name: String, value: Any?): Boolean {
        val f = findField(obj.javaClass, name) ?: return false
        if (runCatching { f.set(obj, value) }.isSuccess) return true
        return unsafePut(f, obj, value)
    }

    /** 写 int 字段（`style` / `moduleType` 都是 int）。 */
    private fun setInt(obj: Any, name: String, value: Int): Boolean {
        val f = findField(obj.javaClass, name) ?: return false
        if (f.type != Int::class.javaPrimitiveType && f.type != Int::class.java) return false
        val cur = runCatching { f.getInt(obj) }.getOrNull()
        if (cur == value) return false
        if (runCatching { f.setInt(obj, value) }.isSuccess) return true
        return unsafePut(f, obj, value)
    }

    /** 泛型实参（`List<MenuGroupV2>` → `MenuGroupV2`）；取不到返回 null。 */
    private fun elementClass(f: Field): Class<*>? = runCatching {
        (f.genericType as? ParameterizedType)
            ?.actualTypeArguments
            ?.firstOrNull() as? Class<*>
    }.getOrNull()

    // ---- sw0 state holder hook -----------------------------------------------------
    // 9.20 mineV2 里，VM 处理完后把 MenuGroupV2 列表塞进 sw0.d（sectionListV2），
    // AccountMineV2.D 在 VM 里可能只包含部分组或为空；sw0.d 才是 Compose 页面真正消费的列表。
    // 构造器和 copy 方法 `a(...)` 都 hook，保证不漏。
    private val sw0Hooked = AtomicBoolean(false)

    private fun hookSw0(xp: XposedInterface, cl: ClassLoader) {
        if (!sw0Hooked.compareAndSet(false, true)) return
        val sw0 = runCatching { Class.forName("sw0", false, cl) }.getOrNull()
        if (sw0 == null) {
            Logger.i("roam", "mine_v2 sw0 class not found")
            return
        }
        val groupCls = runCatching { Class.forName(MENU_GROUP_V2, false, cl) }.getOrNull()
        var count = 0
        for (m in sw0.declaredMethods) {
            // copy/factory: static, returns sw0, takes a List param
            val returnsSw0 = m.returnType == sw0
            val hasList = m.parameterTypes.any { List::class.java.isAssignableFrom(it) }
            if (!returnsSw0 || !hasList) continue
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE + 1, "sw0#${m.name}${m.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            Logger.i("roam", "mine_v2 sw0 fn ${m.name}/${m.parameterCount} hit")
                            purifySw0(r, groupCls)
                        }
                        r
                    }
                true
            }.getOrDefault(false)
            if (ok) count++
        }
        // also hook constructors that take a List
        for (c in sw0.declaredConstructors) {
            if (!c.parameterTypes.any { List::class.java.isAssignableFrom(it) }) continue
            c.isAccessible = true
            val ok = runCatching {
                xp.hook(c)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE + 1, "sw0#<init>${c.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            Logger.i("roam", "mine_v2 sw0 ctor/${c.parameterCount} hit")
                            purifySw0(chain.thisObject, groupCls)
                        }
                        r
                    }
                true
            }.getOrDefault(false)
            if (ok) count++
        }
        Logger.i("roam", "mine_v2 sw0 hooked count=$count")
    }

    private fun purifySw0(sw0: Any?, groupCls: Class<*>?) {
        if (sw0 == null) return
        val tips = MinePurifyFeature.tipsOn()
        val hidden = MineHideAction.selected()
        val styleMode = Prefs.string(Prefs.K_ROAM_DRAWER_STYLE)
        val styleValue = JsonHookFeature.drawerStyleValue(styleMode)
        if (!tips && hidden.isEmpty() && styleValue == null) return
        for (f in allFields(sw0.javaClass)) {
            if (Modifier.isStatic(f.modifiers)) continue
            if (!List::class.java.isAssignableFrom(f.type)) continue
            val value = readField(sw0, f) ?: continue
            @Suppress("UNCHECKED_CAST")
            val list = value as? MutableList<Any?> ?: continue
            if (list.isEmpty()) continue
            val elem = elementClass(f)
            val isGroupList = (groupCls != null && elem == groupCls) ||
                (groupCls != null && list.firstOrNull()?.let { groupCls.isInstance(it) } == true)
            if (!isGroupList) continue
            val before = list.size
            val changed = purifyGroups(list, tips, hidden, styleValue, styleMode)
            Logger.i("roam", "mine_v2 sw0 purify field=${f.name} before=$before after=${list.size} changed=$changed")
        }
    }

    /**
     * ★ 2026-11-28 游戏中心宫格数据源修复：`GameCenterEntrance → MenuGroupV2.Item` 的
     *   转换 lambda（`av5.invoke`，p1n1.b LiveData 的 map 源）在 **ctor 净化之后**由
     *   GameCenterService 的 StateFlow 重新触发 —— 我们清掉的组条目被 VM 重填回来
     *   （「无字图标」的真正来源之一）。在转换出口按标题过滤。
     */
    private val av5Hooked = AtomicBoolean(false)

    private fun hookAv5(xp: XposedInterface, cl: ClassLoader) {
        if (!av5Hooked.compareAndSet(false, true)) return
        val cls = runCatching { Class.forName("av5", false, cl) }.getOrNull()
        if (cls == null) {
            Logger.i("roam", "mine_v2 av5 class not found (host is not 9.20?)")
            return
        }
        val m = cls.declaredMethods.firstOrNull { it.name == "invoke" }
        // av5.invoke 是合成 lambda，宿主可能内联/绕过；同时钩 q1n1.a（真实转换函数）
        runCatching {
            val q = Class.forName("q1n1", false, cl)
            val qa = q.declaredMethods.firstOrNull {
                it.name == "a" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].name.endsWith("GameCenterEntrance")
            }
            if (qa != null) {
                qa.isAccessible = true
                xp.hook(qa)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE + 2, "q1n1#a"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val hidden = MineHideAction.selected()
                            if (hidden.isNotEmpty() && r != null) {
                                val t = text(r, "title")
                                if (t != null && t in hidden) {
                                    Logger.i("roam", "mine_v2 q1n1 filtered title=$t")
                                    // 返回 localShow=false 的 Item：宿主 VM 的 localShow 检查会剔除它
                                    setField(r, "localShow", false)
                                    setField(r, "title", "")
                                }
                            }
                        }
                        r
                    }
                Logger.i("roam", "mine_v2 q1n1.a hooked")
            }
        }
        if (m == null) return
        m.isAccessible = true
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE + 2, "av5#invoke"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val list = r as? List<*> ?: return@runCatching
                        val hidden = MineHideAction.selected()
                        if (hidden.isEmpty()) return@runCatching
                        val kept = list.filter { item ->
                            item == null || text(item, "title") !in hidden
                        }
                        if (kept.size != list.size) {
                            Logger.i("roam", "mine_v2 av5 filtered ${list.size} -> ${kept.size}")
                            // 直接改写返回的 List 内容（原地），而不是改 chain.result
                            runCatching {
                                (list as MutableList<Any?>).clear()
                                (list as MutableList<Any?>).addAll(kept)
                            }
                        }
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.w("roam", "mine_v2 av5 hook failed: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("roam", "mine_v2 av5 hooked ok=$ok")
    }

    private val unsafe: Any? by lazy {
        runCatching {
            val c = Class.forName("sun.misc.Unsafe")
            val f = c.getDeclaredField("theUnsafe")
            f.isAccessible = true
            f.get(null)
        }.getOrNull()
    }

    private fun unsafePut(f: Field, obj: Any, value: Any?): Boolean = runCatching {
        val u = unsafe ?: return false
        val uc = u.javaClass
        val off = uc.getMethod("objectFieldOffset", Field::class.java).invoke(u, f) as Long
        if (value is Int) {
            uc.getMethod("putInt", Any::class.java, java.lang.Long.TYPE, Integer.TYPE)
                .invoke(u, obj, off, value)
        } else {
            uc.getMethod("putObject", Any::class.java, java.lang.Long.TYPE, Any::class.java)
                .invoke(u, obj, off, value)
        }
        true
    }.getOrDefault(false)
}
