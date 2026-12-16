package com.example.skipad

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.ViewConfiguration
import java.util.concurrent.atomic.AtomicLong
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import android.widget.RemoteViews

/**
 * 悬浮按钮服务
 *
 * 交互逻辑（参考苹果小白点）：
 * - 正常状态：
 *   - 点击 → 跳过广告
 *   - 长按 → 进入隐身状态
 *   - 拖动 → 移动位置
 * - 收起状态：
 *   - 按钮靠边显示为半透明小长条
 *   - 点击 → 恢复正常状态
 *
 * 显示逻辑：
 * - 用户启动后常驻显示，主动停止后保持停止。
 * - 广告识别、请求发送、页面确认分开处理；操作始终限定在当前目标应用。
 */
class FloatingButtonService : Service() {

    companion object {
        private const val TAG = "SkipAd_Floating"
        private const val CHANNEL_ID = "skip_ad_floating_channel"
        private const val NOTIFICATION_ID = 1

        const val ACTION_START = "com.example.skipad.START_FLOATING"
        const val ACTION_STOP = "com.example.skipad.STOP_FLOATING"
        const val ACTION_REFRESH = "com.example.skipad.REFRESH_FLOATING"
        const val ACTION_PAUSE_AUTO = "com.example.skipad.PAUSE_AUTO"
        const val ACTION_RESUME_AUTO = "com.example.skipad.RESUME_AUTO"
        const val ACTION_SHOW_FLOATING = "com.example.skipad.SHOW_FLOATING"
        const val ACTION_HIDE_FLOATING = "com.example.skipad.HIDE_FLOATING"
        const val ACTION_OPEN_ACCESSIBILITY = "com.example.skipad.OPEN_ACCESSIBILITY"
        @Volatile private var runningInstance: FloatingButtonService? = null

        internal fun isRunning(): Boolean = runningInstance?.pollingStarted == true

        internal fun onRulesChanged() {
            val service = runningInstance ?: return
            service.interactionGeneration.incrementAndGet()
            service.scheduleDetection(0L, "rules_changed")
        }

        internal fun onAccessibilityChange(pkg: String?, windowChange: Boolean) {
            val service = runningInstance ?: return
            if (!service.pollingStarted) return
            val config = ConfigManager.get(service)
            if (!config.autoSkip && service.pendingSkip == null) return
            if (!windowChange && (pkg == null || !config.isAppEnabled(pkg))) return
            val now = SystemClock.uptimeMillis()
            // 极速模式下把内容变化的节流从 80ms 收紧到 40ms，让确认窗口的第二次观测尽快到位。
            val throttle = if (config.fastSkip) 40L else 80L
            val minGap = if (config.fastSkip) 20L else 30L
            val delay = if (windowChange) 0L else maxOf(minGap, service.lastDetectionAt + throttle - now)
            // 布局/内容分层：布局事件（windowChange=true）走廉价复选快速路径，内容事件始终全量扫描。
            service.scheduleDetection(delay, if (windowChange) "event-window" else "event-content")
        }
    }

    private lateinit var windowManager: WindowManager
    private var floatingView: FloatingView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var isStealth = false           // 是否隐身（收起）状态
    private var normalX = 0                 // 收起前的 x 坐标（恢复位置用，修 Bug1）
    private var normalWidth = 0             // 收起前的宽度（恢复尺寸用）
    private var normalHeight = 0            // 收起前的高度（恢复尺寸用）
    private var screenWidth = 0

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var detectionThread: HandlerThread
    private lateinit var detectionHandler: Handler
    @Volatile private var pollingStarted = false
    @Volatile private var interactionActive = false
    // 最近一次检测线程确认的已启用目标 App；主线程据此自适应轮询间隔，避免主线程读节点。
    @Volatile private var lastTargetApp: String? = null
    // 上次全量扫描命中的目标窗口 ID；布局事件据此做廉价复选，选中窗口未变则跳过全量扫描。
    @Volatile private var lastSelectedWindowId: Int? = null
    private val interactionGeneration = AtomicLong(0L)
    private var dragFramePending = false
    private val dragPositionFrame = Runnable {
        if (dragFramePending) {
            dragFramePending = false
            applyDragPosition()
        }
    }
    private val adGate = AdSkipGate()
    private data class PendingSkip(
        val target: String,
        val scope: String,
        val startedAt: Long,
        val automatic: Boolean,
        var fallbackTried: Boolean,
        val evidence: AdObservation,
        var clearSince: Long? = null
    )
    @Volatile private var pendingSkip: PendingSkip? = null
    private var scheduledAt: Long? = null
    private var scheduledCause = "poll"
    @Volatile private var lastDetectionAt = 0L
    private var lastNotificationState = ""
    private var lastEvidenceSummary: String? = null
    private val detectionTask = Runnable {
        scheduledAt = null
        val cause = scheduledCause
        // 先复位排队原因，避免本次运行期间发起的合并读到上一轮遗留值。
        scheduledCause = "poll"
        runDetection(cause)
    }

