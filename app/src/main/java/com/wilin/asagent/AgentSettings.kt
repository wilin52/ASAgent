package com.wilin.asagent

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val accent = Color(0xFF78D8BC)

@Composable
internal fun MemorySettings(agent: AgentViewModel) {
    val prefs by agent.preferences.collectAsStateWithLifecycle()
    var alias by remember { mutableStateOf("") }
    var place by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("启用导航记忆", Modifier.weight(1f))
            Switch(checked = prefs.enabled, onCheckedChange = { agent.savePreferences(prefs.copy(enabled = it)) })
        }
        Text("只保存你在这里设置的偏好。打开高德后 10 分钟内可说“改成步行”。暂停会清除近期路线，保留已保存的设置。")
        val embedding by agent.embeddings.state.collectAsStateWithLifecycle()
        val measuring by agent.measuringEmbedding.collectAsStateWithLifecycle()
        val report by agent.embeddingReport.collectAsStateWithLifecycle()
        val benchmark by agent.benchmarkState.collectAsStateWithLifecycle()
        val task by agent.state.collectAsStateWithLifecycle()
        val ready = !measuring && !benchmark.running && task.canBenchmark
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            if (it != null) agent.configureEmbedding(it)
        }
        Text("地点检索 · $embedding", color = accent)
        Text("可选导入可信的中文 GGUF 句向量模型（最多 512 MiB）。仅在本机计算，未导入时使用内置概念和字词匹配。")
        Row {
            OutlinedButton(enabled = ready, onClick = { picker.launch(arrayOf("*/*")) }) { Text("导入向量模型") }
            TextButton(enabled = ready, onClick = { agent.configureEmbedding(null) }) { Text("移除模型") }
        }
        OutlinedButton(enabled = ready, onClick = { agent.configureEmbedding(null, download = true) }) {
            Text("下载并替换为 BGE 中文 Q8 · 26.5 MB")
        }
        Text("含固定集、90 条扩展、366 条跨类别和 80 条独立验证样例，不读取个人地点。功耗对照约 20 秒，请保持前台、亮度稳定，建议拔掉充电线。")
        Row {
            OutlinedButton(enabled = ready, onClick = { agent.measureEmbedding(false) }) { Text("召回评测") }
            TextButton(enabled = ready, onClick = { agent.measureEmbedding(true) }) { Text("召回与功耗实测") }
        }
        OutlinedButton(enabled = ready, onClick = { agent.measureEmbedding(true, rounds = 3) }) {
            Text("三轮断电功耗对比 · 约 75 秒")
        }
        val single by agent.embeddings.singleThread.collectAsStateWithLifecycle()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("日常地点向量使用单线程", Modifier.weight(1f))
            Switch(single, onCheckedChange = agent.embeddings::setSingleThread, enabled = ready)
        }
        OutlinedButton(enabled = ready, onClick = {
            agent.measureEmbedding(true, rounds = 3, compareThreads = true)
        }) { Text("单线程与双线程对照 · 约 450 秒") }
        val threshold by agent.embeddings.threshold.collectAsStateWithLifecycle()
        Text("描述性查询阈值 $threshold · 短地名向量门槛至少 0.75，校准后结合地点用途排序。校准只使用内置样例，按模型保存。")
        Row {
            OutlinedButton(enabled = ready, onClick = { agent.measureEmbedding(false, true) }) { Text("校准并应用") }
            TextButton(enabled = ready, onClick = agent::resetThreshold) { Text("恢复默认") }
        }
        if (measuring) TextButton(onClick = agent::stopExperiment) { Text("取消操作") }
        if (report.isNotEmpty()) {
            Text(report, color = accent)
            Text("R@1 / R@3 表示前 1 / 3 项命中率。原始正值通常为充入。反向电流仅在电量计下降且量级一致时用于低置信度估算。电源轨和电池反映设备状态，不能直接归因于应用。")
        }
        Text("默认出行方式", color = accent)
        Text("指令中明确指定的方式优先。")
        val modes = listOf(null) + TravelMode.entries
        modes.chunked(3).forEach { group ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                group.forEach { mode ->
                    FilterChip(selected = mode == prefs.mode,
                        onClick = { agent.savePreferences(prefs.copy(mode = mode)) },
                        label = { Text(mode?.label() ?: "不指定", color = if (mode == prefs.mode) Color.Black else Color.White) },
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = accent))
                }
            }
        }
        Text("地点别名", color = accent)
        Text("精确别名直接导航。近义词或部分名称会先展示候选，例如保存“公司”后说“去上班的地方”。")
        Text("例如把“公司”设为“兴东地铁站”，再说“去公司”。实际地点将交给高德。")
        prefs.places.forEach { (name, destination) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$name · $destination", Modifier.weight(1f))
                TextButton(onClick = { alias = name; place = destination }) { Text("编辑", color = accent) }
                TextButton(onClick = {
                    agent.savePreferences(prefs.copy(places = prefs.places - name))
                    if (alias.trim() == name) { alias = ""; place = "" }
                }) { Text("删除", color = accent) }
            }
        }
        val colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White,
            focusedLabelColor = accent, unfocusedLabelColor = Color.LightGray)
        OutlinedTextField(alias, { alias = it.take(24) }, Modifier.fillMaxWidth(),
            label = { Text("别名") }, singleLine = true, colors = colors)
        OutlinedTextField(place, { place = it.take(128) }, Modifier.fillMaxWidth(),
            label = { Text("实际地点") }, singleLine = true, colors = colors)
        Button(enabled = alias.isNotBlank() && place.isNotBlank(), onClick = {
            agent.savePreferences(prefs.copy(places = prefs.places + (alias.trim() to place.trim())))
            alias = ""
            place = ""
        }) { Text(if (alias.trim() in prefs.places) "更新地点" else "保存地点") }
        TextButton(onClick = { confirmClear = true }) { Text("清空导航记忆", color = accent) }
        if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
            title = { Text("清空地点、出行偏好和近期路线？") },
            text = { Text("已提交的任务和运行日志仍会保留。") },
            confirmButton = { TextButton(onClick = {
                agent.savePreferences(Preferences(enabled = prefs.enabled))
                alias = ""
                place = ""
                confirmClear = false
            }) { Text("清空") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } })
    }
}

