package com.itachi.android.service

import com.itachi.android.core.ItachiJson
import com.itachi.android.core.num
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.core.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

data class AiProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val keyPage: String,
    val costHint: String
) {
    val secretName: String get() = if (id == "gemini") "gemini" else "ai.$id"

    companion object {
        val all: List<AiProvider> = listOf(
            AiProvider(
                "gemini", "Google Gemini",
                "https://generativelanguage.googleapis.com/v1beta/openai",
                "https://aistudio.google.com/apikey",
                "含免费额度，同时支持 Gemini Live 原生实时语音。"
            ),
            AiProvider(
                "openai", "OpenAI (ChatGPT)",
                "https://api.openai.com/v1",
                "https://platform.openai.com/api-keys",
                "按量计费，需使用你自己的 API Key。"
            ),
            AiProvider(
                "anthropic", "Anthropic (Claude)",
                "https://api.anthropic.com/v1",
                "https://platform.claude.com/settings/keys",
                "按量计费，需使用你自己的 API Key。"
            ),
            AiProvider(
                "openrouter", "OpenRouter",
                "https://openrouter.ai/api/v1",
                "https://openrouter.ai/settings/keys",
                "一个 Key 访问多种模型，带 :free 后缀可免费调用。"
            ),
            AiProvider(
                "groq", "Groq",
                "https://api.groq.com/openai/v1",
                "https://console.groq.com/keys",
                "推理极快，提供免费额度。"
            ),
            AiProvider(
                "huggingface", "Hugging Face",
                "https://router.huggingface.co/v1",
                "https://huggingface.co/settings/tokens",
                "支持 HF Inference Providers 路由（可加 :fastest / :cheapest 后缀），同时复用此 Token 在端侧 GGUF 页下载受限模型。"
            ),
            AiProvider(
                "custom", "自定义 OpenAI 接口 / 本地服务",
                "",
                "",
                "兼容 Ollama、LM Studio、Termux llama-server / AetherOS 或任意 OpenAI 格式接口。"
            )
        )

        fun of(id: String?): AiProvider? = all.firstOrNull { it.id == id }
    }
}

interface IMind {
    val id: String
    val isPrivate: Boolean
    val isAvailable: Boolean
    suspend fun chat(
        messages: JsonArray,
        tools: JsonArray?,
        deep: Boolean,
        maxTokens: Int
    ): JsonObject
}

data class ModelListResult(val models: List<String>, val suggested: String?)
data class SmokeTestResult(val ms: Long, val supportsTools: Boolean, val model: String)

/**
 * Port of Itachi.Service/Cloud.cs.
 * Supports 6 providers, daily request cap, 2-min 429/5xx backoff, unsupported-parameter cache,
 * strict HTTPS-or-loopback check, and automatic API key redaction in errors.
 */
