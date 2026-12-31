package com.wilin.asagent

/** Domain evidence is useful only when supported by the embedding model. */
internal object PlaceEvidence {
    private val cues = mapOf(
        "公司" to "办公|上班|工作单位|打卡",
        "父母家" to "父母|双亲|爸.*妈|妈.*爸",
        "家" to "自家|居住|自己住|平时住|回住处",
        "学校" to "上学|放学|上课|校园|读书",
        "健身房" to "健身|力量训练|练力量|举铁|撸铁|哑铃|有氧",
        "医院" to "看病|就医|就诊|挂号(?!信)|门诊|急诊|坐诊",
        "地铁站" to "地铁|地下铁|轨道交通",
        "停车场" to "停车|停放.*车|车.*停放|车库",
        "图书馆" to "借书|还书|归还图书|借阅|阅览|自习",
        "机场" to "航站楼|飞机|航班|登机|民航",
        "高铁站" to "高铁|动车|铁路客运",
        "超市" to "日用品|生鲜|采购食材|生活卖场",
        "银行" to "存款|取钱|取款|办.*银行卡",
        "电影院" to "看电影|放映|影城|看大片",
        "药店" to "买.*药|配药|药房",
        "加油站" to "加油|汽油|燃油",
        "邮局" to "寄信|邮票|明信片|挂号信",
        "游泳馆" to "泳池|游泳|蛙泳|自由泳",
        "酒店" to "住宿|宾馆|旅馆|入住",
        "公园" to "公园|绿地|散步|遛弯"
    ).mapValues { Regex(it.value) }

    // A facility inside or near a place is often a different destination.
    private val otherPoi = Regex("用品|器材|器械|专卖|售票|博物馆|宠物|大巴|共享|公交|维修|服务中心|自助机|周边|旁边|附近|对面|门口的")

    // A named business, competing facility or adjacent shop should not inherit the
    // category of the nearest remembered place just because a few characters match.
    private val adjacent = Regex("(旁边|附近|对面|隔壁|门口|周边)的?.+")
    private val business = Regex("用品|器材|器械|专卖|零售|维修|配件|销售|批发|商城|设备|售票|报名")
    private val facility = Regex("(中心|大厅|车站|货运站|市场|学校|学院|医院|诊所|场|馆|局|所|站|店|院|厅|厂|室|园|城)$")
    private val generic = "的去在和了想我这家店场馆中心地方区域位置门点里那楼市区路室站所厅做买给打"
    private val retail = Regex("买|卖|购买|选购|喝|吃|订购")
    private val activity = Regex("参加|上课|训练|演出|展览|表演|欣赏|听|参观|观看|学习|考试|办理")

    fun incompatible(query: String, alias: String, destination: String): Boolean {
        if (query == alias || query == destination || query in alias || query in destination) return false
        val landmark = adjacent.find(query)?.let { query.substring(0, it.range.first) }
        if (landmark != null && !adjacent.containsMatchIn(destination) &&
            (landmark.contains(alias) || landmark.contains(destination))) return true
        if (alias in cues && cues.getValue(alias).containsMatchIn(query)) return false
        val label = alias + destination
        if (business.containsMatchIn(query) && !business.containsMatchIn(label)) return true
        val shared = query.any { it !in generic && it in label }
        if (shared) return false
        if (retail.containsMatchIn(query) && activity.containsMatchIn(label)) return true
        return query.length >= 3 && facility.containsMatchIn(query) && !descriptive.containsMatchIn(query)
    }

    fun conflict(query: String, alias: String, destination: String): Boolean {
        if (query == alias || query == destination || alias !in cues) return false
        return otherPoi.containsMatchIn(query) &&
            (query.contains(alias) || cues.getValue(alias).containsMatchIn(query)) &&
            !otherPoi.containsMatchIn(destination)
    }

    fun fuse(query: String, names: Map<String, Double>, raw: Map<String, Double>): Map<String, Double> {
        if (query.length <= 3 || otherPoi.containsMatchIn(query)) return names
        val category = cues.entries.firstOrNull { it.value.containsMatchIn(query) }?.key ?: return names
        val similarity = raw[category] ?: return names
        if (similarity < 0.45) return names
        val boost = 0.65 + 0.25 * similarity
        return names + (category to maxOf(names.getValue(category), boost))
    }

    private val descriptive = Regex("的|平时|经常|常去|哪里|地方|帮我|想要|可以|乘坐|办理|参加|参观|训练|服务|体验|做个|给.{1,6}[做打]|带.{1,5}去")

