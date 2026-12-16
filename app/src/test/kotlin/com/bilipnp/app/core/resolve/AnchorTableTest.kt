package com.bilipnp.app.core.resolve

import com.bilipnp.app.core.framework.HookRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 锚点表的**生成一致性**单测（2026-12-16）。
 *
 * ## 为什么要这条测试
 *
 * `GeneratedAnchors.kt` 是生成文件，唯一真相源是 `anchors/anchors.json`。
 * 但生成器（`tools/gen_anchors.py`）一度从仓库里消失，于是「改 JSON 忘了重新
 * 生成」和「手改生成文件」这两种漂移**没有任何检查能发现** —— 直到某天装钩
 * 少了一条、日志里静默漏了一个 site。
 *
 * 本测试把这条链焊死：**磁盘上的 JSON 必须与编译进 APK 的表逐字段一致**。
 * 漂了就红，谁也不用靠记性。
 *
 * ## 为什么可以在 JVM 里读到 JSON
 *
 * Gradle 的 test workingDir 是模块目录（`app/`），所以 `../anchors/anchors.json`
 * 就是仓库里的真相源。文件不在（比如把 app/ 单独拷出去编译）时整条测试 skip，
 * 不用失败制造噪声 —— 这不是「数据坏了」，是「上下文不全」。
 */
class AnchorTableTest {

    private fun anchorsJson(): JSONObject {
        // Gradle 的 test workingDir 是模块目录（`app/`），但 `run-junit.bat` 可能从
        // 仓库根启动 —— 两个位置都试，找不到才 skip。
        val candidates = listOf("../anchors/anchors.json", "anchors/anchors.json")
        val f = candidates.map { File(it) }.firstOrNull { it.isFile }
        assumeTrue("anchors/anchors.json not reachable from ${File(".").absolutePath}", f != null)
        return JSONObject(f!!.readText(Charsets.UTF_8))
    }

    @Test
    fun `generated table matches anchors json`() {
        val doc = anchorsJson()
        val anchors = doc.getJSONArray("anchors")
        assertEquals(
            "生成表条数与 anchors.json 不一致（跑 python tools/gen_anchors.py）",
            anchors.length(), GeneratedAnchors.ALL.size,
        )
        assertEquals(
            "SPEC_VERSION 与 anchors.json 的 specVersion 不一致",
            doc.getInt("specVersion"), GeneratedAnchors.SPEC_VERSION,
        )

        for (i in 0 until anchors.length()) {
            val a = anchors.getJSONObject(i)
            val spec = GeneratedAnchors.ALL[i]
            val where = "anchors[$i] id=${a.getString("id")}"
            assertEquals("$where: id 顺序/内容与生成表不一致", a.getString("id"), spec.id)
            assertEquals("$where: feature", a.getString("feature"), spec.feature)
            assertEquals("$where: site", a.getInt("site"), spec.site)
            assertEquals("$where: kind", a.getString("kind"), spec.kind.name)
            assertEquals("$where: critical", a.optBoolean("critical", false), spec.critical)

            val cands = a.getJSONArray("candidates")
            assertEquals("$where: 候选条数", cands.length(), spec.candidates.size)
            for (j in 0 until cands.length()) {
                val c = cands.getJSONObject(j)
                val got = spec.candidates[j]
                val cw = "$where candidates[$j]"
                assertEquals("$cw: className", c.getString("className"), got.className)
                assertEquals("$cw: method", c.optString("method", ""), got.method ?: "")
                assertEquals(
                    "$cw: paramCount",
                    if (c.has("paramCount")) c.getInt("paramCount") else null,
                    got.paramCount,
                )
                assertEquals("$cw: returnType", c.optString("returnType", ""), got.returnType ?: "")
                assertEquals(
                    "$cw: isStatic",
                    if (c.has("isStatic")) c.getBoolean("isStatic") else null,
                    got.isStatic,
                )
                val ptypes = c.optJSONArray("paramTypes")
                if (ptypes == null) {
                    assertEquals("$cw: paramTypes", null, got.paramTypes)
                } else {
                    val want = (0 until ptypes.length()).map { ptypes.getString(it) }
                    assertEquals("$cw: paramTypes", want, got.paramTypes)
                }
                assertEquals("$cw: note", c.optString("note", ""), got.note)
            }
        }
    }

    @Test
    fun `ids are globally unique`() {
        val ids = GeneratedAnchors.ALL.map { it.id }
        val dup = ids.groupingBy { it }.eachCount().filterValues { it > 1 }
        assertTrue("重复的锚点 id: $dup", dup.isEmpty())
    }

    @Test
    fun `features are all registered`() {
        // 生成器把 feature 硬编码在 tools/gen_anchors.py 的 FEATURES 里（它不能
        // import 业务代码）。两边一旦漂了，锚点会挂到一个 HookRegistry 不认识的
        // feature 上 —— 那种 feature 永远不会进 capability 报告，等于静默消失。
        val known = HookRegistry.ALL_FEATURES
        for (spec in GeneratedAnchors.ALL) {
            assertTrue(
                "锚点 ${spec.id} 的 feature '${spec.feature}' 不在 HookRegistry.ALL_FEATURES=$known",
                spec.feature in known,
            )
        }
    }

    @Test
    fun `every candidate is usable`() {
        for (spec in GeneratedAnchors.ALL) {
            assertTrue("锚点 ${spec.id} 没有候选", spec.candidates.isNotEmpty())
            for ((i, c) in spec.candidates.withIndex()) {
                assertTrue("${spec.id}#$i className 为空", c.className.isNotBlank())
                assertTrue("${spec.id}#$i className 不该带 L; 描述符", !c.className.startsWith("L"))
                assertTrue("${spec.id}#$i className 不该带斜杠", !c.className.contains('/'))
                if (spec.kind == AnchorSpec.Kind.METHOD) {
                    assertTrue("${spec.id}#$i METHOD 型候选缺 method", !c.method.isNullOrBlank())
                }
                val pt = c.paramTypes
                if (pt != null && c.paramCount != null) {
                    assertEquals("${spec.id}#$i paramTypes 条数与 paramCount 不一致", c.paramCount, pt.size)
                }
            }
        }
    }

    @Test
    fun `lookup by id works`() {
        for (spec in GeneratedAnchors.ALL) {
            assertEquals(spec.id, GeneratedAnchors.get(spec.id)?.id)
        }
        assertEquals(null, GeneratedAnchors.get("no.such.anchor"))
        // of(feature) 必须与 ALL 的过滤结果一致（菜单按 feature 分组展示）。
        for (f in HookRegistry.ALL_FEATURES) {
            assertEquals(
                GeneratedAnchors.ALL.filter { it.feature == f }.map { it.id },
                GeneratedAnchors.of(f).map { it.id },
            )
        }
    }
}
