package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义底栏的纯逻辑测试。
 *
 * 这里锁的是**策略**（怎么解析配置、怎么判定命中、怎么保证不全删），
 * 装钩层（`resource.a#k(TabResponse)` 的反射与列表删除）只有真机证据能覆盖 —— 见 `docs\阶段记录-2026-10-15.md`。
 */
class BottomBarPolicyTest {

    private fun entry(id: String, name: String, uri: String = "") = BottomBarPolicy.BottomEntry(id, name, uri)

    private val bottom = listOf(
        entry("home", "首页"),
        entry("dynamic", "动态"),
        entry("popular", "热门"),
        entry("mine", "我的"),
    )

    /** 带 uri 的底栏（宿主真实形状：`MainResourceManager$Tab.uri:String`）。 */
    private val bottomWithUri = listOf(
        entry("home", "首页", "bilibili://home"),
        entry("dynamic", "动态", "bilibili://dynamic"),
        entry("mine", "我的", "bilibili://user_center/mine"),
    )

    @Test
    fun `upstream key names are pinned`() {
        // 上游键名是审计取证用的，改名会让清单里的对照表失效。
        assertEquals("customize_bottom_bar", BottomBarPolicy.UPSTREAM_KEY)
        assertEquals("hided_bottom_items", BottomBarPolicy.UPSTREAM_HIDDEN_KEY)
        assertEquals("drawer", BottomBarPolicy.UPSTREAM_DRAWER_KEY)
    }

    @Test
    fun `host anchors are pinned`() {
        // 7.4.0 实测：smali9\...\ui\main2\resource\a.smali:311 的 static k(TabResponse)Z。
        assertEquals("tv.danmaku.bili.ui.main2.resource.a", BottomBarPolicy.HOST_HOOK_CLASS)
        assertEquals("k", BottomBarPolicy.HOST_HOOK_METHOD)
        assertEquals("roam.hide_bottom(tabData.bottom)", BottomBarPolicy.SIG)
        assertEquals("tabData", BottomBarPolicy.FIELD_TAB_DATA)
        assertEquals("bottom", BottomBarPolicy.FIELD_BOTTOM)
        assertEquals("tabId", BottomBarPolicy.FIELD_TAB_ID)
        assertEquals("name", BottomBarPolicy.FIELD_NAME)
        assertEquals("uri", BottomBarPolicy.FIELD_URI)
        // 与上游 Y0.java:28 同值，改这里等于改了「我的」项的判据。
        assertEquals("bilibili://user_center/mine", BottomBarPolicy.MINE_URI_PREFIX)
    }

    @Test
    fun `parse hidden splits on newline comma and separator marks`() {
        // 三种分隔符都要吃：菜单里写换行、手抄可能写逗号或顿号。
        val parsed = BottomBarPolicy.parseHidden("动态\n热门,我的、首页")
        assertEquals(setOf("动态", "热门", "我的", "首页"), parsed)
    }

    @Test
    fun `parse hidden trims and drops blanks`() {
        assertEquals(setOf("动态"), BottomBarPolicy.parseHidden("  动态 \n\n  ,，、 \n"))
        assertTrue(BottomBarPolicy.parseHidden(null).isEmpty())
        assertTrue(BottomBarPolicy.parseHidden("   ").isEmpty())
    }

    @Test
    fun `parse hidden caps entries and entry length`() {
        // 与 Prefs 的 1000 字符上限相容：32 项 × 32 字符足够，超出按下标截断。
        val many = (1..40).joinToString("\n") { "t$it" }
        assertEquals(BottomBarPolicy.MAX_ENTRIES, BottomBarPolicy.parseHidden(many).size)
        val long = "x".repeat(80)
        assertEquals(BottomBarPolicy.MAX_ENTRY_LEN, BottomBarPolicy.parseHidden(long).single().length)
    }

    @Test
    fun `is hidden matches tabId or name`() {
        val hidden = setOf("dynamic", "热门")
        assertTrue(BottomBarPolicy.isHidden(entry("dynamic", "动态"), hidden))
        assertTrue(BottomBarPolicy.isHidden(entry("popular", "热门"), hidden))
        assertFalse(BottomBarPolicy.isHidden(entry("mine", "我的"), hidden))
        // 空配置 = 一律不隐藏（默认关时零行为）。
        assertFalse(BottomBarPolicy.isHidden(entry("dynamic", "动态"), emptySet()))
    }

