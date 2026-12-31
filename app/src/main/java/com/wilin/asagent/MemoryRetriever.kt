package com.wilin.asagent

import java.text.Normalizer

internal data class PlaceHit(val alias: String, val destination: String, val score: Double)

internal class MemoryRetriever(private val engine: EmbeddingEngine = EmbeddingEngine()) {
    private val prefix = Regex("^(?:我的|咱们的|我们的|我们|本人)")
    private val spaces = Regex("\\s+")

    private fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase().replace(spaces, "").replaceFirst(prefix, "")

    private fun score(query: String, name: String): Double {
        val target = normalize(name)
        if (query == target) return 1.0
        if (minOf(query.length, target.length) < 2) return 0.0
        if (target.contains(query) || query.contains(target)) return 0.8
        val a = query.windowed(2).toSet()
        val b = target.windowed(2).toSet()
        return 2.0 * a.intersect(b).size / (a.size + b.size)
    }

    suspend fun search(query: String, context: TaskContext): List<PlaceHit> {
        val places = context.memory?.places?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val key = normalize(query)
        if (key.isBlank()) return emptyList()
        val names = (places.keys + places.values).map(::normalize).filter(String::isNotBlank).distinct()
        val normalized = places.entries.associate { normalize(it.key) to normalize(it.value) }
        val scores = engine.similarities(key, names, context, normalized)
        return rank(key, places, scores)
    }

    internal fun rank(key: String, places: Map<String, String>, scores: Map<String, Double>, guard: Boolean = true, strict: Boolean = true, actions: Boolean = true, consensus: Boolean = true, events: Boolean = true): List<PlaceHit> {
        fun relevance(name: String) = maxOf(score(key, name), scores[normalize(name)] ?: 0.0)
        return places.mapNotNull { (alias, destination) ->
            if (guard && strict && actions && consensus && events &&
                PlaceEvidence.eventConflict(key, normalize(alias), normalize(destination))) return@mapNotNull null
            if (guard && strict && actions && consensus &&
                PlaceEvidence.mismatchedService(key, normalize(alias), normalize(destination))) return@mapNotNull null
            if (guard && strict && actions && PlaceEvidence.competing(key, normalize(alias), normalize(destination))) return@mapNotNull null
            if (guard && strict && PlaceEvidence.incompatible(key, normalize(alias), normalize(destination))) return@mapNotNull null
            if (guard && PlaceEvidence.conflict(key, normalize(alias), normalize(destination))) return@mapNotNull null
            PlaceHit(alias, destination, maxOf(relevance(alias), relevance(destination)))
        }.filter { it.score >= 0.65 }.sortedWith(compareByDescending<PlaceHit> { it.score }.thenBy { it.alias })
            .distinctBy { it.destination }.take(3)
    }
}
