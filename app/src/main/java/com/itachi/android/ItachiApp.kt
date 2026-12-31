package com.itachi.android

import android.app.Application
import com.itachi.android.core.Origin
import com.itachi.android.core.SystemItachiClock
import com.itachi.android.core.guardian.Approval
import com.itachi.android.core.guardian.GuardianService
import com.itachi.android.core.mind.Scene
import com.itachi.android.core.planning.WorkStore
import com.itachi.android.core.store.AndroidSqlDriver
import com.itachi.android.core.store.EventLog
import com.itachi.android.core.store.MemoryStore
import com.itachi.android.core.store.SettingsStore
import com.itachi.android.hands.AndroidHands
import com.itachi.android.hands.ReminderReceiver
import com.itachi.android.service.AndroidKeyStoreSecrets
import com.itachi.android.service.AndroidVoiceEngine
import com.itachi.android.service.Assistant
import com.itachi.android.service.ChatImportStore
import com.itachi.android.service.CloudMind
import com.itachi.android.service.Cortex
import com.itachi.android.service.DailyBackupWorker
import com.itachi.android.service.LocalLlamaMind
import com.itachi.android.service.OfflineModelManager
import com.itachi.android.service.ReminderStore
import com.itachi.android.service.SherpaOnnxSttEngine
import com.itachi.android.service.ToolRegistry
import com.itachi.android.service.UsageTracker
import com.itachi.android.service.VoskSttEngine
import com.itachi.android.service.WorkflowMacro
import com.itachi.android.service.WorkflowStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

data class ChatTurnUi(
    val id: Long,
    val fromOwner: Boolean,
    val text: String,
    val scene: Scene? = null,
    val deep: Boolean = false,
    val answeredBy: String = "",
    val originalPrompt: String = ""
)

/**
 * Innovation #2: Application-scoped reactive state container surviving configuration changes,
 * hydrating conversation turns from SQLite on boot, syncing live voice transcripts and Floating Orb stops.
 */
class ItachiContainer(app: Application) {
    val clock = SystemItachiClock
    val db = AndroidSqlDriver(app)
    val events = EventLog(db, clock)
    val settings = SettingsStore(db, events, clock)
    val secrets = AndroidKeyStoreSecrets(app)
    val memory = MemoryStore(db, events, clock)
    val work = WorkStore(db, memory, clock)
    val workflows = WorkflowStore(db, clock)
    val usage = UsageTracker(db, settings, clock)
    val guardian = GuardianService(db, events, settings, clock, secrets.createLedgerSigner())
    val hands = AndroidHands(app)
    val reminders = ReminderStore(
        db = db,
        clock = clock,
        onScheduled = { ReminderReceiver.schedule(app, it) },
        onCancelled = { ReminderReceiver.cancel(app, it) }
    )
    val chats = ChatImportStore(db, clock)
    val offlineModels = OfflineModelManager(app, secrets)
    val localLlama = LocalLlamaMind(settings, offlineModels)
    val cloudMind = CloudMind(settings, secrets, usage)
    val cortex = Cortex(context = app) { listOf(localLlama, cloudMind) }
    val voskStt = VoskSttEngine(app)
    val sherpaStt = SherpaOnnxSttEngine(app, settings)

    private val uiTurnSeq = AtomicLong(1L)

    private val _mood = MutableStateFlow("idle")
    val mood: StateFlow<String> = _mood.asStateFlow()

    private val _stepLabel = MutableStateFlow("")
    val stepLabel: StateFlow<String> = _stepLabel.asStateFlow()

    private val _autoDeepActive = MutableStateFlow(false)
    val autoDeepActive: StateFlow<Boolean> = _autoDeepActive.asStateFlow()

    private val _latestScene = MutableStateFlow<Scene?>(null)
    val latestScene: StateFlow<Scene?> = _latestScene.asStateFlow()

    private val _halted = MutableStateFlow(false)
    val halted: StateFlow<Boolean> = _halted.asStateFlow()

    private val _pendingApprovals = MutableStateFlow<List<Approval>>(emptyList())
    val pendingApprovals: StateFlow<List<Approval>> = _pendingApprovals.asStateFlow()

    private val _workflowList = MutableStateFlow<List<WorkflowMacro>>(emptyList())
    val workflowList: StateFlow<List<WorkflowMacro>> = _workflowList.asStateFlow()

