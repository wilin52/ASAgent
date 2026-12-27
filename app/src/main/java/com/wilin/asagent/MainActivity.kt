package com.wilin.asagent

import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.speech.RecognizerIntent
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import android.os.Bundle
import androidx.activity.ComponentActivity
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
import androidx.compose.runtime.*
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ASAgentTheme { AssistantScreen(::openApp, ::scheduleReminder, ::openWeChatRideCode, ::prepareWeChatMessage, ::searchAmapPoi) } }
    }

    private fun openWeChatRideCode(): String {
        AgentDebugLog.add(this, "收到乘车码快捷操作")
        if (!WeChatNavigationService.accessibilityEnabled(this)) {
            AgentDebugLog.add(this, "无障碍权限未开启，跳转系统设置")
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return "请在无障碍设置中启用 ASAgent 微信导航，然后返回重试"
        }
        getSharedPreferences(WeChatNavigationService.PREFS, MODE_PRIVATE).edit()
            .putBoolean(WeChatNavigationService.KEY_ACTIVE, true).putInt(WeChatNavigationService.KEY_PHASE, 0)
            .putString(WeChatNavigationService.KEY_ACTION, "ride_code").apply()
        return if (openApp("com.tencent.mm")) "正在微信中搜索乘车码；如果出现多个结果，请选择你所在城市对应的小程序"
        else "没有找到微信，请先安装并登录微信"
    }

    private fun prepareWeChatMessage(contact: String, message: String): String {
        if (!WeChatNavigationService.accessibilityEnabled(this)) {
            AgentDebugLog.add(this, "微信消息草稿：无障碍权限未开启")
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return "请先启用 ASAgent 微信导航，再回来确认并重试"
        }
        getSharedPreferences(WeChatNavigationService.PREFS, MODE_PRIVATE).edit()
            .putBoolean(WeChatNavigationService.KEY_ACTIVE, true)
            .putString(WeChatNavigationService.KEY_ACTION, "wechat_message")
            .putString(WeChatNavigationService.KEY_CONTACT, contact)
            .putString(WeChatNavigationService.KEY_MESSAGE, message)
            .putInt(WeChatNavigationService.KEY_PHASE, 0).apply()
        AgentDebugLog.add(this, "准备微信消息草稿；联系人和正文已保存在本机任务状态")
        return if (openApp("com.tencent.mm")) "正在打开微信并准备草稿；不会自动发送" else "没有找到微信，请先安装并登录微信"
    }

    private fun searchAmapPoi(destination: String, mode: String): String {
        val encoded = android.net.Uri.encode(destination)
        val uri = when (mode) {
            "drive" -> android.net.Uri.parse("androidamap://keywordNavi?sourceApplication=ASAgent&keyword=$encoded&style=0")
            else -> {
                val routeType = when (mode) { "transit" -> 1; "walk" -> 2; "bike" -> 3; else -> 0 }
                android.net.Uri.parse("amapuri://route/plan/?sourceApplication=ASAgent&dname=$encoded&dev=0&t=$routeType")
            }
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage("com.autonavi.minimap")
        return try {
            startActivity(intent)
            AgentDebugLog.add(this, "本地高德POI搜索已启动")
            "已在高德中打开${travelModeLabel(mode)}规划；请确认起点和目的地"
        } catch (_: Exception) {
            "没有找到高德地图，请先安装并登录高德"
        }
    }

    private fun scheduleReminder(task: String, minutes: Long): Boolean {
        val notificationPermissionMissing = android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val intent = Intent(this, ReminderReceiver::class.java).putExtra("task", task).putExtra("notificationId", id)
        val pending = PendingIntent.getBroadcast(this, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarm = getSystemService(AlarmManager::class.java)
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + minutes * 60_000, pending)
        AgentDebugLog.add(this, "提醒已登记：$minutes 分钟后触发；通知权限缺失=$notificationPermissionMissing")
        if (notificationPermissionMissing) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
        return true
    }

    private fun openApp(packageName: String): Boolean {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        startActivity(launch)
        return true
    }
}

