package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AB 配置面：布尔定型层 [AbConfigFeature.boolTargets] 的**形状判定**。
 *
 * 为什么值得单测：这一层的靶子是 `(Ljava/lang/String;Ljava/lang/Boolean;)Ljava/lang/Boolean;`，
 * 它有两个「手一抖就全空」的坑 ——
 *
 * 1. Kotlin 把**非空** `Boolean` 形参/返回值编译成基本类型 `Z`，只有 `Boolean?` 才是装箱
 *    `Ljava/lang/Boolean;`。上游指纹要的是装箱，写成非空就一个都不命中（而且是静默不命中）；
 * 2. 判定放宽到「名字 + 参数个数」会命中 `get(String,String)String` 这类字符串取值器，
 *    把布尔定值塞进字符串读取点 —— 那是会崩宿主逻辑的方向。
 *
 * 合成类把这两个坑都钉住：命中一个（`h`）、继承一个（`inherited`）、其余形状全部必须在
 * 结果里**不存在**。
 */
class AbConfigFeatureTest {

    // ---- 合成宿主（形状由编译器决定，正是要验证的部分）---------------------------

    @Suppress("unused", "UNUSED_PARAMETER")
    private open class BaseSource {
        fun inherited(key: String, def: Boolean?): Boolean? = def
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private class FakeSource : BaseSource() {
        /** 唯一命中形状：装箱进、装箱出。 */
        fun h(key: String, def: Boolean?): Boolean? = def

        /** 非空返回 ⇒ 编译成 `Z`（基本类型），不命中。 */
        fun jPrimitiveReturn(key: String, def: Boolean?): Boolean = def ?: false

        /** 非空形参 ⇒ 编译成 `Z`，不命中。 */
        fun kPrimitiveParam(key: String, def: Boolean): Boolean? = def

        /** 首参不是 String，不命中。 */
        fun lIntFirst(index: Int, def: Boolean?): Boolean? = def

        /** 三个形参，不命中。 */
        fun mThreeParams(key: String, def: Boolean?, extra: Any?): Boolean? = def

        /** 字符串取值器：宽松匹配最容易误命中的那种，不命中。 */
        fun nStringGetter(key: String, def: String?): String? = def
    }

    @Suppress("unused", "UNUSED_PARAMETER")
    private class WithCompanion {
        companion object {
            /** `@JvmStatic` ⇒ 生成的是静态方法，不命中（静态方法没有 this，挂不了实例取值）。 */
            @JvmStatic
            fun pStatic(key: String, def: Boolean?): Boolean? = def
        }
    }

    @Suppress("unused")
    private abstract class AbstractSource {
        abstract fun q(key: String, def: Boolean?): Boolean?
    }

    @Suppress("unused")
    private interface SourceInterface {
        fun r(key: String, def: Boolean?): Boolean?
    }

    // ---- 断言 --------------------------------------------------------------------

    @Test
    fun `matches boxed boolean getters and walks the superclass chain`() {
        val targets = AbConfigFeature.boolTargets(FakeSource::class.java)
        assertEquals("命中数", 2, targets.size)
        assertEquals("命中方法名", setOf("h", "inherited"), targets.map { it.name }.toSet())
        // 继承来的那份必须报**声明类**：挂父类那份才能覆盖全部子类实例。
        val inherited = targets.single { it.name == "inherited" }
        assertEquals(BaseSource::class.java, inherited.declaringClass)
        // 命中项的形状必须逐位是装箱 `(String, Boolean) -> Boolean`（编译器的选择即被测对象）。
        for (t in targets) {
            assertEquals(String::class.java, t.parameterTypes[0])
            assertEquals(java.lang.Boolean::class.java, t.parameterTypes[1])
            assertEquals(java.lang.Boolean::class.java, t.returnType)
        }
    }

    @Test
    fun `skips primitive shaped getters`() {
        val names = AbConfigFeature.boolTargets(FakeSource::class.java).map { it.name }.toSet()
        assertFalse("基本类型返回不得命中", names.contains("jPrimitiveReturn"))
        assertFalse("基本类型形参不得命中", names.contains("kPrimitiveParam"))
    }

    @Test
    fun `skips other signatures`() {
        val names = AbConfigFeature.boolTargets(FakeSource::class.java).map { it.name }.toSet()
        assertFalse(names.contains("lIntFirst"))
        assertFalse(names.contains("mThreeParams"))
        assertFalse("字符串取值器绝不能被布尔层命中", names.contains("nStringGetter"))
    }

    @Test
    fun `skips static methods`() {
        assertTrue(AbConfigFeature.boolTargets(WithCompanion::class.java).isEmpty())
    }

    @Test
    fun `skips abstract declarations`() {
        assertTrue(AbConfigFeature.boolTargets(AbstractSource::class.java).isEmpty())
        assertTrue(AbConfigFeature.boolTargets(SourceInterface::class.java).isEmpty())
    }
}
