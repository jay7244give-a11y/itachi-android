package com.itachi.android.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.itachi.android.BuildConfig
import com.itachi.android.core.Origin
import com.itachi.android.core.store.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

enum class SherpaSttState {
    UNINITIALIZED,
    LOADING,
    READY,
    LISTENING,
    ERROR,
    RELEASED
}

enum class SherpaModelArchitecture(val label: String) {
    ZIPFORMER_TRANSDUCER("Zipformer 串流"),
    PARAFORMER("Paraformer 串流")
}

data class SherpaInstalledModel(
    val id: String,
    val name: String,
    val dir: File,
    val architecture: SherpaModelArchitecture,
    val sizeBytes: Long,
    val tokensPath: String,
    val encoderPath: String,
    val decoderPath: String,
    val joinerPath: String = ""
) {
    val sizeMb: Double get() = sizeBytes / (1024.0 * 1024.0)
}

data class SherpaEngineStatus(
    val state: SherpaSttState = SherpaSttState.UNINITIALIZED,
    val runtimeBundled: Boolean = false,
    val activeModelId: String = "",
    val activeModelName: String = "",
    val message: String = "尚未載入 Sherpa-ONNX 模型"
)

sealed class SherpaDownloadState {
    object Idle : SherpaDownloadState()
    data class Downloading(
        val progress: Int,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : SherpaDownloadState()
    object Extracting : SherpaDownloadState()
    object Ready : SherpaDownloadState()
    data class Error(val message: String) : SherpaDownloadState()
}

/**
 * Discovers and validates Sherpa-ONNX Paraformer / Zipformer streaming model directories.
 */
object SherpaModelScanner {
    private fun pickBestOnnx(files: List<File>, prefix: String): File? {
        val matches = files.filter {
            it.isFile && it.name.startsWith(prefix, ignoreCase = true) && it.name.endsWith(".onnx", ignoreCase = true)
        }
        if (matches.isEmpty()) return null
        // Prefer int8 quantized models on mobile CPUs for low latency & smaller memory footprint.
        return matches.firstOrNull { it.name.contains("int8", ignoreCase = true) } ?: matches.first()
    }

    fun inspectModelDir(dir: File?): SherpaInstalledModel? {
        if (dir == null || !dir.exists() || !dir.isDirectory) return null
        val files = dir.listFiles()?.toList().orEmpty()
        val tokens = files.firstOrNull { it.isFile && it.name.equals("tokens.txt", ignoreCase = true) }
            ?: return null
        val encoder = pickBestOnnx(files, "encoder") ?: return null
        val decoder = pickBestOnnx(files, "decoder") ?: return null
        val joiner = pickBestOnnx(files, "joiner")
        val arch = if (joiner != null) SherpaModelArchitecture.ZIPFORMER_TRANSDUCER else SherpaModelArchitecture.PARAFORMER
        val sizeBytes = computeDirSize(dir)
        return SherpaInstalledModel(
            id = dir.name,
            name = dir.name,
            dir = dir,
            architecture = arch,
            sizeBytes = sizeBytes,
            tokensPath = tokens.absolutePath,
            encoderPath = encoder.absolutePath,
            decoderPath = decoder.absolutePath,
            joinerPath = joiner?.absolutePath.orEmpty()
        )
    }

    fun scanModelsRoot(rootDir: File?): List<SherpaInstalledModel> {
        if (rootDir == null || !rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val direct = inspectModelDir(rootDir)
        val children = rootDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.mapNotNull { inspectModelDir(it) }
            ?.sortedBy { it.name }
            .orEmpty()
        return if (children.isNotEmpty()) children else listOfNotNull(direct)
    }

    fun findModelRoot(extractDir: File): File? {
        if (inspectModelDir(extractDir) != null) return extractDir
        val children = extractDir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
        return children.firstOrNull { inspectModelDir(it) != null }
    }

    fun computeDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val list = cur.listFiles() ?: continue
            for (f in list) {
                if (f.isDirectory) stack.add(f) else total += f.length()
            }
        }
        return total
    }
}

/**
 * Zip Slip-hardened archive extractor supporting `.zip`, `.tar.bz2`, and `.tar` Sherpa-ONNX model packs.
 */
object SherpaArchiveExtractor {
    private const val DEFAULT_MAX_BYTES = 1536L * 1024L * 1024L
    private const val DEFAULT_MAX_ENTRIES = 4096

    fun resolveSafeEntryFile(destDir: File, entryName: String): File =
        VoskZipExtractor.resolveSafeEntryFile(destDir, entryName)

