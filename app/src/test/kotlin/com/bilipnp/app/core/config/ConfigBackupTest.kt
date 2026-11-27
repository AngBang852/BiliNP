package com.bilipnp.app.core.config

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次6 · E 区「备份和还原 / 导出配置 / 导入配置」的纯逻辑单测。
 *
 * 覆盖点刻意压在**拒绝路径**上：导入是唯一一个"外部数据直接改配置"的入口，
 * 放行规则写错一次就是静默改坏用户配置。全部路径都能在无设备环境下判定。
 */
class ConfigBackupTest {

    private val now = 1760456789012L

    // ---------------------------------------------------------------- 导出

    @Test
    fun export_writesMetaAndCount() {
        val d = ConfigBackup.export(
            linkedMapOf(Prefs.K_MASTER to true, Prefs.K_FEAT_ROAM to false),
            now, "1.0",
        )
        assertEquals(2, d.count)
        assertTrue(d.skipped.isEmpty())

        val root = JSONObject(d.json)
        assertEquals(ConfigBackup.FORMAT, root.getString("format"))
        assertEquals(ConfigBackup.SCHEMA, root.getInt("schema"))
        assertEquals(now, root.getLong("exportedAt"))
        assertEquals("1.0", root.getString("module"))
        assertEquals(2, root.getInt("count"))

        val values = root.getJSONObject("values")
        // 键按字典序：备份文件要能被 diff
        assertEquals(
            listOf(Prefs.K_FEAT_ROAM, Prefs.K_MASTER).sorted(),
            values.keys().asSequence().toList(),
        )
        assertTrue(values.getBoolean(Prefs.K_MASTER))
        assertFalse(values.getBoolean(Prefs.K_FEAT_ROAM))
    }

    @Test
    fun export_skipsNonScalarValues() {
        val d = ConfigBackup.export(
            mapOf(Prefs.K_MASTER to true, "roam.fake_set" to setOf("a", "b")),
            now, "1.0",
        )
        assertEquals(1, d.count)
        assertEquals(listOf("roam.fake_set"), d.skipped)
        assertTrue(ConfigBackup.describe(d).contains("跳过 1 项"))
    }

    @Test
    fun encode_allowsFourScalarsOnly() {
        assertEquals(true, ConfigBackup.encode(true))
        assertEquals("s", ConfigBackup.encode("s"))
        assertEquals(3, ConfigBackup.encode(3))
        assertEquals(4L, ConfigBackup.encode(4L))
        assertNull(ConfigBackup.encode(null))
        assertNull(ConfigBackup.encode(setOf("a")))
        assertNull(ConfigBackup.encode(listOf(1)))
        assertNull(ConfigBackup.encode(1.5))
    }

    @Test
    fun describe_plainWhenNothingSkipped() {
        assertEquals("已导出 2 项", ConfigBackup.describe(ConfigBackup.Dump("{}", 2, emptyList())))
    }

    // ---------------------------------------------------------------- 解析：整体拒绝

    @Test
    fun parse_rejectsNonJson() {
        val p = ConfigBackup.parse("{ this is not json")
        assertFalse(p.ok)
        assertTrue(p.error!!.startsWith("不是合法 JSON"))
        assertTrue(p.values.isEmpty())
    }

    @Test
    fun parse_rejectsForeignFormat() {
        val p = ConfigBackup.parse("""{"format":"other-tool","schema":1,"values":{}}""")
        assertFalse(p.ok)
        assertTrue(p.error!!.contains("格式标识不匹配"))
    }

    @Test
    fun parse_rejectsMissingSchema() {
        val p = ConfigBackup.parse("""{"format":"${ConfigBackup.FORMAT}","values":{}}""")
        assertFalse(p.ok)
        assertTrue(p.error!!.contains("schema"))
    }

    @Test
    fun parse_rejectsNewerSchema() {
        // ★ 2026-10-30：SCHEMA 已升到 2（备份含 appearance 段），旧断言写死 2 会变成「本版本」。
        //   改成 SCHEMA + 1 —— 断言的是「比当前版本更新」，与具体版本号解耦。
        val newer = ConfigBackup.SCHEMA + 1
        val p = ConfigBackup.parse("""{"format":"${ConfigBackup.FORMAT}","schema":$newer,"values":{}}""")
        assertFalse(p.ok)
        assertEquals(newer, p.schema)
        assertTrue(p.error!!.contains("更新版本"))
    }

