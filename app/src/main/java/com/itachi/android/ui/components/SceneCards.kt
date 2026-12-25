package com.itachi.android.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itachi.android.core.mind.Scene
import com.itachi.android.core.mind.ScenePart
import com.itachi.android.ui.theme.ItachiColors

@Composable
fun HolographicSceneCard(
    scene: Scene,
    onApprove: (String) -> Unit = {},
    onDecline: (String) -> Unit = {}
) {
    val borderColor = if (scene.kind == "approval") ItachiColors.DeepGold else ItachiColors.GlassBorder
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = ItachiColors.GlassCard.copy(alpha = 0.92f),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (part in scene.parts) {
                when (part) {
                    is ScenePart.Headline -> {
                        Text(part.title, color = ItachiColors.IceText, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        part.sub?.takeIf { it.isNotBlank() }?.let {
                            Text(it, color = ItachiColors.MutedText, fontSize = 13.sp)
                        }
                    }
                    is ScenePart.Facts -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (f in part.items) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(f.label, color = ItachiColors.CyanBright, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(0.38f))
                                    Spacer(Modifier.width(8.dp))
                                    Text(f.value, color = ItachiColors.IceText, fontSize = 13.sp, modifier = Modifier.weight(0.62f))
                                }
                            }
                        }
                    }
                    is ScenePart.Agenda -> {
                        part.title?.let {
                            Text(it, color = ItachiColors.CyanBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (item in part.items) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            item.title,
                                            color = if (item.tone == "warn") ItachiColors.DeepGold else ItachiColors.IceText,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        item.detail?.let {
                                            Text(it, color = ItachiColors.MutedText, fontSize = 11.sp)
                                        }
                                    }
                                    item.meta?.let {
                                        Spacer(Modifier.width(8.dp))
                                        Text(it, color = ItachiColors.CyanBright, fontSize = 11.sp)
                                    }
                                }
                                HorizontalDivider(color = ItachiColors.GlassBorder.copy(alpha = 0.2f))
                            }
                        }
                    }
                    is ScenePart.Comparison -> {
                        if (part.columns.isNotEmpty()) {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                part.columns.forEach { col ->
                                    Text(col, color = ItachiColors.CyanBright, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                }
                            }
                            HorizontalDivider(color = ItachiColors.GlassBorder)
                            part.rows.forEach { row ->
                                Row(modifier = Modifier.fillMaxWidth()) {
                                    part.columns.indices.forEach { idx ->
                                        Text(row.getOrElse(idx) { "" }, color = ItachiColors.IceText, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                    is ScenePart.Notice -> {
                        val color = when (part.tone) {
                            "warn" -> ItachiColors.DeepGold
                            "good" -> ItachiColors.GoodGreen
                            "quiet" -> ItachiColors.MutedText
                            else -> ItachiColors.IceText
                        }
                        Text(part.text, color = color, fontSize = 13.sp, lineHeight = 19.sp)
                    }
                    is ScenePart.Ask -> {
                        Text("需要审批确认", color = ItachiColors.DeepGold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(part.question, color = ItachiColors.IceText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(part.detail, color = ItachiColors.MutedText, fontSize = 12.sp)
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { onApprove(part.approvalId) },
                                colors = ButtonDefaults.buttonColors(containerColor = ItachiColors.GoodGreen, contentColor = ItachiColors.Obsidian),
                                modifier = Modifier.weight(1f)
                            ) { Text("批准执行", fontWeight = FontWeight.Bold) }
                            OutlinedButton(
                                onClick = { onDecline(part.approvalId) },
                                border = BorderStroke(1.dp, ItachiColors.AlertRed),
                                modifier = Modifier.weight(1f)
                            ) { Text("拒绝", color = ItachiColors.AlertRed) }
                        }
                    }
                    is ScenePart.Guide -> {
                        var selectedTab by remember(part.title) { mutableIntStateOf(0) }
                        Text(part.title, color = ItachiColors.IceText, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        part.summary?.let { Text(it, color = ItachiColors.MutedText, fontSize = 12.sp) }
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            part.tabs.forEachIndexed { idx, tab ->
                                FilterChip(
                                    selected = selectedTab == idx,
                                    onClick = { selectedTab = idx },
                                    label = { Text(tab.name, fontSize = 12.sp) }
                                )
                            }
                        }
                        part.tabs.getOrNull(selectedTab)?.cards?.forEach { card ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = ItachiColors.Obsidian.copy(alpha = 0.65f),
                                border = BorderStroke(1.dp, ItachiColors.GlassBorder.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(10.dp)) {
                                    Text(card.heading, color = ItachiColors.CyanBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                    Spacer(Modifier.height(3.dp))
                                    Text(card.body, color = ItachiColors.IceText, fontSize = 12.sp, lineHeight = 18.sp)
                                }
                            }
                        }
                    }
                }
            }
            scene.source?.let {
                Text("来源：$it", color = Color(0xFF6B85A3), fontSize = 10.sp)
            }
        }
    }
}
