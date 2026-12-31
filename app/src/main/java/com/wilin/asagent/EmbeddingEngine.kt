package com.wilin.asagent

import androidx.core.content.edit
import android.content.Context
import android.net.Uri
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.math.sqrt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class EmbeddingEngine(private val app: Context? = null) {
    private val options = app?.getSharedPreferences("embedding_options", Context.MODE_PRIVATE)
    private val efficient = MutableStateFlow(options?.getBoolean("single_thread", false) == true)
    val singleThread = efficient.asStateFlow()

    fun setSingleThread(enabled: Boolean) {
        options?.edit { putBoolean("single_thread", enabled) }
        efficient.value = enabled
    }

    private val file = app?.let { File(it.noBackupFilesDir, "place-embedding.gguf") }
    private val lock = Mutex()
    private val status = MutableStateFlow(if (file?.isFile == true) "已安装 GGUF 句向量模型" else "内置概念向量")
    val state = status.asStateFlow()
    private val calibration = app?.let { File(it.noBackupFilesDir, "place-threshold.txt") }
    private val limit = MutableStateFlow(ThresholdCalibration.DEFAULT)
    val threshold = limit.asStateFlow()
    private var verifiedKey: String? = null

    private fun key(hash: String) = "${ThresholdCalibration.VERSION}:$hash"

    private fun loadThreshold(model: File) {
        if (verifiedKey != null || calibration?.isFile != true) return
        val id = key(digest(model))
        verifiedKey = id
        val profile = requireNotNull(calibration)
        val saved = runCatching { profile.readText().split(" ") }.getOrNull() ?: return
        if (saved.firstOrNull() == id) saved.getOrNull(1)?.toDoubleOrNull()
            ?.takeIf { it in ThresholdCalibration.grid }?.let { limit.value = it }
    }

    suspend fun resetThreshold() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (calibration?.isFile == true) check(calibration.delete())
            verifiedKey = null
            limit.value = ThresholdCalibration.DEFAULT
        }
    }

    // Called under evaluate's lock with the digest of the file used for inference.
    internal fun saveThreshold(hash: String, value: Double) {
        require(value in ThresholdCalibration.grid)
        val target = requireNotNull(calibration)
        val temp = File(target.parentFile, "place-threshold.tmp")
        val id = key(hash)
        temp.writeText("$id $value")
        check(temp.renameTo(target))
        verifiedKey = id
        limit.value = value
    }

    suspend fun restoreCalibration() = withContext(Dispatchers.IO) {
        lock.withLock { if (file?.isFile == true) loadThreshold(file) }
    }

    private var index = emptyMap<String, FloatArray>()

    private val expected = "5a88d266870fbd27c6f329df60de80e2d4cf3bbd5e6f080bd5c1b2e5abb12039"

    private fun digest(model: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        model.inputStream().use { input ->
            val bytes = ByteArray(65536)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                hash.update(bytes, 0, count)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun <T> evaluate(block: suspend (String, String, suspend (List<String>) -> List<FloatArray>, suspend (List<String>) -> List<FloatArray>) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val model = requireNotNull(file?.takeIf { it.isFile }) { "请先安装句向量模型" }
                val hash = digest(model)
                val label = if (hash == expected) "BGE-small-zh-v1.5 Q8_0" else "自选 GGUF"
                block("$label · ${hash.take(12)}", hash, { encode(model, it, 2) }, { encode(model, it, 1) })
            }
        }

    suspend fun configure(uri: Uri?, download: Boolean = false) = withContext(Dispatchers.IO) {
        lock.withLock {
            val target = requireNotNull(file)
            val temp = File(target.parentFile, "embedding.part")
            val previous = status.value
            var connection: HttpURLConnection? = null
            try {
                if (!download && uri == null) {
                    check(!target.exists() || target.delete())
                    status.value = "内置概念向量"
                } else {
                    status.value = "正在导入并验证句向量…"
                    val context = requireNotNull(app)
                    val stream = if (download) {
                        status.value = "正在下载 BGE 中文模型…"
                        connection = URL("https://huggingface.co/CompendiumLabs/bge-small-zh-v1.5-gguf/resolve/main/bge-small-zh-v1.5-q8_0.gguf").openConnection() as HttpURLConnection
                        connection.connectTimeout = 15000
                        connection.readTimeout = 30000
                        require(connection.responseCode == 200)
                        connection.inputStream
                    } else requireNotNull(context.contentResolver.openInputStream(requireNotNull(uri)))
                    stream.use { input ->
                        temp.outputStream().buffered().use { output ->
                            val buffer = ByteArray(65536)
                            var total = 0L
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                require(total <= if (download) 26472640L else 512L * 1024 * 1024)
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    temp.inputStream().use { input ->
                        require("GGUF".all { input.read() == it.code })
                    }
                    if (download) require(digest(temp) == expected)
                    val dim = encode(temp, listOf("地铁站")).single().size
                    ensureActive()
                    check(temp.renameTo(target))
                    status.value = "已安装 GGUF · $dim 维"
                }
                index = emptyMap()
                verifiedKey = null
                limit.value = ThresholdCalibration.DEFAULT
                calibration?.delete()
            } catch (e: CancellationException) {
                status.value = previous
                throw e
            } catch (_: Exception) {
                status.value = if (target.isFile) "操作失败，保留原模型" else "导入失败，使用内置概念向量"
            } finally {
                connection?.disconnect()
                temp.delete()
            }
        }
    }

    private suspend fun encode(model: File, texts: List<String>, threads: Int = 2): List<FloatArray> {
        val values = LocalModelRuntime.embed(requireNotNull(app), model, texts, threads)
        val dim = values.size / texts.size
        require(dim > 0 && dim * texts.size == values.size)
        return texts.indices.map { unit(values.copyOfRange(it * dim, (it + 1) * dim)) }
    }

    suspend fun invalidate() = lock.withLock { index = emptyMap() }

    suspend fun similarities(query: String, names: List<String>, context: TaskContext,
                             places: Map<String, String> = emptyMap()) =
        withContext(Dispatchers.Default) {
            lock.withLock {
                val vector = features(query)
                val baseline = names.associateWith {
                    if (minOf(it.length, query.length) < 2 && concepts.none { group -> query in group && it in group }) 0.0
                    else cosine(vector, features(it))
                }
                val constrained = context.hot || context.lowMemory || context.powerSave
                if (file?.isFile == true && !constrained && names.size < 256) {
                    try {
                        loadThreshold(file)
                        val missing = names.filterNot(index::containsKey)
                        val focus = if (limit.value < ThresholdCalibration.DEFAULT && places.size >= 2 &&
                            missing.size < 255 && query !in names) PlaceEvidence.focus(query) else null
                        val vectors = encode(file, missing + listOfNotNull(query, focus), if (efficient.value) 1 else 2)
                        ensureActive()
                        index = (index + missing.zip(vectors)).filterKeys { it in names }
                        status.value = "GGUF · ${vectors.last().size} 维 · 缓存 ${index.size} 项"
                        val raw = index.mapValues { cosine(vectors[missing.size], it.value) }
                        val focused = if (focus == null) emptyMap() else index.mapValues { cosine(vectors.last(), it.value) }
                        return@withLock ThresholdCalibration.combine(query, baseline, raw, limit.value, places = places, focused = focused)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        status.value = "模型推理失败，本次使用内置概念向量"
                    }
                } else if (file?.isFile == true) {
                    status.value = "受设备状态或索引规模限制，本次使用内置概念向量"
                }
                baseline
            }
        }

    private fun unit(vector: FloatArray): FloatArray {
        val norm = sqrt(vector.sumOf { it.toDouble() * it })
        require(norm.isFinite() && norm > 0)
        for (i in vector.indices) vector[i] = (vector[i] / norm).toFloat()
        return vector
    }

    internal fun cosine(a: FloatArray, b: FloatArray): Double =
        a.indices.sumOf { a[it].toDouble() * b[it] }.coerceIn(-1.0, 1.0)

    private fun features(text: String): FloatArray {
        val v = FloatArray(1024)
        val concept = concepts.indexOfFirst { text in it }
        if (concept >= 0) v[concept] = 8f
        for (n in 1..2) for (gram in text.windowed(n)) {
            val bucket = (gram.hashCode() and Int.MAX_VALUE) % 496
            v[32 + (n - 1) * 496 + bucket] += if (n == 1) 0.5f else 1f
        }
        return unit(v)
    }

    private val concepts = listOf(
        listOf("公司", "单位", "办公室", "工作地点", "工作的地方", "工作的单位", "上班的公司", "工作地", "上班的地方", "上班地点", "办公地点", "上班"),
        listOf("家", "家里", "住宅", "住处", "住所", "住的地方", "居住地", "家中"),
        listOf("学校", "校园", "上学的地方", "读书的地方", "上学"),
        listOf("健身房", "健身中心", "健身的地方", "锻炼的地方"),
        listOf("医院", "看病的地方", "就诊医院"),
        listOf("地铁站", "地铁口", "地铁入口", "坐地铁的地方"),
        listOf("停车场", "车库", "停车的地方", "停车位"),
        listOf("父母家", "爸妈家", "老爸老妈家", "父母住处")
    )
}
