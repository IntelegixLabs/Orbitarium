package com.orbitarium.ui.copilot

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.orbitarium.copilot.ChatItem
import com.orbitarium.engine.Activity
import com.orbitarium.engine.Actor
import com.orbitarium.engine.ProposalInfo
import com.orbitarium.ui.orrery.components.GlassCard
import com.orbitarium.ui.theme.OrbitPalette
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Chip
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.design.Text

/** Mission Copilot: chat, tool rail, the pending plan and the shared You/Copilot action log. */
@Composable
fun CopilotPanel(
    state: CopilotUiState,
    onAsk: (String) -> Unit,
    onStop: () -> Unit,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassCard(modifier = modifier, padding = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Mission Copilot", style = PicoTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Text(state.chat.brainLabel, color = OrbitPalette.Muted, fontSize = 12.sp)
        }
        if (state.held) {
            Spacer(Modifier.height(6.dp))
            StatusPill("⏸  Time held for the Copilot", OrbitPalette.Accent)
        }
        state.pendingLaunchIn?.let {
            Spacer(Modifier.height(6.dp))
            StatusPill("Launching in %.1f s".format(it), OrbitPalette.Gold)
        }
        Spacer(Modifier.height(10.dp))
        ToolRail(state.tools)
        Spacer(Modifier.height(10.dp))
        Transcript(state.chat.items, Modifier.weight(1f).fillMaxWidth())
        state.proposal?.let {
            Spacer(Modifier.height(8.dp))
            ProposalCard(it, onAccept, onReject)
        }
        Spacer(Modifier.height(8.dp))
        if (!state.chat.busy && state.chat.items.isEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (s in state.suggestions) Chip(label = { Text(s, fontSize = 13.sp) }, onClick = { onAsk(s) })
            }
            Spacer(Modifier.height(8.dp))
        }
        Composer(busy = state.chat.busy, onAsk = onAsk, onStop = onStop)
        Spacer(Modifier.height(10.dp))
        ActivityLog(state.activity)
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Box(
        Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 4.dp),
    ) { Text(text, color = color, fontSize = 12.sp) }
}

/** Every tool the app has registered; available ones are lit, the running one glows gold. */
@Composable
private fun ToolRail(tools: List<ToolChip>) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("Tools", color = OrbitPalette.Muted, fontSize = 11.sp)
        tools.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (t in row) {
                    val color =
                        when {
                            t.active -> OrbitPalette.Gold
                            t.available -> OrbitPalette.Accent
                            else -> Color.White.copy(alpha = 0.25f)
                        }
                    Row(
                        Modifier
                            .weight(1f)
                            .background(color.copy(alpha = if (t.active) 0.22f else 0.07f), RoundedCornerShape(8.dp))
                            .border(1.dp, color.copy(alpha = if (t.active) 0.9f else 0.25f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                            .semantics {
                                contentDescription = "${t.name}: " + if (t.active) "running" else if (t.available) "available" else "unavailable"
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(6.dp).background(color, CircleShape))
                        Spacer(Modifier.width(5.dp))
                        Text(t.name, color = color, fontSize = 10.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun Transcript(items: List<ChatItem>, modifier: Modifier) {
    val list = rememberLazyListState()
    LaunchedEffect(items.size, items.lastOrNull()) { if (items.isNotEmpty()) list.animateScrollToItem(items.size - 1) }
    LazyColumn(modifier = modifier.heightIn(min = 120.dp), state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(items, key = { it.id }) { item ->
            when (item) {
                is ChatItem.User ->
                    Row(Modifier.fillMaxWidth()) {
                        Spacer(Modifier.weight(0.15f))
                        Bubble(item.text, Color.White.copy(alpha = 0.12f), Modifier.weight(0.85f))
                    }
                is ChatItem.Agent -> Bubble(item.text, OrbitPalette.Accent.copy(alpha = 0.12f), Modifier.fillMaxWidth(0.9f))
                is ChatItem.ToolCall -> ToolLine(item)
                is ChatItem.Notice -> Text(item.text, color = OrbitPalette.Warning, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun Bubble(text: String, color: Color, modifier: Modifier) {
    Box(modifier.background(color, RoundedCornerShape(14.dp)).padding(10.dp)) { Text(text, fontSize = 14.sp) }
}

/** A tool call in the transcript: name and args, then the summary it returned. */
@Composable
private fun ToolLine(call: ChatItem.ToolCall) {
    val color = if (call.running) OrbitPalette.Gold else if (call.isError) OrbitPalette.Danger else OrbitPalette.Muted
    Column(Modifier.fillMaxWidth().padding(start = 6.dp)) {
        Text(
            (if (call.running) "⟳ " else "▸ ") + call.name + if (call.args.isNotEmpty()) "(${call.args})" else "",
            color = color,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 2,
        )
        call.summary?.let { Text(it, color = OrbitPalette.Muted, fontSize = 12.sp, maxLines = 3) }
    }
}

/** The agent's plan, waiting on the human. Accepting is the only way the agent's launch happens. */
@Composable
fun ProposalCard(p: ProposalInfo, onAccept: () -> Unit, onReject: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .background(OrbitPalette.Gold.copy(alpha = 0.10f), RoundedCornerShape(16.dp))
            .border(1.dp, OrbitPalette.Gold.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
            .padding(12.dp),
    ) {
        Text("Plan #${p.id}  ·  dotted gold path", color = OrbitPalette.Gold, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Text(p.spec.describe(), fontSize = 13.sp)
        Text(p.verdict, color = OrbitPalette.Success, fontSize = 12.sp)
        if (p.rationale.isNotBlank()) Text(p.rationale, color = OrbitPalette.Muted, fontSize = 12.sp, maxLines = 3)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onAccept, modifier = Modifier.semantics { contentDescription = "Accept plan ${p.id}" }) { Text("✓ Accept") }
            Button(onClick = onReject, modifier = Modifier.semantics { contentDescription = "Reject plan ${p.id}" }) { Text("✕ Reject") }
        }
    }
}

@Composable
private fun Composer(busy: Boolean, onAsk: (String) -> Unit, onStop: () -> Unit) {
    var text by remember { mutableStateOf("") }
    val send = {
        if (text.isNotBlank()) {
            onAsk(text)
            text = ""
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .weight(1f)
                .background(Color.White.copy(alpha = 0.08f), RoundedCornerShape(50))
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (text.isEmpty()) Text("Ask the Copilot…", color = OrbitPalette.Muted, fontSize = 14.sp)
            BasicTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                enabled = !busy,
                textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
                cursorBrush = SolidColor(OrbitPalette.Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Message the Copilot" },
            )
        }
        Spacer(Modifier.width(8.dp))
        if (busy) Button(onClick = onStop) { Text("Stop") } else Button(onClick = { send() }) { Text("Send") }
    }
}

/** Shared action log: every change to the instrument, tagged with who made it. */
@Composable
private fun ActivityLog(activity: List<Activity>) {
    Text("Activity", color = OrbitPalette.Muted, fontSize = 11.sp)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (a in activity.takeLast(5)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val color = if (a.actor == Actor.AGENT) OrbitPalette.Gold else OrbitPalette.Accent
                Box(
                    Modifier.width(64.dp).background(color.copy(alpha = 0.18f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
                ) { Text(a.actor.label, color = color, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                Spacer(Modifier.width(6.dp))
                Text(a.text, fontSize = 12.sp, maxLines = 1)
            }
        }
    }
}
