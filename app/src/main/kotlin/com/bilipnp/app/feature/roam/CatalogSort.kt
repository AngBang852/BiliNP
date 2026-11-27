package com.bilipnp.app.feature.roam

/**
 * 列表排序（2026-11-11 用户：
 * 「收藏集卡面和本地装扮库要加排序方式」）。
 *
 * 两个列表（本地装扮库 / 收藏集卡面）共用同一套排序档位，
 * 存在各自的 int 键里（`roam.skinlib_sort` / `roam.dcard_sort`）。
 *
 * 纯函数、不依赖 Android，可单测（`CatalogSortTest`）。
 */
internal object CatalogSort {

    /** 档位文案（顺序 = 取值）。 */
    val LABELS = arrayOf(
        "名称 A→Z",
        "名称 Z→A",
        "编号 小→大",
        "编号 大→小",
    )

    /** 取值（与 [LABELS] 一一对应）。 */
    val VALUES = arrayOf("name_asc", "name_desc", "id_asc", "id_desc")

    fun labelOf(index: Int): String = LABELS.getOrElse(index) { LABELS[0] }

    fun valueOf(index: Int): String = VALUES.getOrElse(index) { VALUES[0] }

    fun indexOfValue(value: String): Int {
        val i = VALUES.indexOf(value)
        return if (i >= 0) i else 0
    }

    /**
     * 排一次序。
     *
     * ★ 2026-11-12：`Collator.getInstance` 每次调用都要建表（几十毫秒），
     * 而列表页每次渲染都会排一遍 —— 缓存一个实例，菜单明显变快。
     * 中文名用 `Collator` 排（拼音序），直接 `compareTo` 会按码点排、看着像乱序。
     * 同名时按 id 兜底，保证顺序稳定（否则每次刷新条目会跳）。
     */
    fun <T> sort(items: List<T>, value: String, id: (T) -> Long, name: (T) -> String): List<T> {
        val collator = CollatorHolder.INSTANCE
        val byName = Comparator<T> { a, b ->
            val c = collator.compare(name(a), name(b))
            if (c != 0) c else id(a).compareTo(id(b))
        }
        return when (value) {
            "name_desc" -> items.sortedWith(byName.reversed())
            "id_asc" -> items.sortedWith(compareBy(id))
            "id_desc" -> items.sortedWith(compareByDescending(id))
            else -> items.sortedWith(byName)
        }
    }

    private object CollatorHolder {
        val INSTANCE: java.text.Collator =
            java.text.Collator.getInstance(java.util.Locale.CHINA)
    }
}