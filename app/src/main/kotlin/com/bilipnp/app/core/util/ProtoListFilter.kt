package com.bilipnp.app.core.util

import java.lang.reflect.Method

/**
 * protobuf-lite 消息的「新建列表过滤」通用工具（原 AdblockFeature 内部实现抽出共享）。
 *
 * 语义不变（2026-10-13 从评论过滤落地时固化）：
 * - 过滤**永远新建列表**，绝不 in-place 修改宿主集合（验收 HIGH-5 前例）；
 * - 无命中时返回 null =「无需替换」，调用方回退原结果；
 * - 判定失败按「不过滤」处理（宁漏勿误杀）；
 * - lite 契约：重建走 `msg.toBuilder().clearX().addAllX(filtered).build()`，
 *   builder 方法按名字 + 参数个数反射查找。
 */
object ProtoListFilter {

    /** 新建列表过滤；无命中返回 null（表示"无需替换"）。 */
    inline fun filterList(source: List<*>, crossinline isDrop: (Any?) -> Boolean): List<Any?>? {
        var out: ArrayList<Any?>? = null
        for (i in source.indices) {
            val item = source[i]
            val remove = runCatching { isDrop(item) }.getOrDefault(false)
            if (remove) {
                if (out == null) {
                    out = ArrayList<Any?>(source.size)
                    for (j in 0 until i) out += source[j]
                }
            } else if (out != null) {
                out += item
            }
        }
        return out
    }

    /**
     * protobuf-lite 消息的列表字段过滤：
     * `msg.listGetter()` 过滤后如有变化，经
     * `msg.toBuilder().clearX().addAllX(filtered).build()` 重建（lite 契约）。
     * 任何一步失败返回 null =「无需替换 / 回退原结果」，绝不动宿主原集合。
     */
    inline fun refilterProtoList(
        msg: Any,
        listGetter: Method,
        clearName: String,
        addAllName: String,
        crossinline isDrop: (Any?) -> Boolean,
    ): Any? {
        val list = runCatching { listGetter.invoke(msg) as? List<*> }.getOrNull() ?: return null
        val filtered = filterList(list, isDrop) ?: return null
        return runCatching {
            val builder = msg.javaClass.getMethod("toBuilder").invoke(msg)!!
            builder.javaClass.methods.firstOrNull { it.name == clearName && it.parameterCount == 0 }
                ?.invoke(builder)
            builder.javaClass.methods.firstOrNull { it.name == addAllName && it.parameterCount == 1 }
                ?.invoke(builder, filtered)
            builder.javaClass.getMethod("build").invoke(builder)
        }.getOrNull()
    }
}
