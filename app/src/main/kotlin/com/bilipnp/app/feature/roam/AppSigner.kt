package com.bilipnp.app.feature.roam

import com.bilipnp.app.feature.compat.CompatReflect

/**
 * 调用**宿主自己的**签名实现给 query 签名（批次21 新增）。
 *
 * 上游 `utils/KtUtils.kt:234-246 signQuery(...)` → `Utils.java:238 signQuery(Map)`，而 `Utils.signQuery`
 * 与 `Utils.getAppKey()` 在源码里都是空的 `@Keep` 桩 —— 真正的实现由 ReVanced patcher 在编译期
 * 从宿主里**抄过去**。所以上游从来不带 appkey/appsec 常量，它一直用的是宿主的签名能力。
 *
 * 本模块做同一件事，但用运行期反射：
 * - `com.bilibili.nativelibrary.LibBili#signQuery(java.util.Map)` 是**公开静态**方法
 *   （7.4.0 classes4.dex 实测 `0x9`），返回 `com.bilibili.nativelibrary.SignedQuery`；
 * - `SignedQuery#toString()` 就是可直接拼进 URL 的已签名 query（含 appkey/ts/sign 与 URL 编码）。
 *
 * 于是「需要 appkey 签名才能做的事」（直播默认原画、修复 UP 主空间、泰区进度上报）在 7.4.0 上
 * 重新变成可做项 —— 只要 [sign] 返回非空。任何一步取不到都返回 null，调用方据此记 MISSED，
 * 绝不抛异常，也绝不把不签名的 URL 递给宿主（宿主服务端会直接拒）。
 */
internal object AppSigner {

    /** 宿主签名类（classes4.dex）。 */
    internal const val LIB_BILI = "com.bilibili.nativelibrary.LibBili"

    /** 公开静态入口：`public static SignedQuery signQuery(Map params)`。 */
    private const val METHOD_SIGN = "signQuery"

    /** `SignedQuery#toString()` 返回已签名 query。 */
    private const val METHOD_TO_STRING = "toString"

    /** 一次签名尝试的结果：成功给出已签名 query，失败给出不能签的原因（供 HookRegistry 记账）。 */
    internal data class Signed(val query: String?, val reason: String)

    /**
     * 给 [params] 签名。
     *
     * 传进来的表**不要**带 `ts` / `sign` / `appkey` —— 宿主签名入口自己会补 ts 与 sign，
     * 带了反而重复。`qn` 这类业务参数按需塞。
     */
    internal fun sign(cl: ClassLoader, params: Map<String, String>): Signed {
        val cls = runCatching { Class.forName(LIB_BILI, false, cl) }.getOrNull()
            ?: return Signed(null, "$LIB_BILI not found on host")
        // 三个重载：signQuery(Map) / signQuery(Map,II) / signQuery(Map,[B)；按参数个数 1 取到唯一那个。
        val method = CompatReflect.findMethod(cls, METHOD_SIGN, 1)
            ?: return Signed(null, "$LIB_BILI#$METHOD_SIGN(Map) not resolvable")
        val sorted = java.util.TreeMap<String, String>(params)
        val signedQuery = runCatching { method.invoke(null, sorted) }.getOrNull()
            ?: return Signed(null, "$LIB_BILI#$METHOD_SIGN threw (params=${params.size})")
        val query = CompatReflect.callMethod(signedQuery, METHOD_TO_STRING) as? String
        return if (query.isNullOrBlank()) {
            Signed(null, "$METHOD_TO_STRING returned blank")
        } else {
            Signed(query, "signed ${params.size} params")
        }
    }

    /** 宿主 appkey（只为日志/自证用；拿不到不算失败）。 */
    internal fun appKey(cl: ClassLoader): String? = runCatching {
        val cls = Class.forName(LIB_BILI, false, cl)
        CompatReflect.callStatic(cls, "getAppKey") as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }
}
