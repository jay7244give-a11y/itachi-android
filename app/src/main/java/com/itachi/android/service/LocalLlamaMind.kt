package com.itachi.android.service

import com.itachi.android.core.Origin
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.core.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

data class LocalLlamaState(
    val selectedModelId: String = "",
    val loadedModelId: String = "",
    val loading: Boolean = false,
    val runtimeBundled: Boolean = false,
    val status: String = "未启用端侧模型",
    val lastTokPerSec: Float = 0f
)

/**
 * Runtime abstraction over dev.ffmpegkit.llama.Llama (bundled in release/CI builds via Maven AAR).
 * Using reflection keeps local offline JVM tests green while calling the real native llama.cpp JNI
 * library directly when bundled in the APK.
 */
interface LocalLlamaBackend {
    val isAvailable: Boolean
    suspend fun load(modelPath: String, contextSize: Int, threads: Int): Any
    suspend fun complete(handle: Any, prompt: String, systemPrompt: String, maxTokens: Int): Pair<String, Float>
    fun release(handle: Any)
}

object ReflectiveLlamaBackend : LocalLlamaBackend {
    private val jniClass: Class<*>? = runCatching {
        Class.forName("dev.ffmpegkit.llama.LlamaJNI")
    }.getOrNull()

    private fun jniInstance(clazz: Class<*>): Any =
        clazz.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)

    override val isAvailable: Boolean
        get() = jniClass != null

    override suspend fun load(modelPath: String, contextSize: Int, threads: Int): Any =
        withContext(Dispatchers.Default) {
            val jni = jniClass ?: throw IllegalStateException("APK 未内置 llama.cpp 推理内核，请安装包含本地引擎的 v0.9.2+ 版本。")
            try {
                val instance = jniInstance(jni)
                val m = jni.getDeclaredMethod(
                    "nativeLoadModel",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).apply { isAccessible = true }
                val handle = (m.invoke(instance, modelPath, contextSize, threads, 0) as Number).toLong()
                if (handle == 0L) throw IllegalStateException("无法加载 GGUF 模型：$modelPath（可能可用内存不足或文件损坏）")
                handle
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw (e.targetException as? Exception) ?: IllegalStateException(e.targetException?.message ?: "加载失败")
            }
        }

    override suspend fun complete(handle: Any, prompt: String, systemPrompt: String, maxTokens: Int): Pair<String, Float> =
        withContext(Dispatchers.Default) {
            val jni = jniClass ?: throw IllegalStateException("llama.cpp 内核不可用。")
            try {
                val instance = jniInstance(jni)
                val m = jni.getDeclaredMethod(
                    "nativeComplete",
                    Long::class.javaPrimitiveType,
                    String::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).apply { isAccessible = true }
                val rawJson = m.invoke(
                    instance,
                    handle as Long,
                    prompt,
                    systemPrompt,
                    maxTokens,
                    0.7f,
                    0.9f,
                    40,
                    -1
                ) as String
                val doc = com.itachi.android.core.ItachiJson.parseObject(rawJson)
                    ?: throw IllegalStateException("端侧推理返回无效 JSON。")
                doc.str("error")?.takeIf { it.isNotBlank() }?.let { err ->
                    throw IllegalStateException("端侧推理失败：$err")
                }
                val text = doc.str("text").orEmpty().trim()
                val tps = (doc["tokensPerSecond"]?.toString()?.toFloatOrNull()) ?: 0f
                text to tps
            } catch (e: java.lang.reflect.InvocationTargetException) {
                throw (e.targetException as? Exception) ?: IllegalStateException(e.targetException?.message ?: "推理失败")
            }
        }

    override fun release(handle: Any) {
        runCatching {
            val jni = jniClass ?: return
            val instance = jniInstance(jni)
            val m = jni.getDeclaredMethod("nativeReleaseModel", Long::class.javaPrimitiveType).apply { isAccessible = true }
            m.invoke(instance, handle as Long)
        }
    }
}

/**
 * On-device private GGUF Mind powered by llama.cpp (arm64-v8a NEON).
 * - Strictly serialized via Mutex (LlamaModel is single-threaded).
 * - Lazy-loads the selected installed GGUF on first chat or explicit user tap so cold boot stays instant.
 * - Always `isPrivate = true` (100% offline, never transmits data off the phone).
 */