    /** 检测状态和跨进程查询串行在专用线程；主线程只处理窗口与触摸。 */
    private fun scheduleDetection(delayMs: Long, cause: String) {
        if (!pollingStarted) return
        if (Looper.myLooper() != detectionHandler.looper) {
            detectionHandler.post { scheduleDetection(delayMs, cause) }
            return
        }
        if (interactionActive) {
            adGate.cancelCandidate()
            pendingSkip?.clearSince = null
            return
        }
        val due = SystemClock.uptimeMillis() + delayMs.coerceAtLeast(0L)
        if (scheduledAt?.let { it <= due } == true) {
            // 内容事件合并进已排队的窗口事件时升级为全量扫描，保证内容变化不会被布局事件的廉价复选吞掉。
            if (cause == "event-content" && scheduledCause == "event-window") scheduledCause = "event-content"
            return
        }
        detectionHandler.removeCallbacks(detectionTask)
        scheduledAt = due
        // 反向同理：窗口事件抢到更早的执行时机时，保留已排队内容事件的全量意图。
        scheduledCause = if (scheduledCause == "event-content" && cause == "event-window") "event-content" else cause
        detectionHandler.postAtTime(detectionTask, due)
    }

    private fun runDetection(cause: String) {
        if (!pollingStarted) return
        if (Looper.myLooper() != detectionHandler.looper) {
            scheduleDetection(0L, cause)
            return
        }
        if (interactionActive) {
            adGate.cancelCandidate()
            pendingSkip?.clearSince = null
            return
        }
        lastDetectionAt = SystemClock.uptimeMillis()
        try {
            val config = ConfigManager.get(this)
            val pending = pendingSkip
            if (pending != null) {
                if (pending.automatic && !config.autoSkip) {
                    pendingSkip = null
                    adGate.cancelCandidate()
                } else verifyPendingSkip()
            } else if (config.autoSkip) {
                tryAutoSkip(cause)
            } else adGate.cancelCandidate()
            if (pendingSkip != null) scheduleDetection(100L, "verify")
        } catch (e: Exception) {
            adGate.cancelCandidate()
            pendingSkip = null
            Log.e(TAG, "广告检测失败，不执行跳过", e)
            RecognitionHistory.record(this, "检测异常", "检测中发生 ${e.javaClass.simpleName}，本次未执行跳过")
        }
    }

    // 贴边收起：拖到屏幕边缘并持续 2 秒不动 → 自动收起成小长方形
    private var edgeHoldRunnable: Runnable? = null
    private val edgeHoldMs = 2000L          // 贴边持续多久触发收起
    private val edgeThresholdDp = 14        // 距离屏幕边缘多少 dp 以内算「贴边」

    // 定时检测前台应用
    private val foregroundChecker = object : Runnable {
        override fun run() {
            if (!pollingStarted) return
            val config = ConfigManager.get(this@FloatingButtonService)
            checkAccessibilityHealth(config)
            try {
                checkShouldShow()
                // 无障碍连接状态参与通知刷新，服务断开后立即把常驻通知切到醒目提示。
                val accessible = SkipAdAccessibilityService.isRunning()
                val configured = accessible || SkipAdAccessibilityService.isConfigured(this@FloatingButtonService)
                val notificationState = "${config.autoSkip}:$accessible:$configured:${config.floatingEnabled}:${Settings.canDrawOverlays(this@FloatingButtonService)}"
                if (notificationState != lastNotificationState) {
                    RecognitionHistory.record(this@FloatingButtonService, "运行状态",
                        "自动识别${if (config.autoSkip) "开启" else "暂停"}；无障碍${if (accessible) "已连接" else "未连接"}；悬浮窗${if (config.floatingEnabled) "开启" else "关闭"}")
                    if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, createNotification())
                    }
                    lastNotificationState = notificationState
                }
                runDetection("poll")
            } catch (e: Exception) {
                Log.e(TAG, "悬浮窗保活检测异常", e)
                RecognitionHistory.record(this@FloatingButtonService, "检测异常", "运行状态检查发生 ${e.javaClass.simpleName}，将继续重试")
            }

