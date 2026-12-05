package com.example.skipad

/** 独立于 Android 定时器的确认/去重状态。未知页面只取消候选，不解除已执行锁。 */
internal class AdSkipGate {
    data class Decision(val send: Boolean = false, val recheckMs: Long? = null, val newCandidate: Boolean = false)
    private data class Candidate(val scope: String, val confidence: AdConfidence, val ruleKey: String,
        val firstAt: Long, val confirmMs: Long, val requireTwoSamples: Boolean, var samples: Int = 1)
    private data class ClearState(val scope: String, val since: Long)
    private var candidate: Candidate? = null
    private val attemptedPackages = mutableSetOf<String>()
    private val clearSince = mutableMapOf<String, ClearState>()
    private var nextAllowedAt = 0L

    fun cancelCandidate() {
        candidate = null
        clearSince.clear()
    }

    fun evaluate(observation: AdObservation?, now: Long): Decision {
        // 未知页面（无法观测）只取消候选，不解除已执行锁：无法确认广告是否真的消失。
        if (observation == null) {
            cancelCandidate()
            return Decision()
        }
        val pkg = observation.packageName
        // 广告已消失（无任何广告证据）：即使当前读不到播放器上下文，也推进同包解锁计时。
        // 横屏全屏播放会自动隐藏顶部「退出/反馈」外壳，inPlayer 瞬态为假；若仍要求 inPlayer
        // 为真才解锁，首跳过后去重锁永不释放，下一条广告会被永久抑制（表现为重启后只能跳一次）。
        // 其他应用/窗口的无广告状态不解除这个包的锁。
        if (observation.confidence == AdConfidence.NONE) {
            candidate = null
            clearSince.keys.retainAll(setOf(pkg))
            if (pkg in attemptedPackages) {
                val previous = clearSince[pkg]
                val state = if (previous?.scope == observation.scope) previous
                    else ClearState(observation.scope, now).also { clearSince[pkg] = it }
                val remaining = 800L - (now - state.since)
                if (remaining > 0) return Decision(recheckMs = remaining)
                attemptedPackages.remove(pkg)
                clearSince.remove(pkg)
            }
            return Decision()
        }
        // 仍有广告证据但不在已确认播放器内：不确认、不解锁，保持去重锁，避免误判页面触发连跳。
        if (!observation.inPlayer) {
            candidate = null
            return Decision()
        }
        clearSince.clear()
        if (!observation.isAd || pkg in attemptedPackages) {
            candidate = null
            return Decision()
        }
        val previous = candidate
        val confirmMs = observation.effectiveConfirmMs
        // 仅当极速模式把窗口缩到比默认短时，才要求 MEDIUM 连续两次稳定观测，防止单帧瞬态误判；HIGH 显式按钮单帧即可信。
        val requireTwoSamples = observation.confirmMs != null &&
            observation.confirmMs < observation.confidence.confirmMs && observation.confidence == AdConfidence.MEDIUM
        val changed = previous == null || previous.scope != observation.scope ||
            previous.confidence != observation.confidence || previous.ruleKey != observation.ruleKey ||
            previous.confirmMs != confirmMs
        candidate = if (changed) Candidate(observation.scope, observation.confidence, observation.ruleKey, now, confirmMs, requireTwoSamples)
        else previous!!.copy(samples = previous.samples + 1)
        val current = candidate!!
        val dueAt = maxOf(current.firstAt + current.confirmMs, nextAllowedAt)
        val ready = now >= dueAt && (!current.requireTwoSamples || current.samples >= 2)
        return if (ready) Decision(send = true)
        else Decision(recheckMs = dueAt - now, newCandidate = changed)
    }

    fun markSent(observation: AdObservation, now: Long) {
        attemptedPackages.add(observation.packageName)
        candidate = null
        clearSince.clear()
        nextAllowedAt = now + 700L
    }

    fun markFailed(now: Long) {
        candidate = null
        nextAllowedAt = now + 700L
    }
}
