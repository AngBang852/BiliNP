package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 移除视频满意度调查弹窗（2026-12-29）。
 *
 * 现象：看完视频退出播放、回到首页时，偶尔在刚才那条视频的卡片上弹出一张调查卡片：
 * 「您对该视频的内容满意吗？」+ 满意 / 一般 / 不满意（右上角 ×）。
 * 文案由服务端下发，所以资源里搜不到；按埋点串定位到宿主两套「用户满意度组件」：
 *
 * 1. `main.ugc-video-detail-vertical.user-satisfaction-component.*`
 *    → `com.bilibili.video.story.action.widget.StoryQuestionnaireInfoWidget`
 *    （竖屏视频详情/StoryVideoActivity 的 Compose 问卷组件；`a(StoryDetail$QuestionnaireInfo, ContinuationImpl)` 是显示入口，
 *    内部 setContent 渲染 title/options）。数据来自 `StoryDetail.QuestionnaireInfo`。
 * 2. `united.player-video-detail.user-satisfaction-component.*`
 *    → `com.bilibili.ship.theseus.ugc.intro.questionaire.QuestionnaireService#a(t692)`
 *    （普通视频详情 UnitedBizDetailsActivity 的简介区问卷，返回一个 RunningUIComponent）。
 * 3. 新版 kntr story page（`com.bilibili.story.page.*`）的
 *    `com.bilibili.story.page.questionnaire.StoryQuestionnaireService#start()`：
 *    监听播放展示状态流，命中带问卷（zmq2）的条目就写入 cnq2 状态 → 页面在卡片上叠出满意度问卷。
 *
 * 做法：总开关 `roam.home.block_satisfaction_survey`（首页页「移除视频满意度调查弹窗」，默认关）。
 * 开着时：
 * - ① `StoryQuestionnaireService.start()` 直接不执行（不启动监听 → 不会触发问卷）；
 * - ② `StoryQuestionnaireInfoWidget.a(...)` 直接返回 Unit（不 setContent、不显示）；
 * - ③ `QuestionnaireService.a(t692)` 返回一个空的 RunningUIComponent（宿主自己的「已显示过」分支也返回这种空组件）。
 * 关着时一律 `chain.proceed()`，零行为变化。任一锚点缺失只记 MISSED，不影响其它钩子与宿主。
 */
