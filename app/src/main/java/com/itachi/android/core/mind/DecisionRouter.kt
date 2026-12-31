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

/**
 * User-configurable AI control policy determining Local vs Cloud authority.
 */
enum class RoutingPolicy(
    val id: String,
    val shortLabel: String,
    val displayName: String,
    val description: String
) {
    AUTO_SMART(
        id = "auto_smart",
        shortLabel = "智慧",
        displayName = "智慧自動",
        description = "簡單與離線對話優先走端側，遇到資料庫/程式/架構等複雜任務或長文自動升級雲端。"
    ),
    CLOUD_FIRST(
        id = "cloud_first",
        shortLabel = "雲端",
        displayName = "雲端做主",
        description = "優先呼叫雲端模型（含 Hugging Face Router / Gemini），失敗或離線才降級至端側。"
    ),
    LOCAL_FIRST(
        id = "local_first",
        shortLabel = "本地",
        displayName = "本地做主",
        description = "優先使用端側 GGUF 本地推論，失敗或端側明確無法處理時自動轉交雲端重答。"
    ),
    LOCAL_ONLY(
        id = "local_only",
        shortLabel = "純離線",
        displayName = "純離線",
        description = "強制僅使用端側本地模型，絕不傳送對話至任何雲端服務。"
    );

    fun next(): RoutingPolicy {
        val list = entries
        return list[(ordinal + 1) % list.size]
    }

    companion object {
        fun fromId(raw: String?): RoutingPolicy {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == clean || it.name.lowercase() == clean } ?: AUTO_SMART
        }
    }
}

data class RouteDecision(
    val lane: RouteLane,
    val intent: Intent?,
    val reason: String,
    val autoDeep: Boolean,
    val stickyKept: Boolean = false,
    val preferCloud: Boolean = false
)

/**
 * Zero-latency (< 1 ms), zero-RAM-overhead, cache-friendly sticky phase decision engine.
 *
 * Layer 0: Immediate safety/control intents & local fast-path commands (< 1 ms, offline).
 * Layer 1: Explicit user Deep Focus override.
 * Layer 2: Policy-aware engineering/length classification & deterministic complexity scoring.
 * Layer 3: Sticky phase continuity on short follow-ups within 3 minutes to preserve prompt cache.
 */
object DecisionRouter {
    private const val STICKY_WINDOW_MS = 3L * 60L * 1000L
    private const val AUTO_SMART_CLOUD_LENGTH_THRESHOLD = 80

    private val safetyControlIntents = setOf("stop", "resume", "approve", "decline", "undo")

    private val engineeringOrComplexIntentRx = Regex(
        "(資料庫|数据库|向量庫|向量库|知識庫|知识庫|知识库|程式碼|代码|架構|架构|重構|重构|除錯|调试|排查|分析|翻譯|翻译|腳本|脚本|資料表|数据表|演算法|算法|" +
            "\\b(?:sql|sqlite|chromadb|chroma|postgres|mysql|schema|code|coding|refactor|debug|architect|architecture|analyze|analyse|translate|translation|python|kotlin|java|typescript|docker|kubernetes)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val explicitDeepRx = Regex(
        "(深度分析|深入分析|详细分析|詳細分析|详细对比|詳細對比|全面分析|全面评估|全面評估|系统性|系統性|架构设计|架構設計|方案设计|方案設計|技术选型|技術選型|" +
            "代码审查|程式碼審查|审查代码|排查根因|根因分析|重构方案|重構方案|制定.{0,12}计划|制定.{0,12}計畫|利弊权衡|利弊權衡|优缺点对比|優缺點對比|一步一步|" +
            "\\b(?:deep\\s*dive|step\\s*by\\s*step|trade-?offs?|architecture|root\\s*cause|code\\s*review|refactor|audit|in\\s*depth)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val comparativeOrMultiStepRx = Regex(
        "((?:对比|對比|比较|比較|权衡|權衡).{1,30}(?:和|与|與|还是|還是|vs|并|並)|" +
            "先.{2,25}(?:再|然后|然後)|一方面.{2,25}另一方面|" +
            "(?:1[.、]|第一).{2,40}(?:2[.、]|第二)|" +
            "\\b(?:compare\\s+.+\\s+(?:and|vs|versus|with)|first\\s+.+\\s+then|pros\\s+and\\s+cons)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val analyticalVerbRx = Regex(
        "(分析|评估|評估|规划|規劃|设计|設計|拆解|推导|推導|证明|證明|优化|優化|重构|重構|排查|调试|除錯|编写完整|編寫完整|写一个完整|寫一個完整|" +
            "\\b(?:analy[sz]e|evaluate|design|architect|debug|optimi[sz]e|derive|prove|plan)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val continuationRx = Regex(
        "^(?:继续|繼續|展开说说?|展開說說?|再详细(?:一点|说说)?|再詳細(?:一點|說說)?|为什么|為什麼|还有呢|還有呢|具体(?:怎么|来说|展开)|具體(?:怎麼|來說|展開)|" +
            "那(?:第[一二三四五\\d]|这个|這個|那个|那個|如果|假设|假設)|" +
            "(?:continue|elaborate|go deeper|why\\??|what about|and then|more details?))",
        RegexOption.IGNORE_CASE
    )

