package com.itachi.android

import com.itachi.android.core.FakeItachiClock
import com.itachi.android.core.Origin
import com.itachi.android.core.store.EventLog
import com.itachi.android.core.store.ItachiSchema
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.core.store.SqlDriver
import com.itachi.android.core.store.SqlRow
import com.itachi.android.service.AndroidVoiceEngine
import com.itachi.android.service.AssistantReply
import com.itachi.android.service.InMemorySecretsStore
import com.itachi.android.service.PcmAudioSource
import com.itachi.android.service.SherpaArchiveExtractor
import com.itachi.android.service.SherpaInstalledModel
import com.itachi.android.service.SherpaModelArchitecture
import com.itachi.android.service.SherpaModelScanner
import com.itachi.android.service.SherpaOnnxBackend
import com.itachi.android.service.SherpaOnnxSttEngine
import com.itachi.android.service.SherpaSttState
import com.itachi.android.service.SttProviderType
import com.itachi.android.service.UsageTracker
import com.itachi.android.service.VoiceMode
import kotlinx.coroutines.test.runTest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class SherpaTestSqlDriver : SqlDriver {
    private val conn = DriverManager.getConnection("jdbc:sqlite::memory:")

    init {
        ItachiSchema.migrate(this)
    }

    private fun bind(ps: java.sql.PreparedStatement, args: List<Any?>) {
        args.forEachIndexed { i, v ->
            val idx = i + 1
            when (v) {
                null -> ps.setObject(idx, null)
                is Boolean -> ps.setLong(idx, if (v) 1L else 0L)
                is Int -> ps.setInt(idx, v)
                is Long -> ps.setLong(idx, v)
                is Double -> ps.setDouble(idx, v)
                is Float -> ps.setFloat(idx, v)
                is ByteArray -> ps.setBytes(idx, v)
                else -> ps.setString(idx, v.toString())
            }
        }
    }

    override fun exec(sql: String, args: List<Any?>): Int =
        conn.prepareStatement(sql).use { ps ->
            bind(ps, args)
            if (ps.execute()) 0 else ps.updateCount.coerceAtLeast(0)
        }

    override fun scalar(sql: String, args: List<Any?>): Any? =
        conn.prepareStatement(sql).use { ps ->
            bind(ps, args)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getObject(1) else null }
        }

    override fun <T> query(sql: String, args: List<Any?>, map: (SqlRow) -> T): List<T> {
        val out = mutableListOf<T>()
        conn.prepareStatement(sql).use { ps ->
            bind(ps, args)
            ps.executeQuery().use { rs ->
                val row = object : SqlRow {
                    override fun str(name: String): String = rs.getString(name) ?: ""
                    override fun strOrNull(name: String): String? = rs.getString(name)
                    override fun long(name: String): Long = rs.getLong(name)
                    override fun longOrNull(name: String): Long? = rs.getObject(name)?.let { (it as Number).toLong() }
                    override fun double(name: String): Double = rs.getDouble(name)
                    override fun doubleOrNull(name: String): Double? = rs.getObject(name)?.let { (it as Number).toDouble() }
                }
                while (rs.next()) out.add(map(row))
            }
        }
        return out
    }

    override fun <T> tx(block: () -> T): T = block()
    override fun close() { conn.close() }
}

