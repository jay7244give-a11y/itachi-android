package com.itachi.android.service

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import com.itachi.android.core.ItachiJson
import com.itachi.android.core.num
import com.itachi.android.core.str
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

data class OfflineModelSpec(
    val id: String,
    val name: String,
    val kind: String,
    val fileName: String,
    val url: String,
    val expectedBytes: Long,
    val expectedSha256: String?,
    val minRamGb: Int,
    val description: String,
    val isCustom: Boolean = false
)

data class HfRepoSummary(
    val repoId: String,
    val downloads: Long,
    val likes: Long
)

data class HfGgufFile(
    val repoId: String,
    val path: String,
    val sizeBytes: Long,
    val sha256: String?
)

data class DownloadProgress(
    val modelId: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val status: String,
    val active: Boolean = false
)

data class DeviceHardwareInfo(
    val totalRamGb: Double,
    val availableRamGb: Double,
    val freeStorageGb: Double,
    val hasVulkan: Boolean,
    val recommendedTier: String
)

/**
 * Hardened GGUF OfflineModelManager + Hugging Face Hub Explorer:
 * - Built-in curated GGUF catalog + persisted custom Hugging Face GGUF models.
 * - Live Hugging Face Hub search & repo `.gguf` file listing (reuses encrypted `ai.huggingface` token for gated repos).
 * - Resumable Range downloads with HTTP 416 recovery, storage check, and SHA-256 verification.
 */
