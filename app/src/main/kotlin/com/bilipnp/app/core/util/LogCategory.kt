package com.bilipnp.app.core.util

/**
 * 日志**分类**（2026-11-10 用户：「看看日志还需不需要优化分类更直观？」）。
 *
 * 现状问题：日志页每条只有「级别色块 + tag + 时间」，`tag` 是模块内部叫法
 * （`roam` / `adblock` / `unlock.proxy` / `gate` …），用户看不出「这条是干嘛的」。
 * 一个页面上 `sponsor` 的轮询日志能刷几十条，把真正关心的 `unlock` 挤没。
 *
 * 这里把内部 tag 收敛成 **8 个面向功能的分类**，页面据此
 * ① 每条前面显示分类胶囊，② 顶部提供分类筛选。
 *
 * 分类是**纯函数映射**，不依赖 Android，可单测。
 */
internal object LogCategory {

    /** 一个分类：稳定 key + 显示名 + 颜色（ARGB）。 */
    data class Def(val key: String, val label: String, val color: Int)

    // 颜色只用于分类胶囊的底色，级别仍由左侧字母色块表达，两者不打架。
    private val DEFS = linkedMapOf(
        "entry" to Def("entry", "菜单", 0xFF6C7A89.toInt()),
        "ui" to Def("ui", "界面", 0xFF5B8DEF.toInt()),
        "roam" to Def("roam", "漫游", 0xFF2FA36B.toInt()),
        "unlock" to Def("unlock", "解锁", 0xFFD98324.toInt()),
        "adblock" to Def("adblock", "净化", 0xFF8E6CD1.toInt()),
        "sponsor" to Def("sponsor", "空降", 0xFFD1567A.toInt()),
        "compat" to Def("compat", "兼容", 0xFF3AA6A6.toInt()),
        "core" to Def("core", "内核", 0xFF7A7A7A.toInt()),
        "legacy" to Def("legacy", "旧记录", 0xFF9E9E9E.toInt()),
    )

    /** 供页面初始化的分类清单（顺序即显示顺序）。 */
    val all: List<Def> get() = DEFS.values.toList()

    /**
     * 内部 tag → 分类。
     *
     * 映射原则：**按用户能理解的功能分组**，不按代码目录。
     * 认不出的 tag 一律归 `core`（而不是丢弃）—— 宁可粗一点，也不能让日志消失。
     */
    fun of(tag: String?): Def {
        val t = tag?.trim()?.lowercase().orEmpty()
        val key = when {
            t.isEmpty() -> "legacy"
            t == "crash" -> "core"
            // 菜单 / 页面结构
            t == "entry" -> "entry"
            t == "webui" || t == "ui" -> "ui"
            // 功能域
            t == "roam" || t == "quality" -> "roam"
            t.startsWith("unlock") -> "unlock"
            t == "adblock" -> "adblock"
            t == "sponsor" -> "sponsor"
            t == "compat" -> "compat"
            // 框架层：装钩、解析锚点、生命周期、配置、门禁、解析器
            t == "gate" || t == "hook" || t == "resolve" ||
                t == "lifecycle" || t == "config" || t == "parse" -> "core"
            else -> "core"
        }
        return DEFS[key] ?: DEFS.getValue("core")
    }
}