private class FakeSherpaBackend(
    override val isAvailable: Boolean = true,
    private val throwOnCreate: Throwable? = null,
    private val partialsByChunk: List<String> = listOf("打開", "打開微信"),
    private val endpointAtChunk: Int = 2
) : SherpaOnnxBackend {
    var createdModel: SherpaInstalledModel? = null
    var lastSampleRate: Int = 0
    val acceptCount = AtomicInteger(0)
    val decodeCount = AtomicInteger(0)
    val resetCount = AtomicInteger(0)
    val inputFinishedCount = AtomicInteger(0)
    val releaseStreamCount = AtomicInteger(0)
    val releaseRecognizerCount = AtomicInteger(0)
    @Volatile var lastAcceptedFloats: FloatArray? = null

    private var readyToDecode = false
    private var currentText = ""

    override fun createRecognizer(model: SherpaInstalledModel, sampleRateHz: Int, numThreads: Int): Any {
        throwOnCreate?.let { throw it }
        createdModel = model
        lastSampleRate = sampleRateHz
        return "FAKE_SHERPA_REC:${model.id}"
    }

    override fun createStream(recognizer: Any): Any = "FAKE_SHERPA_STREAM"

    override fun acceptWaveform(stream: Any, samples: FloatArray, sampleRateHz: Int) {
        lastAcceptedFloats = samples.copyOf()
        val idx = acceptCount.incrementAndGet()
        readyToDecode = true
        currentText = partialsByChunk.getOrNull(idx - 1) ?: partialsByChunk.lastOrNull().orEmpty()
    }

    override fun inputFinished(stream: Any) {
        inputFinishedCount.incrementAndGet()
        readyToDecode = true
    }

    override fun isReady(recognizer: Any, stream: Any): Boolean = readyToDecode

    override fun decode(recognizer: Any, stream: Any) {
        decodeCount.incrementAndGet()
        readyToDecode = false
    }

    override fun getResultText(recognizer: Any, stream: Any): String = currentText

    override fun isEndpoint(recognizer: Any, stream: Any): Boolean =
        endpointAtChunk > 0 && acceptCount.get() >= endpointAtChunk

    override fun reset(recognizer: Any, stream: Any) {
        resetCount.incrementAndGet()
        currentText = ""
    }

    override fun releaseStream(stream: Any) {
        releaseStreamCount.incrementAndGet()
    }

    override fun releaseRecognizer(recognizer: Any) {
        releaseRecognizerCount.incrementAndGet()
    }
}

private class FakePcmAudioSource(
    private val chunks: List<ShortArray>,
    private val blockAfterChunks: Boolean = false
) : PcmAudioSource {
    private var idx = 0
    @Volatile private var stopped = false
    val stopCount = AtomicInteger(0)
    val chunkDeliveredLatch = CountDownLatch(chunks.size)

    override fun start(): Boolean = true

    override fun read(target: ShortArray): Int {
        if (stopped) return -1
        if (idx < chunks.size) {
            val src = chunks[idx++]
            val len = minOf(src.size, target.size)
            System.arraycopy(src, 0, target, 0, len)
            chunkDeliveredLatch.countDown()
            return len
        }
        if (blockAfterChunks) {
            while (!stopped) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    return -1
                }
            }
            return -1
        }
        return -1
    }

    override fun stopAndRelease() {
        stopped = true
        stopCount.incrementAndGet()
    }
}

class SherpaOnnxSttEngineTest {

