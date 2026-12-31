package com.wilin.asagent

import android.content.Context
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** Local Qwen3 0.6B Q4_K_M model storage and llama.cpp inference. */
object LocalModelRuntime {
    const val MODEL_FILE = "Qwen3-0.6B-Q4_K_M.gguf"
    private const val MODEL_URL = "https://huggingface.co/NANI-Nithin/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf?download=true"
    internal const val SYSTEM_PROMPT = "你是手机语音助手的本地意图解析器。用户输入后只输出一个JSON对象，不要解释、不要Markdown、不要思考过程。导航请求输出{\"action\":\"navigate\",\"destination\":\"纯地点名称\",\"mode\":\"drive|transit|walk|bike\"}；默认驾车，公交或地铁用transit，步行用walk，骑行用bike。提醒请求输出{\"action\":\"reminder\",\"task\":\"提醒内容\",\"minutes\":整数}。其他请求输出{\"action\":\"answer\",\"text\":\"简短中文回答\"}。不要编造联系人或地点。"
    private var loadedPrompt: String? = null
    private val engineMutex = Mutex()

    internal suspend fun embed(context: Context, model: File, texts: List<String>, threads: Int) = engineMutex.withLock {
        val engine = AiChat.getInferenceEngine(context.applicationContext)
        engine.state.first { it !is InferenceEngine.State.Uninitialized && it !is InferenceEngine.State.Initializing }
        engine.embed(model.absolutePath, texts.toTypedArray(), threads)
    }

    fun modelFile(context: Context) = File(context.filesDir, MODEL_FILE)
    fun isInstalled(context: Context) = modelFile(context).let { it.isFile && it.length() > 300_000_000L }

    suspend fun download(context: Context, progress: (Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val target = modelFile(context)
        if (isInstalled(context)) return@withContext
        val partial = File(context.filesDir, "$MODEL_FILE.part")
        var offset = partial.length()
        var connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
        }
        try {
            connection.connect()
            if (offset > 0 && connection.responseCode != HttpURLConnection.HTTP_PARTIAL) {
                connection.disconnect()
                partial.delete()
                offset = 0
                connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 30_000
                }
                connection.connect()
            }
            check(connection.responseCode in 200..299) { "模型下载失败：HTTP ${connection.responseCode}" }
            val rangeTotal = connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            val total = rangeTotal ?: (connection.contentLengthLong.takeIf { it > 0 }?.plus(offset) ?: -1L)
            connection.inputStream.use { input ->
                RandomAccessFile(partial, "rw").use { output ->
                    output.seek(offset)
                    val buffer = ByteArray(128 * 1024)
                    var received = offset
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        received += count
                        progress(received, total)
                    }
                }
            }
            check(partial.length() > 300_000_000L) { "模型文件不完整（${partial.length()} bytes）" }
            RandomAccessFile(partial, "r").use { file ->
                val magic = ByteArray(4)
                file.readFully(magic)
                check(String(magic, Charsets.US_ASCII) == "GGUF") { "下载文件不是有效的 GGUF 模型" }
            }
            check(partial.renameTo(target)) { "无法保存模型文件" }
        } finally {
            connection.disconnect()
        }
    }

    private val releases = mutableMapOf<String, Int>()

    internal suspend fun releaseCounts() = engineMutex.withLock { releases.toMap() }

    private fun release(engine: InferenceEngine, reason: String) {
        if (engine.state.value !is InferenceEngine.State.ModelReady &&
            engine.state.value !is InferenceEngine.State.Error) return
        engine.cleanUp()
        loadedPrompt = null
        releases[reason] = (releases[reason] ?: 0) + 1
    }

    internal suspend fun trimIfIdle(context: Context, reason: String = "explicit", claim: () -> Boolean) = engineMutex.withLock {
        if (!claim()) return@withLock
        val engine = AiChat.getInferenceEngine(context)
        release(engine, reason)
        PowerOptimizer.unloaded()
    }

    internal suspend fun classify(
        context: Context,
        instruction: String,
        isolated: Boolean = false,
        model: File = modelFile(context),
        systemPrompt: String = SYSTEM_PROMPT,
        report: (InferenceSample) -> Unit
    ): String = engineMutex.withLock {
        check(model.isFile) { "本地模型尚未下载" }
        val engine = AiChat.getInferenceEngine(context.applicationContext)
        engine.state.first { it !is InferenceEngine.State.Uninitialized && it !is InferenceEngine.State.Initializing }
        val planning = systemPrompt != SYSTEM_PROMPT
        val policy = if (isolated && !planning) null else PowerOptimizer.policy(context).let {
            if (planning) it.copy(idleMs = minOf(it.idleMs, 30_000L)) else it
        }
        PowerOptimizer.begin(policy)
        when {
            engine.state.value is InferenceEngine.State.Error -> release(engine, "error")
            isolated -> release(engine, "isolated")
            loadedPrompt != systemPrompt -> release(engine, "prompt_change")
        }
        val measurement = PerformanceMonitor.Measurement()
        var success = false
        try {
            when (engine.state.value) {
                is InferenceEngine.State.Initialized -> {
                    engine.loadModel(model.absolutePath)
                    policy?.let { engine.setThreadCount(it.threads) }
                    engine.setSystemPrompt(systemPrompt)
                    loadedPrompt = systemPrompt
                    measurement.loaded()
                }
                is InferenceEngine.State.ModelReady -> policy?.let { engine.setThreadCount(it.threads) }
                else -> error("本地模型当前不可用")
            }
            engine.resetToSystemPrompt(planning)
            engine.sendUserPrompt("/no_think\n用户指令：$instruction", predictLength = if (systemPrompt == SYSTEM_PROMPT) 96 else 192)
                .onEach { if (it.isNotBlank()) measurement.output() }
                .toList().joinToString("").trim().also { success = it.isNotBlank() }
        } finally {
            try {
                report(measurement.finish(context, success))
            } finally {
                if (isolated || policy == null || !success || policy.idleMs == 0L) {
                    release(engine, when {
                        !success -> "failed"
                        isolated -> "isolated"
                        policy?.hot == true -> "thermal"
                        else -> "memory"
                    })
                    PowerOptimizer.unloaded()
                } else {
                    PowerOptimizer.idle(context.applicationContext, policy)
                }
            }
        }
    }
}