@Composable
internal fun EvaluationSettings(agent: AgentViewModel) {
    val metrics by agent.metrics.collectAsStateWithLifecycle()
    val rows by agent.replayRows.collectAsStateWithLifecycle()
    val benchmark by agent.benchmarkState.collectAsStateWithLifecycle()
    val measuring by agent.measuringEmbedding.collectAsStateWithLifecycle()
    val history by agent.history.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) agent.runBenchmark(uri)
    }
    val samples by agent.performance.collectAsStateWithLifecycle()
    val task by agent.state.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("本次会话", color = accent)
        Text("解析 ${metrics.requests} 次 · 无效或失败 ${metrics.invalid} 次")
        if (metrics.requests > 0) Text("平均解析耗时 ${metrics.totalMs / metrics.requests} ms")
        metrics.counts.forEach { (source, count) -> Text("${source.label}  $count 次") }
        Text("工具受理 ${metrics.accepted} / ${metrics.tools} 次")
        Text("含手动操作。已启动外部应用或已登记提醒计为受理，最终结果需在目标应用确认。")
        HorizontalDivider()
        val power by PowerOptimizer.state.collectAsStateWithLifecycle()
        val feedback by agent.feedback.entries.collectAsStateWithLifecycle()
        Text("日常本地推理 · 最近 50 次", color = accent)
        Text(power)
        Text("常规空闲 120 秒卸载，省电或低电量时缩短至 15 秒，高热时推理结束即释放。")
        Text(samples.summary())
        Text("PSS 为推理结束时的进程内存。热状态 0 至 6，数值越高表示系统热压力越大。")
        HorizontalDivider()
        Text("真实模型评测 · 本机 GGUF", color = accent)
        Text("下次评测包含 ${feedback.count { it.included }} 条个人样例，可在“反馈与纠错”调整。")
        Text("每条样例重新加载本地模型，会清除当前模型的对话缓存。可能耗时、发热，期间暂停新指令。不会请求云端或执行工具。")
        if (measuring) {
            Text("向量模型操作进行中，完成后可运行生成模型评测。")
        } else if (benchmark.running) {
            Button(enabled = !benchmark.stopping, onClick = agent::stopBenchmark) { Text("停止评测") }
        } else {
            Button(enabled = task.canBenchmark, onClick = { agent.runBenchmark() }) { Text("评测已安装的 Qwen3") }
            OutlinedButton(enabled = task.canBenchmark, onClick = { picker.launch(arrayOf("*/*")) }) {
                Text("选择候选 GGUF 并评测", color = accent)
            }
            Text("候选文件临时复制到应用缓存，请预留足够空间。不会替换已安装的模型。")
        }
        if (benchmark.message.isNotEmpty()) Text(benchmark.message)
        val results = benchmark.rows
        if (results.isNotEmpty()) {
            Text("有效输出 ${results.count { it.valid }}/${results.size} · 动作正确 ${results.count { it.correctAction }}/${results.size} · 通过 ${results.count { it.passed }}/${results.size}", color = accent)
            Text(results.mapNotNull { it.sample }.summary())
            results.forEach { row ->
                Text((if (row.passed) "通过" else "失败") + " · " + row.input +
                    (row.sample?.let { " · ${it.elapsedMs} ms" } ?: ""))
                if (!row.passed) Text("预期 ${row.expected}\n实际 ${row.actual}", color = Color(0xFFFFAB91))
            }
        }
        HorizontalDivider()
        if (history.isNotEmpty()) {
            BenchmarkComparison(history)
            HorizontalDivider()
        }
        Text("离线回放", color = accent)
        Text("用固定指令、模拟模型响应和示例偏好检查路由与参数。不会调用真实模型、联网或打开应用。")
        Row {
            Button(onClick = agent::replay) { Text("运行回放") }
            TextButton(enabled = !benchmark.running && !measuring, onClick = agent::resetMetrics) { Text("清空统计、结果和历史", color = accent) }
        }
        if (rows.isNotEmpty()) Text("通过 ${rows.count { it.passed }} / ${rows.size} 项", color = accent)
        rows.forEach { row ->
            Text((if (row.passed) "通过" else "失败") + " · " + row.input)
            if (!row.passed) Text("预期 ${row.expected}\n实际 ${row.actual}", color = Color(0xFFFFAB91))
        }
    }
}

