package com.bilipnp.app.ui.nativeui

import com.bilipnp.app.core.config.ConfigBackup
import com.bilipnp.app.core.config.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/** Portable configuration, not a dump of the host's private storage. No files/URIs/identities in this model. */
internal object MenuBackupCodec {
    const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_KEYS = 4096
    private const val MAX_SKINS = 10000
    private const val MAX_ACTIVE_SKIN_CHARS = 256 * 1024
    private const val NAV = "navigation"
    private val appearanceTypes = AppearanceValues().toMap()
    val navigationDefaults = mapOf("ui_style" to "material", "page_motion" to "aosp", "dock_mode" to "glass")
    private val navValues = mapOf("ui_style" to setOf("material","miuix"), "page_motion" to setOf("aosp","miuix"),
        "dock_mode" to setOf("glass","docked","hidden","blur","plain"))
    data class Data(
        val features: Map<String,Any>,
        val appearance: Map<String,Any>,
        val navigation: Map<String,Any>,
        val skipped: Int,
        /** 本地装扮库列表（skin-index.json 的条目；2026-12-17 起进备份）。 */
        val skins: List<Map<String,Any>> = emptyList(),
        /** 当前应用的装扮数据：按 静图 / 动图 / 主题主数据 分区（2026-12-17 起进备份）。 */
        val activeSkin: Map<String, Map<String, String>> = emptyMap(),
    )
    data class Export(val bytes: ByteArray, val included: Int, val skipped: Int)
    private val intRanges = mapOf(Prefs.K_SPONSOR_MIN_SECONDS to 0..3600, Prefs.K_ROAM_DANMAKU_WEIGHT to 0..10)
    private val cats = setOf("sponsor","selfpromo","interaction","intro","outro","preview","filler","padding","music_offtopic","jumpscare","poi_highlight","exclusive_access")
    // Only closed, public choice vocabularies. Unlike free-form keyword/UID lists these cannot
    // encode an account name, secret, custom endpoint, JSON blob or a device-local file.
    private val tokenSets = mapOf(
        Prefs.K_ADBLOCK_SEARCH_TYPES to setOf("hot_banner","video","related_search","game","user","ad","comic","channel","bangumi","subject","collection","article","twitter","live","ketang"),
        Prefs.K_ROAM_LIVE_PURIFY_TYPES to setOf("follow","wishlist","banner","gift_star","combo"),
        Prefs.K_ROAM_HIDE_TOP_TABS to setOf("live","promo","hottopic","bangumi","movie","korea","新征程","other_tabs"),
    )
    private fun presetList(k:String,v:Any?):String? {
        val raw=v as? String ?: return null
        if(raw.isEmpty())return ""
        if(raw.length>768)return null
        val tokens=raw.split(',', '\n').map(String::trim).filter(String::isNotEmpty)
        val allowed=tokenSets.getValue(k)
        if(tokens.size>64 || tokens.any { it !in allowed } || (k==Prefs.K_ROAM_HIDE_TOP_TABS && tokens.toSet()==allowed))return null
        return raw
    }
    private val categoryModes = setOf("AUTO_SKIP","MANUAL_SKIP","SHOW_OVERLAY","DISABLED")
    private val speedValues = setOf("0","0.5","0.75","1.0","1.25","1.5","2.0","2.5","3.0")
    private val enums = mapOf(Prefs.K_DECODER_MODE to setOf("auto","v3_hw","software"),
        Prefs.K_SPONSOR_SKIP_BTN_DURATION to setOf("segment","5s","3s"), Prefs.K_SPONSOR_DEFAULT_CATEGORY to cats,
        Prefs.K_ROAM_DRAWER_STYLE to setOf("off","list","button"),
        Prefs.K_ROAM_RELATE_MODE to setOf("off","nothing","only_av"),
        Prefs.K_ROAM_PLAYER_DEFAULT_SPEED to speedValues,
        Prefs.K_ROAM_PLAYER_LONG_PRESS_SPEED to speedValues)