    fun extractArchiveSafely(
        archiveFile: File,
        destDir: File,
        fileNameHint: String = archiveFile.name,
        maxTotalBytes: Long = DEFAULT_MAX_BYTES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        isCancelled: () -> Boolean = { false }
    ) {
        val lower = fileNameHint.lowercase()
        when {
            lower.endsWith(".zip") -> {
                VoskZipExtractor.extractSafely(
                    zipFile = archiveFile,
                    destDir = destDir,
                    maxTotalBytes = maxTotalBytes,
                    maxEntries = maxEntries,
                    isCancelled = isCancelled
                )
            }
            lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".bz2") -> {
                BufferedInputStream(FileInputStream(archiveFile)).use { raw ->
                    BZip2CompressorInputStream(raw, true).use { bz2 ->
                        extractTarStreamSafely(bz2, destDir, maxTotalBytes, maxEntries, isCancelled)
                    }
                }
            }
            lower.endsWith(".tar") -> {
                BufferedInputStream(FileInputStream(archiveFile)).use { raw ->
                    extractTarStreamSafely(raw, destDir, maxTotalBytes, maxEntries, isCancelled)
                }
            }
            else -> {
                // Auto-detect by magic header: PK (ZIP) vs BZ (BZip2)
                val magic = ByteArray(4)
                FileInputStream(archiveFile).use { it.read(magic) }
                if (magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()) {
                    VoskZipExtractor.extractSafely(archiveFile, destDir, maxTotalBytes, maxEntries, isCancelled)
                } else if (magic[0] == 'B'.code.toByte() && magic[1] == 'Z'.code.toByte()) {
                    BufferedInputStream(FileInputStream(archiveFile)).use { raw ->
                        BZip2CompressorInputStream(raw, true).use { bz2 ->
                            extractTarStreamSafely(bz2, destDir, maxTotalBytes, maxEntries, isCancelled)
                        }
                    }
                } else {
                    throw IllegalArgumentException("不支援的壓縮格式（僅支援 .tar.bz2 與 .zip 模型包）：$fileNameHint")
                }
            }
        }
    }

    private fun extractTarStreamSafely(
        input: InputStream,
        destDir: File,
        maxTotalBytes: Long,
        maxEntries: Int,
        isCancelled: () -> Boolean
    ) {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IllegalStateException("無法建立解壓縮暫存目錄：${destDir.absolutePath}")
        }
        var entryCount = 0
        var totalWritten = 0L
        val buffer = ByteArray(32 * 1024)

        TarArchiveInputStream(input).use { tis ->
            var entry = tis.nextTarEntry
            while (entry != null) {
                if (isCancelled()) throw CancellationException("已取消解壓縮")
                entryCount++
                if (entryCount > maxEntries) {
                    throw SecurityException("壓縮檔條目數量超過安全上限（$maxEntries）")
                }
                if (entry.isSymbolicLink || entry.isLink) {
                    throw SecurityException("Zip Slip 防護：拒絕壓縮檔中的符號連結條目：${entry.name}")
                }
                val cleanName = entry.name.removePrefix("./")
                if (cleanName.isNotBlank() && cleanName != ".") {
                    val outFile = resolveSafeEntryFile(destDir, cleanName)
                    if (entry.isDirectory) {
                        if (!outFile.exists() && !outFile.mkdirs()) {
                            throw IllegalStateException("無法建立目錄：${outFile.absolutePath}")
                        }
                    } else {
                        val parent = outFile.parentFile
                        if (parent != null && !parent.exists() && !parent.mkdirs()) {
                            throw IllegalStateException("無法建立父目錄：${parent.absolutePath}")
                        }
                        FileOutputStream(outFile).use { fos ->
                            var read = tis.read(buffer)
                            while (read > 0) {
                                if (isCancelled()) throw CancellationException("已取消解壓縮")
                                totalWritten += read
                                if (totalWritten > maxTotalBytes) {
                                    throw SecurityException("解壓縮總大小超過安全上限（${maxTotalBytes / (1024 * 1024)} MB）")
                                }
                                fos.write(buffer, 0, read)
                                read = tis.read(buffer)
                            }
                        }
                    }
                }
                entry = tis.nextTarEntry
            }
        }
    }
}

/**
 * Runtime abstraction over `com.k2fsa.sherpa.onnx.OnlineRecognizer` & `OnlineStream`.
 * Using reflection keeps offline JVM unit tests green when `-PenableSherpaOnnx=true` is disabled,
 * while calling the real prebuilt Sherpa-ONNX JNI AAR directly when bundled in CI/release builds.
 */
interface SherpaOnnxBackend {
    val isAvailable: Boolean
    fun createRecognizer(model: SherpaInstalledModel, sampleRateHz: Int, numThreads: Int): Any
    fun createStream(recognizer: Any): Any
    fun acceptWaveform(stream: Any, samples: FloatArray, sampleRateHz: Int)
    fun inputFinished(stream: Any)
    fun isReady(recognizer: Any, stream: Any): Boolean
    fun decode(recognizer: Any, stream: Any)
    fun isEndpoint(recognizer: Any, stream: Any): Boolean
    fun getResultText(recognizer: Any, stream: Any): String
    fun reset(recognizer: Any, stream: Any)
    fun releaseStream(stream: Any)
    fun releaseRecognizer(recognizer: Any)
}

object ReflectiveSherpaOnnxBackend : SherpaOnnxBackend {
    private val recognizerClass: Class<*>? = loadClassOrNull("com.k2fsa.sherpa.onnx.OnlineRecognizer")
    private val streamClass: Class<*>? = loadClassOrNull("com.k2fsa.sherpa.onnx.OnlineStream")
    private val recognizerConfigClass: Class<*>? = loadClassOrNull("com.k2fsa.sherpa.onnx.OnlineRecognizerConfig")
    private val modelConfigClass: Class<*>? = loadClassOrNull("com.k2fsa.sherpa.onnx.OnlineModelConfig")
    private val transducerConfigClass: Class<*>? = loadClassOrNull("com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig")
    private val paraformerConfigClass: Class<*>? = loadClassOrNull("com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig")
    private val featureConfigClass: Class<*>? = loadClassOrNull("com.k2fsa.sherpa.onnx.FeatureConfig")

    private fun loadClassOrNull(name: String): Class<*>? =
        try {
            Class.forName(name)
        } catch (_: Throwable) {
            null
        }

    private fun unwrap(t: Throwable): Throwable =
        if (t is InvocationTargetException && t.targetException != null) t.targetException else t

    private fun setProp(target: Any, setterName: String, argType: Class<*>, value: Any?) {
        val m = target.javaClass.getMethod(setterName, argType)
        m.invoke(target, value)
    }

    override val isAvailable: Boolean
        get() = recognizerClass != null &&
            streamClass != null &&
            recognizerConfigClass != null &&
            modelConfigClass != null &&
            featureConfigClass != null

