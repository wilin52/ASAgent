package com.wilin.asagent

import androidx.core.content.edit
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wilin.asagent.ui.theme.ASAgentTheme

private val Ink = Color(0xFFE5ECE8)
private val Green = Color(0xFF78D8BC)
private val Muted = Color(0xFF9AA8A2)
private val Page = Color(0xFF101513)
private val Surface = Color(0xFF1A211F)

class MainActivity : ComponentActivity() {
    private val agent by viewModels<AgentViewModel>()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            PowerOptimizer.trim(applicationContext)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Retire the previous version's transient handoff, including any stale draft.
        getSharedPreferences("wechat_navigation", MODE_PRIVATE).edit { clear() }
        enableEdgeToEdge()
        val tool = AndroidTool(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                agent.state.collect { task ->
                    if (task.phase == Phase.READY) agent.executePending(task.id, tool)
                }
            }
        }
        setContent { ASAgentTheme { AssistantScreen(agent) } }
    }
}

@Composable
private fun AssistantScreen(agent: AgentViewModel) {
    val task by agent.state.collectAsStateWithLifecycle()
    val benchmark by agent.benchmarkState.collectAsStateWithLifecycle()
    val measuring by agent.measuringEmbedding.collectAsStateWithLifecycle()
    val busy = task.busy || task.restored || benchmark.running || measuring
    val inputBlocked = busy || task.planning || task.phase == Phase.APPROVE
    val utterance = task.input
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val configStore = remember { ModelConfigStore(context.applicationContext) }
    val providers = CloudProviders.endpoints.keys.toList()
    var selectedProvider by remember { mutableStateOf(providers.first()) }
    var modelName by remember { mutableStateOf("gpt-4.1-mini") }
    val endpoint = CloudProviders.endpoints[selectedProvider].orEmpty()
    var configuredKey by remember(selectedProvider) { mutableStateOf("") }
    var configMessage by remember { mutableStateOf("") }
    var settingsPage by remember { mutableStateOf("") }
    var selectedRun by remember { mutableStateOf<RunSession?>(null) }
    var logRefresh by remember { mutableIntStateOf(0) }
    BackHandler(enabled = settingsPage.isNotEmpty()) {
        settingsPage = if (settingsPage == "hub") "" else "hub"
    }
    var providerDialog by remember { mutableStateOf(false) }
    var modelDialog by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { selectedProvider = runCatching { configStore.getActiveProvider(providers.first()) }.getOrDefault(providers.first()) }
    val modelOptions = when (selectedProvider) {
        "Gemini" -> listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash")
        "DeepSeek" -> listOf("deepseek-chat", "deepseek-reasoner")
        "MiniMax" -> listOf("MiniMax-M2.5", "MiniMax-M2.1", "MiniMax-Text-01")
        else -> listOf("gpt-5-codex", "gpt-5", "gpt-4.1-mini")
    }
    LaunchedEffect(selectedProvider) {
        configuredKey = ""
        configMessage = ""
        if (endpoint.isEmpty()) {
            configMessage = "此服务商没有独立接口，请选择其他服务商"
            return@LaunchedEffect
        }
        val saved = runCatching { configStore.load(selectedProvider) }.getOrNull()
        if (saved != null) { modelName = saved.model; configuredKey = saved.apiKey }
        else {
            modelName = when (selectedProvider) { "Gemini" -> "gemini-2.5-flash"; "DeepSeek" -> "deepseek-chat"; "MiniMax" -> "MiniMax-M2.5"; else -> "gpt-4.1-mini" }
            configuredKey = ""
        }
    }
    var manualInstruction by remember { mutableStateOf("") }
    var reminderTask by remember { mutableStateOf("") }
    var reminderMinutes by remember { mutableStateOf("10") }
    var localModelInstalled by remember { mutableStateOf(LocalModelRuntime.isInstalled(context)) }
    var localDownloadProgress by remember { mutableStateOf("") }
    var localDownloading by remember { mutableStateOf(false) }
    var showSpeechDialog by remember { mutableStateOf(false) }
    var speechRecording by remember { mutableStateOf(false) }
    var speechLevel by remember { mutableFloatStateOf(0f) }
    var speechPartialText by remember { mutableStateOf("") }
    var speechAccumulatedText by remember { mutableStateOf("") }
    var speechStatus by remember { mutableStateOf("") }
    var speechSecondsLeft by remember { mutableIntStateOf(60) }
    var speechFinishRequested by remember { mutableStateOf(false) }
    var startSpeechRequested by remember { mutableStateOf(false) }
    var speechTimeoutJob by remember { mutableStateOf<Job?>(null) }
    val speechRecognizer = remember(context) {
        runCatching {
            if (SpeechRecognizer.isRecognitionAvailable(context)) SpeechRecognizer.createSpeechRecognizer(context) else null
        }.getOrNull()
    }
    var accessibilityOn by remember { mutableStateOf(WeChatNavigationService.accessibilityEnabled(context)) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(settingsPage) {
        if (settingsPage == "local-model") localModelInstalled = LocalModelRuntime.isInstalled(context)
    }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) accessibilityOn = WeChatNavigationService.accessibilityEnabled(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(task.id, task.phase) {
        if (task.phase == Phase.CONFIG) settingsPage = "models"
    }
    val handleSpeechText = rememberUpdatedState<(String?) -> Unit> { text ->
        agent.submit(text, selectedProvider)
    }
    fun submitManualInstruction() {
        val instruction = manualInstruction.trim()
        if (instruction.isBlank() || inputBlocked) return
        manualInstruction = ""
        handleSpeechText.value(instruction)
    }
    val speechListener = remember(speechRecognizer) {
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { speechStatus = "正在聆听…" }
            override fun onBeginningOfSpeech() { speechStatus = "正在聆听…" }
            override fun onRmsChanged(rmsdB: Float) {
                speechLevel = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() { speechStatus = "正在识别…" }
            override fun onError(error: Int) {
                speechLevel = 0f
                if (showSpeechDialog && speechRecording && !speechFinishRequested &&
                    (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH)
                ) {
                    speechStatus = "继续聆听…"
                    scope.launch {
                        delay(250)
                        if (showSpeechDialog && speechRecording && !speechFinishRequested) {
                            runCatching { speechRecognizer?.startListening(speechRequest()) }
                        }
                    }
                    return
                }
                speechTimeoutJob?.cancel()
                speechRecording = false
                if (showSpeechDialog) {
                    val errorText = when (error) {
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> "没有听清，请再说一次"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "语音识别网络暂不可用"
                        else -> "语音识别失败，请重试（$error）"
                    }
                    showSpeechDialog = false
                    agent.notice(errorText)
                }
            }
            override fun onResults(results: Bundle?) {
                speechLevel = 0f
                val recognized = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                if (recognized.isNotBlank()) {
                    speechAccumulatedText = listOf(speechAccumulatedText, recognized).filter(String::isNotBlank).joinToString("，")
                    speechPartialText = speechAccumulatedText
                }
                if (speechFinishRequested) {
                    speechTimeoutJob?.cancel()
                    speechRecording = false
                    showSpeechDialog = false
                    handleSpeechText.value(speechAccumulatedText.ifBlank { recognized }.ifBlank { null })
                } else if (showSpeechDialog && speechRecording) {
                    speechStatus = "继续聆听… ${speechSecondsLeft} 秒"
                    scope.launch {
                        delay(250)
                        if (showSpeechDialog && speechRecording && !speechFinishRequested) {
                            runCatching { speechRecognizer?.startListening(speechRequest()) }
                                .onFailure { speechStatus = "续听失败，请点完成" }
                        }
                    }
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                speechPartialText = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }
    }
    fun startSpeechCapture() {
        val recognizer = speechRecognizer
        if (recognizer == null) {
            showSpeechDialog = false
            agent.notice("此设备没有可用的语音识别服务")
            return
        }
        try {
            recognizer.setRecognitionListener(speechListener)
            speechPartialText = ""
            speechAccumulatedText = ""
            speechFinishRequested = false
            speechLevel = 0f
            speechSecondsLeft = 60
            speechStatus = "正在聆听… 最长 1 分钟"
            showSpeechDialog = true
            speechRecording = true
            recognizer.startListening(speechRequest())
            speechTimeoutJob?.cancel()
            speechTimeoutJob = scope.launch {
                for (seconds in 60 downTo 1) {
                    speechSecondsLeft = seconds
                    delay(1_000)
                }
                if (speechRecording && showSpeechDialog) {
                    speechStatus = "已到 1 分钟，正在整理识别结果…"
                    speechFinishRequested = true
                    recognizer.stopListening()
                }
            }
        } catch (_: Exception) {
            speechRecording = false
            showSpeechDialog = false
            agent.notice("无法启动录音，请检查麦克风权限和语音识别服务")
        }
    }
    fun cancelSpeechCapture() {
        speechTimeoutJob?.cancel()
        speechFinishRequested = true
        runCatching { speechRecognizer?.cancel() }
        speechRecording = false
        speechLevel = 0f
        showSpeechDialog = false
        agent.notice("已取消语音输入")
    }
    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startSpeechRequested = true else agent.notice("需要麦克风权限才能开始语音输入")
    }
    LaunchedEffect(startSpeechRequested) {
        if (startSpeechRequested) {
            startSpeechRequested = false
            startSpeechCapture()
        }
    }
    DisposableEffect(speechRecognizer) {
        onDispose {
            speechTimeoutJob?.cancel()
            speechRecognizer?.destroy()
        }
    }
    val apps = listOf(
        Triple("微信", "消息与联系人", "com.tencent.mm"),
        Triple("高德地图", "地点搜索与路线", "com.autonavi.minimap"),
        Triple("网易邮箱", "邮件搜索与草稿", "com.netease.mail"),
        Triple("Gmail", "邮件搜索与草稿", "com.google.android.gm")
    )
    if (settingsPage == "models") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { settingsPage = "hub" }, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)) { Text("‹ 设置", color = Green, fontSize = 16.sp) }
                Text("模型配置", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 8.dp))
            }
            Text("每个服务商独立保存模型、接口地址和密钥", color = Muted, modifier = Modifier.padding(top = 4.dp, bottom = 18.dp))
            Card(onClick = { providerDialog = true }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("模型厂商", color = Muted, fontSize = 12.sp); Text(selectedProvider, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
                    Text("选择  ▾", color = Green)
                }
            }
            Card(enabled = endpoint.isNotEmpty(), onClick = { modelDialog = true }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("当前模型", color = Muted, fontSize = 12.sp); Text(modelName, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
                    Text("更换  ▾", color = Green)
                }
            }
            OutlinedTextField(value = endpoint, onValueChange = {}, readOnly = true, label = { Text("API 地址（由厂商自动配置）") }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), singleLine = true)
            OutlinedTextField(value = configuredKey, onValueChange = { configuredKey = it }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 10.dp), singleLine = true)
            Button(enabled = endpoint.isNotEmpty(), onClick = {
                runCatching { configStore.save(ModelConfig(selectedProvider, modelName.trim(), endpoint.trim(), configuredKey.trim())) }
                    .onSuccess { configMessage = "$selectedProvider 配置已保存到加密数据库" }
                    .onFailure { configMessage = "保存失败：${it.message}" }
            }, modifier = Modifier.padding(top = 14.dp), colors = ButtonDefaults.buttonColors(containerColor = Green)) { Text("保存此服务商配置") }
            if (configMessage.isNotBlank()) Text(configMessage, color = Green, modifier = Modifier.padding(top = 8.dp))
            Text("仅使用列表中预设的服务商接口。模型是否可用取决于账户权限。", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp))
        }
        if (providerDialog) AlertDialog(onDismissRequest = { providerDialog = false }, title = { Text("选择模型厂商") }, text = { Column { providers.forEach { p -> TextButton(onClick = { selectedProvider = p; configStore.setActiveProvider(p); providerDialog = false }) { Text(p, color = if (p == selectedProvider) Green else Ink, fontSize = 16.sp) } } } }, confirmButton = { TextButton(onClick = { providerDialog = false }) { Text("关闭") } })
        if (modelDialog) AlertDialog(onDismissRequest = { modelDialog = false }, title = { Text("选择 $selectedProvider 模型") }, text = { Column { modelOptions.forEach { m -> TextButton(onClick = {
            modelName = m
            runCatching { configStore.save(ModelConfig(selectedProvider, m, endpoint, configuredKey)) }
                .onSuccess { configMessage = "$selectedProvider · $m 已保存" }
                .onFailure { configMessage = "保存失败：${it.message}" }
            modelDialog = false
        }) { Text(m, color = if (m == modelName) Green else Ink, fontSize = 15.sp) } } } }, confirmButton = { TextButton(onClick = { modelDialog = false }) { Text("关闭") } })
        return
    }
    if (settingsPage == "apps") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
            PageHeader("已连接的应用", "‹ 设置", { settingsPage = "hub" })
            Text("点按打开应用", color = Muted, modifier = Modifier.padding(top = 5.dp, bottom = 12.dp))
            if (task.intent is AgentIntent.OpenApp) Text(task.status, color = Muted)
            apps.forEach { (name, detail, pkg) ->
                Card(enabled = !inputBlocked, onClick = { agent.runShortcut(AgentIntent.OpenApp(name, pkg)) }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(name, color = Ink, fontWeight = FontWeight.SemiBold); Text(detail, color = Muted, fontSize = 12.sp) }
                        Text("打开  ›", color = Green)
                    }
                }
            }
        }
        return
    }
    if (settingsPage == "local-model") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
            PageHeader("本地小模型", "‹ 设置", { settingsPage = "hub" })
            Text("Qwen3 0.6B · Q4_K_M · 1024 tokens", color = Muted, modifier = Modifier.padding(top = 5.dp, bottom = 14.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(if (localModelInstalled) "模型已安装" else "尚未下载模型", color = Green, fontWeight = FontWeight.SemiBold)
                    Text(if (localModelInstalled) "约 450 MB · 保存在应用私有目录；卸载应用会删除模型。" else "首次下载约 450 MB。下载完成后，语音指令会先在手机本地解析。", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                    if (!localModelInstalled) Button(enabled = !localDownloading, onClick = {
                        localDownloading = true
                        localDownloadProgress = "准备下载…"
                        scope.launch {
                            runCatching {
                                LocalModelRuntime.download(context) { received, total ->
                                    val now = received / (1024 * 1024)
                                    val end = if (total > 0) " / ${total / (1024 * 1024)} MB" else " MB"
                                    localDownloadProgress = "已下载 $now$end"
                                }
                            }.onSuccess {
                                localModelInstalled = true
                                localDownloadProgress = "下载完成"
                                AgentDebugLog.add(context, "Qwen3-0.6B-Q4_K_M 模型已下载")
                            }.onFailure { localDownloadProgress = "下载失败：${it.message ?: "网络错误"}" }
                            localDownloading = false
                        }
                    }, colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.padding(top = 12.dp)) {
                        Text(if (localDownloading) "正在下载…" else "下载并启用本地模型", color = Color(0xFF00382D))
                    }
                    if (localDownloadProgress.isNotBlank()) Text(localDownloadProgress, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
            }
            Text("本地处理优先用于意图识别、导航方式和地点提取。无法可靠识别时才回退到已配置的云端模型；你也可以在待确认卡片点‘发送到云端’。", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 14.dp))
            Text("模型由 Hugging Face 下载，使用 Qwen3 0.6B 的 Q4_K_M GGUF 量化文件。低端手机可能响应较慢，首次加载模型也会花一些时间。", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
        }
        return
    }
    if (settingsPage == "reminders") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
            PageHeader("定时提醒", "‹ 设置", { settingsPage = "hub" })
            Text("到点通知你执行；不会后台操作其他 App", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    OutlinedTextField(value = reminderTask, onValueChange = { reminderTask = it }, label = { Text("提醒内容") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    OutlinedTextField(value = reminderMinutes, onValueChange = { reminderMinutes = it.filter(Char::isDigit).take(4) }, label = { Text("多少分钟后") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true)
                    val minutes = reminderMinutes.toLongOrNull()
                    Button(
                        enabled = !inputBlocked && reminderTask.isNotBlank() && minutes != null && minutes > 0,
                        onClick = { agent.runShortcut(AgentIntent.Reminder(reminderTask.trim(), minutes ?: return@Button)) },
                        colors = ButtonDefaults.buttonColors(containerColor = Green),
                        modifier = Modifier.padding(top = 10.dp)
                    ) { Text("设置提醒", color = Color(0xFF00382D)) }
                    if (task.intent is AgentIntent.Reminder) Text(task.status, color = Green, fontSize = 12.sp)
                }
            }
        }
        return
    }
    if (settingsPage in setOf("demo", "memory", "evaluation", "feedback", "context", "trace")) {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 8.dp)) {
            PageHeader(when (settingsPage) {
                "demo" -> "离线演示"
                "context" -> "情景感知"
                "trace" -> "链路耗时"
                "memory" -> "个性化记忆"
                "feedback" -> "反馈与纠错"
                else -> "Agent 评测"
            }, "‹ 设置") { settingsPage = "hub" }
            CompositionLocalProvider(LocalContentColor provides Ink) {
                when (settingsPage) {
                    "demo" -> DemoSettings()
                    "context" -> ContextSettings(agent.contextProvider)
                    "trace" -> TraceSettings(agent.trace)
                    "memory" -> MemorySettings(agent)
                    "feedback" -> FeedbackSettings(agent)
                    else -> EvaluationSettings(agent)
                }
            }
        }
        return
    }
    if (settingsPage == "hub") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
            PageHeader("设置", "‹ 主页", { settingsPage = "" })
            val adaptive by agent.adaptiveCloud.collectAsStateWithLifecycle()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("按需优先云端", color = Ink, modifier = Modifier.weight(1f))
                Switch(checked = adaptive, onCheckedChange = agent::setAdaptiveCloud)
            }
            Text("开启后，在非计费网络或计费状态未知时，复杂请求或省电、高热时的一般请求会优先发送给已配置的云端模型。关闭后仍保留本地失败时的云端回退。",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 16.dp))
            listOf(
                Triple("离线演示", "任务规划、失败重规划与循环拦截", "demo"),
                Triple("个性化记忆", "地点偏好、向量模型与功耗评测", "memory"),
                Triple("情景感知", "网络、电量与可选粗略位置", "context"),
                Triple("链路耗时", "P50、P95、阶段占比与慢任务", "trace"),
                Triple("反馈与纠错", "管理反馈和个人评测样例", "feedback"),
                Triple("Agent 评测", "任务统计与离线回放", "evaluation"),
                Triple("模型与 API", "厂商、模型和密钥", "models"), Triple("本地小模型", "Qwen3 0.6B · Q4 · 本地优先识别", "local-model"), Triple("可连接的应用", "微信、高德、网易邮箱、Gmail", "apps"), Triple("定时提醒", "管理提醒任务", "reminders")).forEach { (title, detail, page) ->
                Card(onClick = { settingsPage = page }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                    Row(Modifier.fillMaxWidth().padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { Text(title, color = Ink, fontWeight = FontWeight.SemiBold); Text(detail, color = Muted, fontSize = 12.sp) }
                        Text("›", color = Green, fontSize = 24.sp)
                    }
                }
            }
            OutlinedButton(onClick = { settingsPage = "logs" }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) { Text("运行日志", color = Green) }
        }
        return
    }
    if (settingsPage == "logs") {
        val sessions = remember(logRefresh) { AgentDebugLog.sessions(context) }
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp)) {
            TextButton(onClick = { if (selectedRun != null) selectedRun = null else settingsPage = "hub" }, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (selectedRun == null) "‹ 设置" else "‹ 运行记录", color = Green, fontSize = 16.sp) }
            Text(selectedRun?.title ?: "运行记录", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            if (selectedRun == null) {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 10.dp)) {
                    if (sessions.isEmpty()) Text("暂无任务记录", color = Muted)
                    sessions.forEach { session ->
                        Card(onClick = { selectedRun = session; clipboard.setText(androidx.compose.ui.text.AnnotatedString(session.log)) }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                                Text(session.title, color = Ink, fontWeight = FontWeight.SemiBold)
                                Text(java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(session.startedAt)), color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 5.dp))
                                Text("点开查看并复制本条执行日志", color = Green, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                            }
                        }
                    }
                }
            } else {
                Text("已复制本次任务日志", color = Green, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                Text(selectedRun!!.log, color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 10.dp))
                OutlinedButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(selectedRun!!.log)) }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) { Text("复制本条任务记录") }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { AgentDebugLog.clear(context); selectedRun = null; logRefresh++ }, modifier = Modifier.fillMaxWidth()) { Text("清空全部任务记录") }
            }
        }
        return
    }
    Box(Modifier.fillMaxSize().background(Page)) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 156.dp)) {
        Spacer(Modifier.height(50.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("个人助手", color = Ink, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { settingsPage = "hub" }, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) { Text("⚙ 设置", color = Green, fontSize = 16.sp) }
        }
        if (!accessibilityOn) {
            Card(onClick = { startAccessibilitySettings(context) }, colors = CardDefaults.cardColors(containerColor = Color(0xFF30281B)), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                    Text("无障碍服务已关闭 · 点此重新开启", color = Color(0xFFFFD28A), fontSize = 13.sp)
                    Text("退出请按主页键；在最近任务中上滑清理会强制停止 App，系统会撤销服务授权。", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("说出你要做的事", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text("先听懂，再由你确认", color = Muted, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(24.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp)) {
                Text("当前指令", color = Muted, fontSize = 12.sp)
                Text(if (utterance.isBlank()) "例如：打开高德，搜索附近咖啡店" else utterance,
                    color = if (utterance.isBlank()) Color(0xFF9AA5A0) else Ink, fontSize = 17.sp,
                    modifier = Modifier.padding(top = 10.dp, bottom = 16.dp))
                Text(task.status, color = Muted, fontSize = 12.sp)
                task.source?.takeUnless { busy }?.let {
                    Text("解析来源 · ${it.label}", color = Green, fontSize = 12.sp)
                }
            }
        }
        if (measuring) {
            TextButton(onClick = { settingsPage = "memory" }) { Text("向量模型操作中，查看进度") }
        }
        if (benchmark.running) {
            TextButton(onClick = { settingsPage = "evaluation" }) { Text("本地评测进行中，查看进度", color = Green) }
        }
        if (task.dynamic) {
            Text(if (task.cloudOnly) "云端规划 · 目标、补充和执行记录会发给所选模型" else "端侧动态规划", color = Green)
            task.events.forEach { Text(it, color = Muted, fontSize = 13.sp) }
            if (task.phase == Phase.APPROVE) {
                Button(enabled = !busy, onClick = agent::approveAction) { Text("确认执行此步") }
            }
            if (task.phase == Phase.CLARIFY) Text("请用文字或语音补充，或关闭本次规划", color = Green)
        }
        task.plan?.let { plan ->
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                Text("任务计划 · 第 ${plan.index + 1} / ${plan.steps.size} 步", color = Green)
                plan.steps.forEachIndexed { index, step ->
                    val done = index < plan.index || (!task.planning && index == plan.index)
                    Text("${if (done) "✓" else index + 1}  $step",
                        color = if (index == plan.index) Ink else Muted)
                }
                if (!busy && task.phase in setOf(Phase.PLAN, Phase.FAILED, Phase.CONFIG) &&
                    !(task.intent is AgentIntent.Reminder && task.result is ToolResult.NeedsPermission)) {
                    Button(onClick = agent::continuePlan) {
                        Text(when {
                            task.phase != Phase.PLAN -> "重试当前步骤"
                            plan.index == 0 -> "开始第一步"
                            else -> "继续第 ${plan.index + 1} 步"
                        })
                    }
                }
            }
        }
        if (task.restored) {
            Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                when (val saved = task.intent) {
                    is AgentIntent.Navigate -> Text("${saved.destination} · ${saved.mode.label()}", color = Green)
                    is AgentIntent.Reminder -> Text("${saved.minutes} 分钟后 · ${saved.task}", color = Green)
                    else -> Unit
                }
                Row {
                    if (task.phase == Phase.RECOVERED) {
                        Button(enabled = !benchmark.running && !measuring, onClick = agent::resumeTask) {
                            Text(if (task.intent == null) "重新解析并执行" else "确认继续")
                        }
                    }
                    TextButton(onClick = agent::clearTask) { Text("关闭并清除", color = Muted) }
                }
            }
        } else if (utterance.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B302A)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    when (val intent = task.intent) {
                        is AgentIntent.PlaceChoices -> {
                            intent.options.forEachIndexed { index, route ->
                                OutlinedButton(enabled = !busy, onClick = { agent.choosePlace(route) }) {
                                    Text("${intent.aliases[index]} · ${route.destination} · ${route.mode.label()}", color = Green)
                                }
                            }
                            TextButton(enabled = !busy, onClick = { agent.choosePlace(intent.literal) }) {
                                Text("按原地点搜索 · ${intent.literal.destination}", color = Green)
                            }
                        }
                        is AgentIntent.Answer -> Text(intent.text, color = Ink)
                        is AgentIntent.Navigate -> {
                            Text("高德目的地：${intent.destination} · ${intent.mode.label()}", color = Green)
                            if (!task.dynamic && task.plan == null) Button(enabled = !busy, onClick = agent::reopenMap) { Text("重新打开高德规划") }
                        }
                        is AgentIntent.Nearby -> Text("高德附近搜索：${intent.keyword}", color = Ink)
                        is AgentIntent.Reminder -> {
                            Text("${intent.minutes} 分钟后提醒我　${intent.task}", color = Ink)
                            if (task.phase == Phase.CONFIRM || task.result is ToolResult.NeedsPermission) {
                                Button(enabled = !busy, onClick = agent::confirmReminder) { Text("确认设置提醒") }
                            }
                        }
                        else -> Unit
                    }
                    if (!task.dynamic && !busy && task.source != RouteSource.CONTEXT) FeedbackEditor(agent, task)
                    Row {
                        if (!task.dynamic && task.source != RouteSource.CONTEXT && task.plan == null && task.intent !is AgentIntent.PlaceChoices && (task.intent !is AgentIntent.Action || task.intent is AgentIntent.Navigate)) {
                            TextButton(enabled = !busy, onClick = { agent.submit(utterance, selectedProvider, cloudOnly = true) }) {
                                Text("发送到云端（$selectedProvider）", color = Green)
                            }
                        }
                        TextButton(onClick = agent::clearTask) {
                            Text(when {
                                task.planning -> "取消剩余步骤"
                                task.busy || task.phase == Phase.CONFIRM -> "取消"
                                else -> "关闭"
                            }, color = Muted)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Text("云端请求会自动提交；本地导航和微信草稿在手机执行", color = Muted, fontSize = 11.sp, modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 18.dp))
    }
    Column(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Page).imePadding().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = manualInstruction,
                onValueChange = { manualInstruction = it },
                placeholder = { Text("试试「智能规划，查询时间再去机场」", color = Muted, fontSize = 13.sp) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submitManualInstruction() }),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(16.dp)
            )
            Button(
                onClick = ::submitManualInstruction,
                enabled = manualInstruction.isNotBlank() && !inputBlocked,
                colors = ButtonDefaults.buttonColors(containerColor = Green),
                modifier = Modifier.height(54.dp),
                shape = RoundedCornerShape(16.dp)
            ) { Text("执行", color = Color(0xFF00382D), fontWeight = FontWeight.SemiBold) }
        }
        OutlinedButton(
            enabled = !inputBlocked,
            onClick = {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    startSpeechRequested = true
                } else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            },
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().height(46.dp)
        ) { Text("🎙  开始说话", color = Green, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
    }
    if (showSpeechDialog) {
        Dialog(onDismissRequest = ::cancelSpeechCapture) {
            Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(26.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("正在听你说", color = Ink, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Text("说完自动识别 · 最长 1 分钟", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 5.dp))
                    Row(Modifier.fillMaxWidth().height(74.dp).padding(top = 18.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        repeat(25) { index ->
                            val scale = 8 + (index * 17 % 35)
                            val targetHeight = if (speechRecording) (5f + speechLevel * scale).dp else 5.dp
                            val barHeight by animateDpAsState(targetValue = targetHeight, animationSpec = tween(110), label = "voice-wave-$index")
                            Box(Modifier.padding(horizontal = 2.dp).width(5.dp).height(barHeight).clip(RoundedCornerShape(50)).background(if (speechRecording) Green else Muted.copy(alpha = 0.45f)))
                        }
                    }
                    Text(
                        speechPartialText.ifBlank { speechStatus.ifBlank { "请说出要执行的指令" } },
                        color = if (speechPartialText.isBlank()) Muted else Ink,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(top = 8.dp)
                    )
                    if (speechRecording) Text("00:${speechSecondsLeft.toString().padStart(2, '0')}", color = Green, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = ::cancelSpeechCapture, modifier = Modifier.weight(1f)) { Text("取消说话", color = Muted) }
                        Button(
                            onClick = {
                                speechStatus = "正在整理识别结果…"
                                speechFinishRequested = true
                                speechTimeoutJob?.cancel()
                                speechRecognizer?.stopListening()
                            },
                            enabled = speechRecording,
                            colors = ButtonDefaults.buttonColors(containerColor = Green),
                            modifier = Modifier.weight(1f)
                        ) { Text("完成", color = Color(0xFF00382D)) }
                    }
                }
            }
        }
    }
    }
}

private fun speechRequest() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    // Some recognizers ignore these; the dialog re-arms recognition between speech segments.
    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 60_000L)
    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 60_000L)
}

private fun startAccessibilitySettings(context: android.content.Context) {
    context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

@Composable
private fun PageHeader(title: String, backLabel: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = onBack,
            modifier = Modifier.heightIn(min = 48.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
        ) { Text(backLabel, color = Green, fontSize = 16.sp) }
        Text(title, color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 8.dp))
    }
}
