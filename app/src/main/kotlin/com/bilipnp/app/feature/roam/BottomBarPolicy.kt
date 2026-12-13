package com.bilipnp.app.feature.roam

/**
 * 自定义底栏（上游键 `customize_bottom_bar`）：把首页底部导航里的某些项藏起来。
 *
 * ## 上游语义（逐行核对）
 *
 * - 设置项：`jadx-biliroaming\resources\res\xml\_0_resource_name_obfuscated_res_0x23090001.xml`（`customize_bottom_bar`），
 *   值存成 StringSet 键 `hided_bottom_items`（`biliroaming\G5.java:48` 写、`D5.java:26` 清除）。
 * - 运行期：`biliroaming\C0012ab.java:108-118` 在首页 tab 响应处理里
 *   `objectField = XposedHelpers.getObjectField(obj, "tabData")`，
 *   再 `list4 = getObjectField(objectField, "bottom")` 并用
 *   `AbstractC0375r2.W(list4, new C0078db(stringSet, 1))` 过滤。
 * - 过滤规则（`biliroaming\C0078db.java:55-60`，case 1）：
 *   `str3 = getObjectField(item, "uri")`、`str4 = getObjectField(item, "tabId")`，
 *   `zContains = hidden.contains(str4)`；**返回 true 的项被移除**，同时把
 *   `(name, uri, tabId, !hidden)` 记进上游自己的候选列表（`C0122fb.b`）供设置页展示。
 * - 上游设置页提示：**至少保留一个元素**（`strings.xml` 里该键的 summary），
 *   以及该改动需要重启两次生效（与首页缓存 `home_tab_v2.data` 有关）。
 *
 * ## 7.4.0 实测（本模块据此实现）
 *
 * - 宿主钩点与 [TabInjectFeature] 相同：`tv.danmaku.bili.ui.main2.resource.a#k(MainResourceManager$TabResponse)`，
 *   方法在 `D:\bilinp_tmp\smali9\tv\danmaku\bili\ui\main2\resource\a.smali:311`（`static k(...)Z`），
 *   响应到达的第一处静态调用在 `MainResourceManager.smali:463`。
 * - 字段实名同型：`MainResourceManager$TabData.bottom:List`、`MainResourceManager$Tab` 的
 *   `tabId:String` / `name:String` / `uri:String`（`smali9\...\MainResourceManager$Tab.smali:112/62/124`）。
 *   ⇒ 上游的 `getObjectField(item, "tabId")` 在 7.4.0 是字符串取值，无需类型适配。
 *
 * ## 刻意偏离（每条都有理由）
 *
 * 1. **值与配置方式**：上游用 StringSet（宿主内图形多选）；本模块存**换行分隔的字符串**（键 `roam.hide_bottom_items`），
 *    与既有 `roam.mine.hide` 一致，走同一套推送/校验通道（`Prefs` 的 Set 分支虽支持，但菜单侧不方便展示候选）。
 * 2. **匹配面更宽**：上游只按 `tabId` 匹配；本模块按 `tabId` **或** `name` 匹配 —— 用户看到的是中文名（例如「动态」），
 *    要求他去查 tabId 不现实；两条都命中即视为隐藏。
 * 3. **保留至少一项**：上游靠设置页文案约束；本模块在代码里硬保证（全被隐藏时保留第一项），
 *    否则底栏空掉会让首页无法导航。
 * 4. **只减不增**：本模块不提供「新增底栏项」（上游 `add_custom_button` 是另一个键，属未移植项），也不改顺序与红点。
 *
 * ## 「移动我的页面到侧边栏」（上游键 `drawer`，本模块键 `roam.drawer`）
 *
 * - 上游：`biliroaming\C0012ab.java:115-117` —— 条件为
 *   `getBoolean("drawer", false) && !getBoolean("hidden", false)`（即开了 drawer 且**没**开隐藏功能总闸），
 *   命中后对同一个 `tabData.bottom` 列表再跑一遍 `AbstractC0375r2.W(list3, Y0.e)`；
 *   `Y0.java:20-33` case 2 的判定是
 *   `"uri"` 字段 `startsWith("bilibili://user_center/mine")` → **返回 true 的项被移除**。
 *   ⇒ 上游语义就是「把底栏里指向『我的』页的项移除」，改由左侧抽屉/头像入口进入。
 *   设置项：`biliroaming\Mg.java:938` 注册键 `drawer`。
 * - 7.4.0 同型：`MainResourceManager$Tab.uri:String`（见上），无需额外适配。
 * - 本模块偏离 6：**不与「启用隐藏功能」总闸联动**（该项在 7.4.0 尚未实现，参见 `docs\阶段记录-2026-10-15.md` §14.1）；
 *   只按本开关本身生效。
 */