    // Semantic rescue does not use the category vocabulary. Compare different destinations,
    // not alias and name of the same destination. Never promote an ambiguous neighbour.
    fun rescue(
        query: String, places: Map<String, String>, scores: Map<String, Double>,
        raw: Map<String, Double>, calibrated: Double, strict: Boolean = true
    ): Map<String, Double> {
        val description = descriptive.containsMatchIn(query)
        if (query.length <= 3 || (!strict && !description) || otherPoi.containsMatchIn(query) || scores.values.any { it >= 0.65 }) return scores
        val candidates = places.entries.mapNotNull { (alias, destination) ->
            val a = raw[alias] ?: return@mapNotNull null
            val b = raw[destination] ?: return@mapNotNull null
            Triple(destination, if (a >= b) alias else destination, maxOf(a, b))
        }.sortedByDescending { it.third }.distinctBy { it.first }
        if (candidates.size < 2) return scores
        val (destination, winner, best) = candidates.first()
        if (places.any { (alias, name) -> name == destination && alias in cues }) return scores
        val margin = best - candidates[1].third
        val agreement = places.any { (alias, name) ->
            name == destination && alias != name &&
                minOf(raw[alias] ?: -1.0, raw[name] ?: -1.0) >= 0.50
        }
        if (strict) {
            val winnerNames = places.filterValues { it == destination }.keys
            if (winnerNames.all { incompatible(query, it, destination) }) return scores
            if (!description) {
                // Short action phrases need a distinctive phrase and a clear semantic lead.
                val unique = query.windowed(2).any { term ->
                    term.none { it in generic } && winnerNames.any { term in it } &&
                        places.none { (a, d) -> d != destination && (term in a || term in d) }
                }
                if (!unique || best < 0.60 || margin < 0.09 || facility.containsMatchIn(query)) return scores
            }
            val overlap = query.any { c -> c !in generic && (c in destination || winnerNames.any { c in it }) }
            if (!overlap && (!agreement || margin < 0.075)) return scores
            if (!overlap && retail.containsMatchIn(query) && best < 0.70) return scores
        }
        val floor = maxOf(0.55, calibrated - 0.16)
        if (best < floor || margin < (if (agreement) 0.045 else 0.09)) return scores
        return scores + (winner to (0.65 + (best - floor) * 0.25))
    }

    private val alternative = Regex("培训|专营|经销|批发|用品|器材|设备|配件|维修|租赁|事务所|研究所|生产厂|展销|报名|售票|销售|装备|招聘|博物馆")
    private val action = Regex("想|去|给|帮|带|找|做|打|办|买|卖|看|听|学|练|取|送|吃|喝|换|约|订|体验|试|玩|修|挑|逛|参加|办理|拿|搭|坐|洗|拍|剪|寄|退|租|借|还|去哪|哪里|地方")

    fun competing(query: String, alias: String, destination: String): Boolean {
        if (alias in cues) return false // Existing categories have their own conflict rules.
        if (query == alias || query == destination || query in alias || query in destination) return false
        val label = alias + destination
        if (alternative.findAll(query).any { it.value !in label }) return true
        val other = facility.find(query)?.value ?: return false
        return query.length >= 3 && !descriptive.containsMatchIn(query) &&
            !action.containsMatchIn(query) && !alias.endsWith(other) && !destination.endsWith(other)
    }

    // No category dictionary: a request must lead the next distinct destination
    // and have support from two names or a unique content phrase.
    fun actionRescue(query: String, places: Map<String, String>, raw: Map<String, Double>,
                     scores: Map<String, Double>): Map<String, Double> {
        if (query.length < 4 || !action.containsMatchIn(query) || otherPoi.containsMatchIn(query) ||
            facility.containsMatchIn(query) || scores.values.any { it >= 0.65 }) return scores
        val ranked = places.mapNotNull { (a, d) ->
            val x = raw[a] ?: return@mapNotNull null
            val y = raw[d] ?: return@mapNotNull null
            Triple(a, d, maxOf(x, y))
        }.sortedByDescending { it.third }.distinctBy { it.second }
        if (ranked.size < 2) return scores
        val (alias, name, best) = ranked.first()
        if (alias in cues || incompatible(query, alias, name) || competing(query, alias, name)) return scores
        val unique = query.windowed(2).any { term ->
            term.none { it in generic } && (term in alias || term in name) &&
                places.none { (a, d) -> d != name && (term in a || term in d) }
        }
        val dual = alias != name && minOf(raw.getValue(alias), raw.getValue(name)) >= 0.50
        val lead = best - ranked[1].third
        if (!(unique && best >= 0.52 && lead >= 0.055 ||
                dual && best >= 0.59 && lead >= 0.095)) return scores
        val winner = if (raw.getValue(alias) >= raw.getValue(name)) alias else name
        return scores + (winner to (0.65 + lead * 0.05))
    }

    private val specializedService = Regex("保养|清洗|摄影|加工|回收|展会|收藏展|大排档|修理|售后|代办|出租|二手|配送|托运|仓储|报名|批发")
    private val venue = Regex("剧院|音乐厅|运动场|体育场|球场|展馆|演艺厅|博物院")
    private val request = Regex("想|要|给|帮|带|找|做|打|办|买|卖|看|听|学|练|取|送|吃|喝|换|约|订|试|玩|修|挑|逛|拿|搭|坐|洗|拍|剪|寄|退|租|借|还|乘|教|体验|去哪|哪里|地方")