    /** Default-deny free text and dynamic data. Never accept an arbitrary roam.* external key, URL,
     * account identifier, arbitrary filter text, cache, asset index, file name, or raw theme JSON. */
    private fun categoryKey(k:String) = k.startsWith(Prefs.K_SPONSOR_MODE_PREFIX) && k.removePrefix(Prefs.K_SPONSOR_MODE_PREFIX) in cats
    fun portableFeatureKey(k:String):Boolean = k.length <= 128 && !k.startsWith("roam.repo_") && k!=Prefs.K_MAINT_FORCE_RESCAN && (Prefs.declaredBackupSwitch(k) || k in intRanges || k in tokenSets ||
        k in enums || k==Prefs.K_ROAM_PLAYBACK_SPEED_VALUE || categoryKey(k))
    private fun featureValue(k:String,v:Any?):Any? {
        if(!portableFeatureKey(k) || !Prefs.isAllowedKey(k) || !Prefs.withinDomain(v)) return null
        return when {
            Prefs.declaredBackupSwitch(k) -> v as? Boolean
            k in intRanges -> (v as? Int)?.takeIf { it in intRanges.getValue(k) }
            k in tokenSets -> presetList(k,v)
            k in enums -> (v as? String)?.takeIf { it in enums.getValue(k) }
            categoryKey(k) -> (v as? String)?.takeIf { it in categoryModes }
            k==Prefs.K_ROAM_PLAYBACK_SPEED_VALUE -> {
                val n=when(v){ is Int->v.toLong();is Long->v;else->return null }
                n.takeIf { it==0L || (it in 1L..Int.MAX_VALUE.toLong() && Float.fromBits(it.toInt()) in .25f..5f) }
            }
            else -> null
        }
    }
    private fun appearanceValue(k:String,v:Any?):Any? {
        if(k=="font")return (v as? Int)?.takeIf { it in 0..2 } // legacy font index
        return when(appearanceTypes[k]){
            is Boolean -> v as? Boolean
            is String -> (v as? String)?.takeIf { k=="theme.mode" && it in setOf("system","light","dark") }
            is Int -> (v as? Int)?.takeIf { n -> when(k){
                "schema" -> n in 1..AppearanceValues.SCHEMA
                "accent.custom" -> true
                "accent" -> n in 0..UiTokens.ACCENT_CUSTOM_INDEX
                "background" -> n in 0..8; "background.dim" -> n in 0..80; "background.blur" -> n in 0..24
                "background.zoom" -> n in 100..180; "background.x","background.y","aberration","glass" -> n in 0..100
                "saturation","brightness" -> n in (if(k=="brightness")40 else 0)..180
                "blur" -> n in 0..40; "refraction" -> n in 0..60; "edge" -> n in 0..80; "rim.width" -> n in 0..20
                "rim.brightness" -> n in 0..50; "tint" -> n in 0..30; "radius" -> n in 10..36
                "font.percent" -> n in 85..140; "density" -> n in 80..130; else -> false } }
            else -> null
        }
    }
    private val ACTIVE_SKIN_KEYS = mapOf(
        // 静图 / 动图 分开记：空间头图静图与动图各一个文件路径键，不能混在一个桶里。
        "static" to setOf("roam.space_bg_local_file"),
        "motion" to setOf("roam.space_bg_motion_file"),
        "theme" to setOf("roam.theme_garb", "roam.theme_json"),
    )

