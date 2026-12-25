package com.itachi.android.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.itachi.android.core.ItachiJson
import com.itachi.android.core.str
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import kotlin.coroutines.resume

enum class VoskSttState {
    UNINITIALIZED,
    LOADING,
    READY,
    LISTENING,
    ERROR,
    RELEASED
}

data class VoskEngineStatus(
    val state: VoskSttState = VoskSttState.UNINITIALIZED,
    val runtimeBundled: Boolean = false,
    val modelPath: String = "",
    val message: String = "离线语音模型未加载"
)

/**
 * Callback bridge for Vosk streaming recognition events.
 */
interface VoskSessionListener {
    fun onPartialResult(rawJson: String)
    fun onResult(rawJson: String)
    fun onFinalResult(rawJson: String)
    fun onError(message: String)
    fun onTimeout()
}

/**
 * Runtime abstraction over org.vosk.* / org.vosk.android.* (bundled via -PenableVosk=true).
 * Mirroring LocalLlamaBackend, reflection keeps offline JVM unit tests green when Maven AARs
 * are not fetched while invoking the real native Vosk/JNA APIs directly when bundled.
 */
interface VoskBackend {
    val isAvailable: Boolean
    fun loadModel(modelPath: String): Any
    fun unpackFromAssets(
        context: Context,
        sourceAssetPath: String,
        targetDirName: String,
        onComplete: (Any) -> Unit,
        onError: (Throwable) -> Unit
    )
    fun createRecognizer(model: Any, sampleRateHz: Float): Any
    fun createSpeechService(recognizer: Any, sampleRateHz: Float): Any
    fun startListening(speechService: Any, listener: VoskSessionListener): Boolean
    fun stopSpeechService(speechService: Any)
    fun shutdownSpeechService(speechService: Any)
    fun closeRecognizer(recognizer: Any)
    fun closeModel(model: Any)
}

object ReflectiveVoskBackend : VoskBackend {
    private val modelClass: Class<*>? = loadClassOrNull("org.vosk.Model")
    private val recognizerClass: Class<*>? = loadClassOrNull("org.vosk.Recognizer")
    private val speechServiceClass: Class<*>? = loadClassOrNull("org.vosk.android.SpeechService")
    private val listenerClass: Class<*>? = loadClassOrNull("org.vosk.android.RecognitionListener")
    private val storageServiceClass: Class<*>? = loadClassOrNull("org.vosk.android.StorageService")
    private val storageCallbackClass: Class<*>? = loadClassOrNull("org.vosk.android.StorageService\$Callback")

    private fun loadClassOrNull(name: String): Class<*>? =
        try {
            Class.forName(name)
        } catch (_: Throwable) {
            null
        }

    private fun unwrapReflectionError(t: Throwable): Throwable =
        if (t is InvocationTargetException && t.targetException != null) t.targetException else t

    override val isAvailable: Boolean
        get() = modelClass != null &&
            recognizerClass != null &&
            speechServiceClass != null &&
            listenerClass != null

    override fun loadModel(modelPath: String): Any {
        val clazz = modelClass
            ?: throw IllegalStateException("APK 未内置 Vosk 离线语音引擎（缺少 org.vosk.Model）。")
        try {
            return clazz.getConstructor(String::class.java).newInstance(modelPath)
        } catch (t: Throwable) {
            throw unwrapReflectionError(t)
        }
    }

    override fun unpackFromAssets(
        context: Context,
        sourceAssetPath: String,
        targetDirName: String,
        onComplete: (Any) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        val storageClazz = storageServiceClass
        val callbackClazz = storageCallbackClass
        if (storageClazz == null || callbackClazz == null) {
            onError(IllegalStateException("APK 未内置 Vosk StorageService。"))
            return
        }
        try {
            val completeProxy = Proxy.newProxyInstance(
                callbackClazz.classLoader,
                arrayOf(callbackClazz)
            ) { _, method, args ->
                if (method.name == "onComplete") {
                    val model = args?.firstOrNull()
                    if (model != null) {
                        onComplete(model)
                    } else {
                        onError(IllegalStateException("StorageService.unpack 返回空模型实例。"))
                    }
                }
                null
            }
            val errorProxy = Proxy.newProxyInstance(
                callbackClazz.classLoader,
                arrayOf(callbackClazz)
            ) { _, method, args ->
                if (method.name == "onComplete") {
                    val err = args?.firstOrNull() as? Throwable
                        ?: IllegalStateException("解压 Vosk 模型失败。")
                    onError(err)
                }
                null
            }
            val unpackMethod = storageClazz.getMethod(
                "unpack",
                Context::class.java,
                String::class.java,
                String::class.java,
                callbackClazz,
                callbackClazz
            )
            unpackMethod.invoke(null, context, sourceAssetPath, targetDirName, completeProxy, errorProxy)
        } catch (t: Throwable) {
            onError(unwrapReflectionError(t))
        }
    }

