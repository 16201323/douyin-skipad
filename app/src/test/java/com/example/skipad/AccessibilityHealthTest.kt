package com.example.skipad

import android.content.ComponentName
import android.provider.Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 无障碍被系统断开时授权可能仍在，用于区分「未授权」与「连接丢失」。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AccessibilityHealthTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val component get() = ComponentName(context, SkipAdAccessibilityService::class.java).flattenToString()

    @Test fun authorizationSurvivesConnectionLoss() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "other.service/Other:$component")
        assertTrue("服务未连接但授权仍在时，应报告为已授权", SkipAdAccessibilityService.isConfigured(context))
    }

    @Test fun missingOrForeignAuthorizationIsUnconfigured() {
        for (value in listOf(null, "", "other.service/Other",
            "com.example.skipad/com.example.skipad.OtherService")) {
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value)
            assertFalse("$value", SkipAdAccessibilityService.isConfigured(context))
        }
    }
}