            // 自适应轮询：极速模式在目标 App 内用更密轮询压低首次观测延迟；
            // 非目标/黑屏时放缓以省资源。lastTargetApp 由检测线程在 tryAutoSkip 中维护，
            // 避免主线程读节点树（读屏必须在检测线程，否则阻塞 UI）。
            val inTargetApp = config.autoSkip && lastTargetApp != null
            val interval = when {
                !inTargetApp -> ConfigManager.DEFAULT_IDLE_POLL_MS.toLong()
                config.fastSkip -> ConfigManager.DEFAULT_FAST_POLL_MS.toLong()
                else -> config.detectIntervalMs.toLong()
            }
            if (pollingStarted && (config.autoSkip || config.floatingEnabled))
                handler.postDelayed(this, interval)
        }
    }

    // 无障碍服务被系统静默断开后，本服务与悬浮窗仍在运行，用户会误以为自动跳过正常。
    // 只在断开时提示一次，恢复连接后重新武装。
    private var accessibilityLostAlerted = false

    private fun checkAccessibilityHealth(config: ConfigManager) {
        if (SkipAdAccessibilityService.isRunning()) {
            if (accessibilityLostAlerted) {
                accessibilityLostAlerted = false
                RecognitionHistory.record(this, "服务连接", "无障碍服务已重新连接，自动跳过恢复")
            }
            return
        }
        if (!config.autoSkip || accessibilityLostAlerted) return
        accessibilityLostAlerted = true
        val configured = SkipAdAccessibilityService.isConfigured(this)
        val message = if (configured) "无障碍服务连接已断开，自动跳过暂时失效；点击通知栏可重新开启"
            else "无障碍服务已被关闭，自动跳过暂时失效；点击通知栏可重新开启"
        RecognitionHistory.record(this, "服务连接", message)
        // 悬浮窗仍在，必须主动告知；否则用户会以为跳过只是“没识别到”。
        handler.post {
            if (pollingStarted) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        screenWidth = resources.displayMetrics.widthPixels
        detectionThread = HandlerThread("SkipAdDetection", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        detectionHandler = Handler(detectionThread.looper)
        runningInstance = this

    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val config = ConfigManager.get(this)
        if (intent?.action == ACTION_STOP) {
            RecognitionHistory.record(this, "运行状态", "用户停止自动识别及悬浮窗")
            config.floatingEnabled = false
            config.autoSkip = false
            pollingStarted = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_PAUSE_AUTO) config.autoSkip = false
        if (intent?.action == ACTION_RESUME_AUTO) config.autoSkip = true
        if (intent?.action == ACTION_SHOW_FLOATING) config.floatingEnabled = true
        if (intent?.action == ACTION_HIDE_FLOATING) config.floatingEnabled = false
        RecognitionHistory.record(this, "运行状态", "自动识别${if (config.autoSkip) "开启" else "暂停"}；悬浮窗${if (config.floatingEnabled) "开启" else "关闭"}")
        // 暂停立刻作废正在查询的结果，避免队列清理之前仍发送请求。
        if (!config.autoSkip) {
            interactionGeneration.incrementAndGet()
            detectionHandler.post {
                pendingSkip = null
                adGate.cancelCandidate()
                detectionHandler.removeCallbacks(detectionTask)
                scheduledAt = null
            }
        }
        if ((intent == null && !config.autoSkip && !config.floatingEnabled) ||
            (!config.autoSkip && config.floatingEnabled && !Settings.canDrawOverlays(this))) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, createNotification())
            checkShouldShow()
            if (intent?.action == ACTION_REFRESH && floatingView?.isAttachedToWindow == true) refreshButtonStyle()
            if (!pollingStarted) {
                pollingStarted = true
                Log.d(TAG, "启动唯一检测轮询")
                Log.i(TAG, "AdPipeline started auto=${config.autoSkip} fallback_ms=${config.detectIntervalMs}")
            }
            handler.removeCallbacks(foregroundChecker)
            if (config.autoSkip || config.floatingEnabled) handler.post(foregroundChecker)
        } catch (e: Exception) {
            Log.e(TAG, "启动悬浮窗失败", e)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun createNotification(): Notification {
        val config = ConfigManager.get(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "广告跳过服务", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "自动跳过状态与暂停恢复控制"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val accessibilityConnected = SkipAdAccessibilityService.isRunning()
        val accessibilityConfigured = accessibilityConnected ||
            SkipAdAccessibilityService.isConfigured(this)
        val automaticStatus = if (!config.autoSkip) "自动跳过已暂停"
            else if (accessibilityConnected) "自动跳过运行中"
            else if (accessibilityConfigured) "无障碍服务已断开 · 点此重新连接"
            else "无障碍服务未开启 · 点此开启"
        val automaticAction = PendingIntent.getService(this, 1, Intent(this, FloatingButtonService::class.java).apply {
            action = if (config.autoSkip) ACTION_PAUSE_AUTO else ACTION_RESUME_AUTO
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val showButton = config.floatingEnabled && Settings.canDrawOverlays(this)
        val floatingAction = if (!showButton && !Settings.canDrawOverlays(this)) {
            // 缺授权时直接打开 Activity 引导，不通过服务间接拉起设置页。
            PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java).apply {
                action = ACTION_SHOW_FLOATING
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        } else PendingIntent.getService(this, 2, Intent(this, FloatingButtonService::class.java).apply {
            action = if (showButton) ACTION_HIDE_FLOATING else ACTION_SHOW_FLOATING
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun controls(expanded: Boolean) = RemoteViews(packageName,
            if (expanded) R.layout.notification_expanded else R.layout.notification_compact).apply {
            setTextViewText(R.id.notification_status, if (expanded) automaticStatus
                else if (!config.autoSkip) "已暂停" else if (accessibilityConnected) "自动运行" else "无障碍断开")
            setTextViewText(R.id.notification_auto, if (config.autoSkip) "暂停识别" else "恢复识别")
            setTextViewText(R.id.notification_floating, if (showButton) "隐藏悬浮窗" else "显示悬浮窗")
            setOnClickPendingIntent(R.id.notification_auto, automaticAction)
            setOnClickPendingIntent(R.id.notification_floating, floatingAction)
            if (expanded) setTextViewText(R.id.notification_detail,
                if (showButton) "手动按钮已显示 · 两个开关可独立控制" else "手动按钮已隐藏 · 自动识别可独立运行")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("抖音跳广告助手")
            .setContentText(automaticStatus)
            .setSmallIcon(R.drawable.ic_skip)
            .setColor(getColor(R.color.ui_accent))
            .setShowWhen(false)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(controls(false))
            .setCustomBigContentView(controls(true))
            .setContentIntent(if (config.autoSkip && !accessibilityConnected)
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).apply {
                    action = ACTION_OPEN_ACCESSIBILITY
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            else PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    /**
     * 创建并显示悬浮按钮
     */
    private fun showFloatingButton(): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        // 引用存在且仍挂在窗口上 → 无需重建，直接复用
        if (floatingView?.isAttachedToWindow == true) return true
        // 残留引用：View 已被系统回收或从窗口移除（权限变化、系统回收等），
        // 但 floatingView 引用还在，旧逻辑会直接 return 导致永远不重建。
        // 这里清空引用，走下面的重建流程。
        floatingView = null
        val button = FloatingView(this)

        val density = resources.displayMetrics.density
        val sizePx = (ConfigManager.get(this).buttonSize * density).toInt()

        layoutParams = WindowManager.LayoutParams(
            sizePx,  // 固定宽度
            sizePx,  // 固定高度（圆形时宽高相等）
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            // 是否保存与坐标正负无关；上半屏的 y 为负数。
            val config = ConfigManager.get(this@FloatingButtonService)
            x = if (config.hasSavedPosition) config.buttonX else (60 * density).toInt()
            y = if (config.hasSavedPosition) config.buttonY else 0
        }

        setupButtonEvents(button)
        floatingView = button
        try {
            windowManager.addView(button, layoutParams)
        } catch (e: Exception) {
            floatingView = null
            Log.e(TAG, "无法创建悬浮窗", e)
            return false
        }
        Log.d(TAG, "悬浮按钮已显示")

        // 重建后恢复收起态：若之前处于收起态（小长方形），View 被系统移除重建会丢失该状态，
        // 这里重新应用收起布局，保证重建前后形态一致。
        if (isStealth) enterStealth()
        return true
    }

    /**
     * 设置按钮的点击、拖动、长按事件
     */
    private fun setupButtonEvents(button: View) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        var downTime = 0L
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        button.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    interactionActive = true
                    interactionGeneration.incrementAndGet()
                    detectionHandler.post {
                        adGate.cancelCandidate()
                        pendingSkip?.clearSince = null
                    }
                    initialX = layoutParams!!.x
                    initialY = layoutParams!!.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    downTime = event.eventTime
                    cancelEdgeHold()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (initialTouchX - event.rawX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) isDragging = true
                    if (isStealth) {
                        if (kotlin.math.abs(dx) > 30) {
                            restoreFromStealth()
                            initialX = layoutParams!!.x
                            initialY = layoutParams!!.y
                            initialTouchX = event.rawX
                            initialTouchY = event.rawY
                        }
                    } else if (isDragging) {
                        layoutParams!!.x = initialX + dx
                        layoutParams!!.y = initialY + dy
                        if (!dragFramePending) {
                            dragFramePending = true
                            button.postOnAnimation(dragPositionFrame)
                        }
                        if (isViewAtEdge()) scheduleEdgeHold() else cancelEdgeHold()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    cancelEdgeHold()
                    if (isDragging && !isStealth) {
                        val finalX = initialX + (initialTouchX - event.rawX).toInt()
                        val finalY = initialY + (event.rawY - initialTouchY).toInt()
                        if (layoutParams!!.x != finalX || layoutParams!!.y != finalY) {
                            layoutParams!!.x = finalX
                            layoutParams!!.y = finalY
                            dragFramePending = true
                        }
                    }
                    flushDragPosition()
                    if (isDragging && !isStealth) saveButtonPosition()
                    val pressDuration = event.eventTime - downTime
                    finishInteraction()
                    if (!isDragging) {
                        if (pressDuration > 600) {
                            if (isStealth) restoreFromStealth() else enterStealth()
                        } else {
                            if (isStealth) restoreFromStealth() else performSkip()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelEdgeHold()
                    flushDragPosition()
                    if (isDragging && !isStealth) saveButtonPosition()
                    finishInteraction()
                    true
                }
                else -> true
            }
        }
    }

    private fun applyDragPosition() {
        val view = floatingView ?: return
        val params = layoutParams ?: return
        if (!view.isAttachedToWindow) return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "悬浮窗移动失败", e)
        }
    }

    private fun flushDragPosition() {
        if (!dragFramePending) return
        floatingView?.removeCallbacks(dragPositionFrame)
        dragFramePending = false
        applyDragPosition()
    }

    private fun finishInteraction() {
        interactionGeneration.incrementAndGet()
        interactionActive = false
        scheduleDetection(100L, "touch-end")
    }

    /** 判断悬浮按钮是否已贴近屏幕左/右边缘（用于触发贴边 2 秒自动收起） */
    private fun isViewAtEdge(): Boolean {
        val lp = layoutParams ?: return false
        val density = resources.displayMetrics.density
        val threshold = (edgeThresholdDp * density).toInt()
        // gravity = END：lp.x 是相对右边缘的偏移，x<=threshold 表示贴近屏幕右边缘；
        // view 左边 = screenWidth - lp.x - lp.width，<=threshold 表示贴近屏幕左边缘。
        val atRightEdge = lp.x <= threshold
        val atLeftEdge = (screenWidth - lp.x - lp.width) <= threshold
        return atRightEdge || atLeftEdge
    }

    /** 启动贴边 2 秒计时，到点自动收起（已在计时中则不重复启动） */
    private fun scheduleEdgeHold() {
        if (edgeHoldRunnable != null) return
        edgeHoldRunnable = Runnable {
            edgeHoldRunnable = null
            if (!isStealth) enterStealth()
        }
        handler.postDelayed(edgeHoldRunnable!!, edgeHoldMs)
    }

    /** 取消贴边收起计时 */
    private fun cancelEdgeHold() {
        edgeHoldRunnable?.let { handler.removeCallbacks(it) }
        edgeHoldRunnable = null
    }

    /** 记忆当前悬浮窗位置到 SharedPreferences（供下次启动恢复） */
    private fun saveButtonPosition() {
        val lp = layoutParams ?: return
        ConfigManager.get(this).apply {
            buttonX = lp.x
            buttonY = lp.y
        }
        Log.d(TAG, "已记忆悬浮窗位置: x=${lp.x}, y=${lp.y}")
    }

    /**
     * 手动点击触发的跳过（弹 Toast 提示）
     */
    private fun performSkip() {
        triggerSkip(isAuto = false)
    }

    /**
     * 统一的跳过入口：手动点击与自动检测都走这里，保证行为与统计一致。
     * @param isAuto true=自动检测触发（不弹 Toast，避免打扰）；false=手动点击
     */
    private fun triggerSkip(isAuto: Boolean, target: String? = null) {
        if (!pollingStarted) return
        if (Looper.myLooper() != detectionHandler.looper) {
            detectionHandler.post { triggerSkip(isAuto, target) }
            return
        }
        submitSkip(isAuto, target ?: ForegroundAppResolver.current(this), null)
    }

    private fun showSkipMessage(message: String) {
        handler.post {
            if (pollingStarted) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun submitSkip(isAuto: Boolean, target: String?, expected: AdObservation?) {
        if (!pollingStarted || interactionActive || pendingSkip != null ||
            (isAuto && !ConfigManager.get(this).autoSkip)) return
        val generation = interactionGeneration.get()
        if (target == null || !ConfigManager.get(this).isAppEnabled(target)) {
            if (!isAuto) showSkipMessage("请先打开已勾选的目标应用")
            return
        }
        // 明确广告提示（HIGH）刚由本轮扫描在同一窗口内确认。倒计时广告总共只有 3~4 秒，
        // 发送前再跑一次全量节点扫描会把指令推迟到倒计时结束，因此仅对自动路径的 HIGH 证据
        // 改用窗口级复核；角标/直播/推广等其余证据与手动路径仍重新读取完整节点树。
        val trusted = expected?.takeIf {
            isAuto && it.isAd && it.confidence == AdConfidence.HIGH &&
                SkipAdAccessibilityService.isRunning() &&
                SkipAdAccessibilityService.matchesVisibleWindow(target, it.windowId)
        }
        val actual = trusted ?: SkipAdAccessibilityService.observeEvidence(target)
        if (isAuto && (actual?.isAd != true || actual.scope != expected?.scope ||
            actual.confidence != expected.confidence || actual.ruleKey != expected.ruleKey ||
            ConfigManager.get(this).adRules.snapshot().version != actual.rulesVersion)) {
            RecognitionHistory.record(this, "复核取消", "广告证据、窗口或规则已变化，取消本次请求并继续检测", actual, target)
            adGate.cancelCandidate()
            return
        }
        if (!canContinueSkip(isAuto, generation)) {
            adGate.cancelCandidate()
            return
        }
        val now = SystemClock.uptimeMillis()
        val hongguo = ConfigManager.get(this).isHongguoApp(target)
        val result: MediaControlService.Companion.SkipResult
        val scrolled: Boolean
        if (hongguo) {
            result = MediaControlService.Companion.SkipResult.FAILED
            if (actual?.isAd != true) {
                if (!isAuto) showSkipMessage("当前没有可上滑的红果广告")
                return
            }
            scrolled = SkipAdAccessibilityService.trySkipByScroll(target, actual) { canContinueSkip(isAuto, generation) }
            if (!scrolled) {
                RecognitionHistory.record(this, "翻页未执行", "未能在当前红果广告窗口上滑", actual, target)
                adGate.markFailed(now)
                return
            }
        } else {
            result = MediaControlService.skipDouyinAd(this, target) {
                canContinueSkip(isAuto, generation) && (!isAuto ||
                    (ConfigManager.get(this).adRules.snapshot().version == actual?.rulesVersion &&
                        SkipAdAccessibilityService.matchesVisibleWindow(target, actual.windowId)))
            }
            scrolled = result == MediaControlService.Companion.SkipResult.FAILED && actual?.isAd == true &&
                SkipAdAccessibilityService.trySkipByScroll(target, actual) { canContinueSkip(isAuto, generation) }
            if (result == MediaControlService.Companion.SkipResult.FAILED && !scrolled) {
                RecognitionHistory.record(this, "发送失败", "未找到可用的媒体会话或广告跳过按钮", actual, target)
                adGate.markFailed(now)
                if (!isAuto) showSkipMessage("未找到可用的播放会话或跳过按钮")
                return
            }
        }
        if (actual?.isAd == true) {
            adGate.markSent(actual, now)
            pendingSkip = PendingSkip(target, actual.scope, now, isAuto,
                result == MediaControlService.Companion.SkipResult.CLICKED || scrolled, actual)
            scheduleDetection(100L, "verify")
        }
        if (scrolled) RecognitionHistory.record(this, if (hongguo) "红果上滑" else "兜底跳过",
            "已请求播放器翻页，等待画面确认", actual, target)
        Log.i(TAG, "AdPipeline request t=$now automatic=$isAuto confidence=${actual?.confidence}")
        RecognitionHistory.record(this, "已发送请求", if (actual?.isAd == true) "${if (isAuto) "自动" else "手动"}提交跳过请求，等待画面确认"
            else "手动请求已发送；当前无可确认的广告证据，不计入成功次数", actual, target)
    }

    /** 只在同一播放器内持续观测到广告消失才计数，未知页面不解除广告去重锁。 */
    private fun verifyPendingSkip() {
        val pending = pendingSkip ?: return
        val generation = interactionGeneration.get()
        if (!canContinueSkip(pending.automatic, generation)) {
            pendingSkip = null
            return
        }
        val now = SystemClock.uptimeMillis()
        val config = ConfigManager.get(this)
        // 极速模式：发请求后给一个过渡宽限期。跳过成功时播放器锚点会在广告→正片切换中短暂消失，
        // 此时 inPlayer/scope 瞬态为假，不应立刻放弃；宽限期内继续复核，确认真正离开目标 App 才中止。
        // 保守模式维持原严格判定。
        val fast = config.fastSkip
        val transitionGraceMs = if (fast) 1200L else 0L
        // 极速模式下接口没跳过时更快兜底（点击/翻页），不必干等 2 秒；保守模式维持 2 秒。
        val fallbackDelayMs = if (fast) 600L else 2000L
        if (!config.isAppEnabled(pending.target) ||
            ForegroundAppResolver.current(this) != pending.target) {
            RecognitionHistory.record(this, "确认中止", "目标已离开可操作窗口或被禁用，本次请求未计为成功", pending.evidence)
            pendingSkip = null
            adGate.cancelCandidate()
            return
        }
        val observation = SkipAdAccessibilityService.observeEvidence(pending.target)
        if (config.adRules.snapshot().version != pending.evidence.rulesVersion ||
            (observation != null && observation.rulesVersion != pending.evidence.rulesVersion)) {
            RecognitionHistory.record(this, "确认中止", "规则已变化，本次请求不累计确认次数", pending.evidence)
            pendingSkip = null
            adGate.cancelCandidate()
            return
        }
        // 无法观测（未知页面）才中止；广告证据已消失（NONE）时，即使横屏播放器外壳隐藏导致
        // inPlayer 瞬态为假或窗口已切换，也继续走「确认广告消失」流程，让去重锁随稳定消失释放，
        // 否则首跳过后锁永不释放、下一条广告被永久抑制。仍显示广告但上下文缺失/窗口变化时保持保守中止。
        val adGone = observation?.confidence == AdConfidence.NONE
        if (observation == null || (!adGone && (!observation.inPlayer || observation.scope != pending.scope))) {
            if (!fast || now - pending.startedAt >= transitionGraceMs) {
                val reason = when {
                    observation == null -> "无法重新读取广告证据"
                    !observation.inPlayer -> "播放器上下文不足或面板遮挡"
                    else -> "播放器窗口已变化"
                }
                RecognitionHistory.record(this, "确认中止", "$reason，本次请求未计为成功", observation ?: pending.evidence)
                pendingSkip = null
                adGate.cancelCandidate()
            }
            // 宽限期内不中止也不调度兜底，下一轮 100ms 复核再判断。
            return
        }
        if (!canContinueSkip(pending.automatic, generation)) {
            adGate.cancelCandidate()
            pending.clearSince = null
            return
        }
        val decision = adGate.evaluate(observation, now)
        decision.recheckMs?.let { scheduleDetection(it, "rearm") }
        if (observation.confidence == AdConfidence.NONE) {
            val since = pending.clearSince ?: now.also { pending.clearSince = it }
            if (now - since >= 800L) {
                ConfigManager.get(this).incrementSkipCount()
                RecognitionHistory.record(this, "已确认跳过", "同一播放器内广告稳定消失", pending.evidence)
                Log.i(TAG, "AdPipeline confirmed t=$now request_to_confirm_ms=${now - pending.startedAt}")
                pendingSkip = null
                return
            }
        } else {
            pending.clearSince = null
            if (observation.isAd && !pending.fallbackTried && now - pending.startedAt >= fallbackDelayMs) {
                pending.fallbackTried = true
                val clicked = SkipAdAccessibilityService.trySkipByClick(pending.target) {
                    canContinueSkip(pending.automatic, generation)
                }
                val scrolled = !clicked && SkipAdAccessibilityService.trySkipByScroll(pending.target, pending.evidence) {
                    canContinueSkip(pending.automatic, generation)
                }
                RecognitionHistory.record(this, if (clicked || scrolled) "兜底跳过" else "兜底不可用",
                    when {
                        clicked -> "媒体请求后广告仍在，已请求点击广告跳过按钮，等待画面确认"
                        scrolled -> "媒体请求后广告仍在，已请求播放器翻页，等待画面确认"
                        else -> "媒体请求后广告仍在，未找到可安全操作的跳过按钮或纵向播放器"
                    }, pending.evidence)
            }
        }
        if (now - pending.startedAt >= 6000L) {
            RecognitionHistory.record(this, "未确认跳过", "已发送请求，但未观察到广告稳定消失", pending.evidence)
            Log.i(TAG, "AdPipeline unconfirmed t=$now")
            pendingSkip = null
        }
    }

    private fun tryAutoSkip(cause: String) {
        val generation = interactionGeneration.get()
        val target = ForegroundAppResolver.current(this)
        if (!canContinueSkip(true, generation)) {
            adGate.cancelCandidate()
            return
        }
        // 布局/内容分层：布局事件只重新确认选中窗口几何（毫秒级，不遍历节点树）；
        // 选中窗口与上次全量扫描一致时直接跳过全量扫描——内容未变时结果必然相同。
        // 复选失败（返回 null）或窗口变化时落入全量路径，保持原有状态记录与日志语义。
        if (cause == "event-window" && target != null) {
            val selection = SkipAdAccessibilityService.revalidateTarget()
            if (selection != null && selection.second == target &&
                selection.first == lastSelectedWindowId) return
        }
        if (!SkipAdAccessibilityService.isRunning() || target == null ||
            !ConfigManager.get(this).isAppEnabled(target)) {
            val unavailable = when {
                !SkipAdAccessibilityService.isRunning() -> "无障碍尚未连接，无法自动识别"
                target == null -> "未发现可操作的目标应用窗口，未执行识别"
                else -> "当前不在已启用的目标应用，未执行识别"
            }
            if (lastEvidenceSummary != unavailable) {
                lastEvidenceSummary = unavailable
                RecognitionHistory.record(this, "识别状态", unavailable)
            }
            lastTargetApp = null
            adGate.cancelCandidate()
            return
        }
        lastTargetApp = target
        val start = SystemClock.uptimeMillis()
        val observation = SkipAdAccessibilityService.observeEvidence(target)
        // 记录本次全量扫描命中的窗口；观测失败时保留旧值，避免事件风暴中反复重置快速路径。
        lastSelectedWindowId = observation?.windowId ?: lastSelectedWindowId
        val now = SystemClock.uptimeMillis()
        if (!canContinueSkip(true, generation)) {
            adGate.cancelCandidate()
            return
        }
        val summary = "${observation?.scope} ${observation?.confidence} ${observation?.reason}"
        if (summary != lastEvidenceSummary) {
            lastEvidenceSummary = summary
            Log.i(TAG, "AdPipeline observation t=$now scan_ms=${now - start} $summary")
            RecognitionHistory.record(this, "识别结果", observation?.reason?.substringBefore(" episode=") ?: "当前窗口不可读或不属于目标应用", observation, target)
        }
        val decision = adGate.evaluate(observation, now)
        if (decision.newCandidate) {
            RecognitionHistory.record(this, "等待二次确认", "检测到广告证据，复核后再发送请求", observation, target)
            Log.i(TAG, "AdPipeline candidate t=$now cause=$cause scan_ms=${now - start} " +
                "confidence=${observation?.confidence} reason=${observation?.reason}")
        }
        decision.recheckMs?.let { scheduleDetection(it, "confirm") }
        if (decision.send) submitSkip(true, target, observation)
    }

    private fun canContinueSkip(automatic: Boolean, generation: Long): Boolean =
        pollingStarted && !interactionActive && generation == interactionGeneration.get() &&
            (!automatic || ConfigManager.get(this).autoSkip)

    /**
     * 进入收起状态：变成小长方形贴边显示（不再藏 2/3 + 变透明）
     */
    private fun enterStealth() {
        flushDragPosition()
        val button = floatingView ?: return
        val lp = layoutParams ?: return
        val density = resources.displayMetrics.density

        // 保存当前位置和尺寸，恢复时还原（修 Bug1：旧逻辑恢复时不还原，导致按钮停在边缘/尺寸错乱）
        normalX = lp.x
        normalWidth = lp.width
        normalHeight = lp.height

        // 收起态小长方形尺寸：竖条，宽 10dp、高 55dp（加大以便曲面屏边缘好点中恢复）
        val rectWidth = (10 * density).toInt()
        val rectHeight = (55 * density).toInt()

        // 判断按钮在屏幕左半还是右半，决定贴哪边（跟随当前位置）
        val centerX = screenWidth / 2
        val currentCenterX = screenWidth - lp.x - lp.width / 2

        lp.width = rectWidth
        lp.height = rectHeight

        if (currentCenterX > centerX) {
            // 靠右 → 贴右边缘（gravity 含 END，x=0 即右边缘贴屏幕右边）
            lp.x = 0
        } else {
            // 靠左 → 贴左边缘（END gravity 下 x = 屏宽 - 条宽，使左边缘贴屏幕左边）
            lp.x = screenWidth - rectWidth
        }
        // 垂直方向由 gravity CENTER_VERTICAL 保证居中，y 保持不变

        // 切换为收起态绘制：半透明圆角小长方形（透明度由 onDraw 内部控制）
        button.setCollapsed(true)
        button.alpha = 1.0f

        isStealth = true
        windowManager.updateViewLayout(button, lp)
        Toast.makeText(this, "已收起，点击恢复", Toast.LENGTH_SHORT).show()
        Log.d(TAG, "进入收起状态(小长方形)")
    }

    /**
     * 从收起状态恢复：还原位置、尺寸和正常绘制
     */
    private fun restoreFromStealth() {
        val button = floatingView ?: return
        val lp = layoutParams ?: return

        // 恢复收起前的位置和尺寸
        lp.x = normalX
        lp.width = normalWidth
        lp.height = normalHeight
        button.alpha = 1.0f
        // 恢复正常按钮绘制（不再画小长方形）
        button.setCollapsed(false)

        isStealth = false
        windowManager.updateViewLayout(button, lp)
        Log.d(TAG, "恢复正常状态")
    }

    /**
     * 刷新按钮样式（配置变更后调用）
     */
    private fun refreshButtonStyle() {
        val button = floatingView ?: return
        val config = ConfigManager.get(this)
        val density = resources.displayMetrics.density

        // 触发 FloatingView 重绘：内部 onDraw 会读取最新配置（颜色/形状/文字/内容模式/图片）
        button.updateConfig()

        // 更新固定宽高（尺寸变化时需要更新 LayoutParams）
        val sizePx = (config.buttonSize * density).toInt()
        layoutParams?.width = sizePx
        layoutParams?.height = sizePx
        // 配置变更视为退出收起态，恢复正常绘制（否则尺寸变了但还画小长方形）
        button.setCollapsed(false)
        layoutParams?.let { windowManager.updateViewLayout(button, it) }

        isStealth = false
        Log.d(TAG, "按钮样式已刷新")
    }

    /**
     * 按独立的显示意愿维护手动按钮；按钮关闭或权限撤回均不停止自动检测。
     */
    private fun checkShouldShow() {
        if (!ConfigManager.get(this).floatingEnabled || !Settings.canDrawOverlays(this)) {
            removeFloatingButton()
            return
        }
        // 用户决定：悬浮窗启动后永久显示，不再随前台应用切换而隐藏。
        // 因此 shouldShow 恒为 true，不做任何前台检测与隐藏判断。
        // 同时每次轮询都校验 View 的真实挂载状态：若被系统意外移除（isAttachedToWindow=false），
        // 立即重建，保证悬浮窗始终可见（解决部分 ROM 切换前台时回收 overlay 导致消失的问题）。
        val isAttached = floatingView?.isAttachedToWindow == true
        if (!isAttached) {
            Log.d(TAG, "永久显示: View未挂载(引用=${floatingView != null})，执行重建")
            if (!showFloatingButton()) {
                Log.w(TAG, "悬浮按钮不可用，自动识别继续运行")
                return
            }
        }
        // 确保 View 可见（即使之前被设为 GONE 也恢复）
        if (floatingView?.visibility != View.VISIBLE) {
            floatingView?.visibility = View.VISIBLE
        }
    }

    private fun removeFloatingButton() {
        val button = floatingView ?: return
        interactionGeneration.incrementAndGet()
        interactionActive = false
        button.removeCallbacks(dragPositionFrame)
        dragFramePending = false
        edgeHoldRunnable?.let(handler::removeCallbacks)
        edgeHoldRunnable = null
        if (button.isAttachedToWindow) runCatching { windowManager.removeView(button) }
        floatingView = null
        layoutParams = null
        isStealth = false
    }

    override fun onDestroy() {
        super.onDestroy()
        pollingStarted = false
        if (runningInstance === this) runningInstance = null
        interactionActive = false
        interactionGeneration.incrementAndGet()
        floatingView?.removeCallbacks(dragPositionFrame)
        dragFramePending = false
        handler.removeCallbacksAndMessages(null)
        detectionHandler.removeCallbacksAndMessages(null)
        detectionHandler.post {
            pendingSkip = null
            adGate.cancelCandidate()
            scheduledAt = null
        }
        detectionThread.quitSafely()
        floatingView?.let {
            if (it.isAttachedToWindow) runCatching { windowManager.removeView(it) }
            floatingView = null
        }
    }
}
