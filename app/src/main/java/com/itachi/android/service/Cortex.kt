package com.itachi.android.service

import android.content.Context
import com.itachi.android.core.ItachiJson
import com.itachi.android.core.mind.RoutingPolicy
import com.itachi.android.core.str
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

data class ToolSpec(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject,
    val isPrivateData: Boolean = false,
    val isExternalUntrusted: Boolean = false,
    val execute: suspend (JsonObject) -> String
)

data class ThoughtResult(
    val text: String,
    val steps: Int,
    val ms: Long,
    val provider: String,
    val deep: Boolean,
    val tainted: Boolean,
    val touchedPrivateData: Boolean,
    val answeredBy: String = "",
    val escalatedToCloud: Boolean = false
)

/**
 * Hardened port of Itachi.Service/Brain.cs Cortex with dynamic Cloud/Local authority scheduling.
 *
 * SECURITY FIXES APPLIED (Audit Critical #1):
 * 1. If a mind is NOT private (`!mind.isPrivate`, i.e. cloud AI with `cloud.private == false`),
 *    all `isPrivateData == true` tools are stripped BEFORE sending the tool schema to the model.
 * 2. Even if a tool dynamically marks `onPrivateAccessed()` during execution, the loop refuses
 *    to transmit that private result to a non-private cloud provider and terminates cleanly.
 *
 * ROUTING & AUTO-ESCALATION:
 * - Persists user-selected `RoutingPolicy` in SharedPreferences (`ai_routing_policy`, default `AUTO_SMART`).
 * - Orders `LocalLlamaMind` vs `CloudMind` strictly according to active `RoutingPolicy` and router hint.
 * - Under `AUTO_SMART` / `LOCAL_FIRST`, automatically escalates incapable local replies to `CloudMind`
 *   when cloud is configured and no private data was touched.
 */