    @Test
    fun parse_rejectsMissingValues() {
        val p = ConfigBackup.parse("""{"format":"${ConfigBackup.FORMAT}","schema":1}""")
        assertFalse(p.ok)
        assertTrue(p.error!!.contains("values"))
    }

    // ---------------------------------------------------------------- 解析：逐键放行

    @Test
    fun parse_roundTripsOwnExport() {
        val json = ConfigBackup.export(
            mapOf(Prefs.K_MASTER to true, Prefs.K_FEAT_ROAM to false), now, "1.0",
        ).json
        val p = ConfigBackup.parse(json)
        assertTrue(p.ok)
        assertEquals(ConfigBackup.SCHEMA, p.schema)
        assertEquals(true, p.values[Prefs.K_MASTER])
        assertEquals(false, p.values[Prefs.K_FEAT_ROAM])
        assertTrue(p.skipped.isEmpty())
    }

    @Test
    fun parse_dropsUnknownAndPathLikeKeys() {
        val json = """
        {"format":"${ConfigBackup.FORMAT}","schema":1,"values":{
          "no.such.key": true,
          "roam.export.path": "/sdcard/x",
          "roam.enable_av": true,
          "${Prefs.K_MASTER}": true }}
        """
        val p = ConfigBackup.parse(json)
        assertTrue(p.ok)
        assertEquals(setOf(Prefs.K_MASTER, "roam.enable_av"), p.values.keys)
        assertEquals(listOf("no.such.key", "roam.export.path"), p.skipped)
    }

    @Test
    fun parse_dropsArraysAndOutOfDomainValues() {
        val json = """
        {"format":"${ConfigBackup.FORMAT}","schema":1,"values":{
          "roam.enable_av": true,
          "roam.hidden_items": ["a","b"],
          "roam.long_note": "${"x".repeat(256 * 1024 + 1)}" }}
        """
        val p = ConfigBackup.parse(json)
        assertTrue(p.ok)
        assertEquals(setOf("roam.enable_av"), p.values.keys)
        assertEquals(listOf("roam.hidden_items", "roam.long_note"), p.skipped)
    }

    @Test
    fun legacyReaderPreservesValuesAtItsDocumentedLimit() {
        // The legacy codec delegates to Prefs.withinDomain (256 Ki characters). The R2 SAF codec
        // separately rejects free-form external text, independent of size; see MenuBackupCodecTest.
        for (n in listOf(1200, 256 * 1024)) {
            val value = "x".repeat(n)
            val json = JSONObject().put("format",ConfigBackup.FORMAT).put("schema",1)
                .put("values", JSONObject().put("roam.long_note", value)).toString()
            val parsed = ConfigBackup.parse(json)
            assertTrue(parsed.ok); assertEquals(value,parsed.values["roam.long_note"])
        }
    }

    @Test
    fun parse_convergesJsonNumbers() {
        val json = """
        {"format":"${ConfigBackup.FORMAT}","schema":1,"values":{
          "roam.int_like": 12.0,
          "roam.real_int": 13,
          "roam.float": 1.5,
          "roam.text": "hi" }}
        """
        val p = ConfigBackup.parse(json)
        assertTrue(p.ok)
        assertEquals(12, p.values["roam.int_like"])
        assertEquals(13, p.values["roam.real_int"])
        assertEquals("hi", p.values["roam.text"])
        assertEquals(listOf("roam.float"), p.skipped)
    }

    // ---------------------------------------------------------------- decode

    @Test
    fun decode_acceptsScalarsAndRejectsEverythingElse() {
        assertEquals(true, ConfigBackup.decode(true))
        assertEquals("s", ConfigBackup.decode("s"))
        assertEquals(3, ConfigBackup.decode(3))
        assertEquals(4L, ConfigBackup.decode(4L))
        assertEquals(3, ConfigBackup.decode(3.0))
        assertNull(ConfigBackup.decode(3.5))
        assertNull(ConfigBackup.decode(Double.NaN))
        assertNull(ConfigBackup.decode(Double.POSITIVE_INFINITY))
        assertNull(ConfigBackup.decode(1.0e30))
        assertNull(ConfigBackup.decode(JSONArray("[1,2]")))
        assertNull(ConfigBackup.decode(JSONObject("{}")))
        assertNull(ConfigBackup.decode(null))
    }
}