class LocalLlamaMind(
    private val settings: SettingsStore,
    private val offlineModels: OfflineModelManager,
    internal val backend: LocalLlamaBackend = ReflectiveLlamaBackend
) : IMind {
    private val mutex = Mutex()
    @Volatile private var loadedHandle: Any? = null
    @Volatile private var loadedId: String = ""

    private val _state = MutableStateFlow(
        LocalLlamaState(
            selectedModelId = settings.get("local.gguf.model", ""),
            runtimeBundled = backend.isAvailable,
            status = buildInitialStatus()
        )
    )
    val state: StateFlow<LocalLlamaState> = _state.asStateFlow()

    override val id: String get() = "local-gguf"
    override val isPrivate: Boolean = true

    private fun selectedSpec(): OfflineModelSpec? {
        val savedId = settings.get("local.gguf.model", "").trim()
        if (savedId.isBlank()) return null
        return offlineModels.catalog.firstOrNull { it.id == savedId && offlineModels.isInstalled(it) }
    }

    override val isAvailable: Boolean
        get() = backend.isAvailable && selectedSpec() != null

    private fun buildInitialStatus(): String {
        val spec = selectedSpec()
        return when {
            !backend.isAvailable -> "当前测试包未内嵌 llama.cpp 内核"
            spec == null -> "未启用端侧模型（可在下方点「启用」加载已下载 GGUF）"
            else -> "已选择 ${spec.name}（将在首次对话或点击加载时载入内存）"
        }
    }

    suspend fun activateModel(spec: OfflineModelSpec): Result<String> = mutex.withLock {
        if (!backend.isAvailable) {
            return Result.failure(IllegalStateException("当前安装包未内置 llama.cpp 推理引擎，请升级至包含本地引擎的 v0.9.2 版本。"))
        }
        val file = offlineModels.fileFor(spec)
        if (!file.exists() || file.length() <= 1024L) {
            return Result.failure(IllegalStateException("模型文件不存在，请先下载。"))
        }
        if (loadedId == spec.id && loadedHandle != null) {
            settings.set("local.gguf.model", spec.id, Origin.OWNER)
            _state.value = _state.value.copy(
                selectedModelId = spec.id,
                loadedModelId = spec.id,
                loading = false,
                status = "端侧引擎已就绪：${spec.name}"
            )
            return Result.success("已启用 ${spec.name}")
        }
        unloadLocked()
        _state.value = _state.value.copy(
            selectedModelId = spec.id,
            loading = true,
            status = "正在将 ${spec.name} 载入手机内存（约 5–15 秒）…"
        )
        return runCatching {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            val handle = backend.load(file.absolutePath, contextSize = 2048, threads = threads)
            loadedHandle = handle
            loadedId = spec.id
            settings.set("local.gguf.model", spec.id, Origin.OWNER)
            _state.value = _state.value.copy(
                selectedModelId = spec.id,
                loadedModelId = spec.id,
                loading = false,
                status = "端侧离线引擎已激活：${spec.name}（${threads} 核 NEON）"
            )
            "端侧引擎已激活：${spec.name}，现在可以直接回驾驶舱纯离线对话！"
        }.onFailure { err ->
            _state.value = _state.value.copy(
                loading = false,
                loadedModelId = "",
                status = "加载失败：${err.message}"
            )
        }
    }

    suspend fun deactivateAndUnload() = mutex.withLock {
        unloadLocked()
        settings.set("local.gguf.model", "", Origin.OWNER)
        _state.value = _state.value.copy(
            selectedModelId = "",
            loadedModelId = "",
            loading = false,
            status = "已卸载端侧模型并释放内存"
        )
    }

    private fun unloadLocked() {
        loadedHandle?.let { backend.release(it) }
        loadedHandle = null
        loadedId = ""
    }

    override suspend fun chat(
        messages: JsonArray,
        tools: JsonArray?,
        deep: Boolean,
        maxTokens: Int
    ): JsonObject = mutex.withLock {
        val spec = selectedSpec()
            ?: throw IllegalStateException("未启用任何已下载的端侧 GGUF 模型。")
        if (loadedHandle == null || loadedId != spec.id) {
            val file = offlineModels.fileFor(spec)
            unloadLocked()
            _state.value = _state.value.copy(loading = true, status = "正在载入 ${spec.name}…")
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            loadedHandle = backend.load(file.absolutePath, contextSize = 2048, threads = threads)
            loadedId = spec.id
            _state.value = _state.value.copy(
                selectedModelId = spec.id,
                loadedModelId = spec.id,
                loading = false,
                status = "端侧离线运行中：${spec.name}"
            )
        }

        val handle = loadedHandle!!
        val systemParts = mutableListOf<String>()
        val convoParts = mutableListOf<String>()
        for (el in messages) {
            val obj = el.jsonObject
            val role = obj.str("role").orEmpty()
            val content = obj.str("content").orEmpty().trim()
            if (content.isBlank()) continue
            when (role) {
                "system" -> systemParts.add(content)
                "user" -> convoParts.add("用户：$content")
                "assistant" -> convoParts.add("助手：$content")
                else -> convoParts.add("$role：$content")
            }
        }
        val sysPrompt = systemParts.joinToString("\n").ifBlank {
            "你是运行在用户安卓手机本地的私人 AI 助手 ITACHI，请使用简洁准确的中文回复。"
        }
        val prompt = if (convoParts.size <= 1) {
            convoParts.firstOrNull()?.removePrefix("用户：").orEmpty()
        } else {
            convoParts.takeLast(6).joinToString("\n")
        }

        val cappedTokens = (if (deep) 768 else 384).coerceAtMost(maxTokens.coerceAtLeast(128))
        val (replyText, tps) = backend.complete(handle, prompt, sysPrompt, cappedTokens)
        _state.value = _state.value.copy(
            lastTokPerSec = tps,
            status = "端侧离线就绪：${spec.name}" + if (tps > 0f) "（${"%.1f".format(tps)} tok/s）" else ""
        )

        buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("message", buildJsonObject {
                        put("role", "assistant")
                        put("content", replyText.ifBlank { "（端侧模型未返回内容，请重试）" })
                    })
                })
            })
        }
    }
}
