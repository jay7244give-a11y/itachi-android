package com.itachi.android.core.mind

/**
 * Execution lane selected by the zero-latency local decision router.
 *
 * Design rationale (data-backed for Android mobile usage):
 * - No extra front-end cloud LLM call: avoids +1 cellular RTT / jitter penalty and prevents
 *   prefix/KV prompt-cache invalidation on routine turns.
 * - No always-resident local router LLM: preserves scarce Android RAM and background survival.
 * - Deterministic & Guardian-safe: routing never bypasses GuardianService or privacy gates.
 */
enum class RouteLane {
    LOCAL_FAST,
    CLOUD_FAST,
    CLOUD_DEEP
}

data class RouteDecision(
    val lane: RouteLane,
    val intent: Intent?,
    val reason: String,
    val autoDeep: Boolean,
    val stickyKept: Boolean = false
)

/**
 * Zero-latency (< 1 ms), zero-RAM-overhead, cache-friendly sticky phase decision engine.
 *
 * Layer 0: Immediate safety/control intents & local fast-path commands (< 1 ms, offline).
 * Layer 1: Explicit user Deep Focus override.
 * Layer 2: Deterministic complexity/phase scoring for automatic Deep Focus escalation.
 * Layer 3: Sticky phase continuity on short follow-ups within 3 minutes to preserve prompt cache.
 */
object DecisionRouter {
    private const val STICKY_WINDOW_MS = 3L * 60L * 1000L

    private val safetyControlIntents = setOf("stop", "resume", "approve", "decline", "undo")

    private val explicitDeepRx = Regex(
        "(深度分析|深入分析|详细分析|详细对比|全面分析|全面评估|系统性|架构设计|方案设计|技术选型|" +
            "代码审查|审查代码|排查根因|根因分析|重构方案|制定.{0,12}计划|利弊权衡|优缺点对比|一步一步|" +
            "\\b(?:deep\\s*dive|step\\s*by\\s*step|trade-?offs?|architecture|root\\s*cause|code\\s*review|refactor|audit|in\\s*depth)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val comparativeOrMultiStepRx = Regex(
        "((?:对比|比较|权衡).{1,30}(?:和|与|还是|vs|并)|" +
            "先.{2,25}(?:再|然后)|一方面.{2,25}另一方面|" +
            "(?:1[.、]|第一).{2,40}(?:2[.、]|第二)|" +
            "\\b(?:compare\\s+.+\\s+(?:and|vs|versus|with)|first\\s+.+\\s+then|pros\\s+and\\s+cons)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val analyticalVerbRx = Regex(
        "(分析|评估|规划|设计|拆解|推导|证明|优化|重构|排查|调试|编写完整|写一个完整|" +
            "\\b(?:analy[sz]e|evaluate|design|architect|debug|optimi[sz]e|derive|prove|plan)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val continuationRx = Regex(
        "^(?:继续|展开说说?|再详细(?:一点|说说)?|为什么|还有呢|具体(?:怎么|来说|展开)|" +
            "那(?:第[一二三四五\\d]|这个|那个|如果|假设)|" +
            "(?:continue|elaborate|go deeper|why\\??|what about|and then|more details?))",
        RegexOption.IGNORE_CASE
    )

    fun decide(
        rawText: String,
        manualDeep: Boolean = false,
        autoDeepEnabled: Boolean = true,
        lastCloudLane: RouteLane? = null,
        lastCloudLaneAtMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): RouteDecision {
        val clean = IntentRouter.stripWake(rawText).trim()
        val intent = IntentRouter.route(rawText)

        // Layer 0: Safety & immediate control intents ALWAYS execute locally regardless of deep toggle.
        if (intent != null && intent.name in safetyControlIntents) {
            return RouteDecision(
                lane = RouteLane.LOCAL_FAST,
                intent = intent,
                reason = "本机紧急/控制指令直达",
                autoDeep = false
            )
        }

        // Layer 0b: Standard fast-path local intents bypass cloud unless user manually forced Deep Focus.
        if (intent != null && !manualDeep) {
            return RouteDecision(
                lane = RouteLane.LOCAL_FAST,
                intent = intent,
                reason = "本机零延迟快车道 (${intent.name})",
                autoDeep = false
            )
        }

        // Layer 1: Manual Deep Focus toggle by user.
        if (manualDeep) {
            return RouteDecision(
                lane = RouteLane.CLOUD_DEEP,
                intent = intent,
                reason = "手动深焦推理模式",
                autoDeep = false
            )
        }

        if (!autoDeepEnabled) {
            return RouteDecision(
                lane = RouteLane.CLOUD_FAST,
                intent = null,
                reason = "日常快速模型（自动深焦已关）",
                autoDeep = false
            )
        }

        // Layer 2: Deterministic complexity scoring.
        val score = complexityScore(clean)
        if (score >= 2) {
            return RouteDecision(
                lane = RouteLane.CLOUD_DEEP,
                intent = null,
                reason = "检测到复杂多步/深度分析任务，自动切换深焦",
                autoDeep = true
            )
        }

        // Layer 3: Sticky phase routing — keep short follow-ups on DEEP within 3 min to preserve prompt cache.
        val withinStickyWindow = lastCloudLane == RouteLane.CLOUD_DEEP &&
            lastCloudLaneAtMs > 0L &&
            (nowMs - lastCloudLaneAtMs) in 0L..STICKY_WINDOW_MS
        if (withinStickyWindow && isFollowUp(clean)) {
            return RouteDecision(
                lane = RouteLane.CLOUD_DEEP,
                intent = null,
                reason = "延续深焦上下文（保护提示词缓存）",
                autoDeep = true,
                stickyKept = true
            )
        }

        return RouteDecision(
            lane = RouteLane.CLOUD_FAST,
            intent = null,
            reason = "日常快速模型（低延迟保缓存）",
            autoDeep = false
        )
    }

    internal fun complexityScore(clean: String): Int {
        if (clean.isBlank()) return 0
        val hasExplicitDeep = explicitDeepRx.containsMatchIn(clean)
        // Guard against over-escalating short casual mobile messages ("今天吃什么", "hello").
        if (clean.length <= 18 && !hasExplicitDeep) return 0

        var score = 0
        if (hasExplicitDeep) score += 3
        if (comparativeOrMultiStepRx.containsMatchIn(clean)) score += 2
        if (clean.contains("```")) score += 2

        val multiQuestion = clean.count { it == '?' || it == '？' } >= 2
        val multiLine = clean.count { it == '\n' } >= 2
        if (clean.length >= 160) score += 2
        else if (clean.length >= 75 || multiQuestion || multiLine) score += 1

        if (analyticalVerbRx.containsMatchIn(clean) && clean.length >= 24) {
            score += 1
        }
        return score
    }

    private fun isFollowUp(clean: String): Boolean {
        if (clean.isBlank() || clean.length > 48) return false
        return continuationRx.containsMatchIn(clean)
    }
}
