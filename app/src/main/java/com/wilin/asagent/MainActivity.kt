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
        setContent { ASAgentTheme { AssistantScreen(::openApp, ::scheduleReminder, ::openWeChatRideCode) } }
    }

    private fun openWeChatRideCode(): String {
        if (!WeChatNavigationService.accessibilityEnabled(this)) {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return "请在无障碍设置中启用 ASAgent 微信导航，然后返回重试"
        }
        getSharedPreferences(WeChatNavigationService.PREFS, MODE_PRIVATE).edit()
            .putBoolean(WeChatNavigationService.KEY_ACTIVE, true).putInt(WeChatNavigationService.KEY_PHASE, 0).apply()
        return if (openApp("com.tencent.mm")) "正在微信中搜索乘车码；如果出现多个结果，请选择你所在城市对应的小程序"
        else "没有找到微信，请先安装并登录微信"
    }

    private fun scheduleReminder(task: String, minutes: Long): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
            return false
        }
        val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val intent = Intent(this, ReminderReceiver::class.java).putExtra("task", task).putExtra("notificationId", id)
        val pending = PendingIntent.getBroadcast(this, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarm = getSystemService(AlarmManager::class.java)
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + minutes * 60_000, pending)
        return true
    }

    private fun openApp(packageName: String): Boolean {
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        startActivity(launch)
        return true
    }
}

