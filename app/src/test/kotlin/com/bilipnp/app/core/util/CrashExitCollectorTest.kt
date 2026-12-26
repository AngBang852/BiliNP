package com.bilipnp.app.core.util

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashExitCollectorTest {

    @Test
    fun recordsCrashAnrNativeAndSystemKills() {
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_CRASH))
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_ANR))
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_SIGNALED))
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_INITIALIZATION_FAILURE))
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE))
        assertTrue(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_DEPENDENCY_DIED))
    }

    @Test
    fun skipsNormalLifecycleExits() {
        assertFalse(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertFalse(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_USER_STOPPED))
        assertFalse(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_PERMISSION_CHANGE))
        assertFalse(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE))
        assertFalse(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_PACKAGE_UPDATED))
        assertFalse(CrashExitCollector.shouldRecordReason(ApplicationExitInfo.REASON_FREEZER))
    }

    @Test
    fun labelsDistinguishCrashKinds() {
        assertEquals("Native 崩溃", CrashExitCollector.reasonLabel(ApplicationExitInfo.REASON_CRASH_NATIVE))
        assertEquals("Java 崩溃", CrashExitCollector.reasonLabel(ApplicationExitInfo.REASON_CRASH))
        assertEquals("ANR 无响应", CrashExitCollector.reasonLabel(ApplicationExitInfo.REASON_ANR))
        assertEquals("低内存被系统回收", CrashExitCollector.reasonLabel(ApplicationExitInfo.REASON_LOW_MEMORY))
    }
}
