package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostRestartPolicyTest {

    @Test
    fun creatorBalModeAndroid16And17UsesAllowAlways() {
        assertEquals(HostRestartPolicy.BAL_MODE_ALLOW_ALWAYS, HostRestartPolicy.creatorBalMode(36))
        assertEquals(HostRestartPolicy.BAL_MODE_ALLOW_ALWAYS, HostRestartPolicy.creatorBalMode(37))
    }

    @Test
    fun creatorBalModeAndroid14And15UsesLegacyAllowedAndOlderNull() {
        assertEquals(HostRestartPolicy.BAL_MODE_ALLOWED_LEGACY, HostRestartPolicy.creatorBalMode(35))
        assertEquals(HostRestartPolicy.BAL_MODE_ALLOWED_LEGACY, HostRestartPolicy.creatorBalMode(34))
        assertNull(HostRestartPolicy.creatorBalMode(33))
        assertNull(HostRestartPolicy.creatorBalMode(28))
    }

    @Test
    fun withoutExactPermissionUsesSmallWindowAlarmNotSetExactOrAlarmClock() {
        // 无 SCHEDULE_EXACT_ALARM 时 setExact / setAlarmClock 均抛 SecurityException，只能走 setWindow 非精确窗口。
        // （Android 16 及以下；API 37+ 见 android17AlwaysSoftRelaunchBecauseBalBlocksAlarmActivity。）
        assertEquals(
            HostRestartPolicy.Path.NONEXACT_WINDOW_ALARM,
            HostRestartPolicy.pathFor(sdkInt = 36, canScheduleExact = false, hasAlarm = true, patchMode = false),
        )
        assertEquals(
            HostRestartPolicy.Path.NONEXACT_WINDOW_ALARM,
            HostRestartPolicy.pathFor(sdkInt = 31, canScheduleExact = false, hasAlarm = true, patchMode = false),
        )
    }

    @Test
    fun android17AlwaysSoftRelaunchBecauseBalBlocksAlarmActivity() {
        // Android 17 (API 37) 真机实证：闹钟 PendingIntent 拉起 Activity 被 BAL 拦掉（精确权限有没有都一样）。
        assertEquals(
            HostRestartPolicy.Path.SOFT_RELAUNCH,
            HostRestartPolicy.pathFor(sdkInt = 37, canScheduleExact = false, hasAlarm = true, patchMode = false),
        )
        assertEquals(
            HostRestartPolicy.Path.SOFT_RELAUNCH,
            HostRestartPolicy.pathFor(sdkInt = 37, canScheduleExact = true, hasAlarm = true, patchMode = false),
        )
    }

    @Test
    fun exactPermissionOrPre31UsesExactAlarm() {
        assertEquals(
            HostRestartPolicy.Path.EXACT_ALARM,
            HostRestartPolicy.pathFor(sdkInt = 36, canScheduleExact = true, hasAlarm = true, patchMode = false),
        )
        assertEquals(
            HostRestartPolicy.Path.EXACT_ALARM,
            HostRestartPolicy.pathFor(sdkInt = 30, canScheduleExact = false, hasAlarm = true, patchMode = false),
        )
    }

    @Test
    fun patchOrMissingAlarmUsesSoftRelaunch() {
        assertEquals(
            HostRestartPolicy.Path.SOFT_RELAUNCH,
            HostRestartPolicy.pathFor(sdkInt = 37, canScheduleExact = true, hasAlarm = true, patchMode = true),
        )
        assertEquals(
            HostRestartPolicy.Path.SOFT_RELAUNCH,
            HostRestartPolicy.pathFor(sdkInt = 37, canScheduleExact = true, hasAlarm = false, patchMode = false),
        )
    }

    @Test
    fun killHappensAfterMenuCloseFlushAndBeforeAlarmTrigger() {
        check(HostRestartPolicy.KILL_DELAY_MS > 500L) { "kill must happen after menu close (~204ms) + flush" }
        check(HostRestartPolicy.KILL_DELAY_MS < HostRestartPolicy.ALARM_TRIGGER_DELAY_MS) {
            "process must die before alarm triggers"
        }
    }
}
