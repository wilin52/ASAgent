package com.wilin.asagent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal class PlaceChallenge(context: Context, reserved: Set<String>, asset: String = "place_challenge.json") {
    val places = linkedMapOf<String, String>()
    val positives = linkedMapOf<String, String>()
    val negatives: List<String>
    val version: String

    private fun JSONArray.strings() = List(length()) { getString(it).trim() }

    init {
        val root = JSONObject(context.assets.open(asset).bufferedReader().use { it.readText() })
        version = root.getString("version")
        val entries = root.getJSONArray("places")
        repeat(entries.length()) { index ->
            val item = entries.getJSONObject(index)
            val alias = item.getString("alias").trim()
            val place = item.getString("destination").trim()
            require(alias.isNotEmpty() && place.isNotEmpty() && alias !in places && place !in places.values)
            places[alias] = place
            val questions = item.getJSONArray("queries").strings()
            require(questions.isNotEmpty())
            questions.forEach { require(positives.put(it, alias) == null) }
        }
        negatives = root.getJSONArray("negatives").strings()
        val queries = positives.keys.toList() + negatives
        require(positives.isNotEmpty() && negatives.isNotEmpty() && queries.size == queries.distinct().size)
        require(queries.none { it.isBlank() || it in reserved || it in places || it in places.values })
    }

    suspend fun compare(
        engine: EmbeddingEngine, threshold: Double, encode: suspend (List<String>) -> List<FloatArray>
    ): String {
        val names = (places.keys + places.values).toList()
        val queries = positives.keys + negatives
        val cores = queries.associateWith { PlaceEvidence.focus(it) }
        val texts = (names + queries + cores.values.filterNotNull()).distinct()
        val vectors = texts.chunked(128).flatMap { batch -> batch.zip(encode(batch)) }.toMap()
        val base = EmbeddingEngine()
        val retriever = MemoryRetriever(base)
        val features = queries.associateWith { base.similarities(it, names, TaskContext()) }
        val raw = queries.associateWith { q ->
            names.associateWith { engine.cosine(vectors.getValue(q), vectors.getValue(it)) }
        }
        val focused = cores.mapValues { (_, core) ->
            if (core == null) emptyMap() else names.associateWith {
                engine.cosine(vectors.getValue(core), vectors.getValue(it))
            }
        }
        fun report(label: String, limit: Double, enrich: Boolean, rescue: Boolean = false, strict: Boolean = false, actions: Boolean = false, consensus: Boolean = false, v8: Boolean = false): String {
            val rows = raw.mapValues { (q, scores) ->
                val fused = ThresholdCalibration.combine(q, features.getValue(q), scores, limit, enrich, if (rescue) places else emptyMap(), strict, actions, consensus,
                    if (v8) focused.getValue(q) else emptyMap())
                retriever.rank(q, places, fused, guard = enrich, strict = strict, actions = actions, consensus = consensus, events = v8).map { it.alias }
            }
            val rank = positives.mapValues { (q, target) -> rows.getValue(q).indexOf(target) + 1 }
            val wrong = negatives.filter { rows.getValue(it).isNotEmpty() }
            fun recall(k: Int) = "%.1f%%".format(100.0 * rank.values.count { it in 1..k } / rank.size)
            val misses = rank.filterValues { it == 0 }.keys.take(4)
            return "$label · R@1 ${recall(1)} · R@3 ${recall(3)} · 误召 ${wrong.size}/${negatives.size}" +
                if (v8) "\n漏召举例 ${misses.joinToString()}\n误召举例 ${wrong.take(4).joinToString()}" else ""
        }
        return listOf("$version · ${places.size} 地点 · ${positives.size} 正例 · ${negatives.size} 负例",
            report("默认", 0.75, false), report("同阈值未增强", threshold, false),
            report("v4 跨类别", threshold, true, true), report("v5 双重核对", threshold, true, true, true),
            report("v6 动作与地点", threshold, true, true, true, true),
            report("v7 双名称", threshold, true, true, true, true, true),
            report("v8 核心短语", threshold, true, true, true, true, true, true)).joinToString("\n")
    }
}