internal object BottomBarPolicy {
    /** 上游键名，仅作审计取证。 */
    internal const val UPSTREAM_KEY = "customize_bottom_bar"
    internal const val UPSTREAM_HIDDEN_KEY = "hided_bottom_items"
    internal const val UPSTREAM_DRAWER_KEY = "drawer"

    internal const val HOST_HOOK_CLASS = "tv.danmaku.bili.ui.main2.resource.a"
    internal const val HOST_HOOK_METHOD = "k"
    internal const val SIG = "roam.hide_bottom(tabData.bottom)"

    /**
     * **生效面**钩点：`MainResourceManager#w(List<Tab>, int) -> List<l>`，全项目唯一的
     * 「底栏 Tab → 页面项」转换器。
     *
     * 取证（`D:\bilinp_tmp\smali9\tv\danmaku\bili\ui\main2\resource\`）：
     * - `MainResourceManager.smali:2371` `.method static w(Ljava/util/List;I)Ljava/util/List;`
     *   —— 方法体第一件事就是 `Collections.sort(p0, n)`，随后逐项 `new l` 并拷
     *   `Tab.tabId → l.a`、`Tab.name → l.b`…；
     * - 全 dex 只有两处调用：`a.smali:757`（`a#g()` 底栏读取，int=2）与
     *   `MainResourceManager.smali:410`（`S()` 首次装配，int=0）。
     *
     * 之所以不能在 `a#k` 之后改 `tabData.bottom`：`S()` 是**先转换、后调 `a#k`**，
     * 而 `a#g()` 用的是 `a#i()/j()` 从 `home_tab_v2.data` 重新解析出来的对象 —— 两处都晚一步。
     * 详见 `BottomBarFeature.installBottomConvert` 的 KDoc。
     */
    /**
     * **生效面**钩点（与上游 BiliRoaming 完全同一条路）：fastjson 的 `JSON.parseObject`。
     *
     * 上游取证（`逆向\哔哩哔哩\jadx-biliroaming\sources\biliroaming\C0155h0.java:2407-2435`）：
     * 版本表先用字符串锚点 **`"toJSON error"`** 在 dex 里找到 `JSON` 类，再按 `"parseObject"`
     * 取方法（未混淆时用 `parseObject`，混淆时退化为 `a`），hook 的形参是
     * `(String, Type, int, Feature[])`；回调 `C0012ab.afterHookedMethod` 里判
     * `result.getClass() == MainResourceManager$TabResponse` 后直接
     * `getObjectField(obj, "tabData") → "bottom" → removeIf(...)`。
     *
     * 为什么这条路能补上「宿主从磁盘缓存重建」的半边：`a#j()` 读 `home_tab_v2.data` 之后走的正是
     * `JSON.parseObject(text, MainResourceManager$TabResponse.class)` —— 解析出口是**同一个**，
     * 所以在解析后改对象，网络首次装配与磁盘缓存重建都会被覆盖。这也解释了我们的两个
     * 「看起来更精准」的钩点（`MainResourceManager#w` / `#I`）真机为什么一次都不命中：
     * 它们所在的装配路在 7.4.0 本机根本没被走（2026-10-19 实测，见阶段记录）。
     */
    internal const val HOST_JSON_CLASS = "com.alibaba.fastjson.JSON"
    internal const val HOST_JSON_METHOD = "parseObject"
    internal const val JSON_SIG = "roam.hide_bottom(JSON.parseObject)"

