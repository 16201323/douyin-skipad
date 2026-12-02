package com.example.skipad

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowTransportControls
import java.time.Duration

@Implements(MediaController.TransportControls::class)
class FastCountingTransportShadow : ShadowTransportControls() {
    @Implementation override fun skipToNext() { super.skipToNext(); count++ }
    companion object { var count = 0 }
}

/** 验证极速模式（fastSkip）能把端到端跳过压到 200ms 内，同时保留确认窗口防瞬间误判。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [RootWindowShadow::class, QueryNodeShadow::class, FastCountingTransportShadow::class])
class FastSkipLatencyTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val pkg = "com.ss.android.ugc.aweme"
    private lateinit var reader: SkipAdAccessibilityService
    private var media: MediaController? = null

    private fun node(text: String = "", id: String? = null, bounds: Rect = Rect(10, 600, 100, 630)) =
        AccessibilityNodeInfo.obtain().apply {
            this.text = text; packageName = pkg; isVisibleToUser = true
            viewIdResourceName = id; setBoundsInScreen(bounds)
        }

    private fun player(ad: String? = null): AccessibilityNodeInfo {
        val root = node(bounds = Rect(0, 0, 1080, 1920))
        shadowOf(root).addChild(node("第12集"))
        shadowOf(root).addChild(node("选集"))
        if (ad != null) shadowOf(root).addChild(node(ad))
        return root
    }

    @Before fun setup() {
        FastCountingTransportShadow.count = 0
        ConfigManager::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit().clear().commit()
        ConfigManager.get(context).fastSkip = true
        shadowOf(context.getSystemService(Context.POWER_SERVICE) as PowerManager).setIsInteractive(true)
        shadowOf(context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setKeyguardLocked(false)
        ShadowSettings.setCanDrawOverlays(true)
        RootWindowShadow.root = player()
        reader = Robolectric.buildService(SkipAdAccessibilityService::class.java).create().get()
        reader.javaClass.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(reader)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
    }

    @After fun cleanup() {
        stopLeakedFloatingService()
        RootWindowShadow.onRead = null; RootWindowShadow.root = null
        media = null
        SkipAdAccessibilityService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun startService() {
        ConfigManager.get(context).apply { autoSkip = true; detectIntervalMs = 2000 }
        media = MediaSession(context, "test").controller.also {
            shadowOf(it).setPackageName(pkg)
            shadowOf(context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager).addController(it)
        }
        floatingServiceOnTestLooper().get().onStartCommand(
            Intent(context, FloatingButtonService::class.java).setAction(FloatingButtonService.ACTION_START), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun contentChanged() {
        reader.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = pkg
        })
    }

    @Test fun highConfidenceAdIsSkippedWithin200msInFastMode() {
        startService()
        RootWindowShadow.root = player("5秒后可继续看下一集")
        contentChanged()
        // 首次观测靠事件（极速模式节流 ~40ms）+ HIGH 确认窗口 50ms + 动作执行，应在 200ms 内完成。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(190))
        assertEquals("极速模式下 HIGH 证据应在 200ms 内触发 skipToNext",
            PlaybackState.ACTION_SKIP_TO_NEXT, shadowOf(media!!.transportControls).lastPerformedAction)
    }

    @Test fun fastModeDoesNotSkipInstantlyConfirmationWindowStillHolds() {
        startService()
        RootWindowShadow.root = player("5秒后可继续看下一集")
        contentChanged()
        // 30ms 内 HIGH 确认窗口（50ms）还没到，不应跳过——保留确认窗口防止单帧瞬态误判。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30))
        assertNotEquals(PlaybackState.ACTION_SKIP_TO_NEXT, shadowOf(media!!.transportControls).lastPerformedAction)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(170))
        assertEquals(PlaybackState.ACTION_SKIP_TO_NEXT, shadowOf(media!!.transportControls).lastPerformedAction)
    }
}
