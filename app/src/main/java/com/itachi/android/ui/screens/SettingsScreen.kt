package com.itachi.android.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.itachi.android.ItachiContainer
import com.itachi.android.core.Origin
import com.itachi.android.core.guardian.Autonomy
import com.itachi.android.hands.FloatingCockpitService
import com.itachi.android.service.AiProvider
import com.itachi.android.ui.theme.ItachiColors
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    container: ItachiContainer,
    onPickChatImportJson: () -> Unit,
    onExportSignedLedger: () -> Unit,
    onImportSherpaModel: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var section by remember { mutableIntStateOf(0) }
    val sections = listOf("AI 模型", "端侧 GGUF", "权限与悬浮窗", "安全账本")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ItachiColors.Obsidian)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("ITACHI 控制中心", color = ItachiColors.IceText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            sections.forEachIndexed { idx, label ->
                FilterChip(
                    selected = section == idx,
                    onClick = { section = idx },
                    label = { Text(label, fontSize = 12.sp) }
                )
            }
        }

        when (section) {
            0 -> AiProviderSettingsTab(container, scope, onImportSherpaModel)
            1 -> OfflineGgufSettingsTab(container, scope)
            2 -> PermissionsAndOverlayTab(container, context, onPickChatImportJson)
            3 -> AuditLedgerTab(container, onExportSignedLedger)
        }
    }
}