@Composable
private fun BenchmarkComparison(history: List<BenchmarkRun>) {
    val latest = history.first()
    val compatible = history.drop(1).filter { latest.comparable(it) }
    var base by remember(history) {
        mutableStateOf(compatible.firstOrNull { it.model != latest.model } ?: compatible.firstOrNull())
    }
    fun label(run: BenchmarkRun): String {
        val time = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date(run.time))
        return "$time · ${run.model.take(12)} · ${run.score}/${run.passed.size}"
    }
    Text("模型版本对比 · ${latest.dataset}", color = accent)
    Text("最新   ${label(latest)}")
    if (compatible.isEmpty()) Text("暂无同一评测协议的历史结果。再完成一次评测即可比较。")
    base?.let { previous ->
        Text("基线   ${label(previous)}")
        Text(if (previous.model == latest.model) "相同模型复测" else "不同模型版本", color = accent)
        Text(latest.comparison(previous))
    }
    var expanded by remember { mutableStateOf(false) }
    if (history.size > 1) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) "收起历史" else "查看历史并切换基线", color = accent)
        }
        if (expanded) history.drop(1).forEach { item ->
            if (latest.comparable(item)) {
                TextButton(onClick = { base = item; expanded = false }) { Text(label(item), color = accent) }
            } else Text("${label(item)} · 协议不同")
        }
    }
}


