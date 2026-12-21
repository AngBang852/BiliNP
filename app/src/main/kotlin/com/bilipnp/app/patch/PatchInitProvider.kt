package com.bilipnp.app.patch

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.util.Log

/**
 * 补丁版 B 站的自启动入口（注入的 manifest 里声明的 provider）。
 *
 * 进程启动顺序：Application.attachBaseContext → 全部 ContentProvider.onCreate →
 * Application.onCreate → 首个 Activity。本类在 Application.onCreate 之前拿到 Context，
 * 正是 LSPlant 初始化和装钩的时机，且不需要改宿主任何 dex。
 *
 * exported=false：它没有任何对外功能，只为「进程启动时被系统实例化一次」而存在。
 * 初始化异常绝不往外抛（provider 抛异常会让进程起不来）。
 */
open class PatchInitProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        return try {
            // 2026-12-20：不再直接调 PatchRuntime —— 先经 PatchBootstrap 建「子优先类加载器」，
            // 让模块自带的 kotlin/androidx 走自己的 dex，避免与宿主同名类/短名撞车。
            PatchBootstrap.start(ctx)
        } catch (t: Throwable) {
            Log.e("BiliNP-Patch", "bootstrap failed", t)
            false
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
