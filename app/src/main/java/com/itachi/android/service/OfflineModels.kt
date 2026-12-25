package com.itachi.android.service

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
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
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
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
    val description: String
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
 * Hardened GGUF OfflineModelManager (Pro Audit Fix #11):
 * - Runs downloads on an application-scoped CoroutineScope so switching UI tabs never cancels them.
 * - Checks free storage space before downloading.
 * - Automatically recovers from HTTP 416 Range Not Satisfiable by clearing corrupt `.part`.
 * - Cooperative cancellation via `ensureActive()` and active-job abort on `delete()`.
 */
class OfflineModelManager(private val context: Context) {
    private val modelsDir = File(context.applicationContext.filesDir, "models").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val _progress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<String, DownloadProgress>> = _progress.asStateFlow()

    val catalog: List<OfflineModelSpec> = listOf(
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
            description = "中文指令遵循能力更强（约 2.1 GB），支持本地工具调用。"
        )
    )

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
                    .header("User-Agent", "ITACHI-Android/0.9.0")
                    .apply { if (offset > 0L) header("Range", "bytes=$offset-") }
                    .build()
            )

            update(spec.id, existing, spec.expectedBytes, "正在连接下载源…", active = true)
            var resp = buildCall(existing).execute()
            if (resp.code == 416) {
                // Recover cleanly from stale/oversized .part file
                resp.close()
                part.delete()
                existing = 0L
                resp = buildCall(0L).execute()
            }
            resp.use { r ->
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
        return ok
    }

    private fun update(id: String, done: Long, total: Long, status: String, active: Boolean) {
        _progress.value = _progress.value + (id to DownloadProgress(id, done, total, status, active))
    }
}