    @Test
    fun modelScannerDetectsZipformerAndParaformerAndPrefersInt8() {
        val root = Files.createTempDirectory("sherpa-scan").toFile()
        try {
            val zipformerDir = File(root, "zipformer-zh-14m").apply { mkdirs() }
            File(zipformerDir, "tokens.txt").writeText("a 1\n")
            File(zipformerDir, "encoder-epoch-99.onnx").writeBytes(ByteArray(128))
            File(zipformerDir, "encoder-epoch-99.int8.onnx").writeBytes(ByteArray(64))
            File(zipformerDir, "decoder-epoch-99.onnx").writeBytes(ByteArray(64))
            File(zipformerDir, "joiner-epoch-99.int8.onnx").writeBytes(ByteArray(32))

            val paraformerDir = File(root, "paraformer-zh-streaming").apply { mkdirs() }
            File(paraformerDir, "tokens.txt").writeText("b 2\n")
            File(paraformerDir, "encoder.int8.onnx").writeBytes(ByteArray(100))
            File(paraformerDir, "decoder.int8.onnx").writeBytes(ByteArray(80))

            // Incomplete directory should be ignored
            val brokenDir = File(root, "incomplete-model").apply { mkdirs() }
            File(brokenDir, "tokens.txt").writeText("c 3\n")

            val models = SherpaModelScanner.scanModelsRoot(root)
            assertEquals(2, models.size)

            val para = models.first { it.id == "paraformer-zh-streaming" }
            assertEquals(SherpaModelArchitecture.PARAFORMER, para.architecture)
            assertEquals("", para.joinerPath)
            assertTrue(para.sizeBytes >= 180L)

            val zip = models.first { it.id == "zipformer-zh-14m" }
            assertEquals(SherpaModelArchitecture.ZIPFORMER_TRANSDUCER, zip.architecture)
            assertTrue(zip.encoderPath.endsWith("encoder-epoch-99.int8.onnx"))
            assertTrue(zip.joinerPath.endsWith("joiner-epoch-99.int8.onnx"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun archiveExtractorSupportsTarBz2AndZipAndBlocksZipSlip() {
        val tempRoot = Files.createTempDirectory("sherpa-archive").toFile()
        try {
            // 1. Valid .tar.bz2 extraction
            val validTarBz2 = File(tempRoot, "valid-model.tar.bz2")
            BufferedOutputStream(FileOutputStream(validTarBz2)).use { bos ->
                BZip2CompressorOutputStream(bos).use { bzos ->
                    TarArchiveOutputStream(bzos).use { tos ->
                        fun addFile(name: String, content: ByteArray) {
                            val entry = TarArchiveEntry(name)
                            entry.size = content.size.toLong()
                            tos.putArchiveEntry(entry)
                            tos.write(content)
                            tos.closeArchiveEntry()
                        }
                        addFile("my-zipformer/tokens.txt", "中 1\n".toByteArray())
                        addFile("my-zipformer/encoder.int8.onnx", ByteArray(16))
                        addFile("my-zipformer/decoder.int8.onnx", ByteArray(16))
                        addFile("my-zipformer/joiner.int8.onnx", ByteArray(16))
                    }
                }
            }
            val destValid = File(tempRoot, "out_valid")
            SherpaArchiveExtractor.extractArchiveSafely(validTarBz2, destValid)
            val discovered = SherpaModelScanner.findModelRoot(destValid)
            assertNotNull(discovered)
            assertEquals("my-zipformer", discovered!!.name)

            // 2. Malicious .tar.bz2 with path traversal must be blocked
            val evilTarBz2 = File(tempRoot, "evil-slip.tar.bz2")
            BufferedOutputStream(FileOutputStream(evilTarBz2)).use { bos ->
                BZip2CompressorOutputStream(bos).use { bzos ->
                    TarArchiveOutputStream(bzos).use { tos ->
                        val payload = "pwned".toByteArray()
                        val entry = TarArchiveEntry("../escaped.txt")
                        entry.size = payload.size.toLong()
                        tos.putArchiveEntry(entry)
                        tos.write(payload)
                        tos.closeArchiveEntry()
                    }
                }
            }
            val destEvil = File(tempRoot, "out_evil")
            try {
                SherpaArchiveExtractor.extractArchiveSafely(evilTarBz2, destEvil)
                fail("Expected SecurityException for tar.bz2 Zip Slip traversal")
            } catch (_: SecurityException) {
                // expected
            }
            assertFalse(File(tempRoot, "escaped.txt").exists())

            // 3. Malicious .zip with path traversal must also be blocked
            val evilZip = File(tempRoot, "evil.zip")
            ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
                zos.putNextEntry(ZipEntry("../../escaped_zip.txt"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
            try {
                SherpaArchiveExtractor.extractArchiveSafely(evilZip, File(tempRoot, "out_evil_zip"))
                fail("Expected SecurityException for zip traversal")
            } catch (_: SecurityException) {
                // expected
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun pcm16ToFloatNormalizesSamplesAccurately() {
        val pcm = shortArrayOf(0, 16384, -32768, 32767)
        val floats = SherpaOnnxSttEngine.pcm16ToFloat(pcm, pcm.size)
        assertEquals(4, floats.size)
        assertEquals(0.0f, floats[0], 0.0001f)
        assertEquals(0.5f, floats[1], 0.0001f)
        assertEquals(-1.0f, floats[2], 0.0001f)
        assertEquals(32767f / 32768f, floats[3], 0.0001f)
    }

    @Test
    fun streamingEndpointEmitsPartialResultAndResetsStream() = runTest {
        val root = Files.createTempDirectory("sherpa-stream").toFile()
        try {
            val modelDir = File(root, "zh-zipformer").apply { mkdirs() }
            File(modelDir, "tokens.txt").writeText("打 1\n")
            File(modelDir, "encoder.int8.onnx").writeBytes(ByteArray(16))
            File(modelDir, "decoder.int8.onnx").writeBytes(ByteArray(16))
            File(modelDir, "joiner.int8.onnx").writeBytes(ByteArray(16))

            val backend = FakeSherpaBackend(
                partialsByChunk = listOf("打開", "打開微信"),
                endpointAtChunk = 2
            )
            val audio = FakePcmAudioSource(
                chunks = listOf(shortArrayOf(16384, -16384), shortArrayOf(8192, 0))
            )
            val engine = SherpaOnnxSttEngine(
                context = null,
                backend = backend,
                permissionChecker = { true },
                audioSourceFactory = { audio },
                customRootDir = root
            )

            assertTrue(engine.loadModelSync().isSuccess)
            assertTrue(engine.isModelReady())
            assertEquals(16000, backend.lastSampleRate)

            val partials = mutableListOf<String>()
            val resultLatch = CountDownLatch(1)
            val finalRef = AtomicReference<String?>(null)

            engine.startListening(
                onPartial = { partials.add(it) },
                onResult = {
                    finalRef.set(it)
                    resultLatch.countDown()
                },
                onError = { fail("Unexpected error: $it") }
            )

            assertTrue("Expected streaming endpoint result", resultLatch.await(3, TimeUnit.SECONDS))
            assertEquals("打開微信", finalRef.get())
            assertTrue(partials.contains("打開"))
            assertTrue(backend.resetCount.get() >= 1)
            assertTrue(audio.stopCount.get() >= 1)

            engine.release()
            assertEquals(1, backend.releaseRecognizerCount.get())
            assertEquals(SherpaSttState.RELEASED, engine.status.value.state)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun manualStopFlushesPendingTranscriptAndReleasesAudio() = runTest {
        val root = Files.createTempDirectory("sherpa-stop").toFile()
        try {
            val modelDir = File(root, "zh-paraformer").apply { mkdirs() }
            File(modelDir, "tokens.txt").writeText("你 1\n")
            File(modelDir, "encoder.onnx").writeBytes(ByteArray(16))
            File(modelDir, "decoder.onnx").writeBytes(ByteArray(16))

            val backend = FakeSherpaBackend(
                partialsByChunk = listOf("幫我查天氣"),
                endpointAtChunk = 0 // never auto-endpoint
            )
            val audio = FakePcmAudioSource(
                chunks = listOf(shortArrayOf(1024, 2048)),
                blockAfterChunks = true
            )
            val engine = SherpaOnnxSttEngine(
                context = null,
                backend = backend,
                permissionChecker = { true },
                audioSourceFactory = { audio },
                customRootDir = root
            )
            assertTrue(engine.loadModelSync().isSuccess)

            val resultLatch = CountDownLatch(1)
            val finalRef = AtomicReference<String?>(null)
            engine.startListening(
                onPartial = {},
                onResult = {
                    finalRef.set(it)
                    resultLatch.countDown()
                },
                onError = { fail("Unexpected error: $it") }
            )

            assertTrue(audio.chunkDeliveredLatch.await(2, TimeUnit.SECONDS))
            engine.stopListening()

            assertTrue("Expected manual stop flush result", resultLatch.await(3, TimeUnit.SECONDS))
            assertEquals("幫我查天氣", finalRef.get())
            assertTrue(backend.inputFinishedCount.get() >= 1)
            assertTrue(backend.resetCount.get() >= 1)
            engine.release()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingNativeLibAndUnsatisfiedLinkErrorNeverCrash() = runTest {
        val root = Files.createTempDirectory("sherpa-link-err").toFile()
        try {
            val modelDir = File(root, "zh-model").apply { mkdirs() }
            File(modelDir, "tokens.txt").writeText("a 1\n")
            File(modelDir, "encoder.onnx").writeBytes(ByteArray(8))
            File(modelDir, "decoder.onnx").writeBytes(ByteArray(8))

            val unbundled = SherpaOnnxSttEngine(
                context = null,
                backend = FakeSherpaBackend(isAvailable = false),
                permissionChecker = { true },
                customRootDir = root
            )
            assertTrue(unbundled.loadModelSync().isFailure)
            assertFalse(unbundled.isModelReady())
            assertEquals(SherpaSttState.ERROR, unbundled.status.value.state)
            unbundled.release()

            val linkErr = SherpaOnnxSttEngine(
                context = null,
                backend = FakeSherpaBackend(
                    isAvailable = true,
                    throwOnCreate = UnsatisfiedLinkError("libsherpa-onnx-jni.so missing")
                ),
                permissionChecker = { true },
                customRootDir = root
            )
            assertTrue(linkErr.loadModelSync().isFailure)
            assertFalse(linkErr.isModelReady())
            assertEquals(SherpaSttState.ERROR, linkErr.status.value.state)
            linkErr.release()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun voiceEngineUsesSherpaWhenSelectedAndFallsBackSafelyWhenMissing() = runTest {
        val db = SherpaTestSqlDriver()
        val clock = FakeItachiClock(1_735_689_600_000L)
        val events = EventLog(db, clock)
        val settings = SettingsStore(db, events, clock)
        val secrets = InMemorySecretsStore()
        val usage = UsageTracker(db, settings, clock)

        // Select SHERPA_ONNX explicitly
        settings.set(AndroidVoiceEngine.SETTING_STT_PROVIDER, SttProviderType.SHERPA_ONNX.id, Origin.OWNER)

        // 1. No Sherpa model installed -> must degrade cleanly to native delegate without throwing
        val emptyRoot = Files.createTempDirectory("sherpa-empty").toFile()
        val fallbackNoticeRef = AtomicReference<String?>(null)
        val emptySherpa = SherpaOnnxSttEngine(
            context = null,
            settings = settings,
            backend = FakeSherpaBackend(isAvailable = true),
            permissionChecker = { true },
            customRootDir = emptyRoot
        )
        val fakeClockMs = AtomicLong(1000L)
        val fallbackVoice = AndroidVoiceEngine(
            context = null,
            secrets = secrets,
            settings = settings,
            usage = usage,
            onTranscriptReady = { AssistantReply("ok") },
            onVoiceTurn = { _, _, _ -> },
            liveToolsProvider = { emptyList() },
            voskStt = null,
            sherpaStt = emptySherpa,
            mainThreadRunner = { it() },
            micPermissionChecker = { true },
            nativeListeningDelegate = { notice, _ -> fallbackNoticeRef.set(notice) },
            clockMs = { fakeClockMs.get() }
        )

        assertTrue(fallbackVoice.toggleListening())
        assertEquals(VoiceMode.LISTENING, fallbackVoice.state.value.mode)
        assertNotNull(fallbackNoticeRef.get())
        assertTrue(fallbackNoticeRef.get()!!.contains("Sherpa-ONNX"))
        fallbackVoice.release()
        emptySherpa.release()
        emptyRoot.deleteRecursively()

        // 2. Sherpa model installed & ready -> must run Sherpa-ONNX and submit final recognized text
        val readyRoot = Files.createTempDirectory("sherpa-ready").toFile()
        try {
            val modelDir = File(readyRoot, "zh-zipformer").apply { mkdirs() }
            File(modelDir, "tokens.txt").writeText("打 1\n")
            File(modelDir, "encoder.int8.onnx").writeBytes(ByteArray(16))
            File(modelDir, "decoder.int8.onnx").writeBytes(ByteArray(16))
            File(modelDir, "joiner.int8.onnx").writeBytes(ByteArray(16))

            val backend = FakeSherpaBackend(
                partialsByChunk = listOf("返回", "返回桌面"),
                endpointAtChunk = 2
            )
            val audio = FakePcmAudioSource(
                chunks = listOf(shortArrayOf(4096, 4096), shortArrayOf(4096, 4096))
            )
            val readySherpa = SherpaOnnxSttEngine(
                context = null,
                settings = settings,
                backend = backend,
                permissionChecker = { true },
                audioSourceFactory = { audio },
                customRootDir = readyRoot
            )
            assertTrue(readySherpa.loadModelSync().isSuccess)

            val transcriptLatch = CountDownLatch(1)
            val transcriptRef = AtomicReference<String?>(null)
            val voice = AndroidVoiceEngine(
                context = null,
                secrets = secrets,
                settings = settings,
                usage = usage,
                onTranscriptReady = { heard ->
                    transcriptRef.set(heard)
                    transcriptLatch.countDown()
                    AssistantReply("已返回桌面")
                },
                onVoiceTurn = { _, _, _ -> },
                liveToolsProvider = { emptyList() },
                voskStt = null,
                sherpaStt = readySherpa,
                mainThreadRunner = { it() },
                micPermissionChecker = { true },
                nativeListeningDelegate = { _, _ -> fail("Should not fall back when Sherpa-ONNX is ready") },
                clockMs = { fakeClockMs.addAndGet(500L) }
            )

            assertEquals("Sherpa-ONNX 串流中文", voice.state.value.engineLabel)
            assertTrue(voice.toggleListening())
            assertTrue("Expected Sherpa-ONNX transcript submission", transcriptLatch.await(3, TimeUnit.SECONDS))
            assertEquals("返回桌面", transcriptRef.get())

            voice.release()
            readySherpa.release()
        } finally {
            readyRoot.deleteRecursively()
            db.close()
        }
    }
}
