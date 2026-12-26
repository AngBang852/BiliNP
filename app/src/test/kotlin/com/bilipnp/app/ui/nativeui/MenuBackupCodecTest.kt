package com.bilipnp.app.ui.nativeui

import com.bilipnp.app.core.config.ConfigBackup
import com.bilipnp.app.core.config.Prefs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Synthetic inputs only: these tests do not touch an Activity, URI, device preferences, or the filesystem. */
class MenuBackupCodecTest {
    private val sample="""{"format":"bilipnp-config","schema":2,"values":{"master":true},"appearance":{"schema":4,"theme.mode":"dark","radius":18},"navigation":{"ui_style":"material","page_motion":"miuix","dock_mode":"blur"}}"""
    private fun bytes(s:String)=s.toByteArray(Charsets.UTF_8)
    private fun rejected(f:()->Any?) { assertTrue("Expected rejected backup",runCatching(f).isFailure) }
    private fun zip(entries:List<Pair<String,ByteArray>>):ByteArray {
        val out=ByteArrayOutputStream();ZipOutputStream(out).use { z->for((k,v)in entries){ z.putNextEntry(ZipEntry(k));z.write(v);z.closeEntry() } };return out.toByteArray()
    }
    @Test fun portableFileRoundTripsAllThreeScopesWithoutChangingInput(){
        val f=mapOf<String,Any>(Prefs.K_MASTER to false,Prefs.K_DECODER_MODE to "v3_hw",Prefs.K_SPONSOR_MIN_SECONDS to 5,Prefs.K_ROAM_PLAYBACK_SPEED_VALUE to 1.5f.toRawBits().toLong())
        val nav=mapOf("ui_style" to "miuix","page_motion" to "miuix","dock_mode" to "plain")
        val lists=MenuBackupCodec.export(mapOf(Prefs.K_ADBLOCK_SEARCH_TYPES to "video\nad",Prefs.K_ROAM_HIDE_TOP_TABS to "promo,live"),emptyMap<String,Any>(),emptyMap<String,Any>(),1L,"test")
        assertEquals(2,MenuBackupCodec.read(lists.bytes.inputStream()).features.size)
        val a=AppearanceValues(theme="system",radius=18,accent=2).toMap(); val dumped=MenuBackupCodec.export(f,a,nav,1L,"test")
        val decoded=MenuBackupCodec.read(dumped.bytes.inputStream());assertEquals(f,decoded.features);assertEquals(a-"schema",decoded.appearance);assertEquals(nav,decoded.navigation)
        assertEquals(0,decoded.skipped);assertEquals(0,dumped.skipped)
        assertTrue(ConfigBackup.parse(dumped.bytes.toString(Charsets.UTF_8)).ok)
    }
    @Test fun oldSchemaOneAndTwoAndPartialAppearanceRemainCompatible(){
        val old=MenuBackupCodec.decode("""{"format":"bilipnp-config","schema":1,"values":{"master":false}}""");assertEquals(mapOf("master" to false),old.features);assertTrue(old.navigation.isEmpty());assertTrue(old.appearance.isEmpty())
        val old2=ConfigBackup.export(mapOf(Prefs.K_MASTER to true),1L,"test",mapOf("font" to 2,"theme.mode" to "dark")).json
        val p=MenuBackupCodec.decode(old2);assertEquals(mapOf("font.percent" to 112,"theme.mode" to "dark"),p.appearance);assertFalse("radius" in p.appearance);assertTrue(p.navigation.isEmpty())
        val reference=MenuBackupCodec.decode(sample);assertEquals(1,reference.features.size);assertEquals(2,reference.appearance.size);assertEquals(3,reference.navigation.size)
    }
    @Test fun secretsFilenamesFreeTextAndArbitraryRoamKeysCannotBeExportedOrImported(){
        val privateValues=mapOf<String,Any>(Prefs.K_SPONSOR_PRIVATE_ID to "private-sample", Prefs.K_SPONSOR_USERNAME to "private-sample", "roam.removed-access-key" to "private-sample",
            "roam.removed-font-path" to "/private-sample/font", "adblock.removed-keywords" to "private-sample",
            Prefs.K_ROAM_SPLASH_LOGO_URL to "content://private-sample",Prefs.K_SPONSOR_STATS_COUNT to 9001L,"roam.any-unregistered-key" to true)
        val dump=MenuBackupCodec.export(privateValues+mapOf("master" to true), mapOf("other" to "private-sample"), mapOf("other" to "private-sample"),1L,"test")
        val output=dump.bytes.toString(Charsets.UTF_8);assertFalse(output.contains("private-sample"));assertEquals(privateValues.size+2,dump.skipped)
        val raw=JSONObject(sample).put("values",JSONObject(privateValues+mapOf("master" to true)));val parsed=MenuBackupCodec.decode(raw.toString());assertEquals(mapOf("master" to true),parsed.features);assertEquals(privateValues.size,parsed.skipped)
    }
    @Test fun onlyRegisteredTypesAndExactAppearanceEnumsPass(){
        val bad="""{"format":"bilipnp-config","schema":2,"values":{"master":"yes","decoder_mode":"endpoint","roam.cool":true},"appearance":{"bogus":42,"blur":9999,"theme.mode":"invalid","radius":"12","accent":2147483648,"motion":false},"navigation":{"ui_style":"x","dock_mode":"other","page_motion":"miuix"}}"""
        val result=MenuBackupCodec.decode(bad);assertTrue(result.features.isEmpty());assertEquals(mapOf("motion" to false),result.appearance);assertEquals(mapOf("page_motion" to "miuix"),result.navigation);assertEquals(10,result.skipped)
    }
    @Test fun invalidTruncatedOrAmbiguousDocumentsAreNotPlans(){
        for(bad in listOf("",sample.dropLast(1),sample+" garbage",sample.replace("true","NaN"),sample.replace("true","Infinity"),sample.replace("true","1e500"),sample.replace("true","true,\"master\":false"),sample.replace("true","true,"),sample.replace("\"master\"","master"),sample.replace("2,\"values\"","999,\"values\""),sample.replace("bilipnp-config","other-config"),sample.replace("\"values\":{\"master\":true}","\"values\":[]"),sample.replace("\"navigation\":{","\"navigation\":null,\"z\":{"))){rejected{MenuBackupCodec.decode(bad)}}
        rejected{MenuBackupCodec.read(byteArrayOf(0xC3.toByte(),0x28).inputStream())}
    }
    @Test fun sizeAndDepthAreBoundedBeforeDeserializing(){
        rejected{MenuBackupCodec.read((" ".repeat(MenuBackupCodec.MAX_BYTES)+sample).byteInputStream())}
        rejected{MenuBackupCodec.read(zip(listOf("config.json" to bytes(" ".repeat(MenuBackupCodec.MAX_BYTES)+sample))).inputStream())}
        rejected{MenuBackupCodec.decode(sample.replace("true","[".repeat(30)+"0"+"]".repeat(30)))}
        rejected{MenuBackupCodec.decode(sample.replace("\"master\":true",(1..4097).joinToString(","){"\"x$it\":0"}))}
    }
    @Test fun legacyZipReadsFirstConfigOnlyNeverAnAssetOrTraversalName(){
        val parsed=MenuBackupCodec.read(zip(listOf("config.json" to bytes(sample),"files/demo" to bytes("ignored"))).inputStream());assertEquals(mapOf("master" to true),parsed.features)
        for(name in listOf("files/demo","../config.json","config.json/","nested/config.json")){rejected{MenuBackupCodec.read(zip(listOf(name to bytes(sample))).inputStream())}}
    }
    @Test fun localSkinsAndActiveSkinRoundTrip(){
        val skins=listOf(mapOf<String,Any>("id" to 1140L,"name" to "阴阳师","cover" to "https://x/cover.jpg","parts" to "card,skin","verifiedAt" to 1796423695526L,"kind" to "suit","pkg" to 1,"source" to "catalog"))
        val active=mapOf(
            "static" to mapOf("roam.space_bg_local_file" to "/storage/space_static.png"),
            "motion" to mapOf("roam.space_bg_motion_file" to "/storage/space_motion.mp4"),
            "theme" to mapOf("roam.theme_garb" to """{"name":"t"}""","roam.theme_json" to """{"user_equip":{}}"""),
        )
        val dumped=MenuBackupCodec.export(emptyMap<String,Any>(),emptyMap<String,Any>(),emptyMap<String,Any>(),1L,"test",skins=skins,activeSkin=active)
        val decoded=MenuBackupCodec.read(dumped.bytes.inputStream())
        assertEquals(1,decoded.skins.size)
        assertEquals("阴阳师",decoded.skins[0]["name"])
        assertEquals(active["static"],decoded.activeSkin["static"])
        assertEquals(active["motion"],decoded.activeSkin["motion"])
        assertEquals(active["theme"],decoded.activeSkin["theme"])
        assertEquals(0,decoded.skipped)
        assertEquals(5,dumped.included)
    }
    @Test fun invalidSkinEntriesAndActiveKeysAreSkipped(){
        val bad="""{"format":"bilipnp-config","schema":2,"values":{},"skins":[{"id":0,"name":"x"},{"id":5,"name":"ok","pkg":1,"cover":"c","parts":"p","verifiedAt":1,"kind":"suit","source":"catalog"}],"activeSkin":{"static":{"roam.space_bg_local_file":"/a.png","evil":"x"},"motion":{"roam.space_bg_motion_file":5},"theme":{"roam.theme_garb":"not json"}}}"""
        val d=MenuBackupCodec.decode(bad)
        assertEquals(1,d.skins.size)
        assertEquals(mapOf("roam.space_bg_local_file" to "/a.png"),d.activeSkin["static"])
        assertTrue(d.activeSkin["motion"]==null)
        assertTrue(d.activeSkin["theme"]==null)
        assertTrue(d.skipped>=4)
    }
    @Test fun playbackSpeedChoicesRoundTripAndUnknownValuesAreRejected(){
        val f=mapOf<String,Any>(
            Prefs.K_ROAM_PLAYER_DEFAULT_SPEED to "1.25",
            Prefs.K_ROAM_PLAYER_LONG_PRESS_SPEED to "3.0",
        )
        val dumped=MenuBackupCodec.export(f,emptyMap<String,Any>(),emptyMap<String,Any>(),1L,"test")
        assertEquals(0,dumped.skipped)
        val decoded=MenuBackupCodec.read(dumped.bytes.inputStream())
        assertEquals(f,decoded.features)
        assertEquals(0,decoded.skipped)
        val bad=MenuBackupCodec.decode("""{"format":"bilipnp-config","schema":2,"values":{"roam.player.speed_default":"99","roam.player.speed_longpress":"Infinity"}}""")
        assertTrue(bad.features.isEmpty())
        assertEquals(2,bad.skipped)
    }
}
