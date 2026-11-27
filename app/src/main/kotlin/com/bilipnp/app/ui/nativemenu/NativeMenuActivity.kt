package com.bilipnp.app.ui.nativemenu

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.UiNode
import com.bilipnp.app.ui.nativeui.UiPrefs
import com.bilipnp.app.ui.nativeui.UiTheme
import org.json.JSONObject

internal enum class MenuTab(val label: String) { HOME("首页"), FEATURE("功能"), LOG("日志"), SETTINGS("设置") }
internal data class MenuLocation(val pageId: String?, val title: String)

internal class MenuUiState {
    var tab by mutableStateOf(MenuTab.HOME)
    val history = mutableStateListOf(MenuLocation(null, "功能"))
    val location: MenuLocation get() = history.last()
    var nodes by mutableStateOf<List<UiNode>>(emptyList())
    var logData by mutableStateOf(JSONObject())
    var logKind by mutableStateOf("run")
    var logDate by mutableStateOf("")
    var version by mutableIntStateOf(0)
}

/** Full native menu: Compose pages and a liquid-glass bottom capsule. */
class NativeMenuActivity : AppCompatActivity() {
    private lateinit var repo: MenuRepository
    private val state = MenuUiState()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        UiPrefs.init(this)
        // Existing host logs remain the source of truth for the log page.
        Logger.init(
            java.io.File(
                android.os.Environment.getExternalStorageDirectory(),
                "Android/data/tv.danmaku.bili/files/bilipnp",
            ),
        )
        repo = MenuRepository(this)
        repo.restoreSnapshot(intent.getStringExtra(MenuRepository.EXTRA_CONFIG_SNAPSHOT)
            ?: MenuRepository.EXTRA_OPEN_MENU)
        setContent {
            NativeMenuTheme {
                NativeMenuApp(
                    state = state,
                    status = repo.status(),
                    onTab = ::selectTab,
                    onNav = ::navigate,
                    onChanged = ::changed,
                    onLogKind = { kind ->
                        state.logKind = kind
                        state.logDate = ""
                        state.version++
                    },
                    onLogDate = { date ->
                        state.logDate = date
                        state.version++
                    },
                    onBack = ::navigateBack,
                    onRestart = repo::restartHost,
                    onClose = ::finish,
                )
            }
        }
        updateSystemBars()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        repo.restoreSnapshot(intent.getStringExtra(MenuRepository.EXTRA_CONFIG_SNAPSHOT)
            ?: MenuRepository.EXTRA_OPEN_MENU)
        state.version++
        updateSystemBars()
    }

    private fun selectTab(next: MenuTab) {
        state.tab = next
        if (next == MenuTab.FEATURE && state.history.isEmpty()) state.history.add(MenuLocation(null, "功能"))
        state.version++
    }

    private fun navigate(pageId: String, title: String) {
        if (pageId == "feature:back") {
            navigateBack()
            return
        }
        state.history.add(MenuLocation(pageId, title.ifBlank { "功能" }))
        state.tab = MenuTab.FEATURE
        state.version++
    }

    private fun navigateBack() {
        if (state.history.size > 1) {
            state.history.removeAt(state.history.lastIndex)
            state.version++
        } else {
            state.tab = MenuTab.FEATURE
            state.version++
        }
    }

    private fun changed() {
        repo.syncSnapshot()
        state.version++
        updateSystemBars()
    }

    private fun updateSystemBars() {
        val light = UiTheme.isLight(this)
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            state.history.size > 1 -> navigateBack()
            state.tab != MenuTab.FEATURE -> selectTab(MenuTab.FEATURE)
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        UiPrefs.save()
        super.onDestroy()
    }
}
