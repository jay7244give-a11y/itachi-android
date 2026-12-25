package com.itachi.android.service

import com.itachi.android.core.ItachiJson
import com.itachi.android.core.str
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
    val touchedPrivateData: Boolean
)

/**
 * Hardened port of Itachi.Service/Brain.cs Cortex.
 *
 * SECURITY FIXES APPLIED (Audit Critical #1):
 * 1. If a mind is NOT private (`!mind.isPrivate`, i.e. cloud AI with `cloud.private == false`),
 *    all `isPrivateData == true` tools are stripped BEFORE sending the tool schema to the model.
 * 2. Even if a tool dynamically marks `onPrivateAccessed()` during execution, the loop refuses
 *    to transmit that private result to a non-private cloud provider and terminates cleanly.
 */
class Cortex(private val minds: () -> List<IMind>) {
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

    fun available(privateOnly: Boolean = false): Boolean =
        minds().any { it.isAvailable && (it.isPrivate || !privateOnly) }

    suspend fun think(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        tools: List<ToolSpec>,
        deep: Boolean,
        privateOnly: Boolean,
        isPrivateTouched: () -> Boolean,
        onToolTainted: () -> Unit = {},
        onStep: (String) -> Unit = {},
        maxSteps: Int = 8
    ): ThoughtResult {
        val start = System.currentTimeMillis()
        val candidates = minds().filter { it.isAvailable && (it.isPrivate || !privateOnly) }
        var lastError: Exception? = null

        for (mind in candidates) {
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
                        return ThoughtResult(
                            text = cleaned,
                            steps = steps,
                            ms = System.currentTimeMillis() - start,
                            provider = mind.id,
                            deep = deep,
                            tainted = tainted,
                            touchedPrivateData = isPrivateTouched()
                        )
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
                                            touchedPrivateData = true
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
        throw lastError ?: IllegalStateException("当前没有可用的 AI 模型。请在「设置 -> AI」配置 API Key 或本地服务。")
    }
}