@Composable
private fun AiProviderSettingsTab(
    container: ItachiContainer,
    scope: kotlinx.coroutines.CoroutineScope,
    onImportSherpaModel: () -> Unit
) {
    var selectedId by remember { mutableStateOf(container.settings.get("cloud.provider", "gemini")) }
    val provider = AiProvider.of(selectedId) ?: AiProvider.all.first()
    var keyInput by remember(selectedId) { mutableStateOf("") } // Clears unsaved key when switching providers!
    var customUrl by remember { mutableStateOf(container.settings.get("cloud.url", "http://127.0.0.1:8080/v1")) }
    var modelInput by remember(selectedId) { mutableStateOf(container.cloudMind.modelFor(provider, deep = false)) }
    var deepModelInput by remember(selectedId) { mutableStateOf(container.cloudMind.deepModelFor(provider)) }
    var allowPrivate by remember { mutableStateOf(container.settings.flag("cloud.private", false)) }
    var geminiLiveOn by remember { mutableStateOf(container.settings.flag("voice.gemini_live", true)) }
    var autoDeepOn by remember { mutableStateOf(container.settings.flag("router.auto_deep", true)) }
    var statusMsg by remember { mutableStateOf("") }
    var discoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    val hasSavedKey = remember(selectedId, statusMsg) { container.secrets.has(provider.secretName) }
    val routingPolicy by container.cortex.policy.collectAsState()
    val cloudConfigured = remember(selectedId, statusMsg, customUrl) { container.cloudMind.isAvailable }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("AI 主控模式（雲端 / 本地調度權）", color = ItachiColors.CyanBright, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        com.itachi.android.core.mind.RoutingPolicy.entries.forEach { policy ->
                            FilterChip(
                                selected = routingPolicy == policy,
                                onClick = {
                                    container.cortex.setPolicy(policy)
                                    statusMsg = "AI 主控模式已切換為「${policy.displayName}」"
                                },
                                label = { Text(policy.displayName, fontSize = 12.sp) }
                            )
                        }
                    }
                    Text(
                        "目前模式：${routingPolicy.displayName} — ${routingPolicy.description}",
                        color = ItachiColors.IceText,
                        fontSize = 11.sp
                    )
                    if (!cloudConfigured && (
                            routingPolicy == com.itachi.android.core.mind.RoutingPolicy.CLOUD_FIRST ||
                                routingPolicy == com.itachi.android.core.mind.RoutingPolicy.AUTO_SMART
                            )
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = ItachiColors.DeepGold.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, ItachiColors.DeepGold.copy(alpha = 0.55f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "提示：尚未偵測到可用的雲端 API Key（目前選擇：${provider.name}）。請於下方填入 Hugging Face Router / Gemini / OpenAI API Key 並點擊「保存」，即可啟用雲端主控與複雜任務自動升級。",
                                color = ItachiColors.DeepGold,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                }
            }
        }

        item {
            Text("选择 AI 服务商（自带 Key / 本地服务）", color = ItachiColors.CyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AiProvider.all.forEach { p ->
                    FilterChip(
                        selected = selectedId == p.id,
                        onClick = {
                            selectedId = p.id
                            container.settings.set("cloud.provider", p.id, Origin.OWNER)
                            discoveredModels = emptyList()
                            statusMsg = "已切换至 ${p.name}"
                        },
                        label = { Text(p.name, fontSize = 12.sp) }
                    )
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(provider.name, color = ItachiColors.IceText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(provider.costHint, color = ItachiColors.MutedText, fontSize = 12.sp)

                    if (provider.id == "custom") {
                        OutlinedTextField(
                            value = customUrl,
                            onValueChange = { customUrl = it },
                            label = { Text("OpenAI 兼容地址 (https:// 或 http://127.0.0.1)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        label = { Text(if (hasSavedKey) "已硬件加密保存 Key（留空保持不变）" else "输入 API Key（AndroidKeyStore 加密）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it },
                        label = { Text("日常快速模型 (Fast)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = deepModelInput,
                        onValueChange = { deepModelInput = it },
                        label = { Text("深度推理模型 (Deep，可选，留空复用快速模型)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (provider.id == "custom") {
                                    container.settings.set("cloud.url", customUrl.trim(), Origin.OWNER)
                                }
                                if (keyInput.isNotBlank()) {
                                    container.secrets.set(provider.secretName, keyInput.trim())
                                    keyInput = ""
                                }
                                if (modelInput.isNotBlank()) {
                                    container.settings.set("cloud.model.${provider.id}", modelInput.trim(), Origin.OWNER)
                                }
                                container.settings.set("cloud.deep_model.${provider.id}", deepModelInput.trim(), Origin.OWNER)
                                container.settings.set("mind.cloud", "true", Origin.OWNER)
                                statusMsg = "配置已通过 AndroidKeyStore 加密保存。"
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.Cyan, contentColor = ItachiColors.Obsidian)
                        ) { Text("保存") }

                        OutlinedButton(onClick = {
                            scope.launch {
                                statusMsg = "正在拉取模型列表…"
                                runCatching { container.cloudMind.fetchModels(provider.id) }
                                    .onSuccess { res ->
                                        discoveredModels = res.models.take(25)
                                        if (!res.suggested.isNullOrBlank()) {
                                            modelInput = res.suggested
                                            container.settings.set("cloud.model.${provider.id}", res.suggested, Origin.OWNER)
                                        }
                                        statusMsg = "验证成功！共发现 ${res.models.size} 个支持对话的模型。"
                                    }
                                    .onFailure { statusMsg = "拉取失败：${it.message}" }
                            }
                        }) { Text("验证并拉取模型") }

                        OutlinedButton(onClick = {
                            scope.launch {
                                statusMsg = "正在测试工具调用…"
                                runCatching { container.cloudMind.smokeTest(provider.id) }
                                    .onSuccess { res ->
                                        statusMsg = "测试通过：${res.model} (${res.ms}ms)，工具调用=${if (res.supportsTools) "支持" else "不支持"}"
                                    }
                                    .onFailure { statusMsg = "测试失败：${it.message}" }
                            }
                        }) { Text("测试") }
                    }

                    if (statusMsg.isNotBlank()) {
                        Text(statusMsg, color = ItachiColors.DeepGold, fontSize = 12.sp)
                    }

                    if (discoveredModels.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            discoveredModels.forEach { m ->
                                FilterChip(
                                    selected = modelInput == m,
                                    onClick = {
                                        modelInput = m
                                        container.settings.set("cloud.model.${provider.id}", m, Origin.OWNER)
                                    },
                                    label = { Text(m, fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("零延迟本地决策路由 (自动深焦)", color = ItachiColors.IceText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("本机 <1ms 粘性决策：口语指令直达本机，日常对话走快速模型保护缓存，复杂对比/架构分析自动切换深焦（零额外网络延迟与内存占用）。", color = ItachiColors.MutedText, fontSize = 11.sp)
                        }
                        Switch(
                            checked = autoDeepOn,
                            onCheckedChange = {
                                autoDeepOn = it
                                container.settings.set("router.auto_deep", it.toString(), Origin.OWNER)
                            }
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("允许在线 AI 查看私密内容 (cloud.private)", color = ItachiColors.IceText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("默认关闭。关闭时本地任务、记忆、屏幕读取与私密用户输入均不会发往云端或 Gemini Live。", color = ItachiColors.MutedText, fontSize = 11.sp)
                        }
                        Switch(
                            checked = allowPrivate,
                            onCheckedChange = {
                                allowPrivate = it
                                container.settings.set("cloud.private", it.toString(), Origin.OWNER)
                            }
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(Modifier.weight(1f)) {
                            Text("优先使用 Gemini Live 原生实时语音", color = ItachiColors.IceText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("需已填写 Gemini Key；未填写或关闭时自动使用 Sherpa-ONNX、Vosk 或安卓原生语音识别与 TTS。", color = ItachiColors.MutedText, fontSize = 11.sp)
                        }
                        Switch(
                            checked = geminiLiveOn,
                            onCheckedChange = {
                                geminiLiveOn = it
                                container.settings.set("voice.gemini_live", it.toString(), Origin.OWNER)
                                container.voice.refreshEngineLabel()
                            }
                        )
                    }

                    var selectedSttProvider by remember {
                        mutableStateOf(container.voice.selectedSttProvider())
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("離線語音辨識引擎", color = ItachiColors.CyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "選擇預設語音辨識引擎（若所選離線模型尚未就緒，將自動安全降級至可用引擎）。",
                            color = ItachiColors.MutedText,
                            fontSize = 11.sp
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            com.itachi.android.service.SttProviderType.entries.forEach { sttType ->
                                FilterChip(
                                    selected = selectedSttProvider == sttType,
                                    onClick = {
                                        selectedSttProvider = sttType
                                        container.settings.set(
                                            com.itachi.android.service.AndroidVoiceEngine.SETTING_STT_PROVIDER,
                                            sttType.id,
                                            Origin.OWNER
                                        )
                                        container.voice.refreshEngineLabel()
                                    },
                                    label = { Text(sttType.label, fontSize = 11.sp) }
                                )
                            }
                        }
                    }

                    val sherpaStatus by container.sherpaStt.status.collectAsState()
                    val sherpaDlState by container.sherpaStt.downloadState.collectAsState()
                    val sherpaModels by container.sherpaStt.installedModels.collectAsState()
                    val sherpaSelectedId by container.sherpaStt.selectedModelId.collectAsState()
                    val sherpaReady = sherpaStatus.state == com.itachi.android.service.SherpaSttState.READY ||
                        sherpaStatus.state == com.itachi.android.service.SherpaSttState.LISTENING
                    val sherpaLoading = sherpaStatus.state == com.itachi.android.service.SherpaSttState.LOADING

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Sherpa-ONNX 串流中文離線語音", color = ItachiColors.IceText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        when (val dl = sherpaDlState) {
                            is com.itachi.android.service.SherpaDownloadState.Downloading -> {
                                val dlMb = dl.downloadedBytes / (1024.0 * 1024.0)
                                val totalLabel = if (dl.totalBytes > 0L) {
                                    "%.1f MB".format(dl.totalBytes / (1024.0 * 1024.0))
                                } else {
                                    "~52 MB"
                                }
                                Text(
                                    "正在下載 Sherpa-ONNX 串流中文模型：${dl.progress}%（${"%.1f".format(dlMb)} / $totalLabel）",
                                    color = ItachiColors.CyanBright,
                                    fontSize = 11.sp
                                )
                                LinearProgressIndicator(
                                    progress = { (dl.progress / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = ItachiColors.Cyan
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {}, enabled = false) {
                                        Text("下載中 ${dl.progress}%", fontSize = 12.sp)
                                    }
                                    OutlinedButton(onClick = { container.sherpaStt.cancelDownload() }) {
                                        Text("取消下載", fontSize = 12.sp)
                                    }
                                }
                            }

                            is com.itachi.android.service.SherpaDownloadState.Extracting -> {
                                Text("正在安全解壓縮並初始化 Sherpa-ONNX 模型…", color = ItachiColors.DeepGold, fontSize = 11.sp)
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = ItachiColors.DeepGold
                                )
                            }

                            is com.itachi.android.service.SherpaDownloadState.Error -> {
                                Text(dl.message, color = ItachiColors.AlertRed, fontSize = 11.sp)
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { container.sherpaStt.downloadAndInstallModel() },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = ItachiColors.Cyan,
                                            contentColor = ItachiColors.Obsidian
                                        )
                                    ) { Text("重試下載", fontSize = 12.sp) }
                                    OutlinedButton(onClick = onImportSherpaModel) {
                                        Text("匯入 .tar.bz2 / .zip", fontSize = 12.sp)
                                    }
                                    OutlinedButton(
                                        onClick = { container.sherpaStt.loadModel() },
                                        enabled = !sherpaLoading
                                    ) { Text("重新檢查", fontSize = 12.sp) }
                                }
                            }

                            else -> {
                                if (sherpaLoading) {
                                    Text("正在初始化 Sherpa-ONNX 串流辨識器…", color = ItachiColors.DeepGold, fontSize = 11.sp)
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = ItachiColors.DeepGold
                                    )
                                } else {
                                    if (sherpaReady) {
                                        Text(
                                            "● Sherpa-ONNX 已就緒：${sherpaStatus.activeModelName}",
                                            color = ItachiColors.GoodGreen,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                    } else {
                                        Text(
                                            if (sherpaStatus.state == com.itachi.android.service.SherpaSttState.ERROR) {
                                                sherpaStatus.message
                                            } else {
                                                "支援 Paraformer / Zipformer 串流中文模型（放置於 files/sherpa-onnx/，或一鍵下載 / 匯入本機模型包）"
                                            },
                                            color = if (sherpaStatus.state == com.itachi.android.service.SherpaSttState.ERROR) ItachiColors.AlertRed else ItachiColors.MutedText,
                                            fontSize = 11.sp
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = { container.sherpaStt.downloadAndInstallModel() },
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = ItachiColors.Cyan,
                                                contentColor = ItachiColors.Obsidian
                                            )
                                        ) {
                                            Text(
                                                if (sherpaModels.isEmpty()) "一鍵下載串流中文 (~52 MB)" else "下載官方 Zipformer",
                                                fontSize = 12.sp
                                            )
                                        }
                                        OutlinedButton(onClick = onImportSherpaModel) {
                                            Text("匯入 .tar.bz2 / .zip", fontSize = 12.sp)
                                        }
                                        OutlinedButton(onClick = { container.sherpaStt.loadModel() }) {
                                            Text("重新檢查", fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }

                        if (sherpaModels.isNotEmpty()) {
                            sherpaModels.forEach { model ->
                                val isDefault = model.id == sherpaSelectedId ||
                                    (sherpaSelectedId.isBlank() && model.id == sherpaStatus.activeModelId)
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = ItachiColors.Obsidian.copy(alpha = 0.55f),
                                    border = BorderStroke(
                                        1.dp,
                                        if (isDefault) ItachiColors.GoodGreen.copy(alpha = 0.65f) else ItachiColors.GlassBorder
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    model.name,
                                                    color = ItachiColors.IceText,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                Text(
                                                    "${model.architecture.label} · ${"%.1f".format(model.sizeMb)} MB",
                                                    color = ItachiColors.MutedText,
                                                    fontSize = 11.sp
                                                )
                                            }
                                            if (isDefault) {
                                                Text(
                                                    "● 目前預設",
                                                    color = ItachiColors.GoodGreen,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (!isDefault) {
                                                Button(
                                                    onClick = {
                                                        container.sherpaStt.selectDefaultModel(model.id)
                                                        selectedSttProvider = com.itachi.android.service.SttProviderType.SHERPA_ONNX
                                                        container.settings.set(
                                                            com.itachi.android.service.AndroidVoiceEngine.SETTING_STT_PROVIDER,
                                                            com.itachi.android.service.SttProviderType.SHERPA_ONNX.id,
                                                            Origin.OWNER
                                                        )
                                                        container.voice.refreshEngineLabel()
                                                    },
                                                    colors = ButtonDefaults.buttonColors(
                                                        containerColor = ItachiColors.Cyan,
                                                        contentColor = ItachiColors.Obsidian
                                                    )
                                                ) { Text("設為預設", fontSize = 11.sp) }
                                            }
                                            OutlinedButton(
                                                onClick = { container.sherpaStt.deleteModel(model.id) }
                                            ) {
                                                Text("刪除", fontSize = 11.sp, color = ItachiColors.AlertRed)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val voskStatus by container.voskStt.status.collectAsState()
                    val voskDlState by container.voskStt.downloadState.collectAsState()
                    val voskReady = voskStatus.state == com.itachi.android.service.VoskSttState.READY ||
                        voskStatus.state == com.itachi.android.service.VoskSttState.LISTENING
                    val voskLoading = voskStatus.state == com.itachi.android.service.VoskSttState.LOADING

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Vosk 離線中文語音", color = ItachiColors.IceText, fontSize = 13.sp, fontWeight = FontWeight.Medium)

                        when (val dl = voskDlState) {
                            is com.itachi.android.service.VoskDownloadState.Downloading -> {
                                val dlMb = dl.downloadedBytes / (1024.0 * 1024.0)
                                val totalLabel = if (dl.totalBytes > 0L) {
                                    "%.1f MB".format(dl.totalBytes / (1024.0 * 1024.0))
                                } else {
                                    "~42 MB"
                                }
                                Text(
                                    "正在下載中文語音包：${dl.progress}%（${"%.1f".format(dlMb)} / $totalLabel）",
                                    color = ItachiColors.CyanBright,
                                    fontSize = 11.sp
                                )
                                LinearProgressIndicator(
                                    progress = { (dl.progress / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = ItachiColors.Cyan
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {},
                                        enabled = false
                                    ) {
                                        Text("下載中 ${dl.progress}%", fontSize = 12.sp)
                                    }
                                    OutlinedButton(onClick = { container.voskStt.cancelDownload() }) {
                                        Text("取消下載", fontSize = 12.sp)
                                    }
                                }
                            }

                            is com.itachi.android.service.VoskDownloadState.Extracting -> {
                                Text("正在解壓縮並初始化模型…", color = ItachiColors.DeepGold, fontSize = 11.sp)
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = ItachiColors.DeepGold
                                )
                            }

                            is com.itachi.android.service.VoskDownloadState.Error -> {
                                Text(dl.message, color = ItachiColors.AlertRed, fontSize = 11.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { container.voskStt.downloadAndInstallModel() },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = ItachiColors.Cyan,
                                            contentColor = ItachiColors.Obsidian
                                        )
                                    ) {
                                        Text("重試", fontSize = 12.sp)
                                    }
                                    OutlinedButton(
                                        onClick = { container.voskStt.loadModel() },
                                        enabled = !voskLoading
                                    ) {
                                        Text(if (voskLoading) "檢查中…" else "重新檢查模型", fontSize = 12.sp)
                                    }
                                }
                            }

                            else -> {
                                if (voskLoading) {
                                    Text("正在解壓縮並初始化模型…", color = ItachiColors.DeepGold, fontSize = 11.sp)
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = ItachiColors.DeepGold
                                    )
                                } else if (voskReady || dl is com.itachi.android.service.VoskDownloadState.Ready) {
                                    Text("● 離線中文語音已就緒", color = ItachiColors.GoodGreen, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = { container.voskStt.deleteModel() }) {
                                            Text("刪除模型釋放空間", fontSize = 12.sp)
                                        }
                                        OutlinedButton(onClick = { container.voskStt.loadModel() }) {
                                            Text("重新檢查模型", fontSize = 12.sp)
                                        }
                                    }
                                } else {
                                    Text(
                                        "未安裝模型（需放置於 files/vosk/vosk-model-small-cn-0.22，或點擊下方一鍵下載）",
                                        color = ItachiColors.MutedText,
                                        fontSize = 11.sp
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = { container.voskStt.downloadAndInstallModel() },
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = ItachiColors.Cyan,
                                                contentColor = ItachiColors.Obsidian
                                            )
                                        ) {
                                            Text("一鍵下載中文語音包 (~42 MB)", fontSize = 12.sp)
                                        }
                                        OutlinedButton(onClick = { container.voskStt.loadModel() }) {
                                            Text("重新檢查模型", fontSize = 12.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineGgufSettingsTab(container: ItachiContainer, scope: kotlinx.coroutines.CoroutineScope) {
    val hw = remember { container.offlineModels.hardwareInfo() }
    val progressMap by container.offlineModels.progress.collectAsState()
    val catalog by container.offlineModels.catalogState.collectAsState()
    val llamaState by container.localLlama.state.collectAsState()
    var verifyMsg by remember { mutableStateOf("") }
    var expectedSha by remember { mutableStateOf("") }
    var hfQuery by remember { mutableStateOf("") }
    var hfStatus by remember { mutableStateOf("") }
    var hfRepos by remember { mutableStateOf<List<com.itachi.android.service.HfRepoSummary>>(emptyList()) }
    var hfFiles by remember { mutableStateOf<List<com.itachi.android.service.HfGgufFile>>(emptyList()) }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(
                    1.dp,
                    if (llamaState.loadedModelId.isNotBlank()) ItachiColors.GoodGreen.copy(alpha = 0.7f) else ItachiColors.GlassBorder
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("设备端侧硬件与 llama.cpp 引擎", color = ItachiColors.CyanBright, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "引擎状态：${llamaState.status}",
                        color = if (llamaState.loadedModelId.isNotBlank()) ItachiColors.GoodGreen else ItachiColors.DeepGold,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        "总内存：${"%.1f".format(hw.totalRamGb)} GB · 可用内存：${"%.1f".format(hw.availableRamGb)} GB · 剩余存储：${"%.1f".format(hw.freeStorageGb)} GB",
                        color = ItachiColors.IceText,
                        fontSize = 12.sp
                    )
                    Text("Vulkan GPU：${if (hw.hasVulkan) "支持" else "未检测到"} · 建议档位：${hw.recommendedTier}", color = ItachiColors.MutedText, fontSize = 12.sp)
                    Text("启用本地 GGUF 后完全断网离线运行（100% 私密不离机），优先于云端 AI 执行。", color = ItachiColors.MutedText, fontSize = 11.sp)
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.DeepGold.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("🤗 Hugging Face 模型库直搜 (GGUF)", color = ItachiColors.DeepGold, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "搜索任意开源 GGUF 仓库或直接粘贴 owner/repo；受限模型会自动复用「AI 模型 → Hugging Face」中加密保存的 HF Token，并自动附带官方 LFS SHA-256 严格校验。",
                        color = ItachiColors.MutedText,
                        fontSize = 11.sp
                    )
                    OutlinedTextField(
                        value = hfQuery,
                        onValueChange = { hfQuery = it },
                        label = { Text("关键词或仓库名（如 Qwen2.5、Llama-3.2、DeepSeek）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    hfStatus = "正在搜索 Hugging Face Hub…"
                                    hfFiles = emptyList()
                                    runCatching { container.offlineModels.searchHuggingFaceGguf(hfQuery) }
                                        .onSuccess { list ->
                                            hfRepos = list
                                            hfStatus = if (list.isEmpty()) "未找到包含 GGUF 的仓库，换个关键词试试。" else "找到 ${list.size} 个热门 GGUF 仓库，点击下方任意仓库查看量化文件："
                                        }
                                        .onFailure { hfStatus = "搜索失败：${it.message}" }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.DeepGold, contentColor = ItachiColors.Obsidian)
                        ) { Text("搜寻 HF") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                hfStatus = "正在读取仓库 .gguf 文件列表…"
                                runCatching { container.offlineModels.listHuggingFaceGgufFiles(hfQuery) }
                                    .onSuccess { files ->
                                        hfFiles = files
                                        hfStatus = if (files.isEmpty()) "该仓库 main 分支下未找到 .gguf 文件。" else "共发现 ${files.size} 个 .gguf 文件，点击即可断点下载："
                                    }
                                    .onFailure { hfStatus = "读取失败：${it.message}" }
                            }
                        }) { Text("查仓库文件") }
                    }
                    if (hfStatus.isNotBlank()) {
                        Text(hfStatus, color = ItachiColors.CyanBright, fontSize = 11.sp)
                    }
                    if (hfRepos.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            hfRepos.forEach { repo ->
                                FilterChip(
                                    selected = hfQuery.trim().equals(repo.repoId, ignoreCase = true),
                                    onClick = {
                                        hfQuery = repo.repoId
                                        scope.launch {
                                            hfStatus = "正在读取 ${repo.repoId} 的 .gguf 文件…"
                                            runCatching { container.offlineModels.listHuggingFaceGgufFiles(repo.repoId) }
                                                .onSuccess { files ->
                                                    hfFiles = files
                                                    hfStatus = if (files.isEmpty()) "该仓库未找到 .gguf 文件。" else "${repo.repoId} 共 ${files.size} 个 .gguf 量化文件："
                                                }
                                                .onFailure { hfStatus = "读取失败：${it.message}" }
                                        }
                                    },
                                    label = { Text("${repo.repoId} (${repo.likes}★)", fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                    if (hfFiles.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            hfFiles.take(8).forEach { f ->
                                val mb = (f.sizeBytes / (1024L * 1024L)).coerceAtLeast(1L)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(f.path.substringAfterLast('/'), color = ItachiColors.IceText, fontSize = 12.sp)
                                        Text("${mb} MB${if (f.sha256 != null) " · 含官方 SHA-256" else ""}", color = ItachiColors.MutedText, fontSize = 10.sp)
                                    }
                                    OutlinedButton(onClick = {
                                        runCatching {
                                            val spec = container.offlineModels.registerHuggingFaceGguf(f)
                                            container.offlineModels.startDownload(spec) { msg -> verifyMsg = msg }
                                            hfStatus = "已加入端侧列表并开始下载：${spec.fileName}"
                                        }.onFailure { hfStatus = "导入失败：${it.message}" }
                                    }) { Text("下载", fontSize = 11.sp) }
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = expectedSha,
                onValueChange = { expectedSha = it },
                label = { Text("可选：填入官方预期 SHA-256 开启严格哈希比对") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (verifyMsg.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(verifyMsg, color = ItachiColors.DeepGold, fontSize = 12.sp)
            }
        }

        items(catalog, key = { it.id }) { spec ->
            val prog = progressMap[spec.id]
            val installed = container.offlineModels.isInstalled(spec)
            val isActive = llamaState.selectedModelId == spec.id
            val isLoaded = llamaState.loadedModelId == spec.id
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassSurface,
                border = BorderStroke(
                    1.dp,
                    when {
                        isLoaded -> ItachiColors.GoodGreen
                        installed -> ItachiColors.Cyan.copy(alpha = 0.6f)
                        else -> ItachiColors.GlassBorder
                    }
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(spec.name, color = ItachiColors.IceText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(
                            when {
                                isLoaded -> "运行中"
                                isActive -> "已设为默认"
                                installed -> "已安装"
                                else -> "${spec.expectedBytes / (1024 * 1024)} MB"
                            },
                            color = if (isLoaded || installed) ItachiColors.GoodGreen else ItachiColors.CyanBright,
                            fontSize = 12.sp
                        )
                    }
                    Text(spec.description, color = ItachiColors.MutedText, fontSize = 12.sp)
                    if (prog != null) {
                        Text(prog.status, color = ItachiColors.DeepGold, fontSize = 11.sp)
                        if (prog.active && prog.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { (prog.downloadedBytes.toFloat() / prog.totalBytes.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (!installed) {
                            Button(
                                enabled = prog?.active != true,
                                onClick = {
                                    container.offlineModels.startDownload(spec, expectedSha.ifBlank { null }) { msg ->
                                        verifyMsg = msg
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.Cyan, contentColor = ItachiColors.Obsidian)
                            ) { Text(if (prog?.active == true) "后台下载中…" else "断点下载") }
                        } else {
                            if (isLoaded) {
                                OutlinedButton(
                                    enabled = !llamaState.loading,
                                    onClick = {
                                        scope.launch {
                                            container.localLlama.deactivateAndUnload()
                                            verifyMsg = "已卸载 ${spec.name} 并释放手机内存。"
                                        }
                                    }
                                ) { Text("卸载释放内存", color = ItachiColors.DeepGold) }
                            } else {
                                Button(
                                    enabled = !llamaState.loading,
                                    onClick = {
                                        scope.launch {
                                            verifyMsg = "正在加载 ${spec.name} 到本地推理引擎…"
                                            val res = container.localLlama.activateModel(spec)
                                            verifyMsg = res.fold(
                                                onSuccess = { "✅ $it" },
                                                onFailure = { "❌ ${it.message}" }
                                            )
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.GoodGreen, contentColor = ItachiColors.Obsidian)
                                ) { Text(if (llamaState.loading && isActive) "载入内存中…" else "启用离线引擎") }
                            }
                            OutlinedButton(onClick = {
                                scope.launch {
                                    val (ok, msg) = container.offlineModels.verifyModel(spec, expectedSha.ifBlank { null })
                                    verifyMsg = (if (ok) "✅ " else "❌ ") + msg
                                }
                            }) { Text("校验 SHA-256") }
                            OutlinedButton(onClick = {
                                scope.launch {
                                    if (isActive || isLoaded) container.localLlama.deactivateAndUnload()
                                    container.offlineModels.delete(spec)
                                    verifyMsg = "已删除 ${spec.fileName}"
                                }
                            }) { Text("删除", color = ItachiColors.AlertRed) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionsAndOverlayTab(
    container: ItachiContainer,
    context: android.content.Context,
    onPickChatImportJson: () -> Unit
) {
    var autonomy by remember { mutableStateOf(container.guardian.mode) }
    val overlayRunning by FloatingCockpitService.runningFlow.collectAsState()
    var autoShowInBackground by remember { mutableStateOf(container.settings.flag("overlay.auto_background", false)) }
    var accReady by remember { mutableStateOf(container.hands.isAccessibilityReady()) }
    var canOverlay by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var chatCount by remember { mutableStateOf(container.chats.count()) }
    var showOverlayPermissionDialog by remember { mutableStateOf(false) }

    fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    // Pro Audit Fix: refresh live permission & import status whenever user returns from Android Settings!
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                accReady = container.hands.isAccessibilityReady()
                canOverlay = Settings.canDrawOverlays(context)
                chatCount = container.chats.count()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    if (showOverlayPermissionDialog) {
        AlertDialog(
            onDismissRequest = { showOverlayPermissionDialog = false },
            containerColor = ItachiColors.GlassCard,
            title = { Text("需要「顯示在其他應用程式上層」權限", color = ItachiColors.IceText, fontSize = 16.sp) },
            text = {
                Text(
                    "啟用「懸浮之眼（Floating Oculus Iris）」需要系統懸浮窗權限，授權後即可在其他 App 畫面上短按語音對話、長按展開全介面、拖曳自動貼邊。",
                    color = ItachiColors.MutedText,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showOverlayPermissionDialog = false
                        openOverlayPermissionSettings()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.Cyan, contentColor = ItachiColors.Obsidian)
                ) { Text("前往開啟權限") }
            },
            dismissButton = {
                TextButton(onClick = { showOverlayPermissionDialog = false }) {
                    Text("稍後再說", color = ItachiColors.MutedText)
                }
            }
        )
    }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Guardian 自主权限等级", color = ItachiColors.CyanBright, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Autonomy.entries.forEach { m ->
                            FilterChip(
                                selected = autonomy == m,
                                onClick = {
                                    autonomy = m
                                    container.settings.set("autonomy", m.name.lowercase(), Origin.OWNER)
                                },
                                label = {
                                    Text(
                                        when (m) {
                                            Autonomy.OBSERVER -> "观察者(全确认)"
                                            Autonomy.BALANCED -> "均衡(推荐)"
                                            Autonomy.AUTONOMOUS -> "自主"
                                        },
                                        fontSize = 11.sp
                                    )
                                }
                            )
                        }
                    }
                    Text("下拉状态栏也可添加「ITACHI 驾驶舱」快捷磁贴，无需常驻悬浮窗即可随时呼出。", color = ItachiColors.MutedText, fontSize = 11.sp)
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("无障碍跨应用读屏与操控", color = ItachiColors.IceText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "当前状态：${if (accReady) "✅ 已连接运行中（已屏蔽密码框、系统设置及金融/密码应用）" else "未启用（点击下方前往系统无障碍开启 ITACHI）"}",
                        color = if (accReady) ItachiColors.GoodGreen else ItachiColors.DeepGold,
                        fontSize = 12.sp
                    )
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }) { Text("打开系统无障碍设置") }
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(
                    1.dp,
                    if (overlayRunning) ItachiColors.Cyan.copy(alpha = 0.7f) else ItachiColors.GlassBorder
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("懸浮之眼（Floating Oculus Iris）", color = ItachiColors.CyanBright, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "懸浮窗權限：${if (canOverlay) "✅ 已授權" else "未授權"} · 服務狀態：${if (overlayRunning) "運行中（切出主介面自動浮現）" else "已關閉"}",
                        color = if (overlayRunning) ItachiColors.GoodGreen else ItachiColors.MutedText,
                        fontSize = 12.sp
                    )
                    Text(
                        "手勢操作：短按開始／結束語音傾聽 · 長按 (0.5s) 震動並展開全介面 · 拖曳放開自動貼邊記憶位置。",
                        color = ItachiColors.MutedText,
                        fontSize = 11.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val granted = Settings.canDrawOverlays(context)
                                canOverlay = granted
                                if (!granted) {
                                    showOverlayPermissionDialog = true
                                } else if (overlayRunning) {
                                    FloatingCockpitService.stop(context)
                                } else {
                                    val started = FloatingCockpitService.start(context, initiallyVisible = false)
                                    if (started) {
                                        android.widget.Toast.makeText(
                                            context,
                                            "懸浮之眼已啟動，切換至桌面或其他 App 時自動浮現",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (overlayRunning) ItachiColors.AlertRed else ItachiColors.Cyan,
                                contentColor = if (overlayRunning) Color.White else ItachiColors.Obsidian
                            )
                        ) { Text(if (overlayRunning) "關閉懸浮之眼" else "啟動懸浮之眼") }

                        if (!canOverlay) {
                            OutlinedButton(onClick = { showOverlayPermissionDialog = true }) {
                                Text("授予懸浮窗權限")
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("退到背景自動顯示懸浮之眼", color = ItachiColors.IceText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Text("離開主駕駛艙時自動喚出懸浮之眼；回到全螢幕介面時自動隱藏，不重疊兩層眼睛。", color = ItachiColors.MutedText, fontSize = 11.sp)
                        }
                        Switch(
                            checked = autoShowInBackground,
                            onCheckedChange = { enabled ->
                                if (enabled && !Settings.canDrawOverlays(context)) {
                                    canOverlay = false
                                    showOverlayPermissionDialog = true
                                } else {
                                    autoShowInBackground = enabled
                                    container.settings.set("overlay.auto_background", enabled.toString(), Origin.OWNER)
                                }
                            }
                        )
                    }
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("历史 AI 聊天记录导入", color = ItachiColors.IceText, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text("已导入 $chatCount 条对话（支持 ChatGPT / Claude / Gemini JSON，上限 10 MB 保护手机内存）。", color = ItachiColors.MutedText, fontSize = 12.sp)
                    OutlinedButton(onClick = onPickChatImportJson) { Text("选择 JSON 文件导入") }
                }
            }
        }
    }
}

@Composable
private fun AuditLedgerTab(
    container: ItachiContainer,
    onExportSignedLedger: () -> Unit
) {
    var verifyResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val entries = remember(verifyResult) { container.guardian.history(50) }
    val totalCount = remember(verifyResult) { container.guardian.ledgerCount() }

    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ItachiColors.GlassCard,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("防篡改审计账本 (AndroidKeyStore HMAC-SHA256)", color = ItachiColors.CyanBright, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text("总计 $totalCount 条只读追加记录（下方展示最近 50 条），已启用 WorkManager 每日 WAL 安全备份。", color = ItachiColors.MutedText, fontSize = 11.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val broken = container.guardian.verifyLedger()
                                val countNow = container.guardian.ledgerCount()
                                verifyResult = if (broken == null) {
                                    true to "✅ 账本全链校验通过（全部 $countNow 条记录完整无篡改）"
                                } else {
                                    false to "❌ 警告：第 #$broken 条账本哈希链断裂！"
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.Cyan, contentColor = ItachiColors.Obsidian)
                        ) { Text("校验完整性") }
                        OutlinedButton(onClick = onExportSignedLedger) {
                            Text("导出签名账本")
                        }
                    }
                    verifyResult?.let { (ok, msg) ->
                        Text(msg, color = if (ok) ItachiColors.GoodGreen else ItachiColors.AlertRed, fontSize = 12.sp)
                    }
                }
            }
        }

        items(entries, key = { it.seq }) { e ->
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = ItachiColors.GlassSurface,
                border = BorderStroke(1.dp, ItachiColors.GlassBorder.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("#${e.seq} ${e.capability} [${e.phase}]", color = ItachiColors.CyanBright, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text(e.origin.name, color = ItachiColors.MutedText, fontSize = 10.sp)
                    }
                    Text(e.objective, color = ItachiColors.IceText, fontSize = 12.sp)
                    Text("HMAC: ${e.hash.take(24)}…", color = ItachiColors.MutedText, fontSize = 10.sp)
                }
            }
        }

        item {
            Spacer(Modifier.height(8.dp))
            Text(
                "开源与合规声明：本安卓版基于 techgptoffical/ITACHI 0.9.0 (MIT License) 审核并安全重构移植，默认采用 MIT 开源许可的常规青蓝虹膜与金色十二线深焦图案（Deep Focus），不包含第三方版权角色素材。",
                color = ItachiColors.MutedText,
                fontSize = 11.sp
            )
        }
    }
}