    override fun createRecognizer(model: Any, sampleRateHz: Float): Any {
        val mClass = modelClass
            ?: throw IllegalStateException("缺少 org.vosk.Model。")
        val rClass = recognizerClass
            ?: throw IllegalStateException("缺少 org.vosk.Recognizer。")
        try {
            val ctor = rClass.getConstructor(mClass, Float::class.javaPrimitiveType)
            return ctor.newInstance(model, sampleRateHz)
        } catch (t: Throwable) {
            throw unwrapReflectionError(t)
        }
    }

    override fun createSpeechService(recognizer: Any, sampleRateHz: Float): Any {
        val rClass = recognizerClass
            ?: throw IllegalStateException("缺少 org.vosk.Recognizer。")
        val sClass = speechServiceClass
            ?: throw IllegalStateException("缺少 org.vosk.android.SpeechService。")
        try {
            val ctor = sClass.getConstructor(rClass, Float::class.javaPrimitiveType)
            return ctor.newInstance(recognizer, sampleRateHz)
        } catch (t: Throwable) {
            throw unwrapReflectionError(t)
        }
    }

    override fun startListening(speechService: Any, listener: VoskSessionListener): Boolean {
        val sClass = speechServiceClass
            ?: throw IllegalStateException("缺少 org.vosk.android.SpeechService。")
        val lClass = listenerClass
            ?: throw IllegalStateException("缺少 org.vosk.android.RecognitionListener。")
        try {
            val proxy = Proxy.newProxyInstance(
                lClass.classLoader,
                arrayOf(lClass)
            ) { proxyObj, method, args ->
                when (method.name) {
                    "onPartialResult" -> listener.onPartialResult(args?.firstOrNull() as? String ?: "")
                    "onResult" -> listener.onResult(args?.firstOrNull() as? String ?: "")
                    "onFinalResult" -> listener.onFinalResult(args?.firstOrNull() as? String ?: "")
                    "onError" -> {
                        val err = args?.firstOrNull() as? Throwable
                        listener.onError(err?.message ?: "Vosk 语音识别异常")
                    }
                    "onTimeout" -> listener.onTimeout()
                    "toString" -> return@newProxyInstance "VoskRecognitionListenerProxy"
                    "hashCode" -> return@newProxyInstance System.identityHashCode(proxyObj)
                    "equals" -> return@newProxyInstance (proxyObj === args?.firstOrNull())
                }
                null
            }
            val startMethod = sClass.getMethod("startListening", lClass)
            return (startMethod.invoke(speechService, proxy) as? Boolean) ?: false
        } catch (t: Throwable) {
            throw unwrapReflectionError(t)
        }
    }

    override fun stopSpeechService(speechService: Any) {
        try {
            val stopMethod = speechService.javaClass.getMethod("stop")
            stopMethod.invoke(speechService)
        } catch (_: Throwable) {
        }
    }

    override fun shutdownSpeechService(speechService: Any) {
        try {
            val shutdownMethod = speechService.javaClass.getMethod("shutdown")
            shutdownMethod.invoke(speechService)
        } catch (_: Throwable) {
        }
    }

    override fun closeRecognizer(recognizer: Any) {
        try {
            val closeMethod = recognizer.javaClass.getMethod("close")
            closeMethod.invoke(recognizer)
        } catch (_: Throwable) {
        }
    }

