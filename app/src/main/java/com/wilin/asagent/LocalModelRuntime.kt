package com.wilin.asagent

import android.content.Context
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
    private const val SYSTEM_PROMPT = "你是手机语音助手的本地意图解析器。用户输入后只输出一个JSON对象，不要解释、不要Markdown、不要思考过程。导航请求输出{\"action\":\"navigate\",\"destination\":\"纯地点名称\",\"mode\":\"drive|transit|walk|bike\"}；默认驾车，公交或地铁用transit，步行用walk，骑行用bike。提醒请求输出{\"action\":\"reminder\",\"task\":\"提醒内容\",\"minutes\":整数}。其他请求输出{\"action\":\"answer\",\"text\":\"简短中文回答\"}。不要编造联系人或地点。"
    private val engineMutex = Mutex()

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

    suspend fun classify(context: Context, instruction: String): String = engineMutex.withLock {
        val file = modelFile(context)
        check(isInstalled(context)) { "本地模型尚未下载" }
        val engine = AiChat.getInferenceEngine(context.applicationContext)
        engine.state.first { it !is InferenceEngine.State.Uninitialized && it !is InferenceEngine.State.Initializing }
        when (engine.state.value) {
            is InferenceEngine.State.Initialized -> {
                engine.loadModel(file.absolutePath)
                engine.setSystemPrompt(SYSTEM_PROMPT)
            }
            is InferenceEngine.State.ModelReady -> Unit
            else -> error("本地模型当前不可用：${engine.state.value}")
        }
        engine.sendUserPrompt("/no_think\n用户指令：$instruction", predictLength = 96)
            .toList().joinToString("").trim()
    }
}