internal object HomeSatisfactionFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "satisfaction"

    private const val SITE_STORY_PAGE = 257
    private const val SIG_STORY_PAGE = "story.page.questionnaire#start"
    private const val SITE_STORY_WIDGET = 258
    private const val SIG_STORY_WIDGET = "story.widget.questionnaire#show"
    private const val SITE_UNITED = 259
    private const val SIG_UNITED = "theseus.questionnaire#create"

    private const val CLS_STORY_PAGE = "com.bilibili.story.page.questionnaire.StoryQuestionnaireService"
    private const val CLS_STORY_WIDGET = "com.bilibili.video.story.action.widget.StoryQuestionnaireInfoWidget"
    private const val CLS_QUESTIONNAIRE_INFO = "com.bilibili.video.story.StoryDetail\$QuestionnaireInfo"
    private const val CLS_CONTINUATION = "kotlin.coroutines.jvm.internal.ContinuationImpl"
    private const val CLS_UNITED = "com.bilibili.ship.theseus.ugc.intro.questionaire.QuestionnaireService"
    private const val CLS_RUNNING = "com.bilibili.app.gemini.ui.RunningUIComponent"
    private const val CLS_EMPTY = "com.bilibili.app.gemini.ui.EmptyViewComponent"
    private const val CLS_UI_COMPONENT = "com.bilibili.app.gemini.ui.UIComponent"
    private const val CLS_STATE_FLOW_KT = "kotlinx.coroutines.flow.StateFlowKt"
    private const val CLS_MUTABLE_STATE_FLOW = "kotlinx.coroutines.flow.MutableStateFlow"
    private const val CLS_FUNCTION1 = "kotlin.jvm.functions.Function1"

    private val logged = AtomicBoolean(false)

    /** 开关（首页 →「移除视频满意度调查弹窗」）。默认关 = 零行为变化。 */
    fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_SATISFACTION)

    fun install(xp: IHookBridge, cl: ClassLoader) {
        // ① 新版 kntr story page 的问卷服务：start() 只负责启动监听问卷触发，直接不执行即可。
        runCatching {
            val cls = Class.forName(CLS_STORY_PAGE, false, cl)
            val m = cls.getDeclaredMethod("start")
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_STORY_PAGE, SIG_STORY_PAGE))
                .intercept { chain ->
                    if (enabled()) {
                        if (logged.compareAndSet(false, true)) Logger.i(TAG, "blocked story.page questionnaire start")
                        null
                    } else {
                        chain.proceed()
                    }
                }
            register(SITE_STORY_PAGE, SIG_STORY_PAGE, true, true, "armed on $CLS_STORY_PAGE#start()V")
        }.onFailure {
            register(SITE_STORY_PAGE, SIG_STORY_PAGE, false, false, "${it.javaClass.simpleName}: ${it.message}")
        }

        // ② 竖屏详情 StoryVideoActivity 的 Compose 问卷组件：显示入口 a(QuestionnaireInfo, ContinuationImpl) 直接返回 Unit。
        runCatching {
            val cls = Class.forName(CLS_STORY_WIDGET, false, cl)
            val info = Class.forName(CLS_QUESTIONNAIRE_INFO, false, cl)
            val cont = Class.forName(CLS_CONTINUATION, false, cl)
            val m = cls.getDeclaredMethod("a", info, cont)
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_STORY_WIDGET, SIG_STORY_WIDGET))
                .intercept { chain ->
                    if (enabled()) {
                        if (logged.compareAndSet(false, true)) Logger.i(TAG, "blocked story.widget questionnaire show")
                        Unit
                    } else {
                        chain.proceed()
                    }
                }
            register(SITE_STORY_WIDGET, SIG_STORY_WIDGET, true, true, "armed on $CLS_STORY_WIDGET#a(QuestionnaireInfo,Continuation)")
        }.onFailure {
            register(SITE_STORY_WIDGET, SIG_STORY_WIDGET, false, false, "${it.javaClass.simpleName}: ${it.message}")
        }

        // ③ 普通视频详情 UnitedBizDetailsActivity：QuestionnaireService.a(t692) 返回空 RunningUIComponent。
        runCatching {
            val cls = Class.forName(CLS_UNITED, false, cl)
            val m = cls.declaredMethods.firstOrNull {
                it.name == "a" && it.parameterCount == 1 && it.returnType.name == CLS_RUNNING
            } ?: error("a(t692):RunningUIComponent not found")
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_UNITED, SIG_UNITED))
                .intercept { chain ->
                    if (enabled()) {
                        val empty = emptyComponent(cl)
                        if (empty != null) {
                            if (logged.compareAndSet(false, true)) Logger.i(TAG, "blocked united questionnaire component")
                            empty
                        } else {
                            chain.proceed()
                        }
                    } else {
                        chain.proceed()
                    }
                }
            register(SITE_UNITED, SIG_UNITED, true, true, "armed on $CLS_UNITED#a(t692):RunningUIComponent")
        }.onFailure {
            register(SITE_UNITED, SIG_UNITED, false, false, "${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 构造宿主自己的「空问卷组件」：`RunningUIComponent(EmptyViewComponent(MutableStateFlow(0f)), 0, null, 6)`。 */
    private fun emptyComponent(cl: ClassLoader): Any? = runCatching {
        val flow = Class.forName(CLS_STATE_FLOW_KT, false, cl)
            .getMethod("MutableStateFlow", Any::class.java)
            .invoke(null, 0f)
        val emptyCls = Class.forName(CLS_EMPTY, false, cl)
        val mfCls = Class.forName(CLS_MUTABLE_STATE_FLOW, false, cl)
        val empty = emptyCls.getConstructor(mfCls).newInstance(flow)
        val runningCls = Class.forName(CLS_RUNNING, false, cl)
        val uiCls = Class.forName(CLS_UI_COMPONENT, false, cl)
        val fn1 = Class.forName(CLS_FUNCTION1, false, cl)
        runningCls.getConstructor(uiCls, Int::class.javaPrimitiveType, fn1, Int::class.javaPrimitiveType)
            .newInstance(empty, 0, null, 6)
    }.getOrNull()

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, site, sig, resolved, armed, reason)
    }
}
