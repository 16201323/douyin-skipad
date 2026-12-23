package com.example.skipad

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal enum class RuleMode(val label: String) {
    EXACT("完整匹配"), CONTAINS("包含关键词"), COUNTDOWN("倒计时模板"), NUMBERED_BADGE("编号角标"), SUFFIX("结尾匹配")
}

internal enum class RuleEvidence(val label: String) {
    PROMPT("广告提示"), BADGE("边缘小角标"), CAPTION("介绍广告后缀"), LIVE("短剧内直播引流"),
    PROMOTION("短剧内推广卡片")
}

internal data class AdRule(val id: String, val name: String, val pattern: String,
    val mode: RuleMode = RuleMode.EXACT, val evidence: RuleEvidence = RuleEvidence.PROMPT,
    val enabled: Boolean = true) {
    val query: String get() = normalize(pattern).removePrefix("{秒}")

    fun validationError(): String? = when {
        id.isBlank() || id.length > 80 -> "规则编号无效"
        name.isBlank() || name.length > 32 -> "名称应为 1～32 个字符"
        normalize(pattern).length !in 2..60 || query.length < 2 -> "匹配内容应为 2～60 个字符"
        mode == RuleMode.COUNTDOWN && (!normalize(pattern).startsWith("{秒}") ||
            normalize(pattern).removePrefix("{秒}").contains("{秒}")) -> "倒计时模板以 {秒} 开头，例如 {秒}秒后可继续看下一集"
        else -> null
    }

    companion object {
        private val whitespace = Regex("\\s+")
        fun normalize(value: String): String =
            if (value.any { it.isWhitespace() }) value.replace(whitespace, "") else value
        /** 抖音会把广告标签和介绍栏的展开控件合并成同一个可访问标签。 */
        fun captionLabel(value: String): String = normalize(value).let {
            if (it.endsWith("广告展开")) it.removeSuffix("展开") else it
        }
    }
}

internal class AdRuleSet(val rules: List<AdRule>, val version: String) {
    private class Matcher(val rule: AdRule) {
        val text = AdRule.normalize(rule.pattern)
        val keyword = rule.query
        val regex = when (rule.mode) {
            RuleMode.COUNTDOWN -> Regex("^\\d{1,6}" + Regex.escape(text.removePrefix("{秒}")) + "[。！!]?$" )
            RuleMode.NUMBERED_BADGE -> Regex("^" + Regex.escape(text) + "(?:\\d+/\\d+)?$")
            else -> null
        }
        fun matches(value: String): Boolean = when (rule.mode) {
            RuleMode.EXACT -> value == text
            RuleMode.CONTAINS -> value.contains(text)
            RuleMode.SUFFIX -> value.endsWith(text)
            else -> value.contains(keyword) && regex!!.matches(value)
        }
    }
    private val matchers = rules.filter { it.enabled }.map(::Matcher)

    val searchTerms by lazy {
        val terms = linkedSetOf("退出", "返回", "反馈", "剧", "集", "广告", "直播", "展开", "评论", "搜索", "会员", "回复", "个人主页")
        val common = listOf("滑", "下载", "打开", "观看")
        for (matcher in matchers) {
            val word = matcher.keyword
            if (terms.none { word.contains(it) }) terms.add(common.firstOrNull { word.contains(it) } ?: word)
        }
        terms
    }

    fun matching(value: String): List<AdRule> {
        val text = AdRule.normalize(value)
        if (text.isEmpty() || matchers.none { text.contains(it.keyword) }) return emptyList()
        // 可访问标签可能把箭头/锁图标和“按钮”角色并入提示；按“非字母数字”裁掉首尾修饰
        // （锁图标是代理对，不能用逐字符白名单）。
        val label = text.trimStart { !it.isLetterOrDigit() }.removeSuffix("按钮")
            .trimEnd { !it.isLetterOrDigit() }
        return matchers.filter { it.matches(text) ||
            (it.rule.evidence == RuleEvidence.CAPTION && it.rule.mode == RuleMode.SUFFIX &&
                it.matches(AdRule.captionLabel(value))) ||
            ((it.rule.mode == RuleMode.EXACT || it.rule.mode == RuleMode.COUNTDOWN) &&
                (it.rule.evidence == RuleEvidence.PROMPT ||
                it.rule.evidence == RuleEvidence.LIVE || it.rule.evidence == RuleEvidence.PROMOTION) &&
                it.matches(label)) }.map { it.rule }
    }