    override fun createRecognizer(model: SherpaInstalledModel, sampleRateHz: Int, numThreads: Int): Any {
        val recClazz = recognizerClass
            ?: throw IllegalStateException("APK 未內建 Sherpa-ONNX 原生函式庫（需啟用 -PenableSherpaOnnx=true 編譯）。")
        val recCfgClazz = recognizerConfigClass!!
        val modelCfgClazz = modelConfigClass!!
        val featCfgClazz = featureConfigClass!!
        try {
            val featCfg = featCfgClazz.getConstructor().newInstance()
            setProp(featCfg, "setSampleRate", Int::class.javaPrimitiveType!!, sampleRateHz)
            setProp(featCfg, "setFeatureDim", Int::class.javaPrimitiveType!!, 80)

            val modelCfg = modelCfgClazz.getConstructor().newInstance()
            setProp(modelCfg, "setTokens", String::class.java, model.tokensPath)
            setProp(modelCfg, "setNumThreads", Int::class.javaPrimitiveType!!, numThreads)
            setProp(modelCfg, "setProvider", String::class.java, "cpu")
            setProp(modelCfg, "setDebug", Boolean::class.javaPrimitiveType!!, false)

            when (model.architecture) {
                SherpaModelArchitecture.ZIPFORMER_TRANSDUCER -> {
                    val tClazz = transducerConfigClass
                        ?: throw IllegalStateException("缺少 OnlineTransducerModelConfig。")
                    val tCfg = tClazz.getConstructor().newInstance()
                    setProp(tCfg, "setEncoder", String::class.java, model.encoderPath)
                    setProp(tCfg, "setDecoder", String::class.java, model.decoderPath)
                    setProp(tCfg, "setJoiner", String::class.java, model.joinerPath)
                    setProp(modelCfg, "setTransducer", tClazz, tCfg)
                }
                SherpaModelArchitecture.PARAFORMER -> {
                    val pClazz = paraformerConfigClass
                        ?: throw IllegalStateException("缺少 OnlineParaformerModelConfig。")
                    val pCfg = pClazz.getConstructor().newInstance()
                    setProp(pCfg, "setEncoder", String::class.java, model.encoderPath)
                    setProp(pCfg, "setDecoder", String::class.java, model.decoderPath)
                    setProp(modelCfg, "setParaformer", pClazz, pCfg)
                }
            }

            val recCfg = recCfgClazz.getConstructor().newInstance()
            setProp(recCfg, "setFeatConfig", featCfgClazz, featCfg)
            setProp(recCfg, "setModelConfig", modelCfgClazz, modelCfg)
            setProp(recCfg, "setEnableEndpoint", Boolean::class.javaPrimitiveType!!, true)
            setProp(recCfg, "setDecodingMethod", String::class.java, "greedy_search")

            val ctor = recClazz.getConstructor(AssetManager::class.java, recCfgClazz)
            return ctor.newInstance(null, recCfg)
        } catch (t: Throwable) {
            throw unwrap(t)
        }
    }

    override fun createStream(recognizer: Any): Any {
        try {
            val m = recognizer.javaClass.getMethod("createStream", String::class.java)
            return m.invoke(recognizer, "")
        } catch (t: Throwable) {
            throw unwrap(t)
        }
    }

    override fun acceptWaveform(stream: Any, samples: FloatArray, sampleRateHz: Int) {
        try {
            val m = stream.javaClass.getMethod("acceptWaveform", FloatArray::class.java, Int::class.javaPrimitiveType)
            m.invoke(stream, samples, sampleRateHz)
        } catch (t: Throwable) {
            throw unwrap(t)
        }
    }

    override fun inputFinished(stream: Any) {
        try {
            stream.javaClass.getMethod("inputFinished").invoke(stream)
        } catch (_: Throwable) {
        }
    }

    override fun isReady(recognizer: Any, stream: Any): Boolean {
        val sClazz = streamClass ?: return false
        return try {
            (recognizer.javaClass.getMethod("isReady", sClazz).invoke(recognizer, stream) as? Boolean) ?: false
        } catch (t: Throwable) {
            throw unwrap(t)
        }
    }

    override fun decode(recognizer: Any, stream: Any) {
        val sClazz = streamClass ?: return
        try {
            recognizer.javaClass.getMethod("decode", sClazz).invoke(recognizer, stream)
        } catch (t: Throwable) {
            throw unwrap(t)
        }
    }

    override fun isEndpoint(recognizer: Any, stream: Any): Boolean {
        val sClazz = streamClass ?: return false
        return try {
            (recognizer.javaClass.getMethod("isEndpoint", sClazz).invoke(recognizer, stream) as? Boolean) ?: false
        } catch (t: Throwable) {
            throw unwrap(t)
        }
    }

    override fun getResultText(recognizer: Any, stream: Any): String {
        val sClazz = streamClass ?: return ""
        return try {
            val resObj = recognizer.javaClass.getMethod("getResult", sClazz).invoke(recognizer, stream) ?: return ""
            (resObj.javaClass.getMethod("getText").invoke(resObj) as? String).orEmpty()
        } catch (t: Throwable) {
            throw unwrap(t)
        }
    }

    override fun reset(recognizer: Any, stream: Any) {
        val sClazz = streamClass ?: return
        try {
            recognizer.javaClass.getMethod("reset", sClazz).invoke(recognizer, stream)
        } catch (_: Throwable) {
        }
    }

    override fun releaseStream(stream: Any) {
        try {
            stream.javaClass.getMethod("release").invoke(stream)
        } catch (_: Throwable) {
        }
    }

