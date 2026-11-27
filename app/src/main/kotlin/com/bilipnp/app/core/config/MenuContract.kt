package com.bilipnp.app.core.config

/** Recognize old in-host shortcuts only. A new menu click never starts an Activity. */
object MenuContract {
    const val EXTRA_OPEN_MENU = "${Prefs.MODULE_PACKAGE}.extra.OPEN_MENU"
    const val HOST_SETTINGS_ACTIVITY = "com.bilibili.app.preferences.BiliPreferencesActivity"
}