    companion object {
        val defaultRules: List<AdRule> = listOf(
            AdRule("builtin_vip_promo", "会员入口推广组合", "全剧免广告"),
            AdRule("builtin_badge", "广告角标", "广告", RuleMode.NUMBERED_BADGE, RuleEvidence.BADGE),
            AdRule("builtin_next", "下一集倒计时", "{秒}秒后可继续看下一集", RuleMode.COUNTDOWN),
            AdRule("builtin_swipe", "上滑倒计时", "{秒}秒后可继续上滑看剧", RuleMode.COUNTDOWN),
            AdRule("builtin_continue", "上滑继续观看短剧", "上滑继续观看短剧"),
            AdRule("builtin_continue_short", "上滑继续看短剧", "上滑继续看短剧"),
            AdRule("builtin_continue_collection", "上滑继续观看合集", "上滑继续观看合集"),
            AdRule("builtin_continue_video", "横屏上滑继续观看", "上滑继续观看视频"),
            AdRule("builtin_unlock_next", "横屏解锁下一集倒计时", "{秒}秒后可上滑解锁下一集", RuleMode.COUNTDOWN),
            AdRule("builtin_wait", "倒计时结束提示", "倒计时结束后可滑动"),
            AdRule("builtin_wait_continue", "倒计时结束继续提示", "倒计时结束后可继续滑动"),
            AdRule("builtin_caption", "介绍末尾广告", "广告", RuleMode.SUFFIX, RuleEvidence.CAPTION),
            AdRule("builtin_live_entry", "短剧内直播入口", "点击进入直播间", evidence = RuleEvidence.LIVE),
            AdRule("builtin_live_end", "短剧内直播结束", "直播已结束", evidence = RuleEvidence.LIVE),
            AdRule("builtin_live_watch", "短剧内观看直播入口", "点击观看直播", evidence = RuleEvidence.LIVE),
            AdRule("builtin_promotion_card", "短剧内推广卡片", "免费观看", evidence = RuleEvidence.PROMOTION),
            AdRule("builtin_promo_download", "推广卡片·极速下载", "极速下载", evidence = RuleEvidence.PROMOTION),
            AdRule("builtin_promo_open", "推广卡片·立即打开", "立即打开", evidence = RuleEvidence.PROMOTION),
            AdRule("builtin_promo_install", "推广卡片·立即下载", "立即下载", evidence = RuleEvidence.PROMOTION)
        )
        val defaults: AdRuleSet by lazy { create(defaultRules) }
        fun create(rules: List<AdRule>): AdRuleSet {
            val serialized = AdRuleStore.encode(rules)
            val digest = MessageDigest.getInstance("SHA-256").digest(serialized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return AdRuleSet(rules.toList(), digest)
        }
    }
}

/** 编译结果只在配置字符串变化时更新；检测过程中使用同一份不可变规则快照。 */
internal class AdRuleStore(context: Context) {
    private val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
    private var cachedRaw: String? = null
    private var cached: AdRuleSet? = null

    @Synchronized fun snapshot(): AdRuleSet {
        var raw = prefs.getString("ad_rules_v1", null)
        if (cached != null && raw == cachedRaw) return cached!!
        var rules = if (raw == null) AdRuleSet.defaultRules else runCatching {
            val array = JSONArray(raw)
            require(array.length() <= MAX_RULES)
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                AdRule(item.getString("id"), item.getString("name"), item.getString("pattern"),
                    RuleMode.valueOf(item.getString("mode")), RuleEvidence.valueOf(item.getString("evidence")),
                    item.optBoolean("enabled", true)).also { require(it.validationError() == null) }
            }.also { list -> require(list.map { it.id }.distinct().size == list.size) }
        }.getOrElse { AdRuleSet.defaultRules }
        val pending = migrations.filterKeys { !prefs.getBoolean(it, false) }
        if (pending.isNotEmpty()) {
            val editor = prefs.edit()
            if (raw != null && rules.isNotEmpty()) {
                val enabled = rules.any { it.enabled }
                val existing = rules.mapTo(mutableSetOf()) { it.id }
                val additions = pending.values.flatten().filter(existing::add).take(MAX_RULES - rules.size)
                if (additions.isNotEmpty()) {
                    rules = rules + additions.map { id -> AdRuleSet.defaultRules.single { it.id == id }.copy(enabled = enabled) }
                    raw = encode(rules)
                    editor.putString("ad_rules_v1", raw)
                }
            }
            pending.keys.forEach { editor.putBoolean(it, true) }
            editor.apply()
        }
        return AdRuleSet.create(rules).also { cachedRaw = raw; cached = it }
    }

    @Synchronized fun save(rules: List<AdRule>) {
        require(rules.size <= MAX_RULES) { "最多保存 $MAX_RULES 条规则" }
        require(rules.map { it.id }.distinct().size == rules.size) { "规则编号重复" }
        rules.forEach { require(it.validationError() == null) { it.validationError()!! } }
        val editor = prefs.edit().putString("ad_rules_v1", encode(rules))
        migrations.keys.forEach { editor.putBoolean(it, true) }
        editor.apply()
        cached = null
    }

    fun reset() = save(AdRuleSet.defaultRules)

    companion object {
        private val migrations = mapOf(
            "promotion_card_rules_migrated_v1" to listOf("builtin_promotion_card"),
            "promo_cta_rules_migrated_v1" to listOf("builtin_promo_download", "builtin_promo_open", "builtin_promo_install"),
            "landscape_rules_migrated_v1" to listOf("builtin_continue_video", "builtin_unlock_next"),
            "live_watch_rule_migrated_v1" to listOf("builtin_live_watch"),
            "collection_rules_migrated_v1" to listOf("builtin_continue_collection", "builtin_wait_continue"),
            "vip_promo_migrated_v1" to listOf("builtin_vip_promo")
        )
        const val MAX_RULES = 24
        fun encode(rules: List<AdRule>): String = JSONArray().apply {
            rules.forEach { rule -> put(JSONObject().put("id", rule.id).put("name", rule.name)
                .put("pattern", rule.pattern).put("mode", rule.mode.name).put("evidence", rule.evidence.name)
                .put("enabled", rule.enabled)) }
        }.toString()
    }
}
