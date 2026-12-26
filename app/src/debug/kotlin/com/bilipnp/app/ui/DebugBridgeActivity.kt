package com.bilipnp.app.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.util.Log
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.feature.roam.GuestCommentChecker
import com.bilipnp.app.patcher.PatchEngine
import com.bilipnp.app.patcher.PatchTargets
import java.io.File

/**
 * Debug-only automation bridge, moved out of the exported SettingsActivity.
 *
 * The component exists only in the debug source set and is protected by
 * android.permission.DUMP in AndroidManifest.xml, so ordinary third-party apps cannot
 * invoke arbitrary APK/icon rendering, patching or preference broadcasts. adb shell holds
 * DUMP and can still use it:
 *
 *   adb shell am start -n com.bilipnp.app/.ui.DebugBridgeActivity \
 *       --ez bilipnp.iconrender true --es bilipnp.apk <in.apk> --es bilipnp.out <png>
 */
class DebugBridgeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        if (i?.getBooleanExtra("bilipnp.iconrender", false) == true) {
            val apkPath = i.getStringExtra("bilipnp.apk")
            val outPath = i.getStringExtra("bilipnp.out")
            if (!apkPath.isNullOrEmpty() && !outPath.isNullOrEmpty()) {
                Thread {
                    runCatching {
                        val ai = packageManager.getPackageArchiveInfo(apkPath, 0)
                        val iconId = ai?.applicationInfo?.icon ?: 0
                        val am = android.content.res.AssetManager::class.java.getDeclaredConstructor().newInstance()
                        am.javaClass.getMethod("addAssetPath", String::class.java).invoke(am, apkPath)
                        val res = android.content.res.Resources(am, null, null)
                        @Suppress("DEPRECATION")
                        val drawable = res.getDrawable(iconId, null)
                        val size = 192
                        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                        val canvas = android.graphics.Canvas(bmp)
                        drawable?.setBounds(0, 0, size, size)
                        drawable?.draw(canvas)
                        File(outPath).outputStream().use {
                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                        Log.i(
                            "BiliNP-Icon",
                            "render iconId=0x${iconId.toString(16)} cls=${drawable?.javaClass?.name} " +
                                "intrinsic=${drawable?.intrinsicWidth}x${drawable?.intrinsicHeight} -> $outPath",
                        )
                    }.onFailure { Log.e("BiliNP-Icon", "icon render failed", it) }
                }.also { it.isDaemon = true }.start()
            }
        }
        if (i?.getBooleanExtra("bilipnp.fullpatch", false) == true) {
            val apkPath = i.getStringExtra("bilipnp.apk")
            val outPath = i.getStringExtra("bilipnp.out")
            if (!apkPath.isNullOrEmpty() && !outPath.isNullOrEmpty()) {
                Thread {
                    runCatching {
                        val started = System.currentTimeMillis()
                        PatchEngine.patch(
                            applicationContext,
                            File(apkPath),
                            File(outPath),
                            PatchTargets.DEFAULT,
                            null,
                            true,
                        ) { step ->
                            Log.i("BiliNP-Icon", "step ${step.percent}% ${step.message}")
                        }
                        val ms = System.currentTimeMillis() - started
                        Log.i("BiliNP-Icon", "full patch OK -> $outPath ${File(outPath).length()}B in ${ms}ms")
                    }.onFailure { Log.e("BiliNP-Icon", "full patch failed", it) }
                }.also { it.isDaemon = true }.start()
            }
        }
        if (i?.getBooleanExtra("bilipnp.selftest", false) == true) {
            val rpid = i.getLongExtra("bilipnp.rpid", 0L)
            Thread {
                val result = GuestCommentChecker.check(GuestCommentChecker.Target(170001, 1, rpid))
                Log.i("BiliNP-SelfTest", "guest check rpid=$rpid -> $result")
            }.also { it.isDaemon = true }.start()
        }
        if (i?.getBooleanExtra("bilipnp.setpref", false) == true) {
            val key = i.getStringExtra("bilipnp.key")
            val stringValue = i.getStringExtra("bilipnp.valueString")
                ?: i.getStringExtra("bilipnp.valueB64")?.let {
                    runCatching { String(Base64.decode(it, Base64.NO_WRAP), Charsets.UTF_8) }.getOrNull()
                }
            val value = i.getBooleanExtra("bilipnp.value", false)
            if (!key.isNullOrEmpty()) {
                val update = Intent(Prefs.ACTION_PREFS_UPDATE)
                    .setPackage(HOST_PACKAGE)
                    .putExtra("key", key)
                if (stringValue != null) {
                    update.putExtra("type", "string").putExtra("value", stringValue)
                } else {
                    update.putExtra("type", "bool").putExtra("value", value)
                }
                sendBroadcast(update)
                Log.i("BiliNP-SelfTest", "setpref sent $key=" + (stringValue ?: value.toString()))
            }
        }
        finish()
    }
}