    /**
     * 上游同款类定位锚点：用**字符串**在 dex 里找 JSON 类，而不是写死类名
     * （`C0155h0.java:2409` `findMethodUsingString("toJSON error", …)` → 声明类 → `parseObject`）。
     * 本模块走 DexKit `usingStrings("toJSON error")` 拿到方法再取 `declaringClass`。
     */
    internal const val JSON_CLASS_ANCHOR = "toJSON error"
    internal const val JSON_ANCHOR_SIG = "roam.hide_bottom(JSON.class-by-anchor)"

    /** 解析结果的目标类型：只有它才做底栏过滤（其余 JSON 一律零开销放行）。 */
    internal const val HOST_TAB_RESPONSE_CLASS =
        "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabResponse"

    /**
     * 过滤点之二：`MainResourceManager#w(List<Tab>, int)`，全 dex 唯一的「底栏 Tab → 页面项」转换器
     * （`a#g()` 的 `w(bottom,2)`、`S()` 的 `w(bottom,0)`）。真机日志证明这条路确实被走过。
     */
    internal const val HOST_CONVERT_CLASS = "tv.danmaku.bili.ui.main2.resource.MainResourceManager"
    internal const val HOST_CONVERT_METHOD = "w"
    internal const val CONVERT_SIG = "roam.hide_bottom(MainResourceManager.w)"

    /**
     * 宿主自己把首页 tab 数据落盘的缓存文件名。
     *
     * 取证（`D:\bilinp_tmp\smali9\tv\danmaku\bili\ui\main2\resource\a.smali`）：
     * - `a#k(TabResponse)` 第 4~8 行：`new File(getFilesDir(), "home_tab_v2.data")` → 存在先删 →
     *   `FileUtils.writeStringToFile(file, JSON.toJSONString(response))`；
     * - `a#j()` 第 3~14 行：内存里没有 TabResponse 时 `readFileToString` 再
     *   `JSON.parseObject(text, MainResourceManager$TabResponse.class)`。
     *
     * ⇒ 这个文件就是**宿主自己的 tab 数据快照**，结构与内存对象一致（`tabData.bottom`）。
     * 设置页读它 = 与宿主同源，不需要猜任何 tabId 常量。
     *
     * ★ 为什么必须有这条退路（2026-10-19 用户反馈「需要展示的底栏项目点不开」的根因）：
     * 运行期捕获只发生在 `a#k` 被调用的那一瞬间（即真的收到一次 tab 响应）。宿主冷启动时
     * 大量情况下直接走 `a#j()` 从磁盘缓存恢复、根本不调 `k`（这也是上游「需要重启两次生效」
     * 的由来）⇒ 捕获列表为空 ⇒ 多选对话框没候选可列 ⇒ 用户看到的就是「点不开、设置不了」。
     */
    internal const val HOST_TAB_CACHE_FILE = "home_tab_v2.data"
    /** 缓存文件读取上限：正常只有几十 KB；超过 1 MiB 视为异常文件，不解析。 */
    internal const val MAX_CACHE_BYTES = 1 shl 20

    /**
     * 缓存 JSON 里 TabData 所在的键名 —— **不是** `tabData`。
     *
     * 2026-10-19 真机取证（`adb logcat`，文件 4539 字符）：
     * ```
     * W BiliNP : bottom candidates: cache unparsed -> chars=4539
     *            topKeys=[code, config, data, message, ttl] … bottom=absent
     * ```
     * 原因在反编译里写着：`MainResourceManager$TabResponse.tabData` 字段带
     * `@JSONField(name = "data")`（`MainResourceManager$TabResponse.smali` 中该字段的注解），
     * 父类 `com.bilibili.okretro.BaseResponse` 贡献 `code/message/ttl`，
     * `TabResponse.version` 的 JSON 名是 `ver`、`abTest` 是 `abtest`。
     * ⇒ 真实形状是 `{"code":0,"message":"0","ttl":1,"config":{…},
     * "data":{"bottom":[…],"top":[…],"tab":[…],"top_more":[…]}}`。
     * 首次实现按字段名猜成 `tabData` 因此在真机上解析出 0 项。
     */
    internal const val CACHE_FIELD_DATA = "data"