@Composable
private fun AssistantScreen(openApp: (String) -> Boolean, scheduleReminder: (String, Long) -> Boolean, openWeChatRideCode: () -> String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val configStore = remember { ModelConfigStore(context.applicationContext) }
    val providers = listOf("Codex", "Gemini", "DeepSeek", "Muse", "MiniMax")
    var selectedProvider by remember { mutableStateOf(providers.first()) }
    var modelName by remember { mutableStateOf("gpt-4.1-mini") }
    var endpoint by remember { mutableStateOf("https://api.openai.com/v1/responses") }
    var configuredKey by remember { mutableStateOf("") }
    var configMessage by remember { mutableStateOf("") }
    var showConfig by remember { mutableStateOf(false) }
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
    var reminderTask by remember { mutableStateOf("") }
    var reminderMinutes by remember { mutableStateOf("10") }
    var reminderStatus by remember { mutableStateOf("") }
    var accessibilityOn by remember { mutableStateOf(WeChatNavigationService.accessibilityEnabled(context)) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) accessibilityOn = WeChatNavigationService.accessibilityEnabled(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!text.isNullOrBlank()) { utterance = text; pending = true; status = "请检查任务内容，再确认执行" }
        else status = "没有识别到语音，请重试"
    }
    val apps = listOf(
        Triple("微信", "消息与联系人", "com.tencent.mm"),
        Triple("高德地图", "地点搜索与路线", "com.autonavi.minimap"),
        Triple("网易邮箱", "邮件搜索与草稿", "com.netease.mail"),
        Triple("Gmail", "邮件搜索与草稿", "com.google.android.gm")
    )
    if (showConfig) {
        Column(Modifier.fillMaxSize().background(Page).windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            TextButton(onClick = { showConfig = false }, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)) { Text("‹ 返回", color = Green, fontSize = 15.sp) }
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
    Column(Modifier.fillMaxSize().background(Page).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)) {
        Spacer(Modifier.height(50.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("AS  ·  语音助手", color = Green, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { showConfig = true }) { Text("⚙ 模型配置", color = Green) }
        }
        if (!accessibilityOn) {
            Card(onClick = { startAccessibilitySettings(context) }, colors = CardDefaults.cardColors(containerColor = Color(0xFF30281B)), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Text("微信导航权限未开启 · 点此前往无障碍设置", color = Color(0xFFFFD28A), fontSize = 13.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("说出你要做的事", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text("先听懂，再由你确认", color = Muted, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(24.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp)) {
                Text("当前指令", color = Muted, fontSize = 12.sp)
                Text(if (utterance.isBlank()) "例如：打开高德，搜索附近咖啡店" else utterance,
                    color = if (utterance.isBlank()) Color(0xFF9AA5A0) else Ink, fontSize = 17.sp,
                    modifier = Modifier.padding(top = 10.dp, bottom = 16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = {
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
                            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说出要执行的任务")
                        }
                        try { speech.launch(intent) } catch (_: Exception) { status = "此设备暂不支持语音识别" }
                    }, shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = Green)) {
                        Text("🎙 开始说话", modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(status, color = Muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                }
            }
        }
        if (pending) {
            Spacer(Modifier.height(12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B302A)), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("待确认", color = Green, fontWeight = FontWeight.Bold)
                    Text("发送给云端的内容只有这条指令。请勿包含验证码、密码或不必要的个人信息。", color = Ink, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp))
                    Text("当前模型：$selectedProvider · $modelName", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp))
                    Row {
                        TextButton(enabled = !busy, onClick = {
                            val config = runCatching { configStore.load(selectedProvider) }.getOrNull()
                            if (config == null || config.apiKey.isBlank()) { status = "请先到模型配置填写并保存 $selectedProvider API Key"; return@TextButton }
                            busy = true; status = "正在发送当前指令…"; modelResult = ""
                            Thread {
                                val answer = runCatching { askCloud(config, utterance) }.fold({ it }, { "请求失败：${it.message ?: "网络错误"}" })
                                android.os.Handler(android.os.Looper.getMainLooper()).post { modelResult = answer; status = "云端已返回；请检查结果"; busy = false }
                            }.start()
                        }) { Text(if (busy) "处理中…" else "发送给云端", color = Green) }
                        TextButton(enabled = !busy, onClick = { pending = false; utterance = ""; modelResult = ""; status = "已取消" }) { Text("取消", color = Muted) }
                    }
                    if (isRideCodeRequest(utterance)) {
                        Button(onClick = { status = openWeChatRideCode() }, colors = ButtonDefaults.buttonColors(containerColor = Green), modifier = Modifier.fillMaxWidth()) {
                            Text("打开微信乘车码", color = Color(0xFF00382D))
                        }
                    }
                    if (modelResult.isNotBlank()) Text(modelResult, color = Ink, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
        Spacer(Modifier.height(25.dp))
        Text("可连接的应用", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text("点按可打开应用；自动操作将在后续接入", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp, bottom = 10.dp))
                apps.forEach { (name, detail, pkg) ->
            Card(onClick = { status = if (openApp(pkg)) "$name 已打开" else "未找到$name。请确认已安装，或检查应用包名。" }, colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(38.dp).background(Color(0xFF263A34), CircleShape), contentAlignment = Alignment.Center) { Text(name.take(1), color = Green, fontWeight = FontWeight.Bold) }
                    Column(Modifier.weight(1f).padding(start = 12.dp)) { Text(name, color = Ink, fontWeight = FontWeight.SemiBold); Text(detail, color = Muted, fontSize = 12.sp) }
                    Text("打开  ›", color = Green, fontSize = 13.sp)
                }
            }
        }
        Spacer(Modifier.height(18.dp))
        Text("定时任务", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text("到点提醒你执行；不会在后台自动操作其他 App", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
        Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp)) {
                OutlinedTextField(value = reminderTask, onValueChange = { reminderTask = it }, label = { Text("提醒内容") }, placeholder = { Text("例如：下班时给张三发消息") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    OutlinedTextField(value = reminderMinutes, onValueChange = { reminderMinutes = it.filter(Char::isDigit).take(4) }, label = { Text("多少分钟后") }, modifier = Modifier.width(150.dp), singleLine = true)
                    Spacer(Modifier.width(10.dp))
                    Button(onClick = {
                        val minutes = reminderMinutes.toLongOrNull()
                        reminderStatus = when {
                            reminderTask.isBlank() -> "请先填写提醒内容"
                            minutes == null || minutes < 1 -> "时间至少为 1 分钟"
                            scheduleReminder(reminderTask, minutes) -> "已设置：$minutes 分钟后提醒"
                            else -> "设置失败，请重试"
                        }
                    }, colors = ButtonDefaults.buttonColors(containerColor = Green), shape = RoundedCornerShape(12.dp)) { Text("设置提醒") }
                }
                if (reminderStatus.isNotBlank()) Text(reminderStatus, color = Green, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
        }
        Spacer(Modifier.height(14.dp))
        Text("隐私提示  ·  当前版本不上传语音或保存指令", color = Muted, fontSize = 11.sp, modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 18.dp))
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
            .put(JSONObject().put("role", "system").put("content", "你是手机助手。用中文简短回答，通常不超过120字，不要重复隐私提醒或写长篇教程。当前客户端只能打开已安装的App和设置定时提醒，尚不能在微信、高德、网易邮箱或Gmail内部自动点击、搜索、发送或打开小程序。用户要求这些未支持的操作时，先用一句话说明当前能力边界，再给最多3条最直接的操作路径；不要说已经执行。涉及发消息、发邮件、付款、删除时，提醒用户核对并确认。若用户是在咨询问题，直接回答问题。"))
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