    override fun closeModel(model: Any) {
        try {
            val closeMethod = model.javaClass.getMethod("close")
            closeMethod.invoke(model)
        } catch (_: Throwable) {
        }
    }
}

/**
 * Pure Kotlin parser for Vosk JSON payloads (`{"text": "..."}` / `{"partial": "..."}`).
 */
object VoskJsonParser {
    private val cjkInterSpace = Regex("(?<=[\\u4E00-\\u9FFF])\\s+(?=[\\u4E00-\\u9FFF])")

    fun extractText(rawJson: String?): String {
        if (rawJson.isNullOrBlank()) return ""
        return try {
            val obj = ItachiJson.parseObject(rawJson) ?: return ""
            normalize(obj.str("text").orEmpty())
        } catch (_: Throwable) {
            ""
        }
    }

    fun extractPartial(rawJson: String?): String {
        if (rawJson.isNullOrBlank()) return ""
        return try {
            val obj = ItachiJson.parseObject(rawJson) ?: return ""
            normalize(obj.str("partial").orEmpty())
        } catch (_: Throwable) {
            ""
        }
    }

    private fun normalize(raw: String): String =
        raw.trim().replace(cjkInterSpace, "")
}

/**
 * Phase 1 Offline Vosk STT Engine Skeleton:
 * - Loads unpacked models from `context.filesDir/vosk/<modelName>` (or external files dir / custom dir)
 *   via `Model(path)`, or unpacks bundled `assets/<modelName>` via `StorageService.unpack` (with direct
 *   asset copy fallback when no `uuid` file is present).
 * - Uses 16000.0f Hz `Recognizer(model, 16000.0f)` + `SpeechService(recognizer, 16000.0f)`.
 * - Guards every native/JNA/AudioRecord call with `try/catch (Throwable)` and strict state-machine locking
 *   so missing `.so` libraries or revoked microphone permissions never crash the app.
 */