    internal const val FIELD_TAB_DATA = "tabData"
    internal const val FIELD_BOTTOM = "bottom"

    /** 顶部标签列表的字段名（`MainResourceManager$TabData.tab`，上游 `customizeHomeTab` 过滤的就是它）。 */
    internal const val FIELD_TOP_TABS = "tab"
    internal const val FIELD_TAB_ID = "tabId"
    internal const val FIELD_NAME = "name"
    internal const val FIELD_URI = "uri"

    /** 「我的」页的 uri 前缀（上游 `Y0.java:28` 同值）。 */
    internal const val MINE_URI_PREFIX = "bilibili://user_center/mine"

    /** 至少保留的底栏项数（上游设置页用文案约束，本模块用代码保证）。 */
    internal const val MIN_KEEP = 1

    /** 配置上限（与 `Prefs` 的字符串长度上限 1000 相容：32 项 × 32 字符足够）。 */
    internal const val MAX_ENTRIES = 32
    internal const val MAX_ENTRY_LEN = 32

    /**
     * 菜单入口标题。
     *
     * ★ 2026-10-19 用户定案（语义统一）：底栏与顶部标签**都按「勾选 = 隐藏」**处理，
     * 默认一个都不勾 = 全部显示。上游 `showing_bottom_items` 是白名单语义，本模块按用户要求
     * 反了过来 —— 这样两个多选项的行为一致，用户不用在两行之间切换思维。
     * 存储仍是隐藏集（`roam.hide_bottom_items`，勾选的项原样写入），运行期过滤与
     * `roam.drawer` 都直接吃这份集合，UI 层不再做取反。
     */
    internal const val TITLE_HIDE = "底栏项目管理"

    /** 旧名保留给文档/审计对照（上游就是「展示」语义），代码里不再使用。 */
    internal const val TITLE_SHOWING_UPSTREAM = "需要展示的底栏项目"
    internal const val BUTTON_OK = "保存"
    internal const val BUTTON_CANCEL = "取消"
    internal const val MSG_NO_CAPTURE =
        "没有读到首页底栏数据（读取顺序：运行期捕获 → 宿主缓存 $HOST_TAB_CACHE_FILE）：先打开一次首页，再回来配置"
    internal const val MSG_KEEP_ONE = "至少要保留一项底栏：不能全部勾选（本次未保存）"
    internal const val MSG_SAVED = "已保存，重启一次或切回首页后生效"
    internal const val MSG_DIALOG_FAILED = "打开配置框失败："

    /** 一项底栏（`id` = tabId，`name` = 中文名，`uri` = 跳转地址，用于「我的」识别）。 */
    internal data class BottomEntry(val id: String, val name: String, val uri: String = "")