@Composable
private fun AssistantScreen(openApp: (String) -> Boolean, scheduleReminder: (String, Long) -> Boolean, openWeChatRideCode: () -> String, openWeChatMessage: (String, String) -> String, searchAmapPoi: (String, String) -> String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val configStore = remember { ModelConfigStore(context.applicationContext) }
    val providers = listOf("Codex", "Gemini", "DeepSeek", "Muse", "MiniMax")
    var selectedProvider by remember { mutableStateOf(providers.first()) }
    var modelName by remember { mutableStateOf("gpt-4.1-mini") }
    var endpoint by remember { mutableStateOf("https://api.openai.com/v1/responses") }
    var configuredKey by remember { mutableStateOf("") }
    var configMessage by remember { mutableStateOf("") }
    var settingsPage by remember { mutableStateOf("") }
    var providerDialog by remember { mutableStateOf(false) }
    var modelDialog by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { selectedProvider = runCatching { configStore.getActiveProvider(providers.first()) }.getOrDefault(providers.first()) }
    val modelOptions = when (selectedProvider) {
        "Gemini" -> listOf("gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash")
        "DeepSeek" -> listOf("deepseek-chat", "deepseek-reasoner")
        "MiniMax" -> listOf("MiniMax-M2.5", "MiniMax-M2.1", "MiniMax-Text-01")
        "Muse" -> listOf("muse", "muse-latest")
        else -> listOf("gpt-5-codex", "gpt-5", "gpt-4.1-mini")
    }
    LaunchedEffect(selectedProvider) {
        val saved = runCatching { configStore.load(selectedProvider) }.getOrNull()
        endpoint = endpointFor(selectedProvider)
        if (saved != null) { modelName = saved.model; configuredKey = saved.apiKey }
        else {
            modelName = when (selectedProvider) { "Gemini" -> "gemini-2.5-flash"; "DeepSeek" -> "deepseek-chat"; "MiniMax" -> "MiniMax-M2.5"; "Muse" -> "muse"; else -> "gpt-4.1-mini" }
            configuredKey = ""
        }
    }
    var utterance by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("就绪 · 语音识别结果仅用于当前任务") }
    var pending by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var modelResult by remember { mutableStateOf("") }
    var messageContact by remember { mutableStateOf("") }
    var messageBody by remember { mutableStateOf("") }
    var messagePreview by remember { mutableStateOf(false) }
    var navigationDestination by remember { mutableStateOf("") }
    var navigationMode by remember { mutableStateOf("drive") }
    var autoSubmitRequest by remember { mutableStateOf<String?>(null) }
    var reminderTask by remember { mutableStateOf("") }
    var reminderMinutes by remember { mutableStateOf("10") }
    var reminderStatus by remember { mutableStateOf("") }
    var localModelInstalled by remember { mutableStateOf(LocalModelRuntime.isInstalled(context)) }
    var localDownloadProgress by remember { mutableStateOf("") }
    var localDownloading by remember { mutableStateOf(false) }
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
    fun submitCloud(instruction: String) {
        val config = runCatching { configStore.load(selectedProvider) }.getOrNull()
        if (config == null || config.apiKey.isBlank()) {
            status = "需要云端处理；请先在设置中配置 $selectedProvider API Key"
            settingsPage = "models"
            return
        }
        busy = true
        status = "正在云端分析…"
        modelResult = ""
        Thread {
            val answer = runCatching { askCloud(config, instruction) }.fold({ it }, { "请求失败：${it.message ?: "网络错误"}" })
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val navDestination = parseNavigationAction(answer)
                if (navDestination != null) {
                    modelResult = "识别为${travelModeLabel(parseExplicitTravelMode(instruction) ?: parseNavigationMode(answer) ?: "drive")}导航：$navDestination"
                    val mode = parseExplicitTravelMode(instruction) ?: parseNavigationMode(answer) ?: "drive"
                    status = searchAmapPoi(navDestination, mode)
                } else {
                    modelResult = parseModelAnswer(answer)
                    status = "云端已返回"
                }
                busy = false
            }
        }.start()
    }
    fun submitWithLocalFirst(instruction: String) {
        if (!LocalModelRuntime.isInstalled(context)) {
            submitCloud(instruction)
            return
        }
        busy = true
        status = "正在手机本地识别…"
        modelResult = ""
        scope.launch {
            val localAnswer = runCatching { LocalModelRuntime.classify(context, instruction) }
            val destination = localAnswer.getOrNull()?.let(::parseNavigationAction)
            if (destination != null) {
                val mode = parseExplicitTravelMode(instruction) ?: localAnswer.getOrNull()?.let(::parseNavigationMode) ?: "drive"
                navigationDestination = destination
                navigationMode = mode
                modelResult = "本地模型识别为${travelModeLabel(mode)}导航：$destination"
                status = searchAmapPoi(destination, mode)
                AgentDebugLog.add(context, "本地 Qwen3-0.6B 识别导航：${travelModeLabel(mode)}")
                busy = false
                return@launch
            }
            val answer = localAnswer.getOrNull()
            val parsedJson = answer?.let(::parseLocalActionObject)
            if (parsedJson?.optString("action") == "answer" && parsedJson.optString("text").isNotBlank()) {
                modelResult = parsedJson.optString("text")
                status = "本地模型已处理；可点‘发送到云端’纠正"
                AgentDebugLog.add(context, "本地 Qwen3-0.6B 已处理一般请求")
                busy = false
            } else {
                AgentDebugLog.add(context, "本地模型未能稳定解析，改用云端：${localAnswer.exceptionOrNull()?.message ?: "JSON格式无效"}")
                busy = false
                submitCloud(instruction)
            }
        }
    }
    LaunchedEffect(autoSubmitRequest) {
        val request = autoSubmitRequest ?: return@LaunchedEffect
        autoSubmitRequest = null
        submitWithLocalFirst(request)
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) {
            utterance = text; pending = true; status = "请检查任务内容，再确认执行"
            val parsed = parseWeChatMessage(text)
            messagePreview = false
            if (parsed != null) {
                messageContact = parsed.first
                messageBody = parsed.second
                pending = false
                AgentDebugLog.add(context, "本地识别微信草稿指令；联系人=${parsed.first}，开始直接填入草稿")
                status = openWeChatMessage(parsed.first, parsed.second)
            }
            navigationDestination = parseNavigationDestination(text).orEmpty()
            navigationMode = parseTravelMode(text)
            if (navigationDestination.isNotBlank()) {
                if (LocalModelRuntime.isInstalled(context)) {
                    AgentDebugLog.add(context, "导航指令交给本地 Qwen3 识别目的地和方式")
                    autoSubmitRequest = text
                } else {
                    AgentDebugLog.add(context, "本地规则识别导航目的地，方式=${travelModeLabel(navigationMode)}")
                    status = searchAmapPoi(navigationDestination, navigationMode)
                }
            } else if (parsed == null && !isRideCodeRequest(text)) autoSubmitRequest = text
        }
        else status = "没有识别到语音，请重试"
    }
    val apps = listOf(
        Triple("微信", "消息与联系人", "com.tencent.mm"),
        Triple("高德地图", "地点搜索与路线", "com.autonavi.minimap"),
        Triple("网易邮箱", "邮件搜索与草稿", "com.netease.mail"),
        Triple("Gmail", "邮件搜索与草稿", "com.google.android.gm")
    )
    if (settingsPage == "models") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            TextButton(onClick = { settingsPage = "hub" }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)) { Text("‹ 设置", color = Green, fontSize = 15.sp) }
            Text("模型配置", color = Ink, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("每个服务商独立保存模型、接口地址和密钥", color = Muted, modifier = Modifier.padding(top = 4.dp, bottom = 18.dp))
            Card(onClick = { providerDialog = true }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("模型厂商", color = Muted, fontSize = 12.sp); Text(selectedProvider, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
                    Text("选择  ▾", color = Green)
                }
            }
            Card(onClick = { modelDialog = true }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("当前模型", color = Muted, fontSize = 12.sp); Text(modelName, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
                    Text("更换  ▾", color = Green)
                }
            }
            OutlinedTextField(value = endpoint, onValueChange = {}, readOnly = true, label = { Text("API 地址（由厂商自动配置）") }, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), singleLine = true)
            OutlinedTextField(value = configuredKey, onValueChange = { configuredKey = it }, label = { Text("API Key") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 10.dp), singleLine = true)
            Button(onClick = {
                runCatching { configStore.save(ModelConfig(selectedProvider, modelName.trim(), endpoint.trim(), configuredKey.trim())) }
                    .onSuccess { configMessage = "$selectedProvider 配置已保存到加密数据库" }
                    .onFailure { configMessage = "保存失败：${it.message}" }
            }, modifier = Modifier.padding(top = 14.dp), colors = ButtonDefaults.buttonColors(containerColor = Green)) { Text("保存此服务商配置") }
            if (configMessage.isNotBlank()) Text(configMessage, color = Green, modifier = Modifier.padding(top = 8.dp))
            Text("说明：Codex、Muse 等服务商的 API 地址和模型名可能因账户或服务版本而异，请按服务商提供的信息填写。", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp))
        }
        if (providerDialog) AlertDialog(onDismissRequest = { providerDialog = false }, title = { Text("选择模型厂商") }, text = { Column { providers.forEach { p -> TextButton(onClick = { selectedProvider = p; configStore.setActiveProvider(p); providerDialog = false }) { Text(p, color = if (p == selectedProvider) Green else Ink, fontSize = 16.sp) } } } }, confirmButton = { TextButton(onClick = { providerDialog = false }) { Text("关闭") } })
        if (modelDialog) AlertDialog(onDismissRequest = { modelDialog = false }, title = { Text("选择 $selectedProvider 模型") }, text = { Column { modelOptions.forEach { m -> TextButton(onClick = {
            modelName = m
            runCatching { configStore.save(ModelConfig(selectedProvider, m, endpointFor(selectedProvider), configuredKey)) }
                .onSuccess { configMessage = "$selectedProvider · $m 已保存" }
                .onFailure { configMessage = "保存失败：${it.message}" }
            modelDialog = false
        }) { Text(m, color = if (m == modelName) Green else Ink, fontSize = 15.sp) } } } }, confirmButton = { TextButton(onClick = { modelDialog = false }) { Text("关闭") } })
        return
    }
    if (settingsPage == "apps") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
            TextButton(onClick = { settingsPage = "hub" }) { Text("‹ 设置", color = Green) }
            Text("已连接的应用", color = Ink, fontSize = 27.sp, fontWeight = FontWeight.Bold)
            Text("点按打开应用", color = Muted, modifier = Modifier.padding(top = 5.dp, bottom = 12.dp))
            apps.forEach { (name, detail, pkg) ->
                Card(onClick = { status = if (openApp(pkg)) "$name 已打开" else "未找到$name。请确认已安装。" }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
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
            TextButton(onClick = { settingsPage = "hub" }) { Text("‹ 设置", color = Green) }
            Text("本地小模型", color = Ink, fontSize = 27.sp, fontWeight = FontWeight.Bold)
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
            TextButton(onClick = { settingsPage = "hub" }) { Text("‹ 设置", color = Green) }
            Text("定时提醒", color = Ink, fontSize = 27.sp, fontWeight = FontWeight.Bold)
            Text("到点通知你执行；不会后台操作其他 App", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    OutlinedTextField(value = reminderTask, onValueChange = { reminderTask = it }, label = { Text("提醒内容") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    OutlinedTextField(value = reminderMinutes, onValueChange = { reminderMinutes = it.filter(Char::isDigit).take(4) }, label = { Text("多少分钟后") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true)
                    Button(onClick = {
                        val minutes = reminderMinutes.toLongOrNull()
                        reminderStatus = when {
                            reminderTask.isBlank() -> "请先填写提醒内容"
                            minutes == null || minutes < 1 -> "时间至少为 1 分钟"
                            scheduleReminder(reminderTask, minutes) -> "已设置：$minutes 分钟后提醒；请允许通知权限以显示提醒"
                            else -> "设置失败，请重试"
                        }
                    }, colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.padding(top = 10.dp)) { Text("设置提醒", color = Color(0xFF00382D)) }
                    if (reminderStatus.isNotBlank()) Text(reminderStatus, color = Green, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
        return
    }
    if (settingsPage == "hub") {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
            TextButton(onClick = { settingsPage = "" }) { Text("‹ 主页", color = Green) }
            Text("设置", color = Ink, fontSize = 29.sp, fontWeight = FontWeight.Bold)
            Text("模型、应用与提醒", color = Muted, modifier = Modifier.padding(top = 4.dp, bottom = 18.dp))
            listOf(Triple("模型与 API", "厂商、模型和密钥", "models"), Triple("本地小模型", "Qwen3 0.6B · Q4 · 本地优先识别", "local-model"), Triple("可连接的应用", "微信、高德、网易邮箱、Gmail", "apps"), Triple("定时提醒", "管理提醒任务", "reminders")).forEach { (title, detail, page) ->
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
        val logs = AgentDebugLog.read(context)
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp)) {
            TextButton(onClick = { settingsPage = "hub" }) { Text("‹ 设置", color = Green) }
            Text("运行日志", color = Ink, fontSize = 27.sp, fontWeight = FontWeight.Bold)
            Text(logs, color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 12.dp))
            Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(logs)) }, modifier = Modifier.weight(1f)) { Text("复制") }
                OutlinedButton(onClick = { AgentDebugLog.clear(context); settingsPage = "hub" }, modifier = Modifier.weight(1f)) { Text("清空") }
            }
        }
        return
    }
    Box(Modifier.fillMaxSize().background(Page)) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 96.dp)) {
        Spacer(Modifier.height(50.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { settingsPage = "hub" }, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp)) { Text("⚙ 设置", color = Green, fontSize = 16.sp) }
            Spacer(Modifier.weight(1f))
            Text("AS · 语音助手", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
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
                Text(status, color = Muted, fontSize = 12.sp)
            }
        }
        if (pending) {
            Spacer(Modifier.height(12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B302A)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("待确认", color = Green, fontWeight = FontWeight.Bold)
                    val localAction = messagePreview || isRideCodeRequest(utterance) || navigationDestination.isNotBlank()
                    Text(if (localAction) "此操作由手机本地处理，不会把这条指令发给云端。" else "这条请求会发送给云端模型处理。请勿包含验证码、密码或不必要的个人信息。", color = Ink, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp))
                    if (!localAction) Text("当前模型：$selectedProvider · $modelName", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
                    Row {
                        if (!localAction) TextButton(enabled = !busy, onClick = { submitCloud(utterance) }) { Text(if (busy) "处理中…" else "重新提交云端", color = Green) }
                        else TextButton(enabled = !busy, onClick = { submitCloud(utterance) }) { Text(if (busy) "处理中…" else "发送到云端", color = Green) }
                        TextButton(enabled = !busy, onClick = { pending = false; utterance = ""; modelResult = ""; status = "已取消" }) { Text("取消", color = Muted) }
                    }
                    if (isRideCodeRequest(utterance)) {
                        Button(onClick = { status = openWeChatRideCode() }, colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.fillMaxWidth()) {
                            Text("打开微信乘车码", color = Color(0xFF00382D))
                        }
                    }
                    if (messagePreview) {
                        Spacer(Modifier.height(10.dp))
                        Text("微信消息草稿 · 发送前请核对", color = Green, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(value = messageContact, onValueChange = { messageContact = it }, label = { Text("联系人名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = messageBody, onValueChange = { messageBody = it }, label = { Text("消息内容") }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                        Button(onClick = { status = openWeChatMessage(messageContact.trim(), messageBody.trim()) }, enabled = messageContact.isNotBlank() && messageBody.isNotBlank(), colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            Text("打开微信并填入草稿", color = Color(0xFF00382D))
                        }
                        Text("App 只会填入草稿；请在微信中核对联系人和内容，再由你点击发送。", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                    if (navigationDestination.isNotBlank()) {
                        Text("高德目的地：$navigationDestination · ${travelModeLabel(navigationMode)}", color = Green, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
                        Button(onClick = { status = searchAmapPoi(navigationDestination, navigationMode) }, colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                            Text("重新打开高德${travelModeLabel(navigationMode)}规划", color = Color(0xFF00382D))
                        }
                        Text("此操作在本机完成，不发送给云端；请在高德确认地点后开始导航。", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 5.dp))
                    }
                    if (modelResult.isNotBlank()) Text(modelResult, color = Ink, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Text("云端请求会自动提交；本地导航和微信草稿在手机执行", color = Muted, fontSize = 11.sp, modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 18.dp))
    }
    Button(onClick = {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出要执行的任务")
        }
        try { speech.launch(intent) } catch (_: Exception) { status = "此设备暂不支持语音识别" }
    }, shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 22.dp, vertical = 10.dp).navigationBarsPadding().height(58.dp)) {
        Text("🎙  开始说话", color = Color(0xFF00382D), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
    }
}

private fun endpointFor(provider: String): String = when (provider) {
    "Gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
    "DeepSeek" -> "https://api.deepseek.com/chat/completions"
    "MiniMax" -> "https://api.minimax.io/v1/chat/completions"
    else -> "https://api.openai.com/v1/chat/completions"
}

private fun startAccessibilitySettings(context: android.content.Context) {
    context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun isRideCodeRequest(text: String): Boolean {
    val normalized = text.replace(" ", "").lowercase()
    return normalized.contains("乘车码") && (normalized.contains("微信") || normalized.startsWith("打开"))
}

private fun parseWeChatMessage(text: String): Pair<String, String>? {
    val normalized = text.trim()
        .replace(Regex("^(?:请)?(?:打开|启动|进入)(?:一下)?微信[，,：:\\s]*"), "")
        .replace(Regex("^(?:请)?(?:用|通过|在)微信[，,：:\\s]*"), "")
    val match = Regex("^给(.+?)发(?:一句|一条|消息|微信)?(?:说)?[，,：:]?(.+)$").matchEntire(normalized) ?: return null
    val contact = match.groupValues[1].trim().removeSuffix("发").trim()
    val message = match.groupValues[2].trim().trimStart('：', ':', '，', ',')
    return if (contact.isNotBlank() && message.isNotBlank()) contact to message else null
}

private fun parseNavigationDestination(text: String): String? {
    val normalized = text.trim()
    val directPrefixes = listOf("我现在想去", "我现在要去", "我要去", "我想去", "导航到", "带我导航到", "带我去", "开车去", "去")
    val prefix = directPrefixes.firstOrNull { normalized.startsWith(it) }
    val destination = if (prefix != null) normalized.removePrefix(prefix).trim() else {
        Regex("(?:我现在)?(?:要)?去(.+?)(?:我应该(?:怎么走|如何走|走|怎么去|如何去)|我该(?:怎么走|如何走|走)|应该(?:怎么走|如何走|走|怎么去)|(?:我)?应该(?:坐|搭|乘|做)?(?:哪路|几路)?公交.*|(?:坐|搭|乘)?(?:哪路|几路)?公交.*|怎么走|怎么去|怎么过去|导航到那里|路线怎么走)?[。！？!?]*$")
            .find(normalized)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }
    return cleanDestination(destination).takeIf { it.isNotBlank() }
}

private fun parseTravelMode(text: String): String {
    return parseExplicitTravelMode(text) ?: "drive"
}

private fun parseExplicitTravelMode(text: String): String? {
    val value = text.lowercase()
    return when {
        listOf("公交", "地铁", "公交车", "公共交通", "坐车").any(value::contains) -> "transit"
        listOf("骑行", "骑车", "自行车").any(value::contains) -> "bike"
        listOf("步行", "走路", "徒步").any(value::contains) -> "walk"
        listOf("驾车", "开车", "自驾").any(value::contains) -> "drive"
        else -> null
    }
}

private fun travelModeLabel(mode: String): String = when (mode) {
    "transit" -> "公交/地铁"
    "walk" -> "步行"
    "bike" -> "骑行"
    else -> "驾车"
}

private fun parseNavigationMode(raw: String): String? = runCatching {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start < 0 || end <= start) null else {
        when (org.json.JSONObject(raw.substring(start, end + 1)).optString("mode")) {
            "transit", "walk", "bike", "drive" -> org.json.JSONObject(raw.substring(start, end + 1)).optString("mode")
            else -> null
        }
    }
}.getOrNull()

private fun parseNavigationAction(raw: String): String? {
    return runCatching {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) null
        else {
            val action = org.json.JSONObject(raw.substring(start, end + 1))
            if (action.optString("action") == "navigate") cleanDestination(action.optString("destination")).takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()
}

private fun parseLocalActionObject(raw: String): JSONObject? = runCatching {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start < 0 || end <= start) null else JSONObject(raw.substring(start, end + 1))
}.getOrNull()

private fun cleanDestination(destination: String): String = destination.trim().replace(
    Regex("(?:我应该(?:怎么走|如何走|走|怎么去|如何去|怎么坐(?:地铁|公交车?|公共交通))|我该(?:怎么走|如何走|走|怎么坐(?:地铁|公交车?))|应该(?:怎么走|如何走|走|怎么去|怎么坐(?:地铁|公交车?|公共交通))|(?:坐|乘|搭)?(?:地铁|公交车?|公共交通)(?:怎么走|路线|怎么去)?|怎么走|怎么去|怎么过去|路线怎么走)[。！？!?]*$"), ""
).trim().trimEnd('。', '！', '!', '?', '？')

private fun parseModelAnswer(raw: String): String = runCatching {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start >= 0 && end > start) {
        val json = org.json.JSONObject(raw.substring(start, end + 1))
        if (json.optString("action") == "answer") json.optString("text").ifBlank { raw } else raw
    } else raw
}.getOrDefault(raw)

private fun askCloud(config: ModelConfig, instruction: String): String {
    val connection = URL(config.endpoint).openConnection() as HttpURLConnection
    connection.requestMethod = "POST"
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    connection.doOutput = true
    connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
    connection.setRequestProperty("Content-Type", "application/json")
    val body = JSONObject().put("model", config.model)
        .put("messages", org.json.JSONArray()
            .put(JSONObject().put("role", "system").put("content", "你是 AS 手机助手的意图分析器。只输出单个 JSON 对象，不要 Markdown 或额外文字。用户明确想去某个地点、问怎么走或要求导航时，输出 {\"action\":\"navigate\",\"destination\":\"地点名称\",\"mode\":\"drive|transit|walk|bike\"}，destination 只保留地点名，去掉‘我现在要去’‘我应该走’‘我应该怎么走’‘我应该怎么坐地铁’等口语措辞。出行方式明确说公交或地铁时 mode=transit，说步行时 mode=walk，说骑行/自行车时 mode=bike；其他情况默认 mode=drive。其他请求输出 {\"action\":\"answer\",\"text\":\"简短中文回答\"}。客户端收到 navigate 后会自动打开高德并按指定方式规划；地图中的同名地点由用户确认。微信消息草稿仍需用户核对并手动发送。"))
            .put(JSONObject().put("role", "user").put("content", instruction)))
        .put("stream", false).toString()
    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
    val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
    val response = stream.bufferedReader().use { it.readText() }
    if (connection.responseCode !in 200..299) throw IllegalStateException("HTTP ${connection.responseCode}: $response")
    val json = JSONObject(response)
    return json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
        ?.takeIf { it.isNotBlank() } ?: "模型没有返回文本"
}