@Composable
internal fun ContextSettings(provider: ContextProvider) {
    var enabled by remember { mutableStateOf(provider.locationEnabled) }
    var snapshot by remember { mutableStateOf<Situation?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    fun change(value: Boolean) {
        snapshot = null
        provider.locationEnabled = value
        enabled = value
        refresh++
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { change(it) }
    LaunchedEffect(refresh) { snapshot = provider.capture() }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("任务开始时读取设备状态。可直接问“现在几点”“还剩多少电”“我在哪里”。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("允许读取粗略位置", Modifier.weight(1f))
            Switch(enabled, onCheckedChange = {
                if (it) permission.launch(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                else change(false)
            })
        }
        Text("只使用最近 10 分钟的系统缓存。没有近期速度时无法判断移动状态。不会主动定位或把设备快照发送给模型。")
        snapshot?.let { s ->
            Text(s.time, color = accent)
            Text(s.network.label + when (s.metered) {
                true -> " · 按流量计费"
                false -> " · 非计费"
                null -> ""
            })
            Text(s.battery + " · " + s.power.reason)
            Text(s.location)
            Text(s.motion)
        }
        OutlinedButton(onClick = { refresh++ }) { Text("刷新状态") }
    }
}

private fun milliseconds(us: Long) = "%.2f ms".format(us / 1000.0)

@Composable
internal fun TraceSettings(trace: TraceManager) {
    val history by trace.history.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("仅保留最近 40 次任务。处理耗时扣除用户确认和步骤间等待，进行中的阶段结束后才计入。")
        OutlinedButton(onClick = trace::clearCompleted) { Text("清除已结束记录") }
        if (history.isEmpty()) Text("提交一条指令后可在这里查看耗时。")
        val analysis = remember(history) { trace.analyze() }
        if (analysis.completed > 0) {
            Text("性能分析 · ${analysis.completed} 次 · 失败 ${analysis.failed} 次", color = accent)
            Text("不含取消、替换和进行中任务。样本较少时 P95 可能等于最大值。")
            with(analysis) {
                Text("端到端 P50 ${milliseconds(elapsed.p50)} · P95 ${milliseconds(elapsed.p95)}")
                Text("处理 P50 ${milliseconds(processing.p50)} · P95 ${milliseconds(processing.p95)}")
                Text("累计等待 ${milliseconds(waitUs)} · 最慢处理 ${milliseconds(processing.max)}")
                Text("最慢任务 ${slowest?.id}")
                largestStage?.let { (stage, times) ->
                    Text("累计耗时最高 · $stage · ${milliseconds(times.total)}", color = accent)
                    Text(hint(stage))
                }
                tailStage?.let { (stage, times) -> Text("阶段 P95 最高 · $stage · ${milliseconds(times.p95)}") }
                slowestSpan?.let { Text("最慢任务关键步骤 · 第${it.step}步 · ${it.stage} · ${milliseconds(it.durationUs)}") }
                Text("按累计处理时间排序", color = accent)
                stages.forEach { (name, times) ->
                    val percent = 100.0 * times.total / processing.total.coerceAtLeast(1)
                    Text("$name ×${times.count} · ${"%.1f".format(percent)}% · P95 ${milliseconds(times.p95)}")
                }
            }
        }
        history.forEach { task ->
            key(task.id, task.startedAt) {
                var expanded by remember { mutableStateOf(false) }
                val time = android.text.format.DateFormat.format("HH:mm:ss", task.startedAt)
                HorizontalDivider()
                Text("$time · ${task.outcome ?: task.active}", color = accent)
                Text("总计 ${milliseconds(task.elapsedUs)} · 处理 ${milliseconds(task.elapsedUs - task.waitUs)}")
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起明细" else "查看明细 · 等待 ${milliseconds(task.waitUs)}")
                }
                if (expanded) Text("任务编号 ${task.id}")
                if (expanded) task.spans.forEach { span ->
                    Row {
                        Text("第${span.step}步 · ${span.stage}", Modifier.weight(1f))
                        Text(milliseconds(span.durationUs))
                    }
                }
            }
        }
    }
}