    @Test
    fun `is hidden ignores blank fields`() {
        // 宿主字段拿不到时留空串，不能因为配置里恰好有空串就命中。
        assertFalse(BottomBarPolicy.isHidden(entry("", ""), setOf("", "动态")))
        assertTrue(BottomBarPolicy.isHidden(entry("", "动态"), setOf("动态")))
    }

    @Test
    fun `plan keeps everything when nothing is hidden`() {
        assertEquals(setOf(0, 1, 2, 3), BottomBarPolicy.plan(bottom, emptySet()))
    }

    @Test
    fun `plan drops only the hidden entries`() {
        assertEquals(setOf(0, 2, 3), BottomBarPolicy.plan(bottom, setOf("动态")))
        assertEquals(setOf(0, 3), BottomBarPolicy.plan(bottom, setOf("动态", "热门")))
    }

    @Test
    fun `plan always keeps at least one entry`() {
        // 上游靠设置页文案约束「至少保留一个元素」；本模块在代码里硬保证（MIN_KEEP=1）。
        // 2026-12-12：全部勾掉时留下的是「我的」（index 3）—— `isProtected` 让「我的」永不删除
        // （用户把它删掉之后模块菜单入口就没了，见 `BottomBarPolicy.isProtected` 的事故注释）。
        assertEquals(setOf(3), BottomBarPolicy.plan(bottom, setOf("首页", "动态", "热门", "我的")))
        assertEquals(1, BottomBarPolicy.MIN_KEEP)
    }

    @Test
    fun `plan on empty list and single entry`() {
        assertTrue(BottomBarPolicy.plan(emptyList(), setOf("动态")).isEmpty())
        assertEquals(setOf(0), BottomBarPolicy.plan(listOf(entry("home", "首页")), emptySet()))
    }

    @Test
    fun `is mine entry matches only the mine uri prefix`() {
        // 上游 Y0.java:28 判据：uri.startsWith("bilibili://user_center/mine")。
        assertTrue(BottomBarPolicy.isMineEntry(entry("mine", "我的", "bilibili://user_center/mine")))
        assertTrue(BottomBarPolicy.isMineEntry(entry("mine", "我的", "  bilibili://user_center/mine?from=x")))
        assertFalse(BottomBarPolicy.isMineEntry(entry("home", "首页", "bilibili://home")))
        assertFalse(BottomBarPolicy.isMineEntry(entry("", "")))
        // 只按 uri 判，不看名字：改名的宿主/皮肤不会误判。
        assertFalse(BottomBarPolicy.isMineEntry(entry("mine", "我的", "")))
    }

    @Test
    fun `plan drops the mine entry only when drawer is on`() {
        // 默认（drawer=false）零行为：不动任何项。
        assertEquals(setOf(0, 1, 2), BottomBarPolicy.plan(bottomWithUri, emptySet(), drawer = false))
        // drawer=true：只移除「我的」项，其余原样。
        assertEquals(setOf(0, 1), BottomBarPolicy.plan(bottomWithUri, emptySet(), drawer = true))
        // 与隐藏配置叠加：两个条件独立生效。
        assertEquals(setOf(0), BottomBarPolicy.plan(bottomWithUri, setOf("动态"), drawer = true))
    }

    @Test
    fun `plan keeps one entry when drawer would remove everything`() {
        val onlyMine = listOf(entry("mine", "我的", "bilibili://user_center/mine"))
        assertEquals(setOf(0), BottomBarPolicy.plan(onlyMine, emptySet(), drawer = true))
    }

    @Test
    fun `serialize joins with newline and dedupes`() {
        assertEquals("dynamic\npopular", BottomBarPolicy.serialize(listOf("dynamic", " popular ", "dynamic")))
        assertEquals("", BottomBarPolicy.serialize(listOf("", "   ")))
    }

