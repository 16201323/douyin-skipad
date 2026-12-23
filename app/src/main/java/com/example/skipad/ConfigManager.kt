package com.example.skipad

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.reflect.KProperty

/**
 * 配置管理类
 * 负责存储和读取悬浮按钮的样式配置、支持的 App 列表、自动跳过开关等。
 * 使用 SharedPreferences 持久化，应用重启后配置不丢失。
 */
class ConfigManager private constructor(private val context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
    internal val adRules = AdRuleStore(context.applicationContext)

    companion object {
        // 配置键名
        private const val KEY_ENABLED_APPS = "enabled_apps"       // 启用的 App 包名（逗号分隔）
        private const val KEY_BUTTON_X = "button_x"               // 记忆的悬浮窗 x 坐标（-1 表示未设置，用默认位置）
        private const val KEY_BUTTON_Y = "button_y"               // 记忆的悬浮窗 y 坐标（-1 表示未设置）
        private const val KEY_STATS_DATE = "stats_date"           // 当前计数所属日期 yyyy-MM-dd（跨天归零用）
        private const val KEY_STATS_TODAY = "stats_today"         // 今日跳过次数
        private const val KEY_STATS_WEEK = "stats_week"           // 本周跳过次数
        private const val KEY_STATS_WEEK_KEY = "stats_week_key"   // 本周标识 yyyy-ww（跨周归零用）

        // 形状常量
        const val SHAPE_CIRCLE = 0
        const val SHAPE_ROUND_RECT = 1
        const val SHAPE_SQUARE = 2
        const val SHAPE_HEART = 3       // 爱心
        const val SHAPE_STAR = 4        // 五角星
        const val SHAPE_CLOUD = 5       // 云朵
        const val SHAPE_TRIANGLE = 6    // 三角形

        // 内容模式常量
        const val CONTENT_TEXT = 0
        const val CONTENT_IMAGE = 1

        // 已知红果应用，另外按桌面应用名称发现其他红果变体。
        const val HONGGUO_PACKAGE = "com.kylin.read"
        internal const val HONGGUO_DRAMA_PACKAGE = "com.phoenix.read"
        internal fun isKnownHongguo(pkg: String) = pkg == HONGGUO_PACKAGE || pkg == HONGGUO_DRAMA_PACKAGE

        // 极速模式轮询间隔：目标 App 内加密以压低首次观测延迟；非目标/黑屏时放缓以省资源。
        const val DEFAULT_FAST_POLL_MS = 150
        const val DEFAULT_IDLE_POLL_MS = 1500

        @Volatile
        private var instance: ConfigManager? = null

        fun get(context: Context): ConfigManager {
            return instance ?: synchronized(this) {
                instance ?: ConfigManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private inner class IntSetting(val key: String, val default: Int, val range: IntRange? = null) {
        operator fun getValue(owner: ConfigManager, property: KProperty<*>) = prefs.getInt(key, default)
        operator fun setValue(owner: ConfigManager, property: KProperty<*>, value: Int) =
            prefs.edit().putInt(key, range?.let { value.coerceIn(it) } ?: value).apply()
    }

    private inner class Toggle(val key: String, val default: Boolean) {
        operator fun getValue(owner: ConfigManager, property: KProperty<*>) = prefs.getBoolean(key, default)
        operator fun setValue(owner: ConfigManager, property: KProperty<*>, value: Boolean) =
            prefs.edit().putBoolean(key, value).apply()
    }

    var buttonColor by IntSetting("button_color", 0xFFE91E63.toInt())
    var buttonAlpha by IntSetting("button_alpha", 230, 0..255)
    var buttonSize by IntSetting("button_size", 56, 36..120)
    var buttonShape by IntSetting("button_shape", SHAPE_ROUND_RECT)
    var contentMode by IntSetting("content_mode", CONTENT_TEXT)
    var detectIntervalMs by IntSetting("detect_interval", 500, 200..2000)
    var buttonX by IntSetting(KEY_BUTTON_X, -1)
    var buttonY by IntSetting(KEY_BUTTON_Y, -1)
    val hasSavedPosition get() = prefs.contains(KEY_BUTTON_X) && prefs.contains(KEY_BUTTON_Y)
    var autoSkip by Toggle("auto_skip", true)
    var fastSkip by Toggle("fast_skip", true)
    var floatingEnabled by Toggle("show_floating_button", false)

    var themeMode: Int
        get() = prefs.getInt("theme_mode", -1).takeIf { it == 1 || it == 2 } ?: -1
        set(value) = prefs.edit().putInt("theme_mode", value.takeIf { it == 1 || it == 2 } ?: -1).apply()
    var buttonText: String
        get() = prefs.getString("button_text", "跳过") ?: "跳过"
        set(value) = prefs.edit().putString("button_text", value).apply()
    var imagePath: String?
        get() = prefs.getString("image_path", null)
        set(value) = prefs.edit().putString("image_path", value).apply()
    var textSize: Float
        get() = prefs.getFloat("text_size", 14f)
        set(value) = prefs.edit().putFloat("text_size", value).apply()

    // ===== 跳过统计 =====
    /** 今日已跳过次数（跨天自动归零） */
    fun getTodaySkipCount(): Int {
        rolloverIfNeeded()
        return prefs.getInt(KEY_STATS_TODAY, 0)
    }

    /** 本周已跳过次数（跨周自动归零） */
    fun getWeekSkipCount(): Int {
        rolloverIfNeeded()
        return prefs.getInt(KEY_STATS_WEEK, 0)
    }

    /** 记录一次成功跳过（内部先处理跨天/跨周归零，再累加今日和本周计数） */
    fun incrementSkipCount() {
        rolloverIfNeeded()
        prefs.edit()
            .putInt(KEY_STATS_TODAY, prefs.getInt(KEY_STATS_TODAY, 0) + 1)
            .putInt(KEY_STATS_WEEK, prefs.getInt(KEY_STATS_WEEK, 0) + 1)
            .apply()
    }

    /**
     * 跨天/跨周归零检查：
     * 每次读/写统计前调用，若当前日期与记录日期不一致，则今日计数清零；
     * 若当前周标识与记录的不一致，本周计数也清零，并更新记录的日期/周标识。
     */
    private fun rolloverIfNeeded() {
        val cal = Calendar.getInstance()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(cal.time)
        val weekKey = "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.WEEK_OF_YEAR)}"
        val savedDate = prefs.getString(KEY_STATS_DATE, "")
        if (savedDate != today) {
            val edit = prefs.edit()
                .putInt(KEY_STATS_TODAY, 0)
                .putString(KEY_STATS_DATE, today)
            // 日期变化时顺带判断周是否也变化，跨周则本周计数归零
            if (prefs.getString(KEY_STATS_WEEK_KEY, "") != weekKey) {
                edit.putInt(KEY_STATS_WEEK, 0).putString(KEY_STATS_WEEK_KEY, weekKey)
            }
            edit.apply()
        }
    }

    private val originalApps = listOf(
        "抖音" to "com.ss.android.ugc.aweme",
        "抖音极速版" to "com.ss.android.ugc.aweme.lite",
        "红果免费漫剧" to HONGGUO_PACKAGE
    )
    private val fixedApps = originalApps + ("红果免费短剧" to HONGGUO_DRAMA_PACKAGE)
    private var discoveredApps = emptyList<Pair<String, String>>()
    private var nextAppDiscovery = -1L

    @Synchronized
    internal fun refreshTargetApps(force: Boolean = false): List<Pair<String, String>> {
        val now = SystemClock.uptimeMillis()
        if (force || now >= nextAppDiscovery) {
            val pm = context.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val fixedPackages = fixedApps.map { it.second }.toSet()
            discoveredApps = pm.queryIntentActivities(launcher, 0).mapNotNull { result ->
                val app = result.activityInfo?.applicationInfo ?: return@mapNotNull null
                if (app.packageName in fixedPackages || app.packageName == context.packageName) return@mapNotNull null
                val label = app.loadLabel(pm).toString().trim()
                val name = label.takeIf { it.startsWith("红果") } ?: result.loadLabel(pm).toString().trim()
                name.takeIf { it.startsWith("红果") }?.let { it to app.packageName }
            }.distinctBy { it.second }.sortedWith(compareBy({ it.first }, { it.second }))
            nextAppDiscovery = now + 5_000L
        }
        return fixedApps + discoveredApps
    }

    private fun isSelected(packageName: String): Boolean {
        val key = "target_enabled:$packageName"
        val legacy = prefs.getString(KEY_ENABLED_APPS, null)
        val default = legacy == null || originalApps.none { it.second == packageName } ||
            packageName in legacy.split(",")
        return prefs.getBoolean(key, default)
    }

    fun getEnabledApps(): Set<String> =
        refreshTargetApps().map { it.second }.filter(::isSelected).toSet()

    fun setEnabledApps(apps: Set<String>) {
        val edit = prefs.edit()
        for ((_, pkg) in refreshTargetApps()) edit.putBoolean("target_enabled:$pkg", pkg in apps)
        edit.apply()
    }

    internal fun setAppEnabled(packageName: String, enabled: Boolean) {
        prefs.edit().putBoolean("target_enabled:$packageName", enabled).apply()
    }

    fun isAppEnabled(packageName: String): Boolean =
        isSelected(packageName) && (fixedApps.any { it.second == packageName } || isHongguoApp(packageName))

    internal fun isHongguoApp(packageName: String): Boolean =
        isKnownHongguo(packageName) || refreshTargetApps().any { (name, pkg) ->
            pkg == packageName && name.startsWith("红果")
        }
}