class OfflineModelManager(
    private val context: Context,
    private val secrets: SecretsStore? = null
) {
    private val modelsDir = File(context.applicationContext.filesDir, "models").apply { mkdirs() }
    private val customCatalogFile = File(modelsDir, "custom_models.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val _progress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<String, DownloadProgress>> = _progress.asStateFlow()

    private val builtInCatalog: List<OfflineModelSpec> = listOf(
        OfflineModelSpec(
            id = "qwen2.5-1.5b-q4",
            name = "Qwen2.5 1.5B Instruct (Q4_K_M GGUF)",
            kind = "gguf",
            fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            url = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            expectedBytes = 1_117_320_736L,
            expectedSha256 = null,
            minRamGb = 6,
            description = "轻量中英双语端侧模型（约 1.1 GB），适合 6GB+ 内存手机离线对话。"
        ),
        OfflineModelSpec(
            id = "gemma-3-4b-q4",
            name = "Gemma 3 4B Instruct (Q4_K_M GGUF)",
            kind = "gguf",
            fileName = "gemma-3-4b-it-Q4_K_M.gguf",
            url = "https://huggingface.co/bartowski/google_gemma-3-4b-it-GGUF/resolve/main/google_gemma-3-4b-it-Q4_K_M.gguf",
            expectedBytes = 2_489_757_856L,
            expectedSha256 = null,
            minRamGb = 8,
            description = "均衡端侧推理模型（约 2.5 GB），建议 8GB+ 内存与 Vulkan GPU 设备。"
        ),
        OfflineModelSpec(
            id = "qwen2.5-3b-q4",
            name = "Qwen2.5 3B Instruct (Q4_K_M GGUF)",
            kind = "gguf",
            fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
            url = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            expectedBytes = 2_104_932_736L,
            expectedSha256 = null,
            minRamGb = 8,
            description = "中文指令遵循能力更强（约 2.1 GB），适合主流 8GB+ 安卓手机离线运行。"
        )
    )

    private val _catalog = MutableStateFlow(builtInCatalog + loadCustomModels())
    val catalogState: StateFlow<List<OfflineModelSpec>> = _catalog.asStateFlow()
    val catalog: List<OfflineModelSpec> get() = _catalog.value

    private fun hfToken(): String? = secrets?.get("ai.huggingface")?.trim()?.takeIf { it.isNotBlank() }

    private fun loadCustomModels(): List<OfflineModelSpec> {
        if (!customCatalogFile.exists()) return emptyList()
        return runCatching {
            val arr = ItachiJson.parseElement(customCatalogFile.readText(Charsets.UTF_8)) as? JsonArray ?: return emptyList()
            arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val id = o.str("id").orEmpty()
                val name = o.str("name").orEmpty()
                val fileName = o.str("fileName").orEmpty()
                val url = o.str("url").orEmpty()
                if (id.isBlank() || fileName.isBlank() || url.isBlank()) return@mapNotNull null
                OfflineModelSpec(
                    id = id,
                    name = name.ifBlank { fileName },
                    kind = "gguf",
                    fileName = fileName,
                    url = url,
                    expectedBytes = o.num("expectedBytes")?.toLong() ?: 0L,
                    expectedSha256 = o.str("expectedSha256")?.takeIf { it.isNotBlank() },
                    minRamGb = o.num("minRamGb")?.toInt() ?: 6,
                    description = o.str("description") ?: "从 Hugging Face Hub 导入的端侧 GGUF 模型",
                    isCustom = true
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun saveCustomModels(customs: List<OfflineModelSpec>) {
        val arr = buildJsonArray {
            for (m in customs) {
                add(buildJsonObject {
                    put("id", m.id)
                    put("name", m.name)
                    put("fileName", m.fileName)
                    put("url", m.url)
                    put("expectedBytes", m.expectedBytes)
                    put("expectedSha256", m.expectedSha256.orEmpty())
                    put("minRamGb", m.minRamGb)
                    put("description", m.description)
                })
            }
        }
        runCatching { customCatalogFile.writeText(arr.toString(), Charsets.UTF_8) }
    }

    fun registerHuggingFaceGguf(file: HfGgufFile): OfflineModelSpec {
        val cleanName = file.path.substringAfterLast('/').filter { it.isLetterOrDigit() || it in "._-" }
        require(cleanName.endsWith(".gguf", ignoreCase = true)) { "仅支持 .gguf 格式的端侧模型文件。" }
        val id = "hf-" + com.itachi.android.core.Ids.sha256Hex("${file.repoId}/${file.path}").take(12)
        val encodedPath = file.path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val spec = OfflineModelSpec(
            id = id,
            name = "${file.repoId.substringAfterLast('/')} · $cleanName",
            kind = "gguf",
            fileName = cleanName,
            url = "https://huggingface.co/${file.repoId}/resolve/main/$encodedPath",
            expectedBytes = file.sizeBytes.coerceAtLeast(1024L),
            expectedSha256 = file.sha256,
            minRamGb = if (file.sizeBytes > 2_000_000_000L) 8 else 6,
            description = "来自 Hugging Face (${file.repoId})",
            isCustom = true
        )
        val existingCustoms = _catalog.value.filter { it.isCustom && it.id != spec.id }
        val nextCustoms = listOf(spec) + existingCustoms
        saveCustomModels(nextCustoms)
        _catalog.value = builtInCatalog + nextCustoms
        return spec
    }

    suspend fun searchHuggingFaceGguf(query: String): List<HfRepoSummary> = withContext(Dispatchers.IO) {
        val q = query.trim()
        require(q.isNotBlank()) { "请输入 Hugging Face 搜索关键词（如 Qwen2.5、Llama-3.2、Gemma、DeepSeek）。" }
        val encoded = URLEncoder.encode(q, "UTF-8")
        val url = "https://huggingface.co/api/models?search=$encoded&filter=gguf&sort=downloads&direction=-1&limit=10"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "ITACHI-Android/${com.itachi.android.BuildConfig.VERSION_NAME}")
            .apply { hfToken()?.let { header("Authorization", "Bearer $it") } }
            .build()
        SafeWeb.publicClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Hugging Face 搜索失败（HTTP ${resp.code}）")
            val arr = ItachiJson.parseElement(raw) as? JsonArray ?: return@withContext emptyList()
            arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val repoId = o.str("id") ?: o.str("modelId") ?: return@mapNotNull null
                HfRepoSummary(
                    repoId = repoId,
                    downloads = o.num("downloads")?.toLong() ?: 0L,
                    likes = o.num("likes")?.toLong() ?: 0L
                )
            }
        }
    }

    suspend fun listHuggingFaceGgufFiles(repoIdRaw: String): List<HfGgufFile> = withContext(Dispatchers.IO) {
        val repoId = repoIdRaw.trim()
            .removePrefix("https://huggingface.co/")
            .removePrefix("http://huggingface.co/")
            .trim('/')
        require(repoId.count { it == '/' } == 1 && !repoId.contains("..")) {
            "请输入合法的 Hugging Face 仓库名（例如 Qwen/Qwen2.5-3B-Instruct-GGUF）。"
        }
        val url = "https://huggingface.co/api/models/$repoId/tree/main"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "ITACHI-Android/${com.itachi.android.BuildConfig.VERSION_NAME}")
            .apply { hfToken()?.let { header("Authorization", "Bearer $it") } }
            .build()
        SafeWeb.publicClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                throw IOException("该仓库为受限模型（Gated），请先在「AI 模型 -> Hugging Face」保存你的 HF Token 并在官网同意协议。")
            }
            if (!resp.isSuccessful) throw IOException("无法读取仓库文件列表（HTTP ${resp.code}）")
            val arr = ItachiJson.parseElement(raw) as? JsonArray ?: return@withContext emptyList()
            arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val path = o.str("path").orEmpty()
                if (!path.endsWith(".gguf", ignoreCase = true)) return@mapNotNull null
                val lfs = o["lfs"] as? JsonObject
                val size = lfs?.num("size")?.toLong() ?: o.num("size")?.toLong() ?: 0L
                val sha = lfs?.str("oid")?.takeIf { it.length == 64 }
                HfGgufFile(repoId = repoId, path = path, sizeBytes = size, sha256 = sha)
            }.sortedBy { it.sizeBytes }
        }
    }

    fun hardwareInfo(): DeviceHardwareInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
        val availGb = mi.availMem / (1024.0 * 1024.0 * 1024.0)
        val freeStorageGb = modelsDir.usableSpace / (1024.0 * 1024.0 * 1024.0)
        val hasVulkan = context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)
        val tier = when {
            totalGb >= 12.0 -> "旗舰级（可运行 4B–8B Q4 GGUF）"
            totalGb >= 8.0 -> "主流级（推荐 3B–4B Q4 GGUF）"
            totalGb >= 6.0 -> "入门级（推荐 1.5B Q4 GGUF）"
            else -> "内存受限（建议使用云端 BYOK 模型）"
        }
        return DeviceHardwareInfo(totalGb, availGb, freeStorageGb, hasVulkan, tier)
    }

    fun fileFor(spec: OfflineModelSpec): File = File(modelsDir, spec.fileName)
    fun isInstalled(spec: OfflineModelSpec): Boolean = fileFor(spec).let { it.exists() && it.length() > 1024 }

    suspend fun computeSha256(file: File): String = withContext(Dispatchers.IO) {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            var n: Int
            while (input.read(buf).also { n = it } > 0) {
                coroutineContext.ensureActive()
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun verifyModel(spec: OfflineModelSpec, customExpectedSha: String? = null): Pair<Boolean, String> {
        val f = fileFor(spec)
        if (!f.exists()) return false to "模型文件尚未下载。"
        val actualSha = computeSha256(f)
        val expected = customExpectedSha?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: spec.expectedSha256?.lowercase()
        return if (expected != null) {
            if (actualSha == expected) true to "SHA-256 严格校验通过：${actualSha.take(16)}…"
            else false to "SHA-256 不匹配！实际值：${actualSha.take(16)}…"
        } else {
            true to "文件大小 ${f.length() / (1024 * 1024)} MB，SHA-256：${actualSha.take(20)}…（填入预期哈希可开启严格比对）"
        }
    }

    fun startDownload(spec: OfflineModelSpec, expectedShaOverride: String? = null, onDone: (String) -> Unit = {}) {
        if (activeJobs[spec.id]?.isActive == true) return
        val job = scope.launch {
            val res = downloadInternal(spec, expectedShaOverride)
            val msg = res.fold(
                onSuccess = { "下载并校验完成：${it.name}" },
                onFailure = { "下载失败：${it.message}" }
            )
            onDone(msg)
            activeJobs.remove(spec.id)
        }
        activeJobs[spec.id] = job
    }

    private suspend fun downloadInternal(spec: OfflineModelSpec, expectedShaOverride: String?): Result<File> = withContext(Dispatchers.IO) {
        val part = File(modelsDir, "${spec.fileName}.part")
        val target = fileFor(spec)
        try {
            val needBytes = (spec.expectedBytes - if (part.exists()) part.length() else 0L).coerceAtLeast(0L)
            if (modelsDir.usableSpace < needBytes + 200L * 1024L * 1024L) {
                throw IOException("可用存储空间不足（至少需要 ${(needBytes / (1024 * 1024)) + 200} MB）。")
            }

            var existing = if (part.exists()) part.length() else 0L
            fun buildCall(offset: Long) = SafeWeb.publicClient.newCall(
                Request.Builder()
                    .url(spec.url)
                    .header("User-Agent", "ITACHI-Android/${com.itachi.android.BuildConfig.VERSION_NAME}")
                    .apply {
                        if (offset > 0L) header("Range", "bytes=$offset-")
                        if (spec.url.startsWith("https://huggingface.co/")) {
                            hfToken()?.let { header("Authorization", "Bearer $it") }
                        }
                    }
                    .build()
            )

            update(spec.id, existing, spec.expectedBytes, "正在连接 Hugging Face 下载源…", active = true)
            var resp = buildCall(existing).execute()
            if (resp.code == 416) {
                resp.close()
                part.delete()
                existing = 0L
                resp = buildCall(0L).execute()
            }
            resp.use { r ->
                if (r.code == 401 || r.code == 403) {
                    throw IOException("HTTP ${r.code}：受限模型需先在「AI 模型 -> Hugging Face」保存 HF Token。")
                }
                if (r.code != 200 && r.code != 206) {
                    throw IOException("下载服务器返回 HTTP ${r.code}")
                }
                val append = r.code == 206 && existing > 0L
                val total = if (append) existing + (r.body?.contentLength() ?: 0L)
                else (r.body?.contentLength()?.takeIf { it > 0 } ?: spec.expectedBytes)
                var done = if (append) existing else 0L

                val stream = r.body?.byteStream() ?: throw IOException("下载流为空")
                FileOutputStream(part, append).use { fos ->
                    val buf = ByteArray(65536)
                    var n: Int
                    var lastReport = 0L
                    while (stream.read(buf).also { n = it } > 0) {
                        coroutineContext.ensureActive()
                        fos.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 250L) {
                            lastReport = now
                            update(spec.id, done, total, "下载中 ${done / (1024 * 1024)} / ${total / (1024 * 1024)} MB", active = true)
                        }
                    }
                }
                update(spec.id, done, total, "正在计算 SHA-256 哈希…", active = true)
                val sha = computeSha256(part)
                val expectedSha = expectedShaOverride?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: spec.expectedSha256?.lowercase()
                if (expectedSha != null && sha != expectedSha) {
                    part.delete()
                    throw IOException("SHA-256 校验失败，已自动删除损坏文件！")
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) throw IOException("重命名模型文件失败。")
                update(spec.id, done, done, "就绪（SHA-256: ${sha.take(12)}…）", active = false)
                Result.success(target)
            }
        } catch (e: Exception) {
            update(spec.id, part.length(), spec.expectedBytes, "已中止：${e.message}", active = false)
            Result.failure(e)
        }
    }

    fun delete(spec: OfflineModelSpec): Boolean {
        activeJobs.remove(spec.id)?.cancel()
        File(modelsDir, "${spec.fileName}.part").delete()
        val ok = fileFor(spec).delete()
        _progress.value = _progress.value - spec.id
        if (spec.isCustom) {
            val remaining = _catalog.value.filter { it.isCustom && it.id != spec.id }
            saveCustomModels(remaining)
            _catalog.value = builtInCatalog + remaining
        }
        return ok
    }

    private fun update(id: String, done: Long, total: Long, status: String, active: Boolean) {
        _progress.value = _progress.value + (id to DownloadProgress(id, done, total, status, active))
    }
}