    @Test
    fun `summary reports counts and captured names`() {
        val noCapture = BottomBarPolicy.summary("", emptyList())
        // 空候选时必须说清两条来源与下一步（用户 2026-10-19 反馈「点不开」的文案依据）。
        assertTrue(noCapture.contains("还没读到当前底栏"))
        assertTrue(noCapture.contains(BottomBarPolicy.HOST_TAB_CACHE_FILE))
        assertTrue(noCapture.contains("先打开一次首页"))

        val configuredNoCapture = BottomBarPolicy.summary("动态", emptyList())
        assertTrue(configuredNoCapture.contains("已隐藏 1 项"))
        assertTrue(configuredNoCapture.contains("先打开一次首页"))

        val withCapture = BottomBarPolicy.summary("动态", bottom)
        assertTrue(withCapture.contains("已隐藏 1 项"))
        assertTrue(withCapture.contains("当前底栏 [4]"))
        assertTrue(withCapture.contains("动态"))
    }

    @Test
    fun `summary falls back to id when name is blank`() {
        val summary = BottomBarPolicy.summary("", listOf(entry("dynamic", "")))
        assertTrue(summary.contains("dynamic"))
    }

    @Test
    fun `describe counts only`() {
        // 日志里不出现底栏名称、uri、reportId。
        assertEquals("bottom total=4 hidden=1 kept=3 drawer=off", BottomBarPolicy.describe(4, 1, 3))
        assertEquals("bottom total=3 hidden=1 kept=2 drawer=on", BottomBarPolicy.describe(3, 1, 2, drawer = true))
        assertFalse(BottomBarPolicy.describe(4, 1, 3).contains("首页"))
    }

    @Test
    fun `summary mentions drawer state only when on`() {
        assertFalse(BottomBarPolicy.summary("", bottom).contains("移动我的页面到侧边栏"))
        val on = BottomBarPolicy.summary("", bottom, drawer = true)
        assertTrue(on.contains("移动我的页面到侧边栏"))
        assertTrue(on.contains(BottomBarPolicy.MINE_URI_PREFIX))
    }

    @Test
    fun `messages are user readable`() {
        assertTrue(BottomBarPolicy.MSG_NO_CAPTURE.contains("首页"))
        // 2026-10-19 语义统一（勾选=隐藏）：全勾会被拒绝，文案要说清「至少保留一项」。
        assertTrue(BottomBarPolicy.MSG_KEEP_ONE.contains("保留一项"))
        assertTrue(BottomBarPolicy.MSG_SAVED.contains("重启"))
        // 标题也统一成「隐藏」口径，并且不再出现「展示」字样（避免两行语义相反）。
        assertTrue(BottomBarPolicy.TITLE_HIDE.contains("底栏项目管理"))
        assertEquals("需要展示的底栏项目", BottomBarPolicy.TITLE_SHOWING_UPSTREAM)
    }

    @Test
    fun `hide semantics are direct now - no inversion`() {
        // 勾选=隐藏：勾中的项原样成为隐藏集，默认空集=全显示（用户 2026-10-19 定案）。
        val entries = BottomBarPolicy.parseCandidates(realCacheJson)
        assertTrue(BottomBarPolicy.plan(entries, BottomBarPolicy.parseHidden("")).size == entries.size)
        val hidden = BottomBarPolicy.parseHidden("dynamic\n我的Bo")
        // 2026-12-12：realCacheJson 的 index 2 是「我的」（uri 指向 user_center/mine），
        // `isProtected` 让它永远保留 —— 期望是 [0, 2] 而不是 [0]。
        assertEquals(setOf(0, 2), BottomBarPolicy.plan(entries, hidden))
    }

    // ---- 宿主 tab 缓存（home_tab_v2.data）解析：设置页候选的第二条来源 -------------

    private val cacheJson = """
        {"tabData":{
          "bottom":[
            {"tabId":"home","name":"首页","uri":"bilibili://root"},
            {"tabId":"dynamic","name":"动态","uri":"bilibili://root?bottom_tab_id=dynamic"},
            {"tabId":"mine","name":"我的","uri":"bilibili://user_center/mine"}
          ],
          "tab":[
            {"tabId":"live","name":"直播","uri":"bilibili://pgc/home"},
            {"tabId":"hottopic","name":"热门","uri":"bilibili://pegasus/hottopic"}
          ],
          "top":[
            {"tabId":"top_game","name":"游戏中心","uri":"bilibili://game_center/home"}
          ]
        }}
    """.trimIndent()

