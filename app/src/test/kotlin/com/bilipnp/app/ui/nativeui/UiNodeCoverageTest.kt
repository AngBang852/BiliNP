package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 「UiNode 每个节点必须被两套渲染器都认识」的防漏契约（2026-11-06）。
 *
 * ## 为什么必须有这个测试
 *
 * [UiNode] 是**唯一数据源**，但它有**两套渲染器**，改任何一边都不会在编译期发现另一边漏了：
 *
 * 1. 宿主内菜单：`UiRenderer.kt`（原生 View，`is UiNode.Xxx` 逐节点画）；
 * 2. 模块 App：`MenuBridge.kt` 把节点序列化成 JSON（`is UiNode.Xxx` → `type:"xxx"`），
 *    再由 `assets/webui/index.html` 按 `node.type` 分派。
 *
 * 2026-11-06 刚加的 [UiNode.Buttons] 就漏了第 2 条链路：`MenuBridge` 把它降级成
 * `type:"note"`（一行文字），App 端「按钮只有文字、点不了」，而原生菜单是真按钮。
 * sealed class 的 `when` 穷尽检查只救得了 Kotlin 的 `when`（MenuBridge），
 * 救不了 index.html 这种**按字符串分派**的 JS —— 所有用到新节点的地方都得人肉记得改。
 *
 * 本测试把「两边都要有分支」钉成断言：反射枚举 [UiNode] 的全部子类，
 * 逐个去两个渲染器源文件里找 `is UiNode.<Name>` 分支，漏了哪个渲染器就点名报哪个。
 * 以后再加节点类型，忘了任何一边测试就红，不用再等真机上发现。
 */
class UiNodeCoverageTest {

    /** 读 `app/src/main/kotlin` 下的源码文本（gradle 单测工作目录是模块目录 `app/`）。 */
    private fun readMainSource(relativeUnderKotlin: String): String {
        val candidates = listOf(
            File("src/main/kotlin/$relativeUnderKotlin"),
            File("app/src/main/kotlin/$relativeUnderKotlin"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("找不到源码文件 $relativeUnderKotlin，尝试过：\n" +
                candidates.joinToString("\n") { it.absolutePath })
        return file.readText()
    }

    /** [UiNode] 的全部子类名（新增节点自动纳入检查，无需改本测试）。 */
    private fun nodeNames(): List<String> {
        // 不用 kotlin-reflect：单测 classpath 里没有它，K 的 sealedSubclasses 会抛
        // KotlinReflectionNotSupportedError（首跑已实测）。改用 Java 反射取 UiNode
        // 的嵌套类，再过滤出真正的 UiNode 子类 —— 会混进 PreviewSpec 这类纯数据嵌套类。
        val names = UiNode::class.java.declaredClasses
            .filter { UiNode::class.java.isAssignableFrom(it) }
            .map { it.simpleName.orEmpty() }
            .filter { it.isNotEmpty() }
            .sorted()
        assertTrue("UiNode 反射不到任何子类，反射机制坏了", names.isNotEmpty())
        return names
    }

    @Test fun everyNodeHasANativeRendererBranch() {
        val renderer = readMainSource("com/bilipnp/app/ui/nativeui/UiRenderer.kt")
        val missing = nodeNames().filterNot { renderer.contains("is UiNode.$it") }
        assertTrue(
            "原生渲染器 UiRenderer.kt 漏了以下节点的分支（新节点必须两头都画）：\n" +
                missing.joinToString("\n") { "  - UiNode.$it" },
            missing.isEmpty(),
        )
    }

    @Test fun everyNodeHasAWebUiBridgeBranch() {
        val bridge = readMainSource("com/bilipnp/app/ui/webui/MenuBridge.kt")
        val missing = nodeNames().filterNot { bridge.contains("is UiNode.$it") }
        assertTrue(
            "WebUI 桥 MenuBridge.kt 漏了以下节点的序列化分支（漏了就会降级/丢弃，" +
                "模块 App 端看不到真控件）：\n" +
                missing.joinToString("\n") { "  - UiNode.$it" },
            missing.isEmpty(),
        )
    }
}