    /**
     * 解析配置：按换行/逗号/顿号切分，去空白，过滤空串，逐项截断到 [MAX_ENTRY_LEN]，
     * 最多 [MAX_ENTRIES] 项。空白与 null 都返回空集合。
     */
    internal fun parseHidden(raw: String?): Set<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptySet()
        return text
            .split('\n', ',', '，', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.length > MAX_ENTRY_LEN) it.substring(0, MAX_ENTRY_LEN) else it }
            .take(MAX_ENTRIES)
            .toSet()
    }

    /** 自定义顺序：与隐藏项同一套分隔符口径，返回去重后的 tabId 序列。 */
    internal fun parseOrder(raw: String?): List<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        return text
            .split('\n', ',', '，', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_ENTRIES)
    }

    internal fun encodeOrder(ids: List<String>): String = ids.joinToString(",")

    /**
     * 从宿主的 tab 缓存文件内容（[HOST_TAB_CACHE_FILE]）解析底栏候选。
     *
     * 结构来源是宿主自己的序列化结果（`JSON.toJSONString(TabResponse)`，7.4.0 真机实测）：
     * ```
     * { "code":0, "message":"0", "ttl":1,
     *   "config": { … },
     *   "data": {                                  ← TabResponse.tabData（@JSONField(name="data")）
     *     "bottom":  [ { "tabId": "…", "name": "…", "uri": "…" }, … ],
     *     "top":     [ … ], "tab": [ … ], "top_more": [ … ]
     *   } }
     * ```
     * 字段名与 7.4.0 的同名 public 字段一致（`MainResourceManager$Tab`：
     * `tabId`/`name`/`uri` 均为 `String`）。也兼容 `tabData` 与根对象两种历史形状（见 [CACHE_FIELD_DATA]）。
     *
     * 纪律：
     * - **只取 `bottom`**，绝不把 `tab`/`top`/`top_more` 里的条目录进来（它们也是带 tabId 的对象，
     *   混进来等于让用户去隐藏顶部标签，语义错位）；
     * - 解析失败 / 文件结构变化一律返回空列表（宁可不给候选，也不给错候选），
     *   并用 [describeCache] 把结构打进日志，下一位排查的人不必再猜；
     * - 逐项去重（同 id 或同名），最多 [MAX_ENTRIES] 项，与配置上限一致。
     *
     * @return 按缓存里的原始顺序（宿主 tab 顺序）返回。
     */
    internal fun parseCandidates(json: String?): List<BottomEntry> {
        val text = json?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val root = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return emptyList()
        val arr = bottomArray(root) ?: return emptyList()
        val out = LinkedHashMap<String, BottomEntry>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val id = item.optString(FIELD_TAB_ID, "").trim()
            val name = item.optString(FIELD_NAME, "").trim()
            val uri = item.optString(FIELD_URI, "").trim()
            if (id.isEmpty() && name.isEmpty()) continue
            // 同名不同 id（皮肤/多语言）各算一项；id 为主键，缺 id 时退回 name。
            out.putIfAbsent(id.ifEmpty { name }, BottomEntry(id, name, uri))
            if (out.size >= MAX_ENTRIES) break
        }
        return out.values.toList()
    }

    /**
     * 从缓存根对象里取 `bottom` 数组：先按真实键 `data`，再兼容 `tabData`（字段名）与根对象。
     * 只认 `bottom`，不碰 `top`/`tab`/`top_more`。
     */
    private fun bottomArray(root: org.json.JSONObject): org.json.JSONArray? {
        val node = root.optJSONObject(CACHE_FIELD_DATA)
            ?: root.optJSONObject(FIELD_TAB_DATA)
            ?: root
        return node.optJSONArray(FIELD_BOTTOM)
    }

    /**
     * 缓存文件的**结构**诊断（只含键名与计数，不含任何 tab 名称 / uri / reportId，可进明文通道）。
     *
     * 真机上「文件在、候选却是 0」时，唯一能定位问题的就是这一行：
     * `bytes=4683 topKeys=[tabData] tabDataKeys=[bottom,tab,top,…] bottom=array:4`
     * vs `bottom=absent` / `bottom=not-array` / `parse=json-error`。
     * （2026-10-19 首次真机验证即靠它把"结构假设错了"这件事揪出来。）
     */
    internal fun describeCache(json: String?): String {
        val text = json?.trim().orEmpty()
        if (text.isEmpty()) return "empty"
        val root = runCatching { org.json.JSONObject(text) }.getOrNull()
            ?: return "parse=json-error chars=${text.length}"
        val node = root.optJSONObject(CACHE_FIELD_DATA)
            ?: root.optJSONObject(FIELD_TAB_DATA)
            ?: root
        val bottom = node.optJSONArray(FIELD_BOTTOM)
        val bottomDesc = when {
            bottom != null -> "array:${bottom.length()}"
            node.has(FIELD_BOTTOM) -> "not-array"
            else -> "absent"
        }
        val topKeys = root.keys().asSequence().take(8).toList()
        val nodeKeys = node.keys().asSequence().take(12).toList()
        return "chars=${text.length} topKeys=$topKeys nodeKeys=$nodeKeys bottom=$bottomDesc"
    }

    /**
     * 条目是否被隐藏。
     *
     * `tabId` 命中即算；`tabId` 为空、或该条目是用户新加的（`custom_`）时再按名字匹配。
     * 2026-12-12：旧配置里可能只存了名字，所以名字匹配保留，但不对新加项生效，
     * 避免同名误伤。
     */
    internal fun isHidden(entry: BottomEntry, hidden: Set<String>): Boolean {
        if (hidden.isEmpty()) return false
        if (entry.id.isNotEmpty() && hidden.contains(entry.id)) return true
        if (entry.id.startsWith("custom_")) return false
        return entry.name.isNotEmpty() && hidden.contains(entry.name)
    }

    /** 是否是指向「我的」页的底栏项（上游 `Y0.java:28` 的同一判据，见「移动我的页面到侧边栏」）。 */
    internal fun isMineEntry(entry: BottomEntry): Boolean =
        entry.uri.trim().startsWith(MINE_URI_PREFIX)

    /**
     * 是否**受保护**、不允许删除/替换的底栏项。
     *
     * ★ 2026-12-12 事故：用户把「我的」删掉后，模块菜单入口（挂在「我的」页）就再也进不去了。
     * 所以「我的」这一项在 UI 上禁用替换/删除，在数据层也强制保留 —— 双保险。
     */
    internal fun isProtected(entry: BottomEntry): Boolean =
        isMineEntry(entry) || entry.name.trim() == "我的"

    /**
     * 计算要**保留**的下标集合。
     *
     * 规则：不在隐藏配置里的全部保留；[drawer] 为真时额外移除「我的」项（见类注释）；
     * 受保护项（[isProtected]）**永远保留**；
     * 若一个都不剩（全被隐藏），保留第一项（[MIN_KEEP]），并把结果收敛成 `0 until total` 的子集。
     */
    internal fun plan(entries: List<BottomEntry>, hidden: Set<String>, drawer: Boolean = false): Set<Int> {
        if (entries.isEmpty()) return emptySet()
        val kept = entries.indices.filterTo(LinkedHashSet()) {
            // ★ 2026-12-12 审核 P2-6：drawer 是**用户显式选择**（把「我的」移到侧边栏），
            //   必须优先于 isProtected —— 否则 `isProtected ||` 会把「我的」永久留下，
            //   这个功能永远不可能生效（测试 `plan drops the mine entry only when drawer is on` 抓到）。
            //   isProtected 挡的是另一条路径：用户在隐藏列表里勾掉「我的」造成入口丢失。
            if (drawer && isMineEntry(entries[it])) false
            else isProtected(entries[it]) || !isHidden(entries[it], hidden)
        }
        if (kept.size >= MIN_KEEP) return kept
        return LinkedHashSet(listOf(0))
    }

    /** 序列化回配置串（换行分隔，保持传入顺序并去重）。 */
    internal fun serialize(values: Collection<String>): String =
        values.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_ENTRIES)
            .joinToString("\n")

    /**
     * 设置页摘要：当前底栏候选 + 已隐藏几项。
     * 只记数量与名称，不落任何 uri / reportId。
     */
    internal fun summary(raw: String?, captured: List<BottomEntry>, drawer: Boolean = false): String {
        val hidden = parseHidden(raw)
        val drawerTail = if (drawer) "；已开启「移动我的页面到侧边栏」（移除指向 $MINE_URI_PREFIX 的项）" else ""
        if (captured.isEmpty()) {
            return if (hidden.isEmpty()) {
                "还没读到当前底栏：先打开一次首页，再点这一行多选" +
                    "（读取顺序：运行期捕获 → 宿主缓存 $HOST_TAB_CACHE_FILE）$drawerTail"
            } else {
                "已隐藏 ${hidden.size} 项；还没读到当前底栏，先打开一次首页再回来多选$drawerTail"
            }
        }
        val names = captured.joinToString("、") { it.name.ifEmpty { it.id } }
        return "当前底栏 [${captured.size}] $names；已隐藏 ${hidden.size} 项$drawerTail"
    }

    /** 只记数量，不记具体名称/uri。 */
    internal fun describe(total: Int, hiddenCount: Int, kept: Int, drawer: Boolean = false): String =
        "bottom total=$total hidden=$hiddenCount kept=$kept drawer=${if (drawer) "on" else "off"}"
}