    fun decide(
        rawText: String,
        manualDeep: Boolean = false,
        autoDeepEnabled: Boolean = true,
        lastCloudLane: RouteLane? = null,
        lastCloudLaneAtMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
        policy: RoutingPolicy = RoutingPolicy.AUTO_SMART,
        cloudAvailable: Boolean = true
    ): RouteDecision {
        val clean = IntentRouter.stripWake(rawText).trim()
        val intent = IntentRouter.route(rawText)

        // Layer 0: Safety & immediate control intents ALWAYS execute locally regardless of deep toggle.
        if (intent != null && intent.name in safetyControlIntents) {
            return RouteDecision(
                lane = RouteLane.LOCAL_FAST,
                intent = intent,
                reason = "本机紧急/控制指令直达",
                autoDeep = false,
                preferCloud = false
            )
        }

        // Layer 0b: Standard fast-path local intents bypass cloud unless user manually forced Deep Focus.
        if (intent != null && !manualDeep) {
            return RouteDecision(
                lane = RouteLane.LOCAL_FAST,
                intent = intent,
                reason = "本机零延迟快车道 (${intent.name})",
                autoDeep = false,
                preferCloud = false
            )
        }

        // Strict offline policy never prefers cloud.
        if (policy == RoutingPolicy.LOCAL_ONLY) {
            return RouteDecision(
                lane = if (manualDeep) RouteLane.CLOUD_DEEP else RouteLane.CLOUD_FAST,
                intent = intent,
                reason = "純離線模式（僅使用端側模型）",
                autoDeep = false,
                preferCloud = false
            )
        }

        val cloudPreferredByPolicy = policy == RoutingPolicy.CLOUD_FIRST && cloudAvailable

        // Layer 1: Manual Deep Focus toggle by user.
        if (manualDeep) {
            val preferCloud = cloudAvailable && policy != RoutingPolicy.LOCAL_FIRST
            return RouteDecision(
                lane = RouteLane.CLOUD_DEEP,
                intent = intent,
                reason = "手动深焦推理模式",
                autoDeep = false,
                preferCloud = preferCloud
            )
        }

        // Layer 2a: AUTO_SMART engineering / long-prompt escalation directly to Cloud when configured.
        val isEngineeringOrLong = isEngineeringOrLongPrompt(clean)
        if (policy == RoutingPolicy.AUTO_SMART && cloudAvailable && isEngineeringOrLong) {
            val score = complexityScore(clean)
            val useDeep = autoDeepEnabled && (score >= 2 || clean.length > AUTO_SMART_CLOUD_LENGTH_THRESHOLD)
            return RouteDecision(
                lane = if (useDeep) RouteLane.CLOUD_DEEP else RouteLane.CLOUD_FAST,
                intent = null,
                reason = "智慧路由：偵測到工程/資料庫/長文需求，直接升級雲端處理",
                autoDeep = useDeep,
                preferCloud = true
            )
        }

        if (!autoDeepEnabled) {
            return RouteDecision(
                lane = RouteLane.CLOUD_FAST,
                intent = null,
                reason = if (cloudPreferredByPolicy) "雲端做主（快速模型）" else "日常快速模型（自动深焦已关）",
                autoDeep = false,
                preferCloud = cloudPreferredByPolicy
            )
        }

        // Layer 2b: Deterministic complexity scoring.
        val score = complexityScore(clean)
        if (score >= 2) {
            val preferCloud = cloudAvailable && (policy == RoutingPolicy.AUTO_SMART || policy == RoutingPolicy.CLOUD_FIRST)
            return RouteDecision(
                lane = RouteLane.CLOUD_DEEP,
                intent = null,
                reason = "检测到复杂多步/深度分析任务，自动切换深焦",
                autoDeep = true,
                preferCloud = preferCloud
            )
        }

        // Layer 3: Sticky phase routing — keep short follow-ups on DEEP within 3 min to preserve prompt cache.
        val withinStickyWindow = lastCloudLane == RouteLane.CLOUD_DEEP &&
            lastCloudLaneAtMs > 0L &&
            (nowMs - lastCloudLaneAtMs) in 0L..STICKY_WINDOW_MS
        if (withinStickyWindow && isFollowUp(clean)) {
            val preferCloud = cloudAvailable && (policy == RoutingPolicy.AUTO_SMART || policy == RoutingPolicy.CLOUD_FIRST)
            return RouteDecision(
                lane = RouteLane.CLOUD_DEEP,
                intent = null,
                reason = "延续深焦上下文（保护提示词缓存）",
                autoDeep = true,
                stickyKept = true,
                preferCloud = preferCloud
            )
        }

        return RouteDecision(
            lane = RouteLane.CLOUD_FAST,
            intent = null,
            reason = when {
                cloudPreferredByPolicy -> "雲端做主（日常快速模型）"
                policy == RoutingPolicy.LOCAL_FIRST -> "本地做主（端側優先推論）"
                else -> "日常快速模型（低延迟保缓存）"
            },
            autoDeep = false,
            preferCloud = cloudPreferredByPolicy
        )
    }

    internal fun isEngineeringOrLongPrompt(clean: String): Boolean {
        if (clean.isBlank()) return false
        if (clean.length > AUTO_SMART_CLOUD_LENGTH_THRESHOLD) return true
        return engineeringOrComplexIntentRx.containsMatchIn(clean)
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
