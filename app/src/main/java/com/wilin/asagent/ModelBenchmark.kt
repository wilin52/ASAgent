package com.wilin.asagent

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal data class ModelRow(
    val input: String, val expected: AgentIntent, val actual: AgentIntent,
    val sample: InferenceSample?
) {
    val valid get() = actual !is AgentIntent.Invalid
    val correctAction get() = valid && expected::class == actual::class
    val passed get() = if (expected is AgentIntent.Answer) correctAction else expected == actual
}

internal data class BenchmarkState(
    val running: Boolean = false, val stopping: Boolean = false,
    val message: String = "", val rows: List<ModelRow> = emptyList()
)

internal class ModelBenchmark(private val context: Context) {
    private val archive = BenchmarkHistory(context)
    private val runs = MutableStateFlow(archive.read())
    val history = runs.asStateFlow()
    private val current = MutableStateFlow(BenchmarkState())
    val state = current.asStateFlow()

    fun reset() {
        if (current.value.running) return
        current.value = BenchmarkState()
        archive.save(emptyList())
        runs.value = emptyList()
    }

    fun stop() {
        if (current.value.running) current.update { it.copy(stopping = true, message = "本条完成后停止") }
    }

    suspend fun run(candidate: Uri?, personal: List<EvaluationCase>) {
        if (current.value.running) return
        if (candidate == null && !LocalModelRuntime.isInstalled(context)) {
            current.value = BenchmarkState(message = "请先在设置中下载本地小模型")
            return
        }
        current.value = BenchmarkState(running = true, message = "正在读取数据集和模型指纹…")
        var message = "评测中断"
        var temporary: File? = null
        try {
            val dataset = withContext(Dispatchers.IO) { EvaluationDataset.load(context, personal) }
            val cases = dataset.cases
            val model = if (candidate == null) LocalModelRuntime.modelFile(context)
                else File.createTempFile("candidate-", ".gguf", context.cacheDir).also { temporary = it }
            val fingerprint = withContext(Dispatchers.IO) {
                val digest = MessageDigest.getInstance("SHA-256")
                val stream = if (candidate == null) model.inputStream()
                    else requireNotNull(context.contentResolver.openInputStream(candidate))
                stream.buffered().use { input ->
                    val magic = ByteArray(4)
                    java.io.DataInputStream(input).readFully(magic)
                    require(magic.contentEquals("GGUF".toByteArray())) { "请选择 GGUF 模型文件" }
                    digest.update(magic)
                    temporary?.outputStream().use { output ->
                        output?.write(magic)
                        val buffer = ByteArray(256 * 1024)
                        while (!current.value.stopping) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                            output?.write(buffer, 0, count)
                        }
                    }
                }
                digest.digest().hexDigest()
            }
            for ((index, case) in cases.withIndex()) {
                if (current.value.stopping) break
                current.update { it.copy(message = "正在评测 ${index + 1} / ${cases.size}") }
                val (_, input, expected) = case
                var sample: InferenceSample? = null
                val actual = try {
                    withContext(Dispatchers.IO) {
                        val raw = LocalModelRuntime.classify(context, input, isolated = true, model = model) { sample = it }
                        AgentIntentParser.fromModel(raw)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    AgentIntent.Invalid("推理失败 · ${error.javaClass.simpleName}")
                }
                current.update { it.copy(rows = it.rows + ModelRow(input, expected, actual, sample)) }
            }
            val rows = current.value.rows
            message = when {
                rows.size != cases.size -> "已停止，显示已完成样例"
                rows.none { it.sample?.success == true } -> "没有有效推理输出，本次未归档"
                else -> {
                    val run = BenchmarkRun(System.currentTimeMillis(), fingerprint, dataset.version, dataset.protocol,
                        cases.indices.associate { cases[it].id to rows[it].passed },
                        rows.count { it.valid }, rows.count { it.correctAction },
                        rows.mapNotNull { it.sample?.takeIf { sample -> sample.success }?.elapsedMs })
                    val updated = (listOf(run) + runs.value).take(20)
                    archive.save(updated)
                    runs.value = updated
                    "评测完成 · ${dataset.version} · ${fingerprint.take(12)}"
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            message = "评测失败，请检查数据集、GGUF 文件和可用空间（${error.javaClass.simpleName}）"
        } finally {
            temporary?.delete()
            current.update { it.copy(running = false, stopping = false, message = message) }
        }
    }
}