class Cortex(
    context: Context? = null,
    initialPolicy: RoutingPolicy? = null,
    private val minds: () -> List<IMind>
) {
    companion object {
        const val PREFS_NAME = "itachi_ai_routing"
        const val KEY_ROUTING_POLICY = "ai_routing_policy"

        private val incapableReplyRegex = Regex(
            "(我不會|我不会|我不知道怎麼做|我不知道怎么做|不知道怎麼做|不知道怎么做|我無法協助|我无法协助|無法協助|无法协助|" +
                "超過能力|超过能力|超出.{0,6}能力|沒有能力|没有能力|做不到|無法完成這項|无法完成这项|" +
                "我只是.{0,10}AI.{0,14}(?:無法|无法|不能|不會|不会|沒有權限|没有权限))",
            RegexOption.IGNORE_CASE
        )

        internal fun looksIncapable(replyText: String): Boolean {
            val clean = replyText.trim()
            if (clean.isBlank()) return true
            return incapableReplyRegex.containsMatchIn(clean)
        }

        internal fun isLocalMind(mind: IMind): Boolean =
            mind is LocalLlamaMind || mind.id == "local-gguf" || mind.id.startsWith("local")

        internal fun formatAnsweredBy(mind: IMind, deep: Boolean): String {
            return if (isLocalMind(mind)) {
                val modelName = if (mind is LocalLlamaMind) {
                    val st = mind.state.value
                    st.loadedModelId.ifBlank { st.selectedModelId }.ifBlank { "GGUF" }
                } else {
                    mind.id
                }
                "LOCAL: $modelName"
            } else {
                val desc = if (mind is CloudMind) {
                    val provider = mind.chosen
                    val model = mind.modelFor(provider, deep)
                    "${provider.name}/$model"
                } else {
                    mind.id
                }
                "CLOUD: $desc"
            }
        }
    }

    private val prefs = runCatching {
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    private val _policy = MutableStateFlow(
        initialPolicy ?: runCatching {
            RoutingPolicy.fromId(prefs?.getString(KEY_ROUTING_POLICY, RoutingPolicy.AUTO_SMART.id))
        }.getOrDefault(RoutingPolicy.AUTO_SMART)
    )
    val policy: StateFlow<RoutingPolicy> = _policy.asStateFlow()

    fun currentPolicy(): RoutingPolicy = _policy.value

    fun setPolicy(newPolicy: RoutingPolicy) {
        _policy.value = newPolicy
        runCatching {
            prefs?.edit()?.putString(KEY_ROUTING_POLICY, newPolicy.id)?.apply()
        }
    }

    private val leakRegex = Regex(
        "<\\|?/?tool_(?:call|response)\\|?>[\\s\\S]*?(<\\|?/?tool_(?:call|response)\\|?>|$)|\\bcall:\\w+\\{[^}]*\\}",
        RegexOption.IGNORE_CASE
    )
    private val taggedToolCallRegex = Regex(
        "<\\|?tool_call\\|?>\\s*(\\{[\\s\\S]*?\\})\\s*</\\|?tool_call\\|?>",
        RegexOption.IGNORE_CASE
    )
    private val fencedJsonCallRegex = Regex(
        "```(?:json)?\\s*(\\{[\\s\\S]*?\"name\"[\\s\\S]*?\\})\\s*```",
        RegexOption.IGNORE_CASE
    )

    internal fun extractInlineToolCalls(content: String, allowedNames: Set<String>): JsonArray? {
        if (content.isBlank() || allowedNames.isEmpty()) return null
        val candidates = buildList {
            taggedToolCallRegex.findAll(content).forEach { add(it.groupValues[1]) }
            if (isEmpty()) {
                fencedJsonCallRegex.findAll(content).forEach { add(it.groupValues[1]) }
            }
            if (isEmpty()) {
                val trimmed = content.trim()
                if (trimmed.startsWith("{") && trimmed.endsWith("}") && trimmed.contains("\"name\"")) {
                    add(trimmed)
                }
            }
        }
        if (candidates.isEmpty()) return null

        val parsedCalls = buildJsonArray {
            var idx = 1
            for (raw in candidates) {
                val obj = ItachiJson.parseObject(raw) ?: continue
                val name = obj.str("name")?.trim().orEmpty()
                if (name !in allowedNames) continue
                val argsEl = obj["arguments"] ?: obj["parameters"]
                val argsJson = when (argsEl) {
                    is JsonObject -> argsEl.toString()
                    null -> "{}"
                    else -> {
                        val s = obj.str("arguments") ?: obj.str("parameters") ?: "{}"
                        if (ItachiJson.parseObject(s) != null) s else "{}"
                    }
                }
                add(buildJsonObject {
                    put("id", "inline_call_${idx++}")
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", name)
                        put("arguments", argsJson)
                    })
                })
            }
        }
        return parsedCalls.takeIf { it.isNotEmpty() }
    }

    internal fun orderedCandidates(
        privateOnly: Boolean,
        effectivePolicy: RoutingPolicy,
        preferCloud: Boolean
    ): List<IMind> {
        val allAvailable = minds().filter { it.isAvailable && (it.isPrivate || !privateOnly) }
        val locals = allAvailable.filter { isLocalMind(it) }
        val clouds = allAvailable.filterNot { isLocalMind(it) }

        return when (effectivePolicy) {
            RoutingPolicy.LOCAL_ONLY -> locals
            RoutingPolicy.CLOUD_FIRST -> clouds + locals
            RoutingPolicy.LOCAL_FIRST -> locals + clouds
            RoutingPolicy.AUTO_SMART -> if (preferCloud) clouds + locals else locals + clouds
        }
    }

    fun available(
        privateOnly: Boolean = false,
        overridePolicy: RoutingPolicy? = null
    ): Boolean {
        val effectivePolicy = overridePolicy ?: currentPolicy()
        return orderedCandidates(privateOnly, effectivePolicy, preferCloud = false).isNotEmpty()
    }

    suspend fun think(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        tools: List<ToolSpec>,
        deep: Boolean,
        privateOnly: Boolean,
        isPrivateTouched: () -> Boolean,
        onToolTainted: () -> Unit = {},
        onStep: (String) -> Unit = {},
        maxSteps: Int = 8,
        preferCloud: Boolean = false,
        overridePolicy: RoutingPolicy? = null
    ): ThoughtResult {
        val start = System.currentTimeMillis()
        val effectivePolicy = overridePolicy ?: currentPolicy()
        val candidates = orderedCandidates(
            privateOnly = privateOnly,
            effectivePolicy = effectivePolicy,
            preferCloud = preferCloud
        )
        var lastError: Exception? = null
        var fallbackLocalResult: ThoughtResult? = null
        var escalated = false

        for ((index, mind) in candidates.withIndex()) {
            val mindIsLocal = isLocalMind(mind)
            // Security fix: never expose private-data tools to a cloud provider unless mind.isPrivate == true.
            val allowedTools = if (mind.isPrivate) tools else tools.filterNot { it.isPrivateData }
            val allowedNames = allowedTools.map { it.name }.toSet()
            val specs = buildJsonArray {
                for (t in allowedTools) {
                    add(buildJsonObject {
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", t.parametersSchema)
                        })
                    })
                }
            }

            val msgs = mutableListOf<JsonObject>()
            msgs.add(buildJsonObject { put("role", "system"); put("content", systemPrompt) })
            for ((role, content) in history) {
                msgs.add(buildJsonObject { put("role", role); put("content", content) })
            }

            var steps = 0
            var leaks = 0
            var tainted = false
            var acted = false
            val seen = mutableMapOf<String, Int>()

            try {
                while (true) {
                    val toolArg = if (steps < maxSteps && specs.isNotEmpty()) specs else null
                    val doc = mind.chat(JsonArray(msgs), toolArg, deep, if (deep) 2400 else 900)
                    val msg = doc["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
                        ?: throw IllegalStateException("模型未返回有效消息。")
                    val nativeCalls = msg["tool_calls"]?.jsonArray
                    val content = msg.str("content").orEmpty()
                    val calls = if (!nativeCalls.isNullOrEmpty()) {
                        nativeCalls
                    } else if (steps < maxSteps) {
                        extractInlineToolCalls(content, allowedNames)
                    } else {
                        null
                    }

                    if (calls.isNullOrEmpty()) {
                        if (leakRegex.containsMatchIn(content) && leaks++ < 2) {
                            msgs.add(buildJsonObject {
                                put("role", "user")
                                put("content", "[System check] Tool call syntax appeared as plain text. Either invoke a valid tool call or answer concisely in plain language.")
                            })
                            continue
                        }
                        val cleaned = leakRegex.replace(content, "").trim()
                        val result = ThoughtResult(
                            text = cleaned,
                            steps = steps,
                            ms = System.currentTimeMillis() - start,
                            provider = mind.id,
                            deep = deep,
                            tainted = tainted,
                            touchedPrivateData = isPrivateTouched(),
                            answeredBy = formatAnsweredBy(mind, deep),
                            escalatedToCloud = escalated && !mindIsLocal
                        )

                        // Auto-Escalation Guardrail: if local mind expresses inability under AUTO_SMART/LOCAL_FIRST,
                        // seamlessly escalate the same request to an available cloud mind without leaking private data.
                        val allowAutoEscalation = effectivePolicy == RoutingPolicy.AUTO_SMART ||
                            effectivePolicy == RoutingPolicy.LOCAL_FIRST
                        val remainingCloud = candidates.drop(index + 1).firstOrNull { !isLocalMind(it) }
                        val safeToEscalate = remainingCloud != null &&
                            (!isPrivateTouched() || remainingCloud.isPrivate)
                        if (mindIsLocal && allowAutoEscalation && !acted && !privateOnly && safeToEscalate && looksIncapable(cleaned)) {
                            fallbackLocalResult = result
                            escalated = true
                            onStep("智能路由：端側回覆受限，自動升級至雲端重答…")
                            break
                        }
                        return result
                    }

                    val assistantContent = if (!nativeCalls.isNullOrEmpty()) content else leakRegex.replace(content, "").trim()
                    msgs.add(buildJsonObject {
                        put("role", "assistant")
                        put("content", assistantContent)
                        put("tool_calls", calls)
                    })

                    for (callEl in calls) {
                        val callObj = callEl.jsonObject
                        val callId = callObj.str("id").orEmpty()
                        val fn = callObj["function"]?.jsonObject
                        val name = fn?.str("name").orEmpty()
                        val rawArgs = fn?.str("arguments").orEmpty().ifBlank { "{}" }
                        steps++

                        val tool = allowedTools.firstOrNull { it.name == name }
                        val sig = "$name|$rawArgs"
                        seen[sig] = (seen[sig] ?: 0) + 1

                        val resultText = when {
                            tool == null -> "该工具当前不可用（若涉及私密数据，请先在设置中开启「允许在线 AI 查看私密内容」）。"
                            (seen[sig] ?: 0) > 2 -> "你已经用相同参数调用过该工具两次，请直接利用已有信息回答或告知缺失项。"
                            else -> {
                                onStep(name)
                                acted = true
                                try {
                                    val parsed = ItachiJson.parseObject(rawArgs) ?: buildJsonObject {}
                                    val res = tool.execute(parsed)
                                    if (tool.isExternalUntrusted) {
                                        tainted = true
                                        onToolTainted()
                                    }
                                    // Defense-in-depth: block sending private tool output back to a non-private cloud model.
                                    if (!mind.isPrivate && (tool.isPrivateData || isPrivateTouched())) {
                                        return ThoughtResult(
                                            text = "已拦截向云端 AI 发送本地私密数据。如需让在线 AI 访问个人任务/记忆/屏幕内容，请在「设置 -> AI」开启「允许在线 AI 查看私密内容」。",
                                            steps = steps,
                                            ms = System.currentTimeMillis() - start,
                                            provider = mind.id,
                                            deep = deep,
                                            tainted = tainted,
                                            touchedPrivateData = true,
                                            answeredBy = formatAnsweredBy(mind, deep)
                                        )
                                    }
                                    res
                                } catch (e: Exception) {
                                    "执行失败：${e.message}"
                                }
                            }
                        }

                        msgs.add(buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", callId)
                            put("content", resultText.take(7000))
                        })
                    }
                }
            } catch (e: Exception) {
                if (acted) throw e
                lastError = e
            }
        }
        if (fallbackLocalResult != null) return fallbackLocalResult
        throw lastError ?: IllegalStateException(
            if (effectivePolicy == RoutingPolicy.LOCAL_ONLY) {
                "純離線模式已啟用，但尚未載入端側 GGUF 模型。請前往「控制中心 -> 端側 GGUF」啟用模型，或切換至「智慧自動 / 雲端做主」。"
            } else {
                "当前没有可用的 AI 模型。请在「设置 -> AI」配置 API Key 或本地服务。"
            }
        )
    }
}