    fun mismatchedService(query: String, alias: String, name: String): Boolean {
        if (query == alias || query == name || query in alias || query in name || alias in cues) return false
        val label = alias + name
        if (specializedService.findAll(query).any { it.value !in label }) return true
        if (venue.containsMatchIn(label) && retail.containsMatchIn(query)) return true
        // A short, competing POI needs more than a single shared character.
        return query.length in 3..6 && facility.containsMatchIn(query) &&
            !request.containsMatchIn(query) && !descriptive.containsMatchIn(query) &&
            query.windowed(2).none { it in alias || it in name }
    }

    // Require the two name views to support the same winner, without extra inference.
    fun consensus(query: String, places: Map<String, String>, raw: Map<String, Double>,
                  scores: Map<String, Double>): Map<String, Double> {
        if (query.length < 4 || scores.values.any { it >= 0.65 } || !request.containsMatchIn(query) ||
            adjacent.containsMatchIn(query) || business.containsMatchIn(query) ||
            facility.containsMatchIn(query) && !query.endsWith("店") && !query.endsWith("馆")) return scores
        val rows = places.mapNotNull { (a, d) ->
            val left = raw[a] ?: return@mapNotNull null
            val right = raw[d] ?: return@mapNotNull null
            Triple(a, d, 0.65 * maxOf(left, right) + 0.35 * minOf(left, right))
        }.sortedByDescending { it.third }.distinctBy { it.second }
        if (rows.size < 2) return scores
        val (alias, name, score) = rows.first()
        if (alias in cues || alias == name || mismatchedService(query, alias, name) ||
            competing(query, alias, name) || incompatible(query, alias, name)) return scores
        val lead = score - rows[1].third
        val left = raw.getValue(alias)
        val right = raw.getValue(name)
        val runnerUp = places.filterValues { it != name }.entries.maxOf {
            maxOf(raw[it.key] ?: -1.0, raw[it.value] ?: -1.0)
        }
        if (maxOf(left, right) - runnerUp < 0.035) return scores
        val bothLead = rows.drop(1).all { left > raw.getValue(it.first) && right > raw.getValue(it.second) }
        val common = query.any { it !in generic && (it in alias || it in name) }
        if (minOf(left, right) < 0.43 || score < 0.505 || lead < 0.06 ||
            (!bothLead && !(common && lead >= 0.10))) return scores
        return scores + ((if (left >= right) alias else name) to (0.65 + lead * 0.05))
    }

    private val event = Regex("(作品展|艺术展|主题展|展览会|博览会|展销会|音乐节|比赛现场|发布会|交易会|展览|展区|特展|展)$")
    private val prefix = Regex("^(?:请|带我|帮我|平时|经常|上次|今天|下班|我|想要|想|要|去|找个|找|可以|给我|约人)+")
    private val suffix = Regex("(?:的地方|的场所|的场地|的店|的那家店|的铺子|的商店|的场馆|哪里)$")

    fun eventConflict(query: String, alias: String, name: String): Boolean {
        if (query == alias || query == name || query in alias || query in name) return false
        return event.containsMatchIn(query) && !event.containsMatchIn(alias) && !event.containsMatchIn(name)
    }

    fun focus(query: String): String? {
        if (query.length !in 4..64 || adjacent.containsMatchIn(query) || event.containsMatchIn(query) ||
            business.containsMatchIn(query) || specializedService.containsMatchIn(query)) return null
        val core = query.replaceFirst(prefix, "").replaceFirst(suffix, "")
        return core.takeIf { it.length >= 2 && it != query && it.any { c -> c !in generic } }
    }

    fun rerank(query: String, places: Map<String, String>, raw: Map<String, Double>,
               focused: Map<String, Double>, scores: Map<String, Double>): Map<String, Double> {
        if (focused.isEmpty() || scores.values.any { it >= 0.65 } || focus(query) == null) return scores
        val rows = places.mapNotNull { (a, d) ->
            val original = maxOf(raw[a] ?: return@mapNotNull null, raw[d] ?: return@mapNotNull null)
            val short = maxOf(focused[a] ?: return@mapNotNull null, focused[d] ?: return@mapNotNull null)
            Triple(a, d, (original + short) / 2)
        }.sortedByDescending { it.third }.distinctBy { it.second }
        if (rows.size < 2) return scores
        val (a, d, best) = rows.first()
        val margin = best - rows[1].third
        if (a in cues || best < 0.51 || margin < 0.065 || competing(query, a, d) ||
            incompatible(query, a, d) || mismatchedService(query, a, d) || eventConflict(query, a, d)) return scores
        for (view in listOf(raw, focused)) {
            val top = maxOf(view.getValue(a), view.getValue(d))
            if (top < 0.46 || rows.drop(1).any {
                maxOf(view.getValue(it.first), view.getValue(it.second)) > top - 0.025
            }) return scores
        }
        return scores + (a to (0.65 + 0.05 * margin))
    }
}
