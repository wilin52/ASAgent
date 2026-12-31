package com.wilin.asagent

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.ensureActive

internal class EmbeddingBenchmark(private val app: Context, private val engine: EmbeddingEngine,
    private val record: (List<BatteryPoint>, Int) -> Unit = { _, _ -> }
) {
    private val places = linkedMapOf(
        "公司" to "南山科技园", "家" to "阳光花园", "学校" to "实验中学",
        "健身房" to "活力运动中心", "医院" to "市人民医院", "地铁站" to "兴东地铁站",
        "停车场" to "中心地下车库", "父母家" to "幸福小区",
        "图书馆" to "市立图书馆", "机场" to "宝安国际机场"
    )
    private val queries = linkedMapOf(
        "办公室" to "公司", "上班的地方" to "公司", "住所" to "家", "平时住的地方" to "家",
        "校园" to "学校", "孩子上课的地方" to "学校", "健身中心" to "健身房", "练力量的场馆" to "健身房",
        "看病的地方" to "医院", "挂号就诊" to "医院", "地铁口" to "地铁站", "搭乘地铁的站点" to "地铁站",
        "车库" to "停车场", "停汽车的地方" to "停车场", "爸妈家" to "父母家", "双亲住的地方" to "父母家",
        "借书的地方" to "图书馆", "看书自习的场馆" to "图书馆", "坐飞机的地方" to "机场", "航站楼" to "机场"
    )
    private val negatives = listOf("海鲜餐厅", "电影院", "宠物店", "海边沙滩", "银行网点")

    // These phrases are never used for the v1 evaluation metrics.
    private val calibrationLabels = linkedMapOf(
        "写字楼办公区" to "公司", "上班打卡处" to "公司", "住宅小区" to "家",
        "家里" to "家", "学生上学的地方" to "学校", "中学校区" to "学校",
        "运动健身场所" to "健身房", "锻炼身体的场所" to "健身房",
        "门诊部" to "医院", "就医的地方" to "医院", "地下铁入口" to "地铁站",
        "轨道交通车站" to "地铁站", "汽车停放点" to "停车场", "地下停车区" to "停车场",
        "爸妈的住处" to "父母家", "父亲母亲的家" to "父母家",
        "公共阅览室" to "图书馆", "借阅图书" to "图书馆",
        "民航客运站" to "机场", "飞机起降场" to "机场"
    )
    private val distractors = listOf("公交总站", "火车站", "长途客运中心", "商场", "体育用品店",
        "书店", "药房", "加油站", "咖啡馆", "美食街", "洗车店", "酒店",
        "购物的地方", "寄包裹的地方", "搭乘公交的车站", "游泳的场馆", "购物中心", "邮局", "办证的地点", "快递柜")

    private fun report(label: String, rows: Map<String, List<String>>): String {
        val ranks = queries.mapValues { (text, expected) -> rows.getValue(text).indexOf(expected) + 1 }
        fun recall(k: Int) = "%.1f%%".format(100.0 * ranks.values.count { it in 1..k } / ranks.size)
        val falseHits = negatives.count { rows.getValue(it).isNotEmpty() }
        val missed = ranks.filterValues { it !in 1..3 }.keys.joinToString("、")
        return "$label · R@1 ${recall(1)} · R@3 ${recall(3)} · 误召 $falseHits/${negatives.size}" +
            if (missed.isEmpty()) "" else "\n漏召 $missed"
    }

    suspend fun run(power: Boolean, calibrate: Boolean = false, rounds: Int = 1, compareThreads: Boolean = false, progress: (String) -> Unit): String = engine.evaluate { model, hash, encode, eco ->
        val all = queries.keys + negatives
        val names = (places.keys + places.values).toList()
        val texts = names + all
        val start = SystemClock.elapsedRealtime()
        val vectors = texts.zip(encode(texts)).toMap()
        val ms = SystemClock.elapsedRealtime() - start
        val base = EmbeddingEngine()
        val retriever = MemoryRetriever(base)
        val baseline = all.associateWith { base.similarities(it, names, TaskContext()) }
        val raw = all.associateWith { query ->
            names.associateWith { engine.cosine(vectors.getValue(query), vectors.getValue(it)) }
        }
        fun ranked(scores: Map<String, Map<String, Double>>) = scores.mapValues { (q, values) ->
            retriever.rank(q, places, values).map { it.alias }
        }
        fun pure(threshold: Double) = raw.mapValues { (_, values) ->
            places.mapValues { (a, d) -> maxOf(values.getValue(a), values.getValue(d)) }
                .filterValues { it >= threshold }.entries.sortedByDescending { it.value }.take(3).map { it.key }
        }
        fun hybrid(threshold: Double) = ranked(raw.mapValues { (q, scores) ->
            ThresholdCalibration.combine(q, baseline.getValue(q), scores, threshold, places = places)
        })
        val training = calibrationLabels.keys + distractors
        check(training.intersect(all).isEmpty())
        val trainingVectors = training.zip(encode(training.toList())).toMap()
        val features = training.associateWith { base.similarities(it, names, TaskContext()) }
        val semantic = training.associateWith { query ->
            names.associateWith { engine.cosine(trainingVectors.getValue(query), vectors.getValue(it)) }
        }
        val scores = ThresholdCalibration.grid.map { t ->
            val rows = ranked(semantic.mapValues { (q, sim) ->
                ThresholdCalibration.combine(q, features.getValue(q), sim, t, places = places)
            })
            CalibrationScore(t,
                calibrationLabels.count { (q, expected) -> rows.getValue(q).firstOrNull() == expected },
                calibrationLabels.count { (q, expected) -> expected in rows.getValue(q) },
                distractors.count { rows.getValue(it).isNotEmpty() })
        }
        val chosen = ThresholdCalibration.choose(scores)
        val initial = scores.single { it.threshold == ThresholdCalibration.DEFAULT }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        progress("正在验证扩展地点集…")
        val expanded = PlaceChallenge(app, training + all)
        val challenge = expanded.compare(engine, chosen.threshold, encode)
        progress("正在评测未参与校准的地点类别…")
        val unseen = PlaceChallenge(app, training + all + expanded.positives.keys + expanded.negatives, "place_unseen.json")
        val knownNames = names + expanded.places.keys + expanded.places.values
        require((unseen.places.keys + unseen.places.values).none { it in knownNames })
        val generalization = unseen.compare(engine, chosen.threshold, encode)
        val transfer = PlaceChallenge(app, training + all + expanded.positives.keys + expanded.negatives +
            unseen.positives.keys + unseen.negatives, "place_transfer.json")
        val prior = knownNames + unseen.places.keys + unseen.places.values
        require((transfer.places.keys + transfer.places.values).none { it in prior })
        val verification = transfer.compare(engine, chosen.threshold, encode)
        val previous = listOf(expanded, unseen, transfer)
        val audit = PlaceChallenge(app, training + all + previous.flatMap { it.positives.keys + it.negatives },
            "place_audit.json")
        require((audit.places.keys + audit.places.values).none { it in prior || it in transfer.places || it in transfer.places.values })
        val auditReport = audit.compare(engine, chosen.threshold, encode)
        val development = previous + audit
        val reserved = training + all + names + development.flatMap {
            it.positives.keys + it.negatives + it.places.keys + it.places.values
        }
        val holdout = PlaceChallenge(app, reserved.toSet(), "place_holdout.json")
        val held = holdout.places.keys + holdout.places.values + holdout.positives.keys + holdout.negatives
        fun canonical(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .lowercase().filterNot(Char::isWhitespace)
        require(held.map(::canonical).toSet().size == 140 &&
            held.map(::canonical).intersect(reserved.map(::canonical).toSet()).isEmpty())
        val independent = holdout.compare(engine, chosen.threshold, encode)
        val priorItems = (reserved + held).toSet()
        val blind = PlaceChallenge(app, priorItems, "place_blind.json")
        val fresh = blind.places.keys + blind.places.values + blind.positives.keys + blind.negatives
        require(fresh.map(::canonical).toSet().size == 112 &&
            fresh.map(::canonical).intersect(priorItems.map(::canonical).toSet()).isEmpty())
        val blindReport = blind.compare(engine, chosen.threshold, encode)
        val known = (priorItems + fresh).map(::canonical).toSet()
        val probe = PlaceChallenge(app, known, "place_probe.json")
        val probeItems = probe.places.keys + probe.places.values + probe.positives.keys + probe.negatives
        require(probeItems.map(::canonical).toSet().size == 112 && probeItems.none { canonical(it) in known })
        val probeReport = probe.compare(engine, chosen.threshold, encode)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (calibrate) engine.saveThreshold(hash, chosen.threshold)
        val result = listOf("$model · ${vectors.values.first().size} 维 · v8",
            "校准集 R@3 命中 ${initial.top3} → ${chosen.top3}/20 · 误召 ${initial.falseHits} → ${chosen.falseHits}/20",
            (if (calibrate) "已应用" else "建议") + "阈值 ${chosen.threshold}",
            "固定评测 · 10 个地点 · 20 正例 · 5 负例 · ${texts.size} 条编码 $ms ms",
            report("内置", ranked(baseline)), report("纯模型 ≥0.75", pure(ThresholdCalibration.DEFAULT)),
            report("默认混合", hybrid(ThresholdCalibration.DEFAULT)),
            report("校准混合", hybrid(chosen.threshold)),
            report("纯模型诊断 ≥0.65", pure(0.65)),
            report("纯模型诊断 ≥0.55", pure(0.55)), challenge, generalization, verification, auditReport, independent, blindReport, probeReport).joinToString("\n")
        if (!power) return@evaluate result
        if (compareThreads) {
            val checkVectors = eco(texts)
            val similarity = texts.indices.minOf { engine.cosine(vectors.getValue(texts[it]), checkVectors[it]) }
            check(similarity >= 0.999) { "线程配置切换后向量一致性不足" }
            val comparison = ThreadComparison.run(app, rounds, record, progress) { threads ->
                if (threads == 1) eco(texts) else encode(texts)
            }
            return@evaluate ThreadComparison.report(comparison, similarity, result)
        }
        val meter = PowerMeasurement(app)
        require(rounds in 1..5)
        val pairs = mutableListOf<PowerPair>()
        val reports = mutableListOf<String>()
        repeat(rounds) { i ->
            val order = if (i % 2 == 0) listOf(false, true) else listOf(true, false)
            val windows = mutableMapOf<Boolean, PowerWindow>()
            for (load in order) {
                val phase = if (load) "推理" else "空闲"
                progress("第 ${i + 1}/$rounds 轮 · $phase · 请保持前台")
                if (rounds > 1) kotlinx.coroutines.delay(2000)
                val window = if (!load) meter.window(record) else meter.window(record) {
                    val policy = PowerOptimizer.policy(app)
                    check(!policy.hot && !policy.lowMemory) { "设备高热或内存紧张，已停止" }
                    encode(texts)
                }
                windows[load] = window
                reports += "第${i+1}轮 $phase · ${window.details}"
            }
            val pair = PowerPair(windows.getValue(false), windows.getValue(true))
            pairs += pair
            reports += pair.deltaMw?.let { "本轮增量 %.1f mW".format(it) } ?: "本轮无法可靠比较"
        }
        val summary = if (rounds > 1) PowerComparison.summary(pairs) else ""
        listOf(summary, reports.joinToString("\n"), result).filter { it.isNotBlank() }.joinToString("\n")
    }
}