    private val _turns = MutableStateFlow<List<ChatTurnUi>>(emptyList())
    val turns: StateFlow<List<ChatTurnUi>> = _turns.asStateFlow()

    val assistant: Assistant = Assistant(
        db = db,
        guardian = guardian,
        memory = memory,
        work = work,
        reminders = reminders,
        chats = chats,
        settings = settings,
        cloudMind = cloudMind,
        cortex = cortex,
        hands = hands,
        clock = clock,
        onMood = { _mood.value = it; if (it == "idle") _stepLabel.value = "" },
        onStep = { _stepLabel.value = if (it.startsWith("智能路由")) it else "执行工具：$it" },
        onScene = { _latestScene.value = it },
        onStopRequested = { voice.stopAll() },
        onStateChanged = { refreshReactiveState() },
        onAutoDeep = { _autoDeepActive.value = it },
        localLlama = localLlama,
        voskStt = voskStt,
        sherpaStt = sherpaStt
    )

    val voice: AndroidVoiceEngine = AndroidVoiceEngine(
        context = app,
        secrets = secrets,
        settings = settings,
        usage = usage,
        onTranscriptReady = { heard ->
            assistant.ask(heard, via = "voice")
        },
        onVoiceTurn = { fromOwner, text, scene ->
            appendTurn(fromOwner, text, scene)
            refreshReactiveState()
        },
        liveToolsProvider = { run ->
            ToolRegistry.build(
                assistant = assistant,
                memory = memory,
                work = work,
                reminders = reminders,
                chats = chats,
                settings = settings,
                hands = hands,
                clock = clock,
                trigger = "voice_live",
                lang = "zh",
                run = run,
                onShowScene = { sc ->
                    _latestScene.value = sc
                    appendTurn(false, "已更新全息卡片", sc)
                },
                onApprovalRequested = { _, sc ->
                    _latestScene.value = sc
                    refreshReactiveState()
                }
            )
        },
        voskStt = voskStt,
        sherpaStt = sherpaStt
    )

    init {
        val hydrated = runCatching {
            assistant.loadRecentUiTurns(25).map {
                ChatTurnUi(uiTurnSeq.getAndIncrement(), it.fromOwner, it.text)
            }
        }.getOrDefault(emptyList())
        _turns.value = hydrated
        refreshReactiveState()
        runCatching { DailyBackupWorker.schedule(app) }
        // Non-blocking background preload of offline STT models if already installed on device.
        runCatching { voskStt.loadModel() }
        runCatching { sherpaStt.loadModel() }
    }

    fun appendTurn(
        fromOwner: Boolean,
        text: String,
        scene: Scene? = null,
        deep: Boolean = false,
        answeredBy: String = "",
        originalPrompt: String = ""
    ) {
        if (text.isBlank() && scene == null) return
        _turns.update { list ->
            (list + ChatTurnUi(uiTurnSeq.getAndIncrement(), fromOwner, text, scene, deep, answeredBy, originalPrompt)).takeLast(80)
        }
    }

    fun refreshReactiveState() {
        _halted.value = guardian.isHalted
        _pendingApprovals.value = runCatching { guardian.pending() }.getOrDefault(emptyList())
        _workflowList.value = runCatching { workflows.all() }.getOrDefault(emptyList())
    }

    fun triggerEmergencyStop(how: String) {
        guardian.emergencyStop(how)
        voice.stopAll()
        refreshReactiveState()
        appendTurn(false, "🛑 已触发紧急停止（来源：$how），所有写操作已冻结。")
    }

    fun resumeFromStop() {
        guardian.resume(Origin.OWNER)
        refreshReactiveState()
        appendTurn(false, "紧急停止已解除，ITACHI 恢复工作。")
    }

    fun release() {
        try {
            voice.release()
        } catch (_: Throwable) {
        }
        try {
            sherpaStt.release()
        } catch (_: Throwable) {
        }
        try {
            voskStt.release()
        } catch (_: Throwable) {
        }
    }
}

class ItachiApp : Application() {
    lateinit var container: ItachiContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = ItachiContainer(this)
    }

    override fun onTerminate() {
        if (::container.isInitialized) {
            try {
                container.release()
            } catch (_: Throwable) {
            }
        }
        super.onTerminate()
    }
}