class VoskSttEngine(
    private val context: Context?,
    private val modelName: String = DEFAULT_MODEL_NAME,
    private val backend: VoskBackend = ReflectiveVoskBackend,
    private val permissionChecker: () -> Boolean = {
        context != null &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }
) {
    companion object {
        const val DEFAULT_MODEL_NAME = "vosk-model-small-cn-0.22"
        const val SAMPLE_RATE_HZ = 16000.0f
        private const val MODELS_SUBDIR = "vosk"
        private val MODEL_MARKERS = listOf("conf", "am", "graph", "ivector", "final.mdl")

        fun isValidModelDir(dir: File?): Boolean {
            if (dir == null || !dir.exists() || !dir.isDirectory) return false
            val entries = dir.listFiles() ?: return false
            if (entries.isEmpty()) return false
            return MODEL_MARKERS.any { marker -> File(dir, marker).exists() }
        }
    }

    private val stateLock = Any()
    private val errHandler = CoroutineExceptionHandler { _, err ->
        updateStatus(VoskSttState.ERROR, message = "离线语音引擎异常：${err.message ?: "未知错误"}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errHandler)

    private val _status = MutableStateFlow(
        VoskEngineStatus(
            state = VoskSttState.UNINITIALIZED,
            runtimeBundled = backend.isAvailable,
            message = if (backend.isAvailable) "离线语音模型未加载" else "未内置 Vosk 原生库"
        )
    )
    val status: StateFlow<VoskEngineStatus> = _status.asStateFlow()

    @Volatile private var modelHandle: Any? = null
    @Volatile private var recognizerHandle: Any? = null
    @Volatile private var speechServiceHandle: Any? = null
    @Volatile private var activeModelPath: String = ""

    fun defaultModelDir(): File? {
        val ctx = context ?: return null
        return File(File(ctx.filesDir, MODELS_SUBDIR), modelName)
    }

    fun isModelReady(): Boolean = synchronized(stateLock) {
        val cur = _status.value.state
        modelHandle != null && (cur == VoskSttState.READY || cur == VoskSttState.LISTENING)
    }

    /**
     * Asynchronously discovers/unpacks and loads the Vosk model from local storage or assets.
     */
    fun loadModel(
        customModelDir: File? = null,
        onReady: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        scope.launch {
            val res = loadModelSync(customModelDir)
            res.onSuccess {
                try {
                    onReady?.invoke()
                } catch (_: Throwable) {
                }
            }.onFailure { err ->
                try {
                    onError?.invoke(err.message ?: "加载离线语音模型失败")
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Suspending model loader suitable for structured coroutines and unit tests.
     */
    suspend fun loadModelSync(customModelDir: File? = null): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            synchronized(stateLock) {
                if (_status.value.state == VoskSttState.RELEASED) {
                    return@withContext Result.failure(IllegalStateException("Vosk 语音引擎已释放。"))
                }
                if (modelHandle != null && _status.value.state != VoskSttState.ERROR) {
                    return@withContext Result.success(Unit)
                }
                if (!backend.isAvailable) {
                    val msg = "当前安装包未内置 Vosk 离线语音引擎（需启用 -PenableVosk=true 编译）。"
                    updateStatusLocked(VoskSttState.ERROR, message = msg)
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                updateStatusLocked(VoskSttState.LOADING, message = "正在加载离线语音模型…")
            }

            // 1. Try existing unpacked local model directory first (custom -> filesDir/vosk -> externalFilesDir/vosk)
            val diskDir = resolveExistingModelDir(customModelDir)
            if (diskDir != null) {
                val loaded = backend.loadModel(diskDir.absolutePath)
                return@withContext commitLoadedModel(loaded, diskDir.absolutePath)
            }

            // 2. Fallback to bundled assets/<modelName>
            val ctx = context
            if (ctx != null && hasAssetDirectory(ctx, modelName)) {
                if (hasAssetFile(ctx, "$modelName/uuid")) {
                    val unpackResult = suspendCancellableCoroutine<Result<Any>> { cont ->
                        try {
                            backend.unpackFromAssets(
                                context = ctx.applicationContext,
                                sourceAssetPath = modelName,
                                targetDirName = MODELS_SUBDIR,
                                onComplete = { loaded ->
                                    if (cont.isActive) cont.resume(Result.success(loaded))
                                },
                                onError = { err ->
                                    if (cont.isActive) cont.resume(Result.failure(err))
                                }
                            )
                        } catch (t: Throwable) {
                            if (cont.isActive) cont.resume(Result.failure(t))
                        }
                    }
                    return@withContext unpackResult.fold(
                        onSuccess = { loaded ->
                            val extPath = ctx.getExternalFilesDir(null)
                                ?.let { File(File(it, MODELS_SUBDIR), modelName).absolutePath }
                                ?: "assets/$modelName"
                            commitLoadedModel(loaded, extPath)
                        },
                        onFailure = { err ->
                            val msg = "解压内置 Vosk 模型失败：${err.message ?: err.javaClass.simpleName}"
                            updateStatus(VoskSttState.ERROR, message = msg)
                            Result.failure(err)
                        }
                    )
                } else {
                    val targetDir = defaultModelDir()
                        ?: throw IllegalStateException("无法获取应用内部存储目录。")
                    copyAssetDirectory(ctx, modelName, targetDir)
                    if (!isValidModelDir(targetDir)) {
                        throw IllegalStateException("解压后的模型目录不完整：${targetDir.absolutePath}")
                    }
                    val loaded = backend.loadModel(targetDir.absolutePath)
                    return@withContext commitLoadedModel(loaded, targetDir.absolutePath)
                }
            }

            val expectedPath = customModelDir?.absolutePath
                ?: defaultModelDir()?.absolutePath
                ?: "filesDir/vosk/$modelName"
            val missingMsg = "未找到离线语音模型（请将 $modelName 解压至 $expectedPath 或打包到 assets/$modelName）。"
            updateStatus(VoskSttState.ERROR, message = missingMsg)
            Result.failure(IllegalStateException(missingMsg))
        } catch (t: Throwable) {
            val msg = "加载 Vosk 离线语音模型失败：${t.message ?: t.javaClass.simpleName}"
            updateStatus(VoskSttState.ERROR, message = msg)
            Result.failure(if (t is Exception) t else RuntimeException(msg, t))
        }
    }

    /**
     * Starts streaming 16kHz PCM microphone capture and offline recognition.
     */
    fun startListening(
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            if (!permissionChecker()) {
                val msg = "缺少麦克风权限（RECORD_AUDIO），无法启动离线语音识别。"
                safeCallback { onError(msg) }
                return
            }

            val currentModel: Any = synchronized(stateLock) {
                when (_status.value.state) {
                    VoskSttState.RELEASED -> {
                        safeCallback { onError("离线语音引擎已释放，请重新初始化。") }
                        return
                    }
                    VoskSttState.LOADING -> {
                        safeCallback { onError("离线语音模型正在加载中，请稍候。") }
                        return
                    }
                    else -> Unit
                }
                if (!backend.isAvailable) {
                    safeCallback { onError("当前安装包未内置 Vosk 离线语音引擎。") }
                    return
                }
                val loaded = modelHandle
                if (loaded == null) {
                    safeCallback { onError("离线语音模型未就绪，请先加载模型。") }
                    return
                }
                // Ensure any previous session is cleanly torn down before opening a new AudioRecord.
                tearDownSessionLocked()
                loaded
            }

            var createdRecognizer: Any? = null
            var createdService: Any? = null
            try {
                val rec = backend.createRecognizer(currentModel, SAMPLE_RATE_HZ)
                createdRecognizer = rec
                val svc = backend.createSpeechService(rec, SAMPLE_RATE_HZ)
                createdService = svc

                val listener = object : VoskSessionListener {
                    override fun onPartialResult(rawJson: String) {
                        val partial = VoskJsonParser.extractPartial(rawJson)
                        if (partial.isNotBlank()) {
                            safeCallback { onPartial(partial) }
                        }
                    }

                    override fun onResult(rawJson: String) {
                        val text = VoskJsonParser.extractText(rawJson)
                        if (text.isNotBlank()) {
                            safeCallback { onResult(text) }
                        }
                    }

                    override fun onFinalResult(rawJson: String) {
                        val text = VoskJsonParser.extractText(rawJson)
                        synchronized(stateLock) {
                            if (_status.value.state == VoskSttState.LISTENING && modelHandle != null) {
                                updateStatusLocked(VoskSttState.READY, activeModelPath, "离线语音模型已就绪")
                            }
                        }
                        if (text.isNotBlank()) {
                            safeCallback { onResult(text) }
                        }
                    }

                    override fun onError(message: String) {
                        stopListening()
                        safeCallback { onError(message.ifBlank { "离线语音识别失败" }) }
                    }

                    override fun onTimeout() {
                        stopListening()
                    }
                }

                synchronized(stateLock) {
                    if (_status.value.state == VoskSttState.RELEASED || modelHandle == null) {
                        backend.shutdownSpeechService(svc)
                        backend.closeRecognizer(rec)
                        safeCallback { onError("离线语音引擎已关闭。") }
                        return
                    }
                    recognizerHandle = rec
                    speechServiceHandle = svc
                    updateStatusLocked(VoskSttState.LISTENING, activeModelPath, "正在离线聆听（16kHz Vosk）…")
                }

                val started = backend.startListening(svc, listener)
                if (!started) {
                    stopListening()
                    safeCallback { onError("无法启动 Vosk 语音监听（麦克风可能被占用）。") }
                }
            } catch (t: Throwable) {
                try {
                    createdService?.let { backend.shutdownSpeechService(it) }
                } catch (_: Throwable) {
                }
                try {
                    createdRecognizer?.let { backend.closeRecognizer(it) }
                } catch (_: Throwable) {
                }
                synchronized(stateLock) {
                    recognizerHandle = null
                    speechServiceHandle = null
                    if (_status.value.state != VoskSttState.RELEASED) {
                        val next = if (modelHandle != null) VoskSttState.READY else VoskSttState.ERROR
                        updateStatusLocked(next, activeModelPath, "启动离线语音失败：${t.message ?: t.javaClass.simpleName}")
                    }
                }
                safeCallback { onError("启动离线语音识别失败：${t.message ?: t.javaClass.simpleName}") }
            }
        } catch (t: Throwable) {
            safeCallback { onError("离线语音引擎异常：${t.message ?: t.javaClass.simpleName}") }
        }
    }

    /**
     * Stops active microphone listening and releases per-session Recognizer/SpeechService safely.
     */
    fun stopListening() {
        try {
            synchronized(stateLock) {
                tearDownSessionLocked()
                if (_status.value.state == VoskSttState.LISTENING) {
                    val next = if (modelHandle != null) VoskSttState.READY else VoskSttState.UNINITIALIZED
                    updateStatusLocked(next, activeModelPath, if (modelHandle != null) "离线语音模型已就绪" else "离线语音模型未加载")
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Releases all native resources (SpeechService, Recognizer, Model) and marks the engine RELEASED.
     */
    fun release() {
        try {
            synchronized(stateLock) {
                tearDownSessionLocked()
                val m = modelHandle
                modelHandle = null
                activeModelPath = ""
                if (m != null) {
                    try {
                        backend.closeModel(m)
                    } catch (_: Throwable) {
                    }
                }
                updateStatusLocked(VoskSttState.RELEASED, "", "离线语音引擎已释放")
            }
        } catch (_: Throwable) {
        }
        try {
            scope.cancel()
        } catch (_: Throwable) {
        }
    }

    private fun tearDownSessionLocked() {
        val svc = speechServiceHandle
        val rec = recognizerHandle
        speechServiceHandle = null
        recognizerHandle = null
        if (svc != null) {
            try {
                backend.stopSpeechService(svc)
            } catch (_: Throwable) {
            }
            try {
                backend.shutdownSpeechService(svc)
            } catch (_: Throwable) {
            }
        }
        if (rec != null) {
            try {
                backend.closeRecognizer(rec)
            } catch (_: Throwable) {
            }
        }
    }

    private fun commitLoadedModel(loaded: Any, path: String): Result<Unit> = synchronized(stateLock) {
        if (_status.value.state == VoskSttState.RELEASED) {
            try {
                backend.closeModel(loaded)
            } catch (_: Throwable) {
            }
            return@synchronized Result.failure(IllegalStateException("模型加载完成前引擎已被释放。"))
        }
        val previous = modelHandle
        modelHandle = loaded
        activeModelPath = path
        if (previous != null && previous !== loaded) {
            try {
                backend.closeModel(previous)
            } catch (_: Throwable) {
            }
        }
        updateStatusLocked(VoskSttState.READY, path, "离线语音模型已就绪")
        Result.success(Unit)
    }

    private fun resolveExistingModelDir(customModelDir: File?): File? {
        val candidates = buildList {
            if (customModelDir != null) add(customModelDir)
            defaultModelDir()?.let { add(it) }
            context?.getExternalFilesDir(null)?.let { ext ->
                add(File(File(ext, MODELS_SUBDIR), modelName))
            }
        }
        return candidates.firstOrNull { isValidModelDir(it) }
    }

    private fun hasAssetDirectory(ctx: Context, assetPath: String): Boolean =
        try {
            val entries = ctx.assets.list(assetPath)
            entries != null && entries.isNotEmpty()
        } catch (_: Throwable) {
            false
        }

    private fun hasAssetFile(ctx: Context, assetFilePath: String): Boolean =
        try {
            ctx.assets.open(assetFilePath).use { true }
        } catch (_: Throwable) {
            false
        }

    private fun copyAssetDirectory(ctx: Context, assetPath: String, targetDir: File) {
        val assets = ctx.assets
        val children = assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            targetDir.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                FileOutputStream(targetDir).use { output ->
                    input.copyTo(output)
                }
            }
            return
        }
        if (!targetDir.exists()) targetDir.mkdirs()
        for (child in children) {
            copyAssetDirectory(ctx, "$assetPath/$child", File(targetDir, child))
        }
    }

    private fun updateStatus(state: VoskSttState, path: String = activeModelPath, message: String) {
        synchronized(stateLock) {
            updateStatusLocked(state, path, message)
        }
    }

    private fun updateStatusLocked(state: VoskSttState, path: String = activeModelPath, message: String) {
        _status.value = VoskEngineStatus(
            state = state,
            runtimeBundled = backend.isAvailable,
            modelPath = path,
            message = message
        )
    }

    private inline fun safeCallback(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }
}
