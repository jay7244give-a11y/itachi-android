package com.itachi.android

import android.content.Context
import com.itachi.android.core.FakeItachiClock
import com.itachi.android.core.store.EventLog
import com.itachi.android.core.store.ItachiSchema
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.core.store.SqlDriver
import com.itachi.android.core.store.SqlRow
import com.itachi.android.service.AndroidVoiceEngine
import com.itachi.android.service.AssistantReply
import com.itachi.android.service.InMemorySecretsStore
import com.itachi.android.service.UsageTracker
import com.itachi.android.service.VoiceMode
import com.itachi.android.service.VoskBackend
import com.itachi.android.service.VoskJsonParser
import com.itachi.android.service.VoskSessionListener
import com.itachi.android.service.VoskSttEngine
import com.itachi.android.service.VoskSttState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private class VoiceTestSqlDriver : SqlDriver {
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

private class FakeVoskBackend(
    override val isAvailable: Boolean = true,
    private val throwOnLoad: Throwable? = null,
    private val throwOnCreateService: Throwable? = null
) : VoskBackend {
    var loadedPath: String? = null
    var lastRecognizerSampleRate: Float? = null
    var lastServiceSampleRate: Float? = null
    @Volatile var activeListener: VoskSessionListener? = null
    var listenerReadyLatch: CountDownLatch = CountDownLatch(1)
    var stoppedCount: Int = 0
    var shutdownCount: Int = 0
    var closedRecognizerCount: Int = 0
    var closedModelCount: Int = 0

    override fun loadModel(modelPath: String): Any {
        throwOnLoad?.let { throw it }
        loadedPath = modelPath
        return "FAKE_MODEL:$modelPath"
    }

    override fun unpackFromAssets(
        context: Context,
        sourceAssetPath: String,
        targetDirName: String,
        onComplete: (Any) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        onComplete("FAKE_ASSET_MODEL:$sourceAssetPath")
    }

    override fun createRecognizer(model: Any, sampleRateHz: Float): Any {
        lastRecognizerSampleRate = sampleRateHz
        return "FAKE_RECOGNIZER:$sampleRateHz"
    }

    override fun createSpeechService(recognizer: Any, sampleRateHz: Float): Any {
        throwOnCreateService?.let { throw it }
        lastServiceSampleRate = sampleRateHz
        return "FAKE_SPEECH_SERVICE:$sampleRateHz"
    }

    override fun startListening(speechService: Any, listener: VoskSessionListener): Boolean {
        activeListener = listener
        listenerReadyLatch.countDown()
        return true
    }

    override fun stopSpeechService(speechService: Any) {
        stoppedCount++
    }

    override fun shutdownSpeechService(speechService: Any) {
        shutdownCount++
    }

    override fun closeRecognizer(recognizer: Any) {
        closedRecognizerCount++
    }

    override fun closeModel(model: Any) {
        closedModelCount++
    }
}

class VoskSttEngineTest {

    @Test
    fun voskJsonParserExtractsTextAndPartialCleanly() {
        assertEquals("打开微信发消息", VoskJsonParser.extractText("""{"text" : "打开 微信 发 消息"}"""))
        assertEquals("hello world", VoskJsonParser.extractText("""{"text": "  hello world  "}"""))
        assertEquals("明天提醒我", VoskJsonParser.extractPartial("""{"partial": "明天 提醒 我"}"""))
        assertEquals("", VoskJsonParser.extractText("""{"text": ""}"""))
        assertEquals("", VoskJsonParser.extractText("not-json"))
        assertEquals("", VoskJsonParser.extractPartial(null))
    }

    @Test
    fun loadStartStopAndReleaseLifecycleUses16kHzAndParsesCallbacks() = runTest {
        val tempDir = Files.createTempDirectory("vosk-model-test").toFile()
        try {
            File(tempDir, "conf").mkdirs()
            val fake = FakeVoskBackend()
            val engine = VoskSttEngine(
                context = null,
                backend = fake,
                permissionChecker = { true }
            )

            assertFalse(engine.isModelReady())
            val loadRes = engine.loadModelSync(customModelDir = tempDir)
            assertTrue(loadRes.isSuccess)
            assertTrue(engine.isModelReady())
            assertEquals(VoskSttState.READY, engine.status.value.state)
            assertEquals(tempDir.absolutePath, fake.loadedPath)

            val partials = mutableListOf<String>()
            val finals = mutableListOf<String>()
            val errors = mutableListOf<String>()

            engine.startListening(
                onPartial = { partials.add(it) },
                onResult = { finals.add(it) },
                onError = { errors.add(it) }
            )

            assertEquals(VoskSttState.LISTENING, engine.status.value.state)
            assertEquals(16000.0f, fake.lastRecognizerSampleRate)
            assertEquals(16000.0f, fake.lastServiceSampleRate)

            fake.activeListener?.onPartialResult("""{"partial": "帮 我 查"}""")
            fake.activeListener?.onResult("""{"text": "帮 我 查 明天 天气"}""")
            fake.activeListener?.onFinalResult("""{"text": "收到"}""")

            assertEquals(listOf("帮我查"), partials)
            assertEquals(listOf("帮我查明天天气", "收到"), finals)
            assertTrue(errors.isEmpty())

            engine.stopListening()
            assertEquals(1, fake.stoppedCount)
            assertEquals(1, fake.shutdownCount)
            assertEquals(1, fake.closedRecognizerCount)
            assertEquals(VoskSttState.READY, engine.status.value.state)

            engine.release()
            assertEquals(1, fake.closedModelCount)
            assertFalse(engine.isModelReady())
            assertEquals(VoskSttState.RELEASED, engine.status.value.state)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun missingNativeLibraryAndPermissionAreHandledWithoutCrashing() = runTest {
        val unavailable = VoskSttEngine(
            context = null,
            backend = FakeVoskBackend(isAvailable = false),
            permissionChecker = { true }
        )
        assertTrue(unavailable.loadModelSync().isFailure)
        assertFalse(unavailable.isModelReady())
        assertEquals(VoskSttState.ERROR, unavailable.status.value.state)

        // UnsatisfiedLinkError (a java.lang.Error, not Exception) must be caught cleanly.
        val tempDir = Files.createTempDirectory("vosk-link-err").toFile()
        try {
            File(tempDir, "am").mkdirs()
            val linkErrEngine = VoskSttEngine(
                context = null,
                backend = FakeVoskBackend(isAvailable = true, throwOnLoad = UnsatisfiedLinkError("libvosk.so missing")),
                permissionChecker = { true }
            )
            assertTrue(linkErrEngine.loadModelSync(customModelDir = tempDir).isFailure)
            assertEquals(VoskSttState.ERROR, linkErrEngine.status.value.state)

            // Missing RECORD_AUDIO permission must fail via callback, never throw.
            val noPermEngine = VoskSttEngine(
                context = null,
                backend = FakeVoskBackend(isAvailable = true),
                permissionChecker = { false }
            )
            assertTrue(noPermEngine.loadModelSync(customModelDir = tempDir).isSuccess)
            var capturedError = ""
            noPermEngine.startListening(
                onPartial = {},
                onResult = {},
                onError = { capturedError = it }
            )
            assertTrue(capturedError.contains("RECORD_AUDIO"))
            assertEquals(VoskSttState.READY, noPermEngine.status.value.state)
            noPermEngine.release()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // -------------------- Phase 2: AndroidVoiceEngine + Vosk Priority & Fallback Tests --------------------

    private fun buildVoiceHarness(
        vosk: VoskSttEngine?,
        nowMs: AtomicLong = AtomicLong(10_000L),
        nativeDelegate: ((String?, (() -> Unit)?) -> Unit)? = null,
        onTranscript: suspend (String) -> AssistantReply = { AssistantReply("收到：$it") },
        onTurn: (Boolean, String) -> Unit = { _, _ -> }
    ): Pair<AndroidVoiceEngine, VoiceTestSqlDriver> {
        val db = VoiceTestSqlDriver()
        val clock = FakeItachiClock(1_700_000_000_000L)
        val events = EventLog(db, clock)
        val settings = SettingsStore(db, events, clock)
        val secrets = InMemorySecretsStore()
        val usage = UsageTracker(db, settings, clock)
        val voice = AndroidVoiceEngine(
            context = null,
            secrets = secrets,
            settings = settings,
            usage = usage,
            onTranscriptReady = onTranscript,
            onVoiceTurn = { fromOwner, text, _ -> onTurn(fromOwner, text) },
            liveToolsProvider = { emptyList() },
            voskStt = vosk,
            mainThreadRunner = { block -> block() },
            micPermissionChecker = { true },
            nativeListeningDelegate = nativeDelegate,
            clockMs = { nowMs.get() }
        )
        return voice to db
    }

    @Test
    fun voiceEnginePrefersVoskWhenReadyAndPipesResultToSubmitRecognizedText() = runTest {
        val tempDir = Files.createTempDirectory("vosk-voice-p2").toFile()
        val fake = FakeVoskBackend()
        val vosk = VoskSttEngine(context = null, backend = fake, permissionChecker = { true })
        val replyLatch = CountDownLatch(1)
        val turns = mutableListOf<Pair<Boolean, String>>()
        val nowMs = AtomicLong(10_000L)
        var nativeFallbackCalled = false

        val (voice, db) = buildVoiceHarness(
            vosk = vosk,
            nowMs = nowMs,
            nativeDelegate = { _, _ -> nativeFallbackCalled = true },
            onTranscript = { heard ->
                AssistantReply("离线回复：$heard")
            },
            onTurn = { fromOwner, text ->
                synchronized(turns) { turns.add(fromOwner to text) }
                if (!fromOwner) replyLatch.countDown()
            }
        )

        try {
            File(tempDir, "conf").mkdirs()
            assertTrue(vosk.loadModelSync(customModelDir = tempDir).isSuccess)

            // Priority 1: Vosk is ready -> starts Vosk offline Chinese listening
            assertTrue(voice.toggleListening())
            assertTrue("Vosk listener should attach on background thread", fake.listenerReadyLatch.await(3, TimeUnit.SECONDS))
            assertFalse(nativeFallbackCalled)
            assertEquals(VoiceMode.LISTENING, voice.state.value.mode)
            assertEquals("Vosk 離線中文", voice.state.value.engineLabel)
            assertEquals("離線中文語音傾聽中…", voice.state.value.caption)

            // Rapid double-tap within 350ms debounce window is ignored (still listening)
            nowMs.set(10_100L)
            assertTrue(voice.toggleListening())
            assertEquals(VoiceMode.LISTENING, voice.state.value.mode)

            // Partial updates caption live on main thread
            fake.activeListener?.onPartialResult("""{"partial": "今 天 天 气"}""")
            assertEquals("今天天气", voice.state.value.caption)

            // Final result invokes submitRecognizedText() and sends to assistant
            fake.activeListener?.onResult("""{"text": "今 天 天 气 怎 么 样"}""")
            assertTrue("Assistant reply turn should complete", replyLatch.await(3, TimeUnit.SECONDS))
            synchronized(turns) {
                assertEquals(true to "今天天气怎么样", turns.first())
                assertEquals(false to "离线回复：今天天气怎么样", turns.last())
            }
        } finally {
            voice.release()
            vosk.release()
            db.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun voiceEngineFallsBackToSystemSpeechWithoutCrashingWhenVoskUnavailableOrLinkError() = runTest {
        // Case A: Vosk model not loaded / native lib unavailable -> automatic fallback to system SpeechRecognizer
        val unreadyVosk = VoskSttEngine(
            context = null,
            backend = FakeVoskBackend(isAvailable = false),
            permissionChecker = { true }
        )
        val capturedNotice = AtomicReference<String?>()
        val (voiceNoModel, db1) = buildVoiceHarness(
            vosk = unreadyVosk,
            nativeDelegate = { notice, _ -> capturedNotice.set(notice) }
        )
        try {
            assertTrue(voiceNoModel.toggleListening())
            assertEquals("系统原生语音", voiceNoModel.state.value.engineLabel)
            assertEquals("未偵測到離線語音模型，已切換系統語音", capturedNotice.get())
        } finally {
            voiceNoModel.release()
            unreadyVosk.release()
            db1.close()
        }

        // Case B: Vosk throws UnsatisfiedLinkError during startListening -> automatic degradation without crash
        val tempDir = Files.createTempDirectory("vosk-voice-fallback").toFile()
        val crashVosk = VoskSttEngine(
            context = null,
            backend = FakeVoskBackend(isAvailable = true, throwOnCreateService = UnsatisfiedLinkError("libjnidispatch.so missing")),
            permissionChecker = { true }
        )
        val fallbackLatch = CountDownLatch(1)
        val errNotice = AtomicReference<String?>()
        val (voiceCrash, db2) = buildVoiceHarness(
            vosk = crashVosk,
            nativeDelegate = { notice, _ ->
                errNotice.set(notice)
                fallbackLatch.countDown()
            }
        )
        try {
            File(tempDir, "conf").mkdirs()
            assertTrue(crashVosk.loadModelSync(customModelDir = tempDir).isSuccess)
            assertTrue(voiceCrash.toggleListening())
            assertTrue("Should auto-degrade to system speech after Vosk start error", fallbackLatch.await(3, TimeUnit.SECONDS))
            assertTrue(errNotice.get().orEmpty().contains("已切換系統語音"))
        } finally {
            voiceCrash.release()
            crashVosk.release()
            db2.close()
            tempDir.deleteRecursively()
        }

        // Case C: Real native fallback path with null context invokes ACTION_RECOGNIZE_SPEECH fallback cleanly (no NPE)
        val dialogTriggered = java.util.concurrent.atomic.AtomicBoolean(false)
        val (voiceDialog, db3) = buildVoiceHarness(
            vosk = null,
            nativeDelegate = null
        )
        try {
            assertTrue(voiceDialog.toggleListening(onSystemSpeechFallback = { dialogTriggered.set(true) }))
            assertTrue(dialogTriggered.get())
            assertTrue(voiceDialog.state.value.caption.contains("未偵測到離線語音模型，已切換系統語音"))
        } finally {
            voiceDialog.release()
            db3.close()
        }
    }

    @Test
    fun assistantStatusSelfCheckReportsVoskState() = runTest {
        val db = VoiceTestSqlDriver()
        val clock = FakeItachiClock(1_700_000_000_000L)
        val events = EventLog(db, clock)
        val settings = SettingsStore(db, events, clock)
        val secrets = InMemorySecretsStore()
        val memory = com.itachi.android.core.store.MemoryStore(db, events, clock)
        val work = com.itachi.android.core.planning.WorkStore(db, memory, clock)
        val reminders = com.itachi.android.service.ReminderStore(db, clock)
        val chats = com.itachi.android.service.ChatImportStore(db, clock)
        val usage = UsageTracker(db, settings, clock)
        val guardian = com.itachi.android.core.guardian.GuardianService(db, events, settings, clock)
        val cloudMind = com.itachi.android.service.CloudMind(settings, secrets, usage)
        val cortex = com.itachi.android.service.Cortex { listOf(cloudMind) }
        val dummyHands = object : com.itachi.android.hands.PlatformHands {
            override fun isAccessibilityReady(): Boolean = false
            override fun openApp(appName: String) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun openUrl(url: String) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun adjustVolume(directionOrPercent: String) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun controlMedia(action: String) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun globalNav(action: String) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun lookScreen(): com.itachi.android.hands.ScreenSnapshot? = null
            override fun pressByNumber(number: Int) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun pressByLabel(label: String) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun scrollScreen(down: Boolean) = com.itachi.android.core.guardian.Outcome(false, "", false)
            override fun typeText(text: String, fieldHint: String?) = com.itachi.android.core.guardian.Outcome(false, "", false)
        }

        val tempDir = Files.createTempDirectory("vosk-status-test").toFile()
        val vosk = VoskSttEngine(context = null, backend = FakeVoskBackend(), permissionChecker = { true })
        val assistant = com.itachi.android.service.Assistant(
            db = db,
            guardian = guardian,
            memory = memory,
            work = work,
            reminders = reminders,
            chats = chats,
            settings = settings,
            cloudMind = cloudMind,
            cortex = cortex,
            hands = dummyHands,
            clock = clock,
            voskStt = vosk
        )
        try {
            val before = assistant.ask("系统状态")
            assertTrue("Expected fallback status, got: ${before.text}", before.text.contains("離線語音 (Vosk)：未安裝（使用系統語音回退）"))

            File(tempDir, "conf").mkdirs()
            assertTrue(vosk.loadModelSync(customModelDir = tempDir).isSuccess)
            val after = assistant.ask("系统状态")
            assertTrue("Expected ready status, got: ${after.text}", after.text.contains("離線語音 (Vosk)：已就緒"))
        } finally {
            vosk.release()
            db.close()
            tempDir.deleteRecursively()
        }
    }
}

