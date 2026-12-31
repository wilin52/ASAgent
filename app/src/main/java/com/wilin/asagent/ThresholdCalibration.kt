package com.wilin.asagent

internal data class CalibrationScore(val threshold: Double, val first: Int, val top3: Int, val falseHits: Int)

internal object ThresholdCalibration {
    const val DEFAULT = 0.75
    const val VERSION = "places-v8"
    val grid = listOf(0.55, 0.575, 0.60, 0.625, 0.65, 0.675, 0.70, 0.725, DEFAULT, 0.80, 0.85)

    // Keep the existing false-positive budget. Prefer a stricter threshold on ties.
    fun choose(rows: List<CalibrationScore>): CalibrationScore {
        val fallback = rows.single { it.threshold == DEFAULT }
        return rows.filter { it.falseHits <= fallback.falseHits && it.first >= fallback.first }
            .maxWith(compareBy<CalibrationScore> { it.top3 }.thenBy { it.first }
                .thenByDescending { it.falseHits }.thenBy { it.threshold })
            .let { if (it.copy(threshold = DEFAULT) == fallback) fallback else it }
    }

    // Preserve the production ranker's 0.65 cutoff for lexical evidence.
    private val description = Regex("的(地方|场所|位置|场馆|地点|区域|站点)|上班|上学|办公|居住|住处|就医|就诊|健身|锻炼|停放|停车|搭乘|乘坐|借阅|阅览|自习|起降|看病|打卡")

    fun effective(query: String, threshold: Double): Double {
        // Short place names often have close but unrelated neighbours (e.g. different stations).
        if (query.length <= 3 || !description.containsMatchIn(query)) return maxOf(DEFAULT, threshold)
        return threshold
    }

    fun combine(query: String, base: Map<String, Double>, raw: Map<String, Double>, calibrated: Double, enrich: Boolean = true,
                places: Map<String, String> = emptyMap(), strict: Boolean = true, actions: Boolean = true, consensus: Boolean = true,
                focused: Map<String, Double> = emptyMap()): Map<String, Double> {
        val threshold = effective(query, calibrated)
        val scores = raw.mapValues { (name, score) ->
            val adjusted = when {
                score < threshold -> 0.0
                threshold >= 0.65 || score >= DEFAULT -> score
                else -> 0.65 + (score - threshold) * 0.10 / (DEFAULT - threshold)
            }
            maxOf(base.getValue(name), adjusted)
        }
        if (!enrich || calibrated >= DEFAULT) return scores
        val fused = PlaceEvidence.fuse(query, scores, raw)
        val rescued = PlaceEvidence.rescue(query, places, fused, raw, calibrated, strict)
        if (!strict || !actions) return rescued
        val actionScores = PlaceEvidence.actionRescue(query, places, raw, rescued)
        if (!consensus) return actionScores
        val agreed = PlaceEvidence.consensus(query, places, raw, actionScores)
        return PlaceEvidence.rerank(query, places, raw, focused, agreed)
    }
}
