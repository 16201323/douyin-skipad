package com.example.skipad

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaSessionManager
import android.service.notification.NotificationListenerService
import android.util.Log

/** 授权后只控制当前可见目标的一个媒体会话，优先选择正在播放的会话。 */
class MediaControlService : NotificationListenerService() {

    companion object {
        private const val TAG = "SkipAd_MediaCtrl"

        enum class SkipResult { SENT, CLICKED, FAILED }

        /** 请求已提交不等于跳过成功；调用者观察页面后再累计统计。 */
        fun skipDouyinAd(context: Context, targetPackage: String, canProceed: () -> Boolean = { true }): SkipResult {
            val config = ConfigManager.get(context)
            if (!canProceed() || !config.isAppEnabled(targetPackage) ||
                ForegroundAppResolver.current(context) != targetPackage) return SkipResult.FAILED
            try {
                val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val component = ComponentName(context, MediaControlService::class.java)
                val controller = manager.getActiveSessions(component)
                    .asSequence().filter { it.packageName == targetPackage }
                    .maxByOrNull { it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
                if (controller != null) {
                    if (!canProceed()) return SkipResult.FAILED
                    controller.transportControls.skipToNext()
                    Log.d(TAG, "已向 $targetPackage 的一个会话发送切集指令，等待页面确认")
                    return SkipResult.SENT
                }
            } catch (e: Exception) {
                Log.e(TAG, "发送媒体指令失败", e)
            }
            return if (canProceed() && SkipAdAccessibilityService.trySkipByClick(targetPackage, canProceed)) {
                SkipResult.CLICKED
            } else SkipResult.FAILED
        }
    }
}
