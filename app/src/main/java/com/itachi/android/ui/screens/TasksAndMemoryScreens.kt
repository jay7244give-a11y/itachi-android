package com.itachi.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itachi.android.ItachiContainer
import com.itachi.android.core.Certainty
import com.itachi.android.core.Origin
import com.itachi.android.core.mind.WhenParser
import com.itachi.android.core.planning.Phrase
import com.itachi.android.core.planning.Planner
import com.itachi.android.core.planning.Routine
import com.itachi.android.core.planning.Severity
import com.itachi.android.core.planning.TaskStatus
import com.itachi.android.core.planning.WorkTime
import com.itachi.android.ui.theme.ItachiColors

@Composable
fun TasksScreen(container: ItachiContainer) {
    var refreshKey by remember { mutableIntStateOf(0) }
    var newTitle by remember { mutableStateOf("") }

    val now = container.clock.nowMs()
    val routine = Routine.from(container.settings)
    val tasks = remember(refreshKey) { container.work.all(openOnly = true) }
    val plan = remember(refreshKey) { Planner.make(now, tasks, container.work.deps(), WorkTime(routine)) }
    val issues = remember(refreshKey) { Planner.inspectIssues(plan, container.memory) }
    val reminders = remember(refreshKey) { container.reminders.pending() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ItachiColors.Obsidian)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("确定性日程规划", color = ItachiColors.IceText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(
            "待办总计约 ${Phrase.length(plan.openMinutes)} · 今日排期 ${plan.blocks.size} 个时段 · 活跃提醒 ${reminders.size} 条",
            color = ItachiColors.MutedText,
            fontSize = 12.sp
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newTitle,
                onValueChange = { newTitle = it },
                placeholder = { Text("添加任务（支持时间，如：剪辑视频 明天17点）", fontSize = 12.sp, color = ItachiColors.MutedText) },
                singleLine = true,
                modifier = Modifier.weight(1f),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ItachiColors.Cyan,
                    unfocusedBorderColor = ItachiColors.GlassBorder,
                    focusedTextColor = ItachiColors.IceText,
                    unfocusedTextColor = ItachiColors.IceText
                )
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val raw = newTitle.trim()
                    if (raw.isNotBlank()) {
                        val p = WhenParser.parse(raw, container.clock.nowMs(), routine.end)
                        container.work.add(p.rest.ifBlank { raw }, dueMs = p.atMs)
                        newTitle = ""
                        refreshKey++
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.Cyan, contentColor = ItachiColors.Obsidian)
            ) {
                Icon(Icons.Default.Add, null)
            }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            if (issues.isNotEmpty()) {
                item {
                    Text("风险预警 (${issues.size})", color = ItachiColors.DeepGold, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                items(issues, key = { it.key }) { issue ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = ItachiColors.AlertRed.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, if (issue.severity == Severity.URGENT) ItachiColors.AlertRed else ItachiColors.DeepGold),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(issue.what, color = ItachiColors.IceText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text("${issue.why} ${issue.recommend}", color = ItachiColors.MutedText, fontSize = 12.sp)
                        }
                    }
                }
            }

            item {
                Text("任务列表 (${plan.outlooks.size})", color = ItachiColors.CyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            if (plan.outlooks.isEmpty()) {
                item {
                    Text("暂无待办任务，可通过上方输入框或驾驶舱语音添加。", color = ItachiColors.MutedText, fontSize = 13.sp)
                }
            }
            items(plan.outlooks, key = { it.task.id }) { o ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = ItachiColors.GlassCard,
                    border = BorderStroke(1.dp, if (o.isLate) ItachiColors.DeepGold else ItachiColors.GlassBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(o.task.title, color = ItachiColors.IceText, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            val dueTxt = o.task.due?.let { "截止 ${Phrase.day(it, now)}" } ?: "预计 ${Phrase.day(o.finishMs, now)}"
                            Text(
                                "${o.task.status.name} · ${o.task.estimate}m · $dueTxt${if (o.isLate) " · 预计逾期" else ""}",
                                color = if (o.isLate) ItachiColors.DeepGold else ItachiColors.MutedText,
                                fontSize = 11.sp
                            )
                        }
                        if (o.task.status != TaskStatus.DOING) {
                            IconButton(onClick = {
                                container.work.setStatus(o.task.id, TaskStatus.DOING)
                                refreshKey++
                            }) {
                                Icon(Icons.Default.PlayArrow, "开始", tint = ItachiColors.CyanBright)
                            }
                        }
                        IconButton(onClick = {
                            container.work.setStatus(o.task.id, TaskStatus.DONE)
                            refreshKey++
                        }) {
                            Icon(Icons.Default.CheckCircle, "完成", tint = ItachiColors.GoodGreen)
                        }
                    }
                }
            }

            if (reminders.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(6.dp))
                    Text("待触发提醒 (${reminders.size})", color = ItachiColors.CyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                items(reminders, key = { it.id }) { r ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = ItachiColors.GlassSurface,
                        border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(r.text, color = ItachiColors.IceText, fontSize = 13.sp)
                                Text("${Phrase.day(r.atMs, now)} ${Phrase.clock(r.atMs)}", color = ItachiColors.CyanBright, fontSize = 11.sp)
                            }
                            IconButton(onClick = {
                                container.reminders.cancel(r.id)
                                refreshKey++
                            }) {
                                Icon(Icons.Default.DeleteOutline, "取消提醒", tint = ItachiColors.MutedText)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MemoryScreen(container: ItachiContainer) {
    var refreshKey by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var quickFact by remember { mutableStateOf("") }

    val facts = remember(refreshKey, searchQuery) {
        if (searchQuery.isBlank()) container.memory.allFacts(80)
        else container.memory.search(searchQuery, 40)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ItachiColors.Obsidian)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("本地知识图谱记忆", color = ItachiColors.IceText, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("所有记忆保存在本机 SQLite；外部来源自动标记为 ASSUMED 且无法静默覆盖你的确认事实。", color = ItachiColors.MutedText, fontSize = 12.sp)

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("搜索记忆实体或关键词…", fontSize = 12.sp, color = ItachiColors.MutedText) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = ItachiColors.Cyan,
                unfocusedBorderColor = ItachiColors.GlassBorder,
                focusedTextColor = ItachiColors.IceText,
                unfocusedTextColor = ItachiColors.IceText
            )
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = quickFact,
                onValueChange = { quickFact = it },
                placeholder = { Text("快速记录一条个人事实…", fontSize = 12.sp, color = ItachiColors.MutedText) },
                singleLine = true,
                modifier = Modifier.weight(1f),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ItachiColors.Cyan,
                    unfocusedBorderColor = ItachiColors.GlassBorder,
                    focusedTextColor = ItachiColors.IceText,
                    unfocusedTextColor = ItachiColors.IceText
                )
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val v = quickFact.trim()
                    if (v.isNotBlank() && !com.itachi.android.core.SecretGuard.looksLikeSecret(v)) {
                        val owner = container.memory.find("Owner") ?: container.memory.entity("person", "Owner")
                        container.memory.learn(
                            owner.id,
                            com.itachi.android.core.Ids.newId("note"),
                            v,
                            Certainty.CONFIRMED,
                            1.0,
                            Origin.OWNER,
                            "owner manual entry"
                        )
                        quickFact = ""
                        refreshKey++
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.Cyan, contentColor = ItachiColors.Obsidian)
            ) { Text("保存") }
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            if (facts.isEmpty()) {
                item { Text("暂无保存的记忆记录。", color = ItachiColors.MutedText, fontSize = 13.sp) }
            }
            items(facts, key = { it.second.id }) { (entity, fact) ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = ItachiColors.GlassCard,
                    border = BorderStroke(1.dp, ItachiColors.GlassBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("${entity.name} · ${fact.key}", color = ItachiColors.CyanBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    fact.certainty.name,
                                    color = when (fact.certainty) {
                                        Certainty.CONFIRMED -> ItachiColors.GoodGreen
                                        Certainty.PROPOSED -> ItachiColors.DeepGold
                                        else -> ItachiColors.MutedText
                                    },
                                    fontSize = 10.sp
                                )
                            }
                            Spacer(Modifier.height(3.dp))
                            Text(fact.value, color = ItachiColors.IceText, fontSize = 13.sp)
                            Text("来源：${fact.source}", color = ItachiColors.MutedText, fontSize = 10.sp)
                        }
                        IconButton(onClick = {
                            container.memory.forget(fact.id, Origin.OWNER)
                            refreshKey++
                        }) {
                            Icon(Icons.Default.DeleteOutline, "遗忘", tint = ItachiColors.AlertRed)
                        }
                    }
                }
            }
        }
    }
}