class CloudMind(
    private val settings: SettingsStore,
    private val secrets: SecretsStore,
    private val usage: UsageTracker
) : IMind {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val unsupportedParams = mutableSetOf<String>()
    @Volatile private var restUntilMs: Long = 0L

    val chosen: AiProvider
        get() = AiProvider.of(settings.get("cloud.provider", "gemini")) ?: AiProvider.all.first()

    override val id: String get() = chosen.id

    fun baseUrl(p: AiProvider): String =
        (if (p.id == "custom") settings.get("cloud.url", "") else p.baseUrl).trimEnd('/')

    fun isLoopback(url: String): Boolean {
        val u = url.toHttpUrlOrNull() ?: return false
        val host = u.host.lowercase().trim('[', ']')
        return host == "localhost" || host == "127.0.0.1" || host == "::1"
    }

    /**
     * Private data may only be sent if the endpoint is loopback (on-device) OR the owner enabled `cloud.private`.
     */
    override val isPrivate: Boolean
        get() = settings.flag("cloud.private", false) || (chosen.id == "custom" && isLoopback(baseUrl(chosen)))

    fun modelFor(p: AiProvider, deep: Boolean = false): String {
        if (deep) {
            val deepSaved = settings.get("cloud.deep_model.${p.id}", "").trim()
            if (deepSaved.isNotBlank()) return deepSaved
        }
        val saved = settings.get("cloud.model.${p.id}", "")
        if (saved.isNotBlank()) return saved
        return when (p.id) {
            "gemini" -> "gemini-2.5-flash"
            "openai" -> "gpt-4o-mini"
            "anthropic" -> "claude-sonnet-4-20250514"
            "groq" -> "llama-3.3-70b-versatile"
            "huggingface" -> "Qwen/Qwen2.5-7B-Instruct:fastest"
            else -> ""
        }
    }

    fun deepModelFor(p: AiProvider): String = settings.get("cloud.deep_model.${p.id}", "").trim()

    fun isReady(p: AiProvider): Boolean =
        baseUrl(p).isNotBlank() && (p.id == "custom" || secrets.has(p.secretName)) && modelFor(p).isNotBlank()

    override val isAvailable: Boolean
        get() {
            val cloudOn = settings.flag("mind.cloud", true)
            val limit = settings.number("cloud.day", 200.0).toLong()
            val used = usage.totalRequestsToday(AiProvider.all.map { it.id } + "gemini-live")
            return cloudOn && isReady(chosen) && System.currentTimeMillis() > restUntilMs && used < limit
        }

    private fun buildRequest(p: AiProvider, method: String, path: String, body: String? = null): Request {
        val root = baseUrl(p)
        val parsed = root.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("AI 服务地址格式无效。")
        if (!parsed.isHttps && !(parsed.scheme == "http" && isLoopback(root))) {
            throw IllegalArgumentException("地址必须使用 https://，或是本机回环 http://127.0.0.1。")
        }
        val b = Request.Builder().url(root + path)
        val key = secrets.get(p.secretName)
        if (!key.isNullOrBlank()) {
            if (p.id == "anthropic" && method == "GET") {
                b.header("x-api-key", key)
                b.header("anthropic-version", "2023-06-01")
            } else {
                b.header("Authorization", "Bearer $key")
            }
        }
        if (body != null) {
            b.method(method, body.toRequestBody(jsonMedia))
        } else {
            b.method(method, null)
        }
        return b.build()
    }

    override suspend fun chat(
        messages: JsonArray,
        tools: JsonArray?,
        deep: Boolean,
        maxTokens: Int
    ): JsonObject = chatWith(chosen, messages, tools, deep, maxTokens)

    private suspend fun chatWith(
        p: AiProvider,
        messages: JsonArray,
        tools: JsonArray?,
        deep: Boolean,
        maxTokens: Int
    ): JsonObject = withContext(Dispatchers.IO) {
        val model = modelFor(p, deep = deep)
        if (model.isBlank()) throw IllegalStateException("请先在设置中为 ${p.name} 选择模型。")

        repeat(5) { attempt ->
            fun supports(opt: String): Boolean = synchronized(unsupportedParams) {
                "${p.id}/$model/$opt" !in unsupportedParams
            }
            val bodyObj = buildJsonObject {
                put("model", model)
                put("messages", messages)
                val limitKey = if (supports("max_tokens") && p.id != "openai") "max_tokens" else "max_completion_tokens"
                put(limitKey, maxTokens + if (deep) 2500 else 600)
                if (p.id != "anthropic" && supports("reasoning_effort") && deep) {
                    put("reasoning_effort", "high")
                }
                if (tools != null && tools.isNotEmpty()) {
                    put("tools", tools)
                }
            }
            val req = buildRequest(p, "POST", "/chat/completions", bodyObj.toString())
            SafeWeb.apiClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val doc = ItachiJson.parseObject(raw)
                        ?: throw IOException("${p.name} 返回了无法解析的 JSON。")
                    val choices = doc["choices"]?.jsonArray
                    if (choices.isNullOrEmpty()) throw IOException("${p.name} 未返回任何回答。")
                    val u = doc["usage"]?.jsonObject
                    usage.add(
                        p.id,
                        u?.num("prompt_tokens")?.toLong() ?: 0L,
                        u?.num("completion_tokens")?.toLong() ?: 0L
                    )
                    return@withContext doc
                }
                if ((resp.code == 400 || resp.code == 422) && attempt < 4) {
                    val bad = listOf("reasoning_effort", "max_tokens").firstOrNull { opt ->
                        bodyObj.containsKey(opt) && raw.contains(opt, ignoreCase = true)
                    }
                    if (bad != null) {
                        synchronized(unsupportedParams) { unsupportedParams.add("${p.id}/$model/$bad") }
                        return@repeat
                    }
                }
                if (resp.code == 429 || resp.code >= 500) {
                    restUntilMs = System.currentTimeMillis() + 2L * 60L * 1000L
                }
                throw IOException(explainError(p, resp.code, raw))
            }
        }
        throw IOException("${p.name} 请求多次被拒绝。")
    }

    suspend fun fetchModels(providerId: String): ModelListResult = withContext(Dispatchers.IO) {
        val p = AiProvider.of(providerId) ?: throw IllegalArgumentException("未知的 AI 服务商。")
        if (p.id != "custom" && !secrets.has(p.secretName)) {
            throw IllegalStateException("请先保存 ${p.name} 的 API Key。")
        }
        fun get(path: String): String {
            val req = buildRequest(p, "GET", path)
            SafeWeb.apiClient.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) throw IOException(explainError(p, r.code, text))
                return text
            }
        }
        if (p.id == "openrouter") get("/key")
        val json = get(if (p.id == "anthropic") "/models?limit=100" else "/models")
        val doc = ItachiJson.parseObject(json) ?: throw IOException("无法解析模型列表。")
        val data = doc["data"]?.jsonArray ?: throw IOException("响应中缺少模型列表。")
        val exclude = Regex("embed|whisper|tts|audio|image|imagen|veo|dall-e|moderation|realtime|transcri|-live|sora|babbage|davinci", RegexOption.IGNORE_CASE)
        val ids = data.mapNotNull { it.str("id") }
            .map { if (it.startsWith("models/")) it.removePrefix("models/") else it }
            .filter { p.id == "custom" || !exclude.containsMatchIn(it) }
            .distinct()
        val suggested = when (p.id) {
            "gemini" -> ids.firstOrNull { it.contains("gemini-2.5-flash", true) } ?: ids.firstOrNull { it.contains("flash", true) }
            "openai" -> ids.firstOrNull { it.contains("mini", true) }
            "anthropic" -> ids.firstOrNull { it.contains("sonnet", true) }
            "openrouter" -> ids.firstOrNull { it.endsWith(":free") }
            "groq" -> ids.firstOrNull { it.contains("70b", true) }
            "huggingface" -> ids.firstOrNull { it.contains("Qwen", true) && it.contains("Instruct", true) }
                ?: ids.firstOrNull { it.contains("DeepSeek", true) }
                ?: ids.firstOrNull { it.contains("Llama", true) }
            else -> null
        } ?: ids.firstOrNull()
        ModelListResult(ids, suggested)
    }

    suspend fun smokeTest(providerId: String): SmokeTestResult {
        val p = AiProvider.of(providerId) ?: throw IllegalArgumentException("未知服务商。")
        if (!isReady(p)) throw IllegalStateException("请先填写 API Key 并选择模型。")
        val start = System.currentTimeMillis()
        val tools = buildJsonArray {
            add(buildJsonObject {
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", "ready")
                    put("description", "Report that tool calling works.")
                    put("parameters", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("word", buildJsonObject { put("type", "string") })
                        })
                        put("required", buildJsonArray { add(JsonPrimitive("word")) })
                    })
                })
            })
        }
        val msgs = buildJsonArray {
            add(buildJsonObject { put("role", "system"); put("content", "You are being tested.") })
            add(buildJsonObject { put("role", "user"); put("content", "Call the tool 'ready' with word='hello'.") })
        }
        val doc = chatWith(p, msgs, tools, false, 200)
        val msg = doc["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
        val calls = msg?.get("tool_calls")?.jsonArray
        restUntilMs = 0L
        return SmokeTestResult(
            ms = System.currentTimeMillis() - start,
            supportsTools = !calls.isNullOrEmpty(),
            model = modelFor(p)
        )
    }

    private fun explainError(p: AiProvider, code: Int, body: String): String {
        val rawMsg = runCatching {
            val e = ItachiJson.parseObject(body)?.get("error")
            e?.str("message") ?: e?.toString().orEmpty()
        }.getOrDefault("")
        val clean = rawMsg
            .replace(Regex("\\s+"), " ")
            .replace(Regex("\\b(sk|gsk|AIza|hf_)[\\w\\-*.]{4,}"), "…")
            .trim()
            .take(160)
        return when {
            code == 401 || code == 403 -> "${p.name} 拒绝了 API Key / Token，请检查权限或是否复制完整。"
            code == 402 -> "${p.name} 提示账户余额或额度不足。"
            code == 404 -> "${p.name} 找不到所选模型，请重新选择。"
            code == 429 -> "${p.name} 达到频率或额度限制。$clean".trim()
            code >= 500 -> "${p.name} 服务端暂时故障（HTTP $code）。"
            code in 300..399 -> "${p.name} 返回了重定向，出于安全策略已拒绝跟随。"
            else -> "${p.name} 返回错误（HTTP $code）：$clean".trim()
        }
    }
}