    /** 本地装扮库条目：只收 skin-index.json 的固定字段，丢弃其它一切。 */
    private fun normalizeSkin(m: Map<String, Any?>): Map<String, Any>? {
        val id = (m["id"] as? Number)?.toLong() ?: return null
        if (id <= 0L) return null
        val name = (m["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val cover = (m["cover"] as? String)?.takeIf { it.length <= 512 } ?: ""
        val parts = (m["parts"] as? String)?.takeIf { it.length <= 200 } ?: ""
        val verifiedAt = (m["verifiedAt"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
        val kind = (m["kind"] as? String)?.takeIf { it.length <= 16 } ?: ""
        val pkg = (m["pkg"] as? Number)?.toInt()?.coerceIn(0, 1) ?: 0
        val source = (m["source"] as? String)?.takeIf { it.length <= 16 } ?: "catalog"
        return linkedMapOf(
            "id" to id, "name" to name, "cover" to cover, "parts" to parts,
            "verifiedAt" to verifiedAt, "kind" to kind, "pkg" to pkg, "source" to source,
        )
    }

    private fun activeSkinPart(name: String, raw: Map<*, *>?): Map<String, String> {
        if (raw == null) return emptyMap()
        val allowed = ACTIVE_SKIN_KEYS[name] ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for ((k, v) in raw) {
            val key = k as? String ?: continue
            if (key !in allowed) continue
            val s = v as? String ?: continue
            if (s.isEmpty() || s.length > MAX_ACTIVE_SKIN_CHARS) continue
            if (name == "theme" && !themeJsonSafe(s)) continue
            out[key] = s
        }
        return out
    }

    /** 备份里的主题 JSON 可含资源 URL，但本地文件 URL 只允许应用自己的 files/garb/ 目录。 */
    private fun safeThemeString(s: String): Boolean {
        val lower = s.lowercase()
        if (lower.startsWith("file://")) {
            val path = s.substring(7)
            val lowerPath = path.lowercase()
            if (path.split('/').any { it == ".." }) return false
            if (lowerPath.contains("%2e") || lowerPath.contains("%2f") || lowerPath.contains("%5c")) return false
            return path.contains("/files/garb/")
        }
        if (lower.startsWith("content:")) return false
        if (lower.startsWith("data:") && !lower.startsWith("data:image/")) return false
        return true
    }

    private fun themeJsonSafe(raw: String): Boolean {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        return themeValueSafe(root)
    }

    private fun themeValueSafe(v: Any?): Boolean = when (v) {
        is String -> safeThemeString(v)
        is JSONObject -> v.keys().asSequence().all { themeValueSafe(v.opt(it)) }
        is JSONArray -> (0 until v.length()).all { themeValueSafe(v.opt(it)) }
        else -> true
    }

    fun export(
        values: Map<String, *>,
        appearance: Map<String, *>,
        nav: Map<String, *>,
        now: Long,
        module: String,
        skins: List<Map<String, *>> = emptyList(),
        activeSkin: Map<String, Map<String, String>> = emptyMap(),
    ): Export {
        fun clean(input: Map<String, *>, select: (String, Any?) -> Any?): Map<String, Any> =
            input.mapNotNull { (k, v) -> select(k, v)?.let { k to it } }.toMap()
        val f = clean(values, ::featureValue)
        val a = clean(appearance, ::appearanceValue)
        val n = clean(nav) { k, v -> (v as? String)?.takeIf { it in navValues[k].orEmpty() } }
        val sk = skins.mapNotNull { m ->
            @Suppress("UNCHECKED_CAST")
            normalizeSkin(m as Map<String, Any?>)
        }
        val ac = ACTIVE_SKIN_KEYS.keys.mapNotNull { part ->
            val cleaned = activeSkinPart(part, activeSkin[part] as Map<*, *>?)
            if (cleaned.isNotEmpty()) part to cleaned else null
        }.toMap()
        val obj = JSONObject(ConfigBackup.export(f, now, module, a).json)
        if (n.isNotEmpty()) obj.put(NAV, JSONObject(n))
        if (sk.isNotEmpty()) obj.put("skins", JSONArray(sk.map { JSONObject(it) }))
        if (ac.isNotEmpty()) obj.put("activeSkin", JSONObject().apply {
            for ((part, m) in ac) put(part, JSONObject(m))
        })
        val bytes = obj.toString(2).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "配置文件过大" }
        val included = f.size + a.size + n.size + sk.size + ac.values.sumOf { it.size }
        val skipped = values.size + appearance.size + nav.size + skins.size +
            activeSkin.values.sumOf { it.size } - included
        return Export(bytes, included, skipped)
    }
    fun decode(json:String):Data {
        require(json.length<=MAX_BYTES && json.toByteArray(Charsets.UTF_8).size<=MAX_BYTES){"配置文件过大"}
        val root=FlatBackupJson(json.removePrefix("\uFEFF")).root()
        require(root["format"]==ConfigBackup.FORMAT){"不是哔哩NP的配置备份"}
        val schema=root["schema"] as? Int;require(schema==1 || schema==2){"配置版本不受支持"}
        fun part(name:String,required:Boolean=false):Map<String,Any?> {
            val field=root[name] ?: if(!required && !root.containsKey(name)) return emptyMap() else error("缺少或无效的配置分区")
            require(field is Map<*,*>){"配置分区格式错误"};require(field.size<=MAX_KEYS){"配置条目过多"}
            @Suppress("UNCHECKED_CAST") return field as Map<String,Any?>
        }
        val rawF=part("values",true);val rawA=part("appearance");val rawN=part(NAV)
        require(rawF.size+rawA.size+rawN.size<=MAX_KEYS){"配置条目过多"}
        var skipped=0;val f=linkedMapOf<String,Any>();val a=linkedMapOf<String,Any>();val n=linkedMapOf<String,Any>()
        for((k,v) in rawF){val value=featureValue(k,v);if(value!=null) f[k]=value else skipped++}
        for((k,v) in rawA){val value=appearanceValue(k,v);if(value!=null)a[k]=value else skipped++}
        // Never reset unspecified appearance fields: migrate only fields actually present in the file.
        val normalized=AppearanceValues.fromMap(a).toMap()
        val legacyFont="font" in a;val knownAppearance=linkedMapOf<String,Any>()
        for(k in a.keys){ if(k!="schema" && k!="font")normalized[k]?.let {knownAppearance[k]=it} }
        if(legacyFont && "font.percent" !in knownAppearance)knownAppearance["font.percent"]=normalized.getValue("font.percent")
        for((k,v) in rawN)if(v is String && v in navValues[k].orEmpty())n[k]=v else skipped++
        // 本地装扮库列表（可选分区；旧备份没有这一节 → 空列表，保持兼容）
        val skins = ArrayList<Map<String, Any>>()
        root["skins"]?.let { rawS ->
            require(rawS is List<*>) { "本地装扮分区格式错误" }
            for (item in rawS) {
                val m = item as? Map<*, *>
                @Suppress("UNCHECKED_CAST")
                val norm = if (m != null) normalizeSkin(m as Map<String, Any?>) else null
                if (norm != null) skins.add(norm) else skipped++
            }
            require(skins.size <= MAX_SKINS) { "本地装扮条目过多" }
        }
        // 当前应用的装扮数据（静图 / 动图 / 主题主数据）
        val active = LinkedHashMap<String, Map<String, String>>()
        root["activeSkin"]?.let { rawA ->
            require(rawA is Map<*, *>) { "当前装扮分区格式错误" }
            for (part in ACTIVE_SKIN_KEYS.keys) {
                val sub = rawA[part] as? Map<*, *> ?: continue
                val allowed = ACTIVE_SKIN_KEYS.getValue(part)
                val cleaned = LinkedHashMap<String, String>()
                for ((k, v) in sub) {
                    val key = k as? String
                    if (key == null || key !in allowed) { skipped++; continue }
                    val s = v as? String
                    if (s == null || s.isEmpty() || s.length > MAX_ACTIVE_SKIN_CHARS ||
                        (part == "theme" && runCatching { JSONObject(s) }.isFailure)) {
                        skipped++; continue
                    }
                    cleaned[key] = s
                }
                if (cleaned.isNotEmpty()) active[part] = cleaned
            }
        }
        return Data(f,knownAppearance,n,skipped,skins,active)
    }
    /** Old ConfigBundle.export always writes config.json FIRST. Do not traverse, copy or extract assets. */
    fun read(input:InputStream):Data {
        // A DEFLATE stream can consume compressed data without expanding it. Bound both sides.
        val capped=object:FilterInputStream(input){
            private var remaining=MAX_BYTES+131072
            override fun read():Int{require(remaining>0){"配置文件过大"};val c=super.read();if(c>=0)remaining--;return c}
            override fun read(b:ByteArray,off:Int,len:Int):Int{require(remaining>0){"配置文件过大"};val n=super.read(b,off,minOf(len,remaining));if(n>0)remaining-=n;return n}
        }
        val stream=PushbackInputStream(BufferedInputStream(capped),4);val head=ByteArray(4);var len=0
        while(len<4){val r=stream.read(head,len,4-len);if(r<0)break;if(r==0)throw java.io.IOException();len+=r};stream.unread(head,0,len)
        fun limited(source:InputStream):ByteArray {
            val out=ByteArrayOutputStream();val block=ByteArray(8192)
            while(true){val c=source.read(block);if(c<0)break;require(c>0 && out.size()+c<=MAX_BYTES){"配置文件为空或过大"};out.write(block,0,c)};return out.toByteArray()
        }
        val bytes=if(len==4 && head.contentEquals(byteArrayOf(80,75,3,4))) ZipInputStream(stream).use { z ->
            val first=z.nextEntry;require(first!=null && !first.isDirectory && first.name=="config.json" && first.size<=MAX_BYTES){"不支持的旧备份包"}
            limited(z)
        } else limited(stream)
        val text=try {Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()}catch(_:java.nio.charset.CharacterCodingException){throw IllegalArgumentException("不是 UTF-8 配置文件")}
        return decode(text)
    }
}

/** Strict JSON before it reaches a preference: JSONObject/JSONTokener on Android also accepts
 * comments, trailing bytes, non-finite/unquoted values and duplicate names. Bound recursion and work. */
private class FlatBackupJson(private val s:String){
    private var p=0;private var tokens=0
    private fun valid(yes:Boolean){require(yes){"备份 JSON 损坏或超出限制"}}
    private fun ws(){while(p<s.length && s[p] in " \t\n\r")p++}
    private fun take(c:Char):Boolean {ws();if(p<s.length && s[p]==c){p++;return true};return false}
    fun root():Map<String,Any?>{ws();val v=value(0);ws();valid(p==s.length && v is Map<*,*>);@Suppress("UNCHECKED_CAST") return v as Map<String,Any?>}
    private fun value(depth:Int):Any?{
        ws();valid(++tokens<=400000 && depth<=12 && p<s.length)
        return when(s[p]){
            '{' -> {p++;val m=linkedMapOf<String,Any?>();if(!take('}')){do { ws();valid(p<s.length && s[p]=='"');val k=string();valid(k.length<=128&&!m.containsKey(k));valid(take(':'));m[k]=value(depth+1);valid(m.size<=4096) }while(take(','));valid(take('}'))};m}
            '[' -> {p++;val list=ArrayList<Any?>();if(!take(']')){do{list+=value(depth+1);valid(list.size<=12000)}while(take(','));valid(take(']'))};list}
            '"' -> string();'t' -> literal("true",true);'f' -> literal("false",false);'n' -> literal("null",null)
            '-', in '0'..'9' -> number();else -> {valid(false);null}
        }
    }
    private fun literal(word:String,v:Any?):Any?{valid(s.startsWith(word,p));p+=word.length;return v}
    private fun string():String{
        valid(s[p++]=='"');val out=StringBuilder();while(p<s.length){val c=s[p++];when(c){'"'->return out.toString();'\\'->{valid(p<s.length);when(val e=s[p++]){
            '"','\\','/'->out.append(e);'b'->out.append('\b');'f'->out.append('\u000C');'n'->out.append('\n');'r'->out.append('\r');'t'->out.append('\t');'u'->{valid(p+4<=s.length);var n=0;repeat(4){val h=s[p++];valid(h in '0'..'9'||h in 'a'..'f'||h in 'A'..'F');n=(n shl 4)+h.digitToInt(16)};out.append(n.toChar())};else->valid(false)}};else->{valid(c>=' ');out.append(c)}};valid(out.length<=1048576)};valid(false);return ""
    }
    private fun number():Any{
        val start=p;if(s[p]=='-')p++;valid(p<s.length)
        if(s[p]=='0')p++ else {valid(s[p] in '1'..'9');while(p<s.length && s[p] in '0'..'9')p++}
        var decimal=false
        if(p<s.length && s[p]=='.'){decimal=true;p++;val first=p;while(p<s.length&&s[p] in '0'..'9')p++;valid(p>first)}
        if(p<s.length && s[p] in "eE"){decimal=true;p++;if(p<s.length&&s[p] in "+-")p++;val first=p;while(p<s.length&&s[p] in '0'..'9')p++;valid(p>first)}
        valid(p-start<=64);val token=s.substring(start,p)
        if(!decimal){val n=token.toLongOrNull() ?: throw IllegalArgumentException("配置数字越界");return if(n in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())n.toInt() else n}
        val d=token.toDoubleOrNull();valid(d!=null && d.isFinite());val exact=runCatching { java.math.BigDecimal(token).longValueExact() }.getOrNull()
        return when{exact==null->d!!; exact in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()->exact.toInt();else->exact}
    }
}
