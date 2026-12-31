package com.itachi.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itachi.android.ItachiContainer
import com.itachi.android.core.Origin
import com.itachi.android.core.mind.Scene
import com.itachi.android.core.mind.ScenePart
import com.itachi.android.core.sound.CueSynth
import com.itachi.android.service.VoiceMode
import com.itachi.android.ui.components.HolographicSceneCard
import com.itachi.android.ui.components.OculusIris
import com.itachi.android.ui.theme.ItachiColors
import kotlinx.coroutines.launch

@Composable
fun CockpitScreen(
    container: ItachiContainer,
    onRequestMicPermission: () -> Unit,
    onLaunchSystemSpeech: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val voiceState by container.voice.state.collectAsState()
    val mood by container.mood.collectAsState()
    val stepLabel by container.stepLabel.collectAsState()
    val autoDeepActive by container.autoDeepActive.collectAsState()
    val llamaState by container.localLlama.state.collectAsState()
    val turns by container.turns.collectAsState()
    val halted by container.halted.collectAsState()
    val pendingApprovals by container.pendingApprovals.collectAsState()
    val workflowList by container.workflowList.collectAsState()
    val overlayRunning by com.itachi.android.hands.FloatingCockpitService.runningFlow.collectAsState()
    val routingPolicy by container.cortex.policy.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    var inputText by remember { mutableStateOf("") }
    var deepFocus by remember { mutableStateOf(false) }
    var showMacroDialog by remember { mutableStateOf(false) }
    var showOverlayPermDialog by remember { mutableStateOf(false) }
    var macroName by remember { mutableStateOf("") }
    var macroCmd by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val effectiveDeepFocus = deepFocus || autoDeepActive

    LaunchedEffect(turns.size) {
        if (turns.isNotEmpty()) listState.animateScrollToItem(turns.lastIndex)
    }

    fun sendCommand(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        inputText = ""
        container.appendTurn(fromOwner = true, text = clean)
        scope.launch {
            val reply = container.assistant.ask(clean, via = "typed", deepRequested = deepFocus)
            CueSynth.playAsync(if (reply.ok) CueSynth.Cue.DONE else CueSynth.Cue.WARN)
            container.appendTurn(
                fromOwner = false,
                text = reply.text,
                scene = reply.scene,
                deep = reply.deep,
                answeredBy = reply.answeredBy,
                originalPrompt = clean
            )
        }
    }

    fun retryWithCloud(prompt: String) {
        val clean = prompt.trim()
        if (clean.isBlank()) return
        scope.launch {
            val reply = container.assistant.ask(
                text = clean,
                via = "retry_cloud",
                deepRequested = true,
                overridePolicy = com.itachi.android.core.mind.RoutingPolicy.CLOUD_FIRST
            )
            CueSynth.playAsync(if (reply.ok) CueSynth.Cue.DONE else CueSynth.Cue.WARN)
            container.appendTurn(
                fromOwner = false,
                text = reply.text,
                scene = reply.scene,
                deep = reply.deep,
                answeredBy = reply.answeredBy,
                originalPrompt = clean
            )
        }
    }

    fun handleVoiceTap() {
        if (!container.voice.hasMicPermission()) {
            onRequestMicPermission()
            return
        }
        CueSynth.playAsync(CueSynth.Cue.WAKE)
        container.voice.toggleListening(onSystemSpeechFallback = onLaunchSystemSpeech)
    }

    val effectiveVoiceMode = when {
        mood == "thinking" -> VoiceMode.THINKING
        else -> voiceState.mode
    }

    if (showOverlayPermDialog) {
        AlertDialog(
            onDismissRequest = { showOverlayPermDialog = false },
            containerColor = ItachiColors.GlassCard,
            title = { Text("需要懸浮窗權限", color = ItachiColors.IceText, fontSize = 16.sp) },
            text = {
                Text(
                    "啟用「懸浮之眼」需允許 ITACHI 顯示在其他應用程式上層，授權後切至其他 App 即可短按語音、長按展開全介面、拖曳自動貼邊。",
                    color = ItachiColors.MutedText,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showOverlayPermDialog = false
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${context.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                }) { Text("前往授權", color = ItachiColors.CyanBright) }
            },
            dismissButton = {
                TextButton(onClick = { showOverlayPermDialog = false }) {
                    Text("取消", color = ItachiColors.MutedText)
                }
            }
        )
    }

    if (showMacroDialog) {
        AlertDialog(
            onDismissRequest = { showMacroDialog = false },
            containerColor = ItachiColors.GlassCard,
            title = { Text("添加自定义快捷指令宏", color = ItachiColors.IceText, fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = macroName,
                        onValueChange = { macroName = it },
                        label = { Text("按钮名称（如：早间简报）") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = macroCmd,
                        onValueChange = { macroCmd = it },
                        label = { Text("对应指令（如：今日计划）") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    runCatching { container.workflows.save(macroName, macroCmd, Origin.OWNER) }
                    container.refreshReactiveState()
                    macroName = ""
                    macroCmd = ""
                    showMacroDialog = false
                }) { Text("保存", color = ItachiColors.CyanBright) }
            },
            dismissButton = {
                TextButton(onClick = { showMacroDialog = false }) { Text("取消", color = ItachiColors.MutedText) }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ItachiColors.Obsidian)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // Top status bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("ITACHI 驾驶舱", color = ItachiColors.IceText, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(
                    when {
                        halted -> "紧急停止已激活"
                        stepLabel.isNotBlank() -> stepLabel
                        voiceState.caption.isNotBlank() -> voiceState.caption.take(40)
                        llamaState.loadedModelId.isNotBlank() -> "${voiceState.engineLabel} · 端侧离线运行中"
                        else -> "${voiceState.engineLabel} · ${if (effectiveDeepFocus) "金色深焦推理" else "智能路由就绪"}"
                    },
                    color = when {
                        halted -> ItachiColors.AlertRed
                        autoDeepActive -> ItachiColors.DeepGold
                        llamaState.loadedModelId.isNotBlank() && voiceState.caption.isBlank() && stepLabel.isBlank() -> ItachiColors.GoodGreen
                        else -> ItachiColors.MutedText
                    },
                    fontSize = 11.sp
                )
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(
                    onClick = {
                        val next = routingPolicy.next()
                        container.cortex.setPolicy(next)
                        android.widget.Toast.makeText(
                            context,
                            "AI 主控模式：${next.displayName}",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    },
                    label = { Text(routingPolicy.shortLabel, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = when (routingPolicy) {
                            com.itachi.android.core.mind.RoutingPolicy.CLOUD_FIRST -> ItachiColors.DeepGold.copy(alpha = 0.24f)
                            com.itachi.android.core.mind.RoutingPolicy.LOCAL_FIRST -> ItachiColors.GoodGreen.copy(alpha = 0.22f)
                            com.itachi.android.core.mind.RoutingPolicy.LOCAL_ONLY -> ItachiColors.GlassSurface
                            com.itachi.android.core.mind.RoutingPolicy.AUTO_SMART -> ItachiColors.Cyan.copy(alpha = 0.22f)
                        },
                        labelColor = when (routingPolicy) {
                            com.itachi.android.core.mind.RoutingPolicy.CLOUD_FIRST -> ItachiColors.DeepGold
                            com.itachi.android.core.mind.RoutingPolicy.LOCAL_FIRST -> ItachiColors.GoodGreen
                            com.itachi.android.core.mind.RoutingPolicy.LOCAL_ONLY -> ItachiColors.IceText
                            com.itachi.android.core.mind.RoutingPolicy.AUTO_SMART -> ItachiColors.CyanBright
                        }
                    )
                )
                AssistChip(
                    onClick = {
                        if (!android.provider.Settings.canDrawOverlays(context)) {
                            showOverlayPermDialog = true
                        } else if (overlayRunning) {
                            com.itachi.android.hands.FloatingCockpitService.stop(context)
                        } else {
                            val started = com.itachi.android.hands.FloatingCockpitService.start(context, initiallyVisible = false)
                            if (started) {
                                android.widget.Toast.makeText(
                                    context,
                                    "懸浮之眼已啟動，切至其他 App 時自動浮現",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    label = { Text(if (overlayRunning) "懸浮中" else "懸浮眼", fontSize = 11.sp) },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = if (overlayRunning) ItachiColors.Cyan.copy(alpha = 0.25f) else ItachiColors.GlassCard,
                        labelColor = if (overlayRunning) ItachiColors.CyanBright else ItachiColors.MutedText
                    )
                )
                AssistChip(
                    onClick = { deepFocus = !deepFocus },
                    label = { Text(if (deepFocus) "深焦" else "自动", fontSize = 11.sp) },
                    leadingIcon = { Icon(Icons.Default.AutoAwesome, null, Modifier.size(14.dp)) },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = if (effectiveDeepFocus) ItachiColors.DeepGold.copy(alpha = 0.22f) else ItachiColors.GlassCard,
                        labelColor = if (effectiveDeepFocus) ItachiColors.DeepGold else ItachiColors.CyanBright,
                        leadingIconContentColor = if (effectiveDeepFocus) ItachiColors.DeepGold else ItachiColors.CyanBright
                    )
                )
                AssistChip(
                    onClick = {
                        if (halted) {
                            container.resumeFromStop()
                        } else {
                            container.triggerEmergencyStop("cockpit_button")
                            CueSynth.playAsync(CueSynth.Cue.ERROR)
                        }
                    },
                    label = { Text(if (halted) "恢复" else "急停", fontSize = 11.sp) },
                    leadingIcon = {
                        Icon(
                            if (halted) Icons.Default.PlayArrow else Icons.Default.PanTool,
                            null,
                            Modifier.size(14.dp)
                        )
                    },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = if (halted) ItachiColors.GoodGreen.copy(alpha = 0.2f) else ItachiColors.AlertRed.copy(alpha = 0.22f),
                        labelColor = if (halted) ItachiColors.GoodGreen else ItachiColors.AlertRed,
                        leadingIconContentColor = if (halted) ItachiColors.GoodGreen else ItachiColors.AlertRed
                    )
                )
            }
        }

        // Holographic Oculus Eye centerpiece
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            OculusIris(
                mode = effectiveVoiceMode,
                deepFocus = effectiveDeepFocus,
                halted = halted,
                voiceLevel = voiceState.level,
                size = 136.dp,
                onClick = { handleVoiceTap() }
            )
        }

        // Reactive Guardian approvals banner (live-synced across typed, Voice, and Gemini Live)
        pendingApprovals.forEach { apr ->
            HolographicSceneCard(
                scene = Scene("approval", listOf(ScenePart.Ask(apr.id, "${apr.summary}？", apr.reason))),
                onApprove = { id ->
                    scope.launch {
                        val res = container.assistant.decideApproval(id, yes = true, byVoice = false)
                        container.appendTurn(fromOwner = false, text = res.text, scene = res.scene)
                    }
                },
                onDecline = { id ->
                    scope.launch {
                        val res = container.assistant.decideApproval(id, yes = false, byVoice = false)
                        container.appendTurn(fromOwner = false, text = res.text, scene = res.scene)
                    }
                }
            )
            Spacer(Modifier.height(6.dp))
        }

        // Conversation & Holographic Scene Stream
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (turns.isEmpty()) {
                item {
                    HolographicSceneCard(
                        scene = Scene(
                            kind = "notice",
                            parts = listOf(
                                ScenePart.Headline("ITACHI ${com.itachi.android.BuildConfig.VERSION_NAME} 已就绪", "全本地安全架构 · llama.cpp 端侧引擎 · 零延迟智能路由"),
                                ScenePart.Notice("点击上方全息虹膜或右下麦克风即可语音对话。日常口令本机 <1ms 直达，复杂分析自动切换金色深焦模式。", "quiet")
                            )
                        )
                    )
                }
            }
            items(turns, key = { it.id }) { turn ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = if (turn.fromOwner) Alignment.End else Alignment.Start
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (turn.fromOwner) ItachiColors.Cyan.copy(alpha = 0.22f) else ItachiColors.GlassSurface,
                        border = BorderStroke(
                            1.dp,
                            when {
                                turn.fromOwner -> ItachiColors.Cyan.copy(alpha = 0.55f)
                                turn.deep -> ItachiColors.DeepGold.copy(alpha = 0.55f)
                                else -> ItachiColors.GlassBorder
                            }
                        )
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            if (!turn.fromOwner && turn.deep) {
                                Text(
                                    text = "✦ 深焦推理",
                                    color = ItachiColors.DeepGold,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(Modifier.height(2.dp))
                            }
                            Text(
                                text = turn.text,
                                color = ItachiColors.IceText,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                        }
                    }
                    if (!turn.fromOwner && turn.answeredBy.isNotBlank()) {
                        val isLocalSource = turn.answeredBy.startsWith("LOCAL:")
                        val sourceDisplay = formatSourceBadge(turn.answeredBy)
                        Row(
                            modifier = Modifier.padding(start = 6.dp, top = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = sourceDisplay,
                                color = if (isLocalSource) ItachiColors.GoodGreen.copy(alpha = 0.85f) else ItachiColors.CyanBright.copy(alpha = 0.85f),
                                fontSize = 10.sp
                            )
                            if (isLocalSource && turn.originalPrompt.isNotBlank() && container.cloudMind.isAvailable) {
                                Surface(
                                    onClick = { retryWithCloud(turn.originalPrompt) },
                                    shape = RoundedCornerShape(10.dp),
                                    color = ItachiColors.DeepGold.copy(alpha = 0.14f),
                                    border = BorderStroke(1.dp, ItachiColors.DeepGold.copy(alpha = 0.45f))
                                ) {
                                    Text(
                                        text = "改由雲端重答",
                                        color = ItachiColors.DeepGold,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                    if (turn.scene != null && turn.scene.kind != "notice") {
                        Spacer(Modifier.height(6.dp))
                        HolographicSceneCard(
                            scene = turn.scene,
                            onApprove = { id ->
                                scope.launch {
                                    val res = container.assistant.decideApproval(id, true, false)
                                    container.appendTurn(false, res.text, res.scene)
                                }
                            },
                            onDecline = { id ->
                                scope.launch {
                                    val res = container.assistant.decideApproval(id, false, false)
                                    container.appendTurn(false, res.text, res.scene)
                                }
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        // Innovation #5: Customizable Workflow Macro quick chips
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            workflowList.forEach { wf ->
                AssistChip(
                    onClick = {
                        container.workflows.recordRun(wf.name)
                        sendCommand(wf.command)
                    },
                    label = { Text(wf.name, fontSize = 12.sp) },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = ItachiColors.GlassSurface,
                        labelColor = ItachiColors.CyanBright
                    )
                )
            }
            AssistChip(
                onClick = { showMacroDialog = true },
                label = { Text("自定义宏", fontSize = 12.sp) },
                leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(14.dp)) },
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = ItachiColors.GlassCard,
                    labelColor = ItachiColors.DeepGold,
                    leadingIconContentColor = ItachiColors.DeepGold
                )
            )
        }

        Spacer(Modifier.height(6.dp))

        // Command bar + voice toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = inputText,
                onValueChange = { inputText = it },
                placeholder = { Text("输入指令或提问…", color = ItachiColors.MutedText, fontSize = 13.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = if (deepFocus) ItachiColors.DeepGold else ItachiColors.Cyan,
                    unfocusedBorderColor = ItachiColors.GlassBorder,
                    focusedTextColor = ItachiColors.IceText,
                    unfocusedTextColor = ItachiColors.IceText,
                    focusedContainerColor = ItachiColors.GlassSurface,
                    unfocusedContainerColor = ItachiColors.GlassSurface
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { sendCommand(inputText) })
            )
            Spacer(Modifier.width(6.dp))
            IconButton(
                onClick = {
                    if (inputText.isNotBlank()) {
                        sendCommand(inputText)
                    } else {
                        handleVoiceTap()
                    }
                },
                modifier = Modifier
                    .size(48.dp)
                    .background(
                        color = when {
                            inputText.isNotBlank() -> ItachiColors.Cyan
                            voiceState.mode == VoiceMode.LISTENING -> ItachiColors.AlertRed
                            else -> ItachiColors.GlassCard
                        },
                        shape = CircleShape
                    )
            ) {
                Icon(
                    imageVector = when {
                        inputText.isNotBlank() -> Icons.AutoMirrored.Filled.Send
                        voiceState.mode == VoiceMode.LISTENING -> Icons.Default.MicOff
                        else -> Icons.Default.Mic
                    },
                    contentDescription = "发送或语音",
                    tint = if (inputText.isNotBlank()) ItachiColors.Obsidian else ItachiColors.IceText
                )
            }
        }
    }
}

private fun formatSourceBadge(answeredBy: String): String {
    val clean = answeredBy.trim()
    return when {
        clean.startsWith("LOCAL:") -> {
            val raw = clean.removePrefix("LOCAL:").trim()
            val friendly = when {
                raw.contains("qwen", ignoreCase = true) && raw.contains("3b", ignoreCase = true) -> "Qwen 3B"
                raw.contains("qwen", ignoreCase = true) && raw.contains("1.5b", ignoreCase = true) -> "Qwen 1.5B"
                raw.contains("gemma", ignoreCase = true) -> "Gemma"
                raw.length > 26 -> raw.take(24) + "…"
                else -> raw
            }
            "端側 $friendly"
        }
        clean.startsWith("CLOUD:") -> {
            val raw = clean.removePrefix("CLOUD:").trim()
            val short = raw
                .replace("Hugging Face", "HF Router")
                .replace("Google Gemini", "Gemini")
            val trimmed = if (short.length > 34) short.take(32) + "…" else short
            "雲端 $trimmed"
        }
        else -> clean
    }
}