    override fun releaseRecognizer(recognizer: Any) {
        try {
            recognizer.javaClass.getMethod("release").invoke(recognizer)
        } catch (_: Throwable) {
        }
    }
}

/**
 * Audio chunk reader abstraction so streaming PCM -> FloatArray decoding can be unit-tested on JVM
 * without hardware microphones, while using real Android `AudioRecord` (16kHz MONO PCM16) on device.
 */
interface PcmAudioSource {
    fun start(): Boolean
    fun read(target: ShortArray): Int
    fun stopAndRelease()
}

private class AndroidPcmAudioSource(private val sampleRateHz: Int) : PcmAudioSource {
    private var recorder: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override fun start(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRateHz / 2)
        val sources = listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (src in sources) {
            val ar = try {
                AudioRecord(
                    src,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
            } catch (_: Throwable) {
                null
            }
            if (ar != null && ar.state == AudioRecord.STATE_INITIALIZED) {
                try {
                    ar.startRecording()
                    if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder = ar
                        return true
                    }
                } catch (_: Throwable) {
                }
                try {
                    ar.release()
                } catch (_: Throwable) {
                }
            } else {
                try {
                    ar?.release()
                } catch (_: Throwable) {
                }
            }
        }
        return false
    }

    override fun read(target: ShortArray): Int {
        val ar = recorder ?: return -1
        return try {
            ar.read(target, 0, target.size)
        } catch (_: Throwable) {
            -1
        }
    }

    override fun stopAndRelease() {
        val ar = recorder
        recorder = null
        if (ar != null) {
            try {
                ar.stop()
            } catch (_: Throwable) {
            }
            try {
                ar.release()
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * Streaming Chinese Offline STT Engine powered by Sherpa-ONNX (Paraformer / Zipformer).
 * - Scans `context.filesDir/sherpa-onnx/` for installed streaming models (`tokens.txt` + `encoder*.onnx`
 *   + `decoder*.onnx` + optional `joiner*.onnx`).
 * - Captures 16kHz MONO PCM16 audio via `AudioRecord`, normalizes to `FloatArray` (`/ 32768.0f`),
 *   feeds `OnlineStream`, emits live `onPartial`, and emits `onResult` on endpoint or manual `stopListening()`.
 * - Supports one-tap downloading (`cacheDir/<model>.part` -> Zip Slip-checked extraction -> atomic swap)
 *   and SAF import of local `.tar.bz2` / `.zip` model archives.
 */
class SherpaOnnxSttEngine(
    private val context: Context?,
    private val settings: SettingsStore? = null,
    private val backend: SherpaOnnxBackend = ReflectiveSherpaOnnxBackend,
    private val permissionChecker: () -> Boolean = {
        context != null &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    },
    private val audioSourceFactory: (Int) -> PcmAudioSource = { rate -> AndroidPcmAudioSource(rate) },
    private val customRootDir: File? = null
) : OfflineSttEngine {
    override val providerType: SttProviderType = SttProviderType.SHERPA_ONNX

    companion object {
        const val SAMPLE_RATE_HZ = 16000
        const val MODELS_SUBDIR = "sherpa-onnx"
        const val SETTING_SELECTED_MODEL = "stt.sherpa.model"
        const val DEFAULT_MODEL_ID = "sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23-mobile"
        const val DEFAULT_MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23-mobile.tar.bz2"

        fun pcm16ToFloat(pcm: ShortArray, count: Int): FloatArray {
            val len = count.coerceIn(0, pcm.size)
            val out = FloatArray(len)
            for (i in 0 until len) {
                out[i] = pcm[i] / 32768.0f
            }
            return out
        }
    }

    private val stateLock = Any()
    private val errHandler = CoroutineExceptionHandler { _, err ->
        updateStatus(SherpaSttState.ERROR, message = "Sherpa-ONNX 異常：${err.message ?: "未知錯誤"}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errHandler)
    private val downloadHttpClient: OkHttpClient by lazy {
        SafeWeb.publicClient.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _status = MutableStateFlow(
        SherpaEngineStatus(
            state = SherpaSttState.UNINITIALIZED,
            runtimeBundled = backend.isAvailable,
            message = if (backend.isAvailable) "尚未安裝 Sherpa-ONNX 模型" else "未內建 Sherpa-ONNX 原生庫"
        )
    )
    val status: StateFlow<SherpaEngineStatus> = _status.asStateFlow()

    private val _downloadState = MutableStateFlow<SherpaDownloadState>(SherpaDownloadState.Idle)
    val downloadState: StateFlow<SherpaDownloadState> = _downloadState.asStateFlow()

    private val _installedModels = MutableStateFlow<List<SherpaInstalledModel>>(emptyList())
    val installedModels: StateFlow<List<SherpaInstalledModel>> = _installedModels.asStateFlow()

    private val _selectedModelId = MutableStateFlow(
        runCatching { settings?.get(SETTING_SELECTED_MODEL, "") }.getOrNull().orEmpty()
    )
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    @Volatile private var recognizerHandle: Any? = null
    @Volatile private var loadedModel: SherpaInstalledModel? = null
    @Volatile private var activeListenJob: Job? = null
    @Volatile private var activeAudioSource: PcmAudioSource? = null
    @Volatile private var listenStopFlag: AtomicBoolean = AtomicBoolean(false)
    @Volatile private var activeDownloadJob: Job? = null
    @Volatile private var activeDownloadCall: Call? = null

    fun modelsRootDir(): File? {
        if (customRootDir != null) return customRootDir
        val ctx = context ?: return null
        return File(ctx.filesDir, MODELS_SUBDIR)
    }

    fun refreshInstalledModels(): List<SherpaInstalledModel> {
        val scanned = SherpaModelScanner.scanModelsRoot(modelsRootDir())
        _installedModels.value = scanned
        val currentSel = _selectedModelId.value
        if (scanned.isNotEmpty() && scanned.none { it.id == currentSel }) {
            val firstId = scanned.first().id
            _selectedModelId.value = firstId
            runCatching { settings?.set(SETTING_SELECTED_MODEL, firstId, Origin.OWNER) }
        } else if (scanned.isEmpty() && currentSel.isNotBlank()) {
            _selectedModelId.value = ""
        }
        return scanned
    }

    override fun isModelReady(): Boolean = synchronized(stateLock) {
        val cur = _status.value.state
        recognizerHandle != null && (cur == SherpaSttState.READY || cur == SherpaSttState.LISTENING)
    }

    fun loadModel(
        preferredModelId: String? = null,
        onReady: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        scope.launch {
            val res = loadModelSync(preferredModelId)
            res.onSuccess {
                safeCallback { onReady?.invoke() }
            }.onFailure { err ->
                safeCallback { onError?.invoke(err.message ?: "載入 Sherpa-ONNX 模型失敗") }
            }
        }
    }

    suspend fun loadModelSync(preferredModelId: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val models = refreshInstalledModels()
            val targetId = preferredModelId?.takeIf { it.isNotBlank() }
                ?: _selectedModelId.value.takeIf { it.isNotBlank() }
                ?: models.firstOrNull()?.id.orEmpty()
            val spec = models.firstOrNull { it.id == targetId } ?: models.firstOrNull()

            val resolvedSpec: SherpaInstalledModel = synchronized(stateLock) {
                if (_status.value.state == SherpaSttState.RELEASED) {
                    return@withContext Result.failure(IllegalStateException("Sherpa-ONNX 引擎已釋放。"))
                }
                if (spec == null) {
                    unloadRecognizerOnlyLocked()
                    updateStatusLocked(SherpaSttState.UNINITIALIZED, "", "", "尚未安裝 Sherpa-ONNX 模型")
                    if (_downloadState.value is SherpaDownloadState.Ready) {
                        _downloadState.value = SherpaDownloadState.Idle
                    }
                    return@withContext Result.failure(IllegalStateException("未在 files/sherpa-onnx/ 找到有效串流中文模型。"))
                }
                if (recognizerHandle != null && loadedModel?.id == spec.id && _status.value.state != SherpaSttState.ERROR) {
                    return@withContext Result.success(Unit)
                }
                if (!backend.isAvailable) {
                    val msg = "當前安裝包未內建 Sherpa-ONNX 原生庫（需啟用 -PenableSherpaOnnx=true 編譯）。"
                    updateStatusLocked(SherpaSttState.ERROR, spec.id, spec.name, msg)
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                updateStatusLocked(SherpaSttState.LOADING, spec.id, spec.name, "正在載入 ${spec.name}…")
                spec
            }

            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val created = backend.createRecognizer(resolvedSpec, SAMPLE_RATE_HZ, threads)

            synchronized(stateLock) {
                if (_status.value.state == SherpaSttState.RELEASED) {
                    try {
                        backend.releaseRecognizer(created)
                    } catch (_: Throwable) {
                    }
                    return@withContext Result.failure(IllegalStateException("模型載入完成前引擎已釋放。"))
                }
                unloadRecognizerOnlyLocked()
                recognizerHandle = created
                loadedModel = resolvedSpec
                _selectedModelId.value = resolvedSpec.id
                runCatching { settings?.set(SETTING_SELECTED_MODEL, resolvedSpec.id, Origin.OWNER) }
                updateStatusLocked(SherpaSttState.READY, resolvedSpec.id, resolvedSpec.name, "Sherpa-ONNX 已就緒：${resolvedSpec.name}")
                _downloadState.value = SherpaDownloadState.Ready
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            val msg = "載入 Sherpa-ONNX 模型失敗：${t.message ?: t.javaClass.simpleName}"
            updateStatus(SherpaSttState.ERROR, message = msg)
            Result.failure(if (t is Exception) t else RuntimeException(msg, t))
        }
    }

    fun selectDefaultModel(modelId: String, onComplete: ((Boolean, String) -> Unit)? = null) {
        _selectedModelId.value = modelId
        runCatching { settings?.set(SETTING_SELECTED_MODEL, modelId, Origin.OWNER) }
        loadModel(
            preferredModelId = modelId,
            onReady = { onComplete?.invoke(true, "已切換預設模型：$modelId") },
            onError = { msg -> onComplete?.invoke(false, msg) }
        )
    }

    override fun startListening(
        onPartial: (String) -> Unit,
        onResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            if (!permissionChecker()) {
                safeCallback { onError("缺少麥克風權限（RECORD_AUDIO），無法啟動 Sherpa-ONNX 語音辨識。") }
                return
            }
            val currentRec: Any = synchronized(stateLock) {
                when (_status.value.state) {
                    SherpaSttState.RELEASED -> {
                        safeCallback { onError("Sherpa-ONNX 引擎已釋放。") }
                        return
                    }
                    SherpaSttState.LOADING -> {
                        safeCallback { onError("Sherpa-ONNX 模型正在載入中，請稍候。") }
                        return
                    }
                    else -> Unit
                }
                if (!backend.isAvailable) {
                    safeCallback { onError("未內建 Sherpa-ONNX 原生庫。") }
                    return
                }
                val rec = recognizerHandle
                if (rec == null) {
                    safeCallback { onError("Sherpa-ONNX 模型尚未就緒。") }
                    return
                }
                stopListeningSessionLocked()
                val m = loadedModel
                updateStatusLocked(SherpaSttState.LISTENING, m?.id.orEmpty(), m?.name.orEmpty(), "Sherpa-ONNX 串流傾聽中…")
                rec
            }

            val stopSignal = AtomicBoolean(false)
            listenStopFlag = stopSignal

            val job = scope.launch(Dispatchers.IO) {
                var stream: Any? = null
                var audio: PcmAudioSource? = null
                var lastPartial = ""
                var emittedResult = false
                try {
                    stream = backend.createStream(currentRec)
                    val source = audioSourceFactory(SAMPLE_RATE_HZ)
                    audio = source
                    activeAudioSource = source

                    if (!source.start()) {
                        throw IllegalStateException("無法開啟 16kHz 麥克風錄音（可能被其他應用佔用）。")
                    }

                    val shortBuf = ShortArray(SAMPLE_RATE_HZ / 10) // 100ms chunks (1600 samples)
                    while (isActive && !stopSignal.get()) {
                        val n = source.read(shortBuf)
                        if (n <= 0) {
                            if (n < 0) break
                            continue
                        }
                        val floats = pcm16ToFloat(shortBuf, n)
                        backend.acceptWaveform(stream, floats, SAMPLE_RATE_HZ)
                        while (backend.isReady(currentRec, stream)) {
                            backend.decode(currentRec, stream)
                        }
                        val text = backend.getResultText(currentRec, stream).trim()
                        if (text.isNotBlank() && text != lastPartial) {
                            lastPartial = text
                            safeCallback { onPartial(text) }
                        }
                        if (backend.isEndpoint(currentRec, stream)) {
                            if (text.isNotBlank()) {
                                emittedResult = true
                                safeCallback { onResult(text) }
                                backend.reset(currentRec, stream)
                                break
                            }
                            backend.reset(currentRec, stream)
                            lastPartial = ""
                        }
                    }

                    // Manual stop or EOF: flush tail frames and emit pending final transcript
                    if (!emittedResult) {
                        try {
                            backend.inputFinished(stream)
                            while (backend.isReady(currentRec, stream)) {
                                backend.decode(currentRec, stream)
                            }
                            val finalText = backend.getResultText(currentRec, stream).trim().ifBlank { lastPartial }
                            if (finalText.isNotBlank() || stopSignal.get()) {
                                emittedResult = true
                                safeCallback { onResult(finalText) }
                            }
                            backend.reset(currentRec, stream)
                        } catch (_: Throwable) {
                        }
                    }
                } catch (_: CancellationException) {
                    // Clean cancellation
                } catch (t: Throwable) {
                    safeCallback { onError("Sherpa-ONNX 辨識錯誤：${t.message ?: t.javaClass.simpleName}") }
                } finally {
                    try {
                        audio?.stopAndRelease()
                    } catch (_: Throwable) {
                    }
                    if (activeAudioSource === audio) {
                        activeAudioSource = null
                    }
                    if (stream != null) {
                        try {
                            backend.releaseStream(stream)
                        } catch (_: Throwable) {
                        }
                    }
                    synchronized(stateLock) {
                        if (_status.value.state == SherpaSttState.LISTENING) {
                            val m = loadedModel
                            val next = if (recognizerHandle != null) SherpaSttState.READY else SherpaSttState.UNINITIALIZED
                            updateStatusLocked(next, m?.id.orEmpty(), m?.name.orEmpty(), if (recognizerHandle != null) "Sherpa-ONNX 已就緒：${m?.name.orEmpty()}" else "尚未載入 Sherpa-ONNX 模型")
                        }
                    }
                }
            }
            activeListenJob = job
        } catch (t: Throwable) {
            safeCallback { onError("啟動 Sherpa-ONNX 失敗：${t.message ?: t.javaClass.simpleName}") }
        }
    }

    override fun stopListening() {
        try {
            synchronized(stateLock) {
                // Graceful stop: signal loop exit & stop AudioRecord so the coroutine flushes final frames and invokes onResult().
                listenStopFlag.set(true)
                try {
                    activeAudioSource?.stopAndRelease()
                } catch (_: Throwable) {
                }
                activeAudioSource = null
                if (_status.value.state == SherpaSttState.LISTENING) {
                    val m = loadedModel
                    val next = if (recognizerHandle != null) SherpaSttState.READY else SherpaSttState.UNINITIALIZED
                    updateStatusLocked(next, m?.id.orEmpty(), m?.name.orEmpty(), if (recognizerHandle != null) "Sherpa-ONNX 已就緒：${m?.name.orEmpty()}" else "尚未載入 Sherpa-ONNX 模型")
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun stopListeningSessionLocked() {
        listenStopFlag.set(true)
        try {
            activeAudioSource?.stopAndRelease()
        } catch (_: Throwable) {
        }
        activeAudioSource = null
        val job = activeListenJob
        activeListenJob = null
        try {
            job?.cancel()
        } catch (_: Throwable) {
        }
        if (_status.value.state == SherpaSttState.LISTENING) {
            val m = loadedModel
            val next = if (recognizerHandle != null) SherpaSttState.READY else SherpaSttState.UNINITIALIZED
            updateStatusLocked(next, m?.id.orEmpty(), m?.name.orEmpty(), if (recognizerHandle != null) "Sherpa-ONNX 已就緒：${m?.name.orEmpty()}" else "尚未載入 Sherpa-ONNX 模型")
        }
    }

    /**
     * Downloads an official streaming Chinese Sherpa-ONNX `.tar.bz2` / `.zip` model pack on Dispatchers.IO,
     * validates Zip Slip safety, atomically installs to `filesDir/sherpa-onnx/<modelId>`, and reloads.
     */
    fun downloadAndInstallModel(
        url: String = DEFAULT_MODEL_URL,
        modelIdHint: String = DEFAULT_MODEL_ID,
        onComplete: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val ctx = context
        val rootDir = modelsRootDir()
        if (ctx == null || rootDir == null) {
            val msg = "缺少儲存目錄，無法下載 Sherpa-ONNX 模型。"
            _downloadState.value = SherpaDownloadState.Error(msg)
            safeCallback { onComplete(false, msg) }
            return
        }
        synchronized(stateLock) {
            if (_status.value.state == SherpaSttState.RELEASED) {
                val msg = "Sherpa-ONNX 引擎已釋放。"
                _downloadState.value = SherpaDownloadState.Error(msg)
                safeCallback { onComplete(false, msg) }
                return
            }
            if (activeDownloadJob?.isActive == true) return
            _downloadState.value = SherpaDownloadState.Downloading(0, 0L, -1L)
        }

        val job = scope.launch(Dispatchers.IO) {
            val ext = if (url.lowercase().endsWith(".zip")) ".zip" else ".tar.bz2"
            val partFile = File(ctx.cacheDir, "$modelIdHint$ext.part")
            val archiveFile = File(ctx.cacheDir, "$modelIdHint$ext")
            val tmpExtract = File(rootDir, ".tmp_extract")
            try {
                if (partFile.exists()) partFile.delete()
                if (archiveFile.exists()) archiveFile.delete()
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "ITACHI-Android/${BuildConfig.VERSION_NAME}")
                    .build()
                val call = downloadHttpClient.newCall(req)
                activeDownloadCall = call

                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("伺服器回傳 HTTP ${resp.code}，無法下載 Sherpa-ONNX 模型。")
                    }
                    val body = resp.body ?: throw IllegalStateException("伺服器未回傳檔案內容。")
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    var lastPct = -1
                    var lastBytes = 0L
                    val buf = ByteArray(32 * 1024)

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            var read = input.read(buf)
                            while (read > 0) {
                                if (!isActive) throw CancellationException("使用者取消下載")
                                output.write(buf, 0, read)
                                downloaded += read
                                val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                                if (pct != lastPct || downloaded - lastBytes >= 131_072L) {
                                    lastPct = pct
                                    lastBytes = downloaded
                                    _downloadState.value = SherpaDownloadState.Downloading(pct, downloaded, totalBytes)
                                }
                                read = input.read(buf)
                            }
                            output.flush()
                        }
                    }

                    if (downloaded <= 0L || (totalBytes > 0L && downloaded != totalBytes)) {
                        throw IllegalStateException("下載不完整（$downloaded / $totalBytes 位元組），請檢查網路後重試。")
                    }
                }
                activeDownloadCall = null

                if (!partFile.renameTo(archiveFile)) {
                    partFile.copyTo(archiveFile, overwrite = true)
                    partFile.delete()
                }

                installFromArchiveFile(archiveFile, archiveFile.name, rootDir, tmpExtract, onComplete)
            } catch (_: CancellationException) {
                partFile.delete()
                archiveFile.delete()
                tmpExtract.deleteRecursively()
                _downloadState.value = if (isModelReady()) SherpaDownloadState.Ready else SherpaDownloadState.Idle
                safeCallback { onComplete(false, "已取消下載") }
            } catch (t: Throwable) {
                partFile.delete()
                archiveFile.delete()
                tmpExtract.deleteRecursively()
                val msg = "下載或安裝失敗：${t.message ?: t.javaClass.simpleName}"
                _downloadState.value = SherpaDownloadState.Error(msg)
                safeCallback { onComplete(false, msg) }
            } finally {
                activeDownloadCall = null
            }
        }
        activeDownloadJob = job
    }

    /**
     * Imports a user-selected local `.tar.bz2` or `.zip` Sherpa-ONNX model package via Android SAF.
     */
    fun importModelArchive(
        inputStreamProvider: () -> InputStream?,
        displayFileName: String,
        onComplete: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val ctx = context
        val rootDir = modelsRootDir()
        if (ctx == null || rootDir == null) {
            safeCallback { onComplete(false, "缺少儲存目錄，無法匯入模型。") }
            return
        }
        if (activeDownloadJob?.isActive == true) {
            safeCallback { onComplete(false, "已有模型正在下載或匯入中，請稍候。") }
            return
        }
        _downloadState.value = SherpaDownloadState.Extracting
        activeDownloadJob = scope.launch(Dispatchers.IO) {
            val safeName = displayFileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "sherpa_import.tar.bz2" }
            val tempArchive = File(ctx.cacheDir, "import_$safeName")
            val tmpExtract = File(rootDir, ".tmp_extract")
            try {
                val input = inputStreamProvider() ?: throw IllegalStateException("無法讀取所選模型檔案。")
                input.use { src ->
                    FileOutputStream(tempArchive).use { out ->
                        src.copyTo(out)
                    }
                }
                installFromArchiveFile(tempArchive, displayFileName, rootDir, tmpExtract, onComplete)
            } catch (_: CancellationException) {
                tempArchive.delete()
                tmpExtract.deleteRecursively()
                _downloadState.value = if (isModelReady()) SherpaDownloadState.Ready else SherpaDownloadState.Idle
                safeCallback { onComplete(false, "已取消匯入") }
            } catch (t: Throwable) {
                tempArchive.delete()
                tmpExtract.deleteRecursively()
                val msg = "匯入模型失敗：${t.message ?: t.javaClass.simpleName}"
                _downloadState.value = SherpaDownloadState.Error(msg)
                safeCallback { onComplete(false, msg) }
            }
        }
    }

    private suspend fun installFromArchiveFile(
        archiveFile: File,
        fileNameHint: String,
        rootDir: File,
        tmpExtract: File,
        onComplete: (Boolean, String) -> Unit
    ) {
        _downloadState.value = SherpaDownloadState.Extracting
        if (tmpExtract.exists()) tmpExtract.deleteRecursively()
        tmpExtract.mkdirs()

        SherpaArchiveExtractor.extractArchiveSafely(
            archiveFile = archiveFile,
            destDir = tmpExtract,
            fileNameHint = fileNameHint,
            isCancelled = { !scope.isActive }
        )

        val extractedRoot = SherpaModelScanner.findModelRoot(tmpExtract)
            ?: throw IllegalStateException("模型包不完整，未找到 tokens.txt、encoder*.onnx 與 decoder*.onnx。")

        val folderName = if (extractedRoot == tmpExtract) {
            fileNameHint
                .removeSuffix(".tar.bz2")
                .removeSuffix(".tbz2")
                .removeSuffix(".zip")
                .removeSuffix(".tar")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { DEFAULT_MODEL_ID }
        } else {
            extractedRoot.name
        }
        val finalDir = File(rootDir, folderName)

        synchronized(stateLock) {
            if (loadedModel?.id == folderName) {
                unloadRecognizerOnlyLocked()
            }
        }
        replaceDirectoryAtomically(extractedRoot, finalDir)
        tmpExtract.deleteRecursively()
        archiveFile.delete()

        refreshInstalledModels()
        val reloadRes = loadModelSync(preferredModelId = folderName)
        reloadRes.fold(
            onSuccess = {
                _downloadState.value = SherpaDownloadState.Ready
                safeCallback { onComplete(true, "Sherpa-ONNX 串流中文模型已就緒：$folderName") }
            },
            onFailure = { err ->
                val msg = err.message ?: "模型解壓完成但載入失敗"
                _downloadState.value = SherpaDownloadState.Error(msg)
                safeCallback { onComplete(false, msg) }
            }
        )
    }

    fun cancelDownload() {
        try {
            activeDownloadCall?.cancel()
        } catch (_: Throwable) {
        }
        activeDownloadCall = null
        try {
            activeDownloadJob?.cancel()
        } catch (_: Throwable) {
        }
        activeDownloadJob = null
        _downloadState.value = if (isModelReady()) SherpaDownloadState.Ready else SherpaDownloadState.Idle
    }

    fun deleteModel(modelId: String, onComplete: ((Boolean, String) -> Unit)? = null) {
        cancelDownload()
        scope.launch(Dispatchers.IO) {
            try {
                val root = modelsRootDir()
                val target = root?.let { File(it, modelId) }
                synchronized(stateLock) {
                    if (loadedModel?.id == modelId) {
                        unloadRecognizerOnlyLocked()
                        if (_status.value.state != SherpaSttState.RELEASED) {
                            updateStatusLocked(SherpaSttState.UNINITIALIZED, "", "", "已刪除模型：$modelId")
                        }
                    }
                }
                if (target != null && target.exists()) {
                    target.deleteRecursively()
                }
                val remaining = refreshInstalledModels()
                if (remaining.isNotEmpty()) {
                    loadModelSync(remaining.first().id)
                } else {
                    _downloadState.value = SherpaDownloadState.Idle
                }
                safeCallback { onComplete?.invoke(true, "已刪除 Sherpa-ONNX 模型：$modelId") }
            } catch (t: Throwable) {
                val msg = "刪除模型失敗：${t.message ?: t.javaClass.simpleName}"
                _downloadState.value = SherpaDownloadState.Error(msg)
                safeCallback { onComplete?.invoke(false, msg) }
            }
        }
    }

    override fun release() {
        try {
            activeDownloadCall?.cancel()
        } catch (_: Throwable) {
        }
        activeDownloadCall = null
        try {
            activeDownloadJob?.cancel()
        } catch (_: Throwable) {
        }
        activeDownloadJob = null
        try {
            synchronized(stateLock) {
                unloadRecognizerOnlyLocked()
                updateStatusLocked(SherpaSttState.RELEASED, "", "", "Sherpa-ONNX 引擎已釋放")
            }
        } catch (_: Throwable) {
        }
        try {
            scope.cancel()
        } catch (_: Throwable) {
        }
    }

    private fun unloadRecognizerOnlyLocked() {
        stopListeningSessionLocked()
        val rec = recognizerHandle
        recognizerHandle = null
        loadedModel = null
        if (rec != null) {
            try {
                backend.releaseRecognizer(rec)
            } catch (_: Throwable) {
            }
        }
    }

    private fun replaceDirectoryAtomically(sourceDir: File, targetDir: File) {
        targetDir.parentFile?.mkdirs()
        val backupDir = File(targetDir.parentFile, ".old_${targetDir.name}")
        if (backupDir.exists()) backupDir.deleteRecursively()
        if (targetDir.exists()) {
            if (!targetDir.renameTo(backupDir)) {
                targetDir.deleteRecursively()
            }
        }
        val renamed = sourceDir.renameTo(targetDir)
        if (!renamed) {
            sourceDir.copyRecursively(targetDir, overwrite = true)
            sourceDir.deleteRecursively()
        }
        if (backupDir.exists()) backupDir.deleteRecursively()
    }

    private fun updateStatus(
        state: SherpaSttState,
        modelId: String = loadedModel?.id.orEmpty(),
        modelName: String = loadedModel?.name.orEmpty(),
        message: String
    ) {
        synchronized(stateLock) {
            updateStatusLocked(state, modelId, modelName, message)
        }
    }

    private fun updateStatusLocked(
        state: SherpaSttState,
        modelId: String,
        modelName: String,
        message: String
    ) {
        _status.value = SherpaEngineStatus(
            state = state,
            runtimeBundled = backend.isAvailable,
            activeModelId = modelId,
            activeModelName = modelName,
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