    @Test
    fun `parse candidates reads only tabData bottom`() {
        // 关键纪律：tab/top 里也是带 tabId 的对象，混进来等于让用户去隐藏顶部标签。
        val list = BottomBarPolicy.parseCandidates(cacheJson)
        assertEquals(listOf("home", "dynamic", "mine"), list.map { it.id })
        assertEquals(listOf("首页", "动态", "我的"), list.map { it.name })
        assertEquals("bilibili://user_center/mine", list.last().uri)
        assertFalse(list.any { it.id == "live" || it.id == "hottopic" || it.id == "top_game" })
    }

    /** 7.4.0 真机实测形状：外层是 `BaseResponse` 信封（code/message/ttl/config），TabData 在 `data` 下。 */
    private val realCacheJson = """
        {"code":0,"message":"0","ttl":1,
         "config":{"pos":1},
         "data":{
           "bottom":[
             {"tabId":"home","name":"首页","uri":"bilibili://root"},
             {"tabId":"dynamic","name":"动态","uri":"bilibili://root?bottom_tab_id=dynamic"},
             {"tabId":"我的Bo","name":"我的","uri":"bilibili://user_center/mine"}
           ],
           "top":[{"tabId":"hottopic","name":"热门","uri":"bilibili://pegasus/hottopic"}],
           "tab":[{"tabId":"live","name":"直播","uri":"bilibili://pgc/home"}],
           "top_more":[{"tabId":"game","name":"游戏中心","uri":"bilibili://game_center/home"}]
         }}
    """.trimIndent()

    @Test
    fun `parse candidates follows the real 7_4_0 envelope`() {
        // 2026-10-19 真机教训：字段名是 data 不是 tabData（TabResponse.tabData 带
        // @JSONField(name="data")）。按字段名猜会让设置页在真机上永远列不出候选。
        val list = BottomBarPolicy.parseCandidates(realCacheJson)
        assertEquals(listOf("home", "dynamic", "我的Bo"), list.map { it.id })
        assertFalse(list.any { it.id == "hottopic" || it.id == "live" || it.id == "game" })

        val desc = BottomBarPolicy.describeCache(realCacheJson)
        assertTrue(desc.contains("bottom=array:3"))
        assertTrue(desc.contains("topKeys=[code"))
        assertFalse(desc.contains("首页"))
    }

    @Test
    fun `parse candidates survives odd cache files`() {
        assertTrue(BottomBarPolicy.parseCandidates(null).isEmpty())
        assertTrue(BottomBarPolicy.parseCandidates("  ").isEmpty())
        assertTrue(BottomBarPolicy.parseCandidates("not json").isEmpty())
        // 没有 tabData 层时按根对象取（宿主若换序列化层级仍能工作）
        assertTrue(BottomBarPolicy.parseCandidates("""{"foo":1}""").isEmpty())
        // 没有 bottom 数组 = 空，不猜
        assertTrue(BottomBarPolicy.parseCandidates("""{"tabData":{"tab":[]}}""").isEmpty())
        // 空对象/缺字段的条目跳过
        assertEquals(
            listOf("home"),
            BottomBarPolicy.parseCandidates("""{"tabData":{"bottom":[{},"x",{"tabId":"home","name":"首页"}]}}""")
                .map { it.id },
        )
    }

    @Test
    fun `parse candidates dedupes and caps entries`() {
        val dup = """{"tabData":{"bottom":[
            {"tabId":"home","name":"首页"},
            {"tabId":"home","name":"首页"},
            {"name":"只有名字"}
        ]}}"""
        val list = BottomBarPolicy.parseCandidates(dup)
        assertEquals(2, list.size)
        assertEquals(listOf("home", ""), list.map { it.id })
        assertEquals("只有名字", list.last().name)

        val many = (1..40).joinToString(",") { """{"tabId":"t$it","name":"n$it"}""" }
        assertEquals(
            BottomBarPolicy.MAX_ENTRIES,
            BottomBarPolicy.parseCandidates("""{"tabData":{"bottom":[$many]}}""").size,
        )
    }

    @Test
    fun `parse candidates builds entries the runtime filter understands`() {
        // 缓存候选与运行期捕获必须同型：parseHidden 命中 id 或 name 都能过滤。
        val list = BottomBarPolicy.parseCandidates(cacheJson)
        val hidden = BottomBarPolicy.parseHidden("dynamic\n我的")
        // 「我的」（index 2）被 isProtected 强制保留，故只剩 0 与 2。
        assertEquals(setOf(0, 2), BottomBarPolicy.plan(list, hidden))
    }
}
