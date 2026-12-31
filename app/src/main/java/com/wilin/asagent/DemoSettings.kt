package com.wilin.asagent

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun DemoSettings() {
    val accent = Color(0xFF78D8BC)
    var selected by remember { mutableStateOf(DemoScenario.FALLBACK) }
    var revision by remember { mutableIntStateOf(0) }
    val run = remember(selected, revision) { AgentDemo(selected) }
    var frame by remember(run) { mutableStateOf<DemoFrame?>(null) }
    var running by remember(run) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("模拟模型和工具 · 不联网，不打开外部应用，不写入个人记录。")
        DemoScenario.entries.forEach { scenario ->
            FilterChip(selected = selected == scenario, enabled = !running,
                onClick = { selected = scenario }, label = { Text(scenario.title) })
        }
        Text(selected.goal, fontWeight = FontWeight.SemiBold)
        val current = frame
        current?.events?.forEachIndexed { index, event ->
            Text("模拟 ${index + 1}  $event")
        }
        if (current != null) {
            Text(if (current.done) current.message else "待确认 · ${current.message}", color = accent)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (current?.done != true) {
                Button(enabled = !running, onClick = {
                    running = true
                    scope.launch {
                        try { frame = run.advance() } finally { running = false }
                    }
                }) { Text(if (current == null) "开始演示" else "确认模拟执行") }
            }
            if (current != null) {
                OutlinedButton(enabled = !running, onClick = { revision++ }) { Text("重置") }
            }
        }
        Text(when (selected) {
            DemoScenario.SEQUENCE -> "观察时间查询如何自动完成，以及外部动作如何逐次等待确认。"
            DemoScenario.FALLBACK -> "模拟地图不可用，观察模型如何根据工具结果提出备选动作。"
            DemoScenario.LOOP -> "模拟模型重复请求同一路线，检查第二次派发前能否停止。"
        })
    }
}
