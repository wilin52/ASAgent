package com.wilin.asagent

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val feedbackColor = Color(0xFF78D8BC)

@Composable
internal fun FeedbackEditor(agent: AgentViewModel, task: AgentState) {
    val original = task.intent ?: return
    if (original !is AgentIntent.Navigate && original !is AgentIntent.Reminder &&
        original !is AgentIntent.Answer && original !is AgentIntent.Invalid) return
    val input = task.plan?.current ?: task.input
    if (input.isBlank() || input.length > 512 || parseWeChatMessage(input) != null) return
    val entries by agent.feedback.entries.collectAsStateWithLifecycle()
    val saved = entries.find { it.input == input }
    var editing by remember(task.id, input) { mutableStateOf(false) }
    TextButton(onClick = { editing = true }) {
        Text(if (saved == null) "评价或纠正识别结果" else "已保存反馈 · 修改", color = feedbackColor)
    }
    if (!editing) return
    val initial = saved?.expected ?: original
    val route = initial as? AgentIntent.Navigate
    val reminder = initial as? AgentIntent.Reminder
    var kind by remember { mutableStateOf(when (initial) {
        is AgentIntent.Navigate -> "导航"
        is AgentIntent.Reminder -> "提醒"
        is AgentIntent.Answer -> "回答"
        else -> ""
    }) }
    var place by remember { mutableStateOf(route?.destination.orEmpty()) }
    var mode by remember { mutableStateOf(route?.mode ?: TravelMode.DRIVE) }
    var content by remember { mutableStateOf(reminder?.task.orEmpty()) }
    var minutes by remember { mutableStateOf(reminder?.minutes?.toString().orEmpty()) }
    var included by remember { mutableStateOf(saved?.included ?: false) }
    val expected = when (kind) {
        "导航" -> place.trim().takeIf { it.isNotBlank() }?.let { AgentIntent.Navigate(it, mode) }
        "提醒" -> minutes.toLongOrNull()?.takeIf { it in 1L..9999L && content.isNotBlank() }
            ?.let { AgentIntent.Reminder(content.trim(), it) }
        "回答" -> AgentIntent.Answer("任意非空回答")
        else -> null
    }
    AlertDialog(onDismissRequest = { editing = false },
        title = { Text("这条指令应该如何处理？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(input)
                Text("本次识别 · ${original.feedbackLabel()}")
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("导航", "提醒", "回答").forEach { name ->
                        FilterChip(kind == name, { kind = name }, label = { Text(name) })
                    }
                }
                when (kind) {
                    "导航" -> {
                        OutlinedTextField(place, { place = it.take(128) }, label = { Text("目的地") })
                        TravelMode.entries.chunked(2).forEach { pair ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                pair.forEach { item ->
                                    FilterChip(mode == item, { mode = item }, label = { Text(item.label()) })
                                }
                            }
                        }
                    }
                    "提醒" -> {
                        OutlinedTextField(content, { content = it.take(512) }, label = { Text("提醒内容") })
                        OutlinedTextField(minutes, { minutes = it.filter(Char::isDigit).take(4) },
                            label = { Text("分钟数（1 至 9999）") })
                    }
                    "回答" -> Text("只评价是否应该回答，不评价答案内容。")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(included, { included = it })
                    Text("加入本地模型评测")
                }
                Text("保存原指令和识别标签到本机。勾选后，已安装模型和你选择的候选模型都可使用这条样例。保存不会执行动作。")
            }
        },
        confirmButton = {
            TextButton(enabled = expected != null, onClick = {
                expected?.let { agent.feedback.save(input, task.source, original, it, included) }
                editing = false
            }) {
                Text(if (expected?.feedbackLabel() == original.feedbackLabel()) "确认识别正确" else "保存纠错")
            }
        },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
}

@Composable
internal fun FeedbackSettings(agent: AgentViewModel) {
    val entries by agent.feedback.entries.collectAsStateWithLifecycle()
    val history by agent.history.collectAsStateWithLifecycle()
    val benchmark by agent.benchmarkState.collectAsStateWithLifecycle()
    var clear by remember { mutableStateOf(false) }
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var exportStatus by remember { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) {
            val selected = entries.filter { it.included }
            scope.launch {
                exportStatus = try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter().use { writer ->
                            selected.forEach { item ->
                                val row = JSONObject().put("id", item.id).put("input", item.input)
                                    .put("expected", item.expected.labelJson())
                                writer.write(row.toString())
                                writer.newLine()
                            }
                        }
                    }
                    "已导出 ${selected.size} 条样例"
                } catch (error: java.io.IOException) {
                    "写入失败，请选择可写入的位置"
                } catch (error: SecurityException) {
                    "没有文件写入权限"
                } catch (error: IllegalStateException) {
                    "无法打开输出文件"
                }
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("共 ${entries.size} 条 · 纠错 ${entries.count { it.corrected }} 条 · 参评 ${entries.count { it.included }} 条")
        Text("在主页结果卡片中评价识别。勾选的样例会加入下一轮本地评测。相同指令只保留最近一次反馈，最多 50 条。")
        if (benchmark.running) Text("本轮已锁定样例，结束后可更改。", color = feedbackColor)
        if (entries.any { it.included }) {
            Text("导出文件包含勾选的原指令和期望标签，请先检查地点与提醒内容。")
            OutlinedButton(onClick = { export.launch("asagent-feedback.jsonl") }) {
                Text("导出参评样例 JSONL", color = feedbackColor)
            }
        }
        if (exportStatus.isNotEmpty()) Text(exportStatus, color = feedbackColor)
        entries.forEach { entry ->
            HorizontalDivider()
            Text(entry.input, color = feedbackColor)
            Text("${entry.source} · ${entry.original}")
            if (entry.corrected) Text("更正为 ${entry.expected.feedbackLabel()}")
            val last = history.firstOrNull { entry.id in it.passed }
            if (last != null) {
                Text("最近参评 · ${last.model.take(12)} · ${if (last.passed[entry.id] == true) "通过" else "未通过"}")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(entry.included, { agent.feedback.include(entry.id, it) }, enabled = !benchmark.running)
                Text("加入评测", Modifier.weight(1f))
                TextButton(enabled = !benchmark.running, onClick = { agent.feedback.remove(entry.id) }) {
                    Text("删除", color = feedbackColor)
                }
            }
        }
        if (entries.isNotEmpty()) TextButton(enabled = !benchmark.running, onClick = { clear = true }) {
            Text("清空反馈", color = feedbackColor)
        }
        if (clear) AlertDialog(onDismissRequest = { clear = false },
            title = { Text("清空所有反馈和个人样例？") },
            text = { Text("运行日志和历史评测摘要分别管理。") },
            confirmButton = { TextButton(onClick = { agent.feedback.clear(); clear = false }) { Text("清空") } },
            dismissButton = { TextButton(onClick = { clear = false }) { Text("取消") } })
    }
}
