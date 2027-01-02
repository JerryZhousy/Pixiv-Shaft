package ceui.pixiv.pnr

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/**
 * 纯 Kotlin 推理引擎：1:1 复现电脑端 `core/model_export.py` 与 `recommend.py` 的评分、
 * 标签解释、系列归并与 MMR 多样性重排逻辑（零 sklearn / Python 依赖）。
 */
data class PnrNumericSpec(
    val col: String,
    val log1p: Boolean,
    val mean: Double,
    val scale: Double,
    val coef: Double,
)

data class PnrFlagSpec(
    val col: String,
    val coef: Double,
)

data class PnrTitleEncoderSpec(
    val model: String,
    val dim: Int,
    val maxLen: Int,
    val modelSha256: String,
    val vocabSha256: String,
    val modelSize: Long,
    val vocabSize: Long,
    val includeSeries: Boolean = false,
)

data class PnrSeriesSeed(
    val id: Long,
    val title: String,
    val pos: Int = 0,
    val total: Int = 0,
)

data class PnrSourcesSpec(
    val subscribeTags: List<String> = emptyList(),
    val topSeries: List<PnrSeriesSeed> = emptyList(),
)

data class PnrTower(
    val intercept: Double,
    val tags: Map<String, Pair<Double, Double>>,
    val tagPairs: Map<String, Pair<Double, Double>>,
    val authorOnehot: Map<String, Double>,
    val numeric: List<PnrNumericSpec>,
    val flags: List<PnrFlagSpec>,
    val titleEmb: FloatArray = FloatArray(0),
)

data class PnrCombiner(
    val a: Double,
    val b: Double,
    val c: Double,
    val logitCap: Double,
)

data class PnrStats(
    val prior: Double,
    val tagRates: Map<String, Double>,
    val authorStats: Map<String, Pair<Int, Double>>,
    val seriesRates: Map<String, Double>,
)

data class PnrRules(
    val nonContentTags: Set<String>,
    val wishTags: Set<String>,
    val blockedTags: List<String>,
    val boostMap: Map<String, Double>,
    val minScore: Double,
    val diversity: Boolean,
    val mmrLambda: Double,
    val maxPerAuthor: Int,
    val onlyChinese: Boolean,
    val minTextLength: Int,
    val minTextLengthSeries: Int,
    val tagAliases: Map<String, String> = emptyMap(),
)

data class PnrNovelInput(
    val id: Long,
    val title: String,
    val caption: String,
    val userId: Long,
    val userName: String,
    val rawTags: List<String>,
    val textLength: Int,
    val totalBookmarks: Int,
    val totalView: Int,
    val isSeries: Boolean,
    val seriesId: Long,
    val seriesTitle: String,
    val isBookmarked: Boolean,
    val xRestrict: Int = 0,
)

data class PnrTowerBreakdown(
    val intercept: Double,
    val tagSum: Double,
    val pairSum: Double,
    val authorOnehot: Double,
    val numericSum: Double,
    val flagSum: Double,
    val titleEmbDot: Double,
    val rawProb: Double,
    val logitRaw: Double,
    val logitCapped: Double,
    val topTags: List<Pair<String, Double>>, // up to 6 positive + up to 6 negative, sorted by |contrib| desc
    val topPairs: List<Pair<String, Double>>, // up to 4 sorted by |contrib| desc
    val numericItems: List<Pair<String, Double>>, // col -> contrib
    val flagItems: List<Pair<String, Double>>, // col -> contrib
)

data class PnrScoreBreakdown(
    val modelType: String,
    val quality: PnrTowerBreakdown?,
    val taste: PnrTowerBreakdown?,
    val combinerIntercept: Double = 0.0,
    val qualityWeight: Double = 0.0,
    val tasteWeight: Double = 0.0,
    val logitCap: Double = 0.0,
    val boostFactors: List<Pair<String, Double>> = emptyList(), // matched (tag, oddsFactor)
    val authorLikes: Int = 0,
    val seriesLikes: Int = 0,
    val usedTitleEmb: Boolean = false,
)

data class PnrScoreResult(
    val rawScore: Double,
    val finalScore: Double,
    val scorePct: Int,
    val whyTags: List<String>,
    val boostTags: List<String>,
    val penaltyTags: List<String>,
    val blockedBy: List<String>,
    val contentTags: List<String>,
    val expandedTags: List<String>,
    val breakdown: PnrScoreBreakdown? = null,
)

data class PnrTasteProfileSummary(
    val positiveTags: List<Pair<String, Double>>,
    val negativeTags: List<Pair<String, Double>>,
    val boostTags: List<Pair<String, Double>>,
    val topAuthorCount: Int,
)

class PnrWeights(
    val schema: Int,
    val modelType: String,
    val trainedAt: String,
    val revision: String,
    val temporalAuc: Double?,
    val topAuthors: Set<String>,
    val stats: PnrStats,
    val seriesLikes: Map<String, Int>,
    val authorLikes: Map<String, Int>,
    val rules: PnrRules,
    val combiner: PnrCombiner?,
    val quality: PnrTower?,
    val taste: PnrTower?,
    val single: PnrTower?,
    val titleEncoder: PnrTitleEncoderSpec? = null,
    val sources: PnrSourcesSpec = PnrSourcesSpec(),
    val seriesKeyMode: String = "title",
) {
    private val blockedTagSet: Set<String> = rules.blockedTags.toSet()

    val usesTitleEmbedding: Boolean
        get() = titleEncoder != null && (
            (taste?.titleEmb?.isNotEmpty() == true) ||
                (single?.titleEmb?.isNotEmpty() == true) ||
                (quality?.titleEmb?.isNotEmpty() == true)
            )

    fun titleTextForEmbedding(novel: PnrNovelInput): String {
        val t = novel.title.trim()
        if (titleEncoder?.includeSeries != true) return t
        val st = novel.seriesTitle.trim()
        return if (st.isNotEmpty() && !t.contains(st)) "$st $t".trim() else t
    }

    private fun canonicalTags(rawTags: List<String>): List<String> {
        val expanded = expandTags(rawTags)
        val aliases = rules.tagAliases
        if (aliases.isEmpty()) return expanded
        val out = ArrayList<String>(expanded.size)
        val seen = HashSet<String>(expanded.size)
        for (t in expanded) {
            val mapped = aliases[t] ?: t
            if (mapped.isNotEmpty() && seen.add(mapped)) out.add(mapped)
        }
        return out
    }

    fun score(
        novel: PnrNovelInput,
        extraBlockedTags: Set<String> = emptySet(),
        topK: Int = 3,
        titleEmbedding: FloatArray? = null,
        removedBlockedTags: Set<String> = emptySet(),
        includeBreakdown: Boolean = false,
    ): PnrScoreResult {
        val expanded = canonicalTags(novel.rawTags)
        val contentTags = expanded.filter { isContentTag(it) }
        val pairTokens = buildTagPairs(contentTags)
        val uidStr = if (novel.userId > 0L) novel.userId.toString() else ""
        val feats = extractFeatures(novel, expanded, contentTags, uidStr)

        val matchedBoost = expanded.filter { it in rules.boostMap }
        val boostFactors = if (includeBreakdown && matchedBoost.isNotEmpty()) {
            matchedBoost.map { it to (rules.boostMap[it] ?: 1.0) }
        } else {
            emptyList()
        }

        val rawProb: Double
        val tagContribs: Map<String, Double>
        val breakdown: PnrScoreBreakdown?
        if (modelType == "two_tower" && combiner != null && quality != null && taste != null) {
            val qOut = scoreTower(
                quality,
                feats,
                contentTags,
                pairTokens,
                uidStr,
                titleEmbedding,
                includeBreakdown = includeBreakdown,
                logitCap = combiner.logitCap,
            )
            val tOut = scoreTower(
                taste,
                feats,
                contentTags,
                pairTokens,
                uidStr,
                titleEmbedding,
                includeBreakdown = includeBreakdown,
                logitCap = combiner.logitCap,
            )
            var lq = logit(qOut.prob)
            var lt = logit(tOut.prob)
            if (combiner.logitCap > 0.0) {
                lq = min(lq, combiner.logitCap)
                lt = min(lt, combiner.logitCap)
            }
            rawProb = sigmoid(combiner.a * lq + combiner.b * lt + combiner.c)
            tagContribs = tOut.tagContribs
            breakdown = if (includeBreakdown) {
                PnrScoreBreakdown(
                    modelType = modelType,
                    quality = qOut.breakdown,
                    taste = tOut.breakdown,
                    combinerIntercept = combiner.c,
                    qualityWeight = combiner.a,
                    tasteWeight = combiner.b,
                    logitCap = combiner.logitCap,
                    boostFactors = boostFactors,
                    authorLikes = (feats["author_likes"] ?: 0.0).toInt(),
                    seriesLikes = (feats["series_likes"] ?: 0.0).toInt(),
                    usedTitleEmb = qOut.usedTitleEmb || tOut.usedTitleEmb,
                )
            } else {
                null
            }
        } else {
            val tower = single ?: taste ?: quality
                ?: return PnrScoreResult(0.5, 0.5, 50, emptyList(), emptyList(), emptyList(), emptyList(), contentTags, expanded)
            val sOut = scoreTower(
                tower,
                feats,
                contentTags,
                pairTokens,
                uidStr,
                titleEmbedding,
                includeBreakdown = includeBreakdown,
                logitCap = 0.0,
            )
            rawProb = sOut.prob
            tagContribs = sOut.tagContribs
            breakdown = if (includeBreakdown) {
                val isQualityFallback = single == null && taste == null && tower === quality
                PnrScoreBreakdown(
                    modelType = modelType,
                    quality = if (isQualityFallback) sOut.breakdown else null,
                    taste = if (isQualityFallback) null else sOut.breakdown,
                    combinerIntercept = 0.0,
                    qualityWeight = if (isQualityFallback) 1.0 else 0.0,
                    tasteWeight = if (isQualityFallback) 0.0 else 1.0,
                    logitCap = 0.0,
                    boostFactors = boostFactors,
                    authorLikes = (feats["author_likes"] ?: 0.0).toInt(),
                    seriesLikes = (feats["series_likes"] ?: 0.0).toInt(),
                    usedTitleEmb = sOut.usedTitleEmb,
                )
            } else {
                null
            }
        }

        val activeBaseRules = if (removedBlockedTags.isEmpty()) {
            rules.blockedTags
        } else {
            rules.blockedTags.filter { it !in removedBlockedTags }
        }
        val allRules = if (extraBlockedTags.isEmpty()) {
            activeBaseRules
        } else {
            activeBaseRules + extraBlockedTags.filter { it !in blockedTagSet && it !in removedBlockedTags }
        }
        val blockedBy = matchedBlockedRules(expanded, allRules)

        val finalScore = if (matchedBoost.isNotEmpty()) {
            applyBoost(rawProb, rules.boostMap, matchedBoost)
        } else {
            rawProb
        }
        val up = ArrayList<String>()
        val down = ArrayList<String>()
        for (t in matchedBoost) {
            val f = rules.boostMap[t] ?: 1.0
            if (f > 1.0) {
                up.add(t)
            } else if (f < 1.0) {
                down.add(t)
            }
        }

        val whyTags = tagContribs.entries
            .asSequence()
            .filter { it.value > 0.0 && it.key.isNotEmpty() }
            .sortedByDescending { it.value }
            .take(topK)
            .map { it.key }
            .toList()

        return PnrScoreResult(
            rawScore = rawProb,
            finalScore = finalScore,
            scorePct = (finalScore * 100.0).roundToInt(),
            whyTags = whyTags,
            boostTags = up,
            penaltyTags = down,
            blockedBy = blockedBy,
            contentTags = contentTags,
            expandedTags = expanded,
            breakdown = breakdown,
        )
    }

    fun effectiveMinTextLength(isSeries: Boolean): Int = if (isSeries) {
        max(0, rules.minTextLengthSeries)
    } else {
        max(rules.minTextLength, TASTE_FEED_MIN_TEXT_LENGTH)
    }

    fun meetsMinTextLength(novel: PnrNovelInput): Boolean {
        val tl = novel.textLength
        if (tl <= 0) return true
        return tl >= effectiveMinTextLength(novel.isSeries)
    }

    fun shouldKeep(
        novel: PnrNovelInput,
        extraBlockedTags: Set<String> = emptySet(),
        removedBlockedTags: Set<String> = emptySet(),
    ): Boolean {
        if (novel.isBookmarked) return true
        val expanded = canonicalTags(novel.rawTags)
        val activeBaseRules = if (removedBlockedTags.isEmpty()) {
            rules.blockedTags
        } else {
            rules.blockedTags.filter { it !in removedBlockedTags }
        }
        val activeExtra = if (removedBlockedTags.isEmpty()) {
            extraBlockedTags
        } else {
            extraBlockedTags.filter { it !in removedBlockedTags }
        }
        if (matchedBlockedRules(expanded, activeBaseRules).isNotEmpty() ||
            (activeExtra.isNotEmpty() && matchedBlockedRules(expanded, activeExtra).isNotEmpty())
        ) {
            return false
        }
        if (rules.onlyChinese && !isChineseNovel(novel.title, novel.caption, novel.rawTags)) {
            return false
        }
        if (!meetsMinTextLength(novel)) {
            return false
        }
        return true
    }

    fun tasteProfileSummary(topTags: Int = 12, topBoost: Int = 10): PnrTasteProfileSummary {
        val tower = taste ?: single
        val tagEntries = tower?.tags?.entries
            ?.asSequence()
            ?.filter { it.key.isNotBlank() && isContentTag(it.key) }
            ?.map { it.key to it.value.second }
            ?.toList()
            .orEmpty()
        val pos = tagEntries.filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(topTags)
        val neg = tagEntries.filter { it.second < 0.0 }
            .sortedBy { it.second }
            .take(topTags)
        val boosts = rules.boostMap.entries
            .asSequence()
            .filter { it.value != 1.0 && it.key.isNotBlank() }
            .sortedByDescending { kotlin.math.abs(ln(max(it.value, 1e-3))) }
            .take(topBoost)
            .map { it.key to it.value }
            .toList()
        val highAffAuthors = stats.authorStats.values.count { (n, rate) -> n >= 3 && rate > stats.prior }
        return PnrTasteProfileSummary(
            positiveTags = pos,
            negativeTags = neg,
            boostTags = boosts,
            topAuthorCount = highAffAuthors,
        )
    }

    fun effectiveSubscribeTags(maxTags: Int = 20): List<String> {
        val explicit = sources.subscribeTags.filter { isContentTag(it) }.distinct()
        if (explicit.isNotEmpty()) return explicit.take(maxTags)
        return rules.boostMap.entries
            .asSequence()
            .filter { it.value >= 1.3 && isContentTag(it.key) }
            .sortedByDescending { it.value }
            .map { it.key }
            .take(maxTags)
            .toList()
    }

    fun isContentTag(tag: String): Boolean {
        val t = tag.trim()
        if (t.isEmpty()) return false
        if (USERS_BADGE_RE.containsMatchIn(t)) return false
        if (t in rules.wishTags) return false
        if (isR18Tag(t)) return false
        if (t in rules.nonContentTags) return false
        return true
    }

    private fun lookupSeriesRate(seriesId: Long, seriesTitle: String): Double {
        val st = seriesTitle.trim()
        if (seriesId > 0L) {
            stats.seriesRates["id:$seriesId"]?.let { return it }
            if (seriesKeyMode != "id_or_title" && st.isNotEmpty()) {
                stats.seriesRates[st]?.let { return it }
            }
            return stats.prior
        }
        return if (st.isNotEmpty()) stats.seriesRates[st] ?: stats.prior else stats.prior
    }

    private fun lookupSeriesLikes(seriesId: Long, seriesTitle: String): Int {
        val st = seriesTitle.trim()
        if (seriesId > 0L) {
            seriesLikes["id:$seriesId"]?.let { return it }
            if (seriesKeyMode != "id_or_title" && st.isNotEmpty()) {
                seriesLikes[st]?.let { return it }
            }
            return 0
        }
        return if (st.isNotEmpty()) seriesLikes[st] ?: 0 else 0
    }

    private fun extractFeatures(
        novel: PnrNovelInput,
        expandedTags: List<String>,
        contentTags: List<String>,
        uidStr: String,
    ): Map<String, Double> {
        val tl = max(0, novel.textLength).toDouble()
        val bm = max(0, novel.totalBookmarks).toDouble()
        val tv = max(0, novel.totalView).toDouble()
        val r18 = novel.xRestrict > 0 || expandedTags.any { isR18Tag(it) }

        val vals = contentTags.mapNotNull { stats.tagRates[it] }
        val au = if (uidStr.isNotEmpty()) stats.authorStats[uidStr] else null
        val seriesRate = lookupSeriesRate(novel.seriesId, novel.seriesTitle)

        val seriesLikeCnt = lookupSeriesLikes(novel.seriesId, novel.seriesTitle).toDouble()
        val authorLikeCnt = if (uidStr.isNotEmpty()) (authorLikes[uidStr] ?: 0).toDouble() else 0.0

        return mapOf(
            "text_length" to tl,
            "total_bookmarks" to bm,
            "total_view" to tv,
            "bookmark_density" to bm / max(tl, 1.0),
            "view_bookmark_rate" to bm / max(tv, 1.0),
            "series_likes" to seriesLikeCnt,
            "author_likes" to authorLikeCnt,
            "users_badge" to extractUsersBadge(expandedTags).toDouble(),
            "wish_badge" to if (expandedTags.any { it in rules.wishTags }) 1.0 else 0.0,
            "is_series" to if (novel.isSeries) 1.0 else 0.0,
            "r18" to if (r18) 1.0 else 0.0,
            "tag_rate_mean" to if (vals.isNotEmpty()) vals.sum() / vals.size else stats.prior,
            "tag_rate_max" to (vals.maxOrNull() ?: stats.prior),
            "tag_rate_min" to (vals.minOrNull() ?: stats.prior),
            "tag_hit_frac" to if (contentTags.isNotEmpty()) vals.size.toDouble() / contentTags.size else 0.0,
            "author_rate" to (au?.second ?: stats.prior),
            "author_n" to (au?.first?.toDouble() ?: 0.0),
            "series_rate" to seriesRate,
        )
    }

    private class TowerScoreOutput(
        val prob: Double,
        val tagContribs: Map<String, Double>,
        val usedTitleEmb: Boolean,
        val breakdown: PnrTowerBreakdown?,
    )

    private fun scoreTower(
        tower: PnrTower,
        feats: Map<String, Double>,
        contentTags: List<String>,
        pairTokens: List<String>,
        uidStr: String,
        titleEmbedding: FloatArray? = null,
        includeBreakdown: Boolean = false,
        logitCap: Double = 0.0,
    ): TowerScoreOutput {
        val intercept = tower.intercept
        val (tagSum, tagContribs) = scoreTfidf(contentTags, tower.tags)
        val (pairSum, pairContribs) = scoreTfidf(pairTokens, tower.tagPairs)
        val authorOnehot = if (tower.authorOnehot.isNotEmpty()) {
            val tok = "AUTHOR::${if (uidStr in topAuthors) uidStr else "OTHER"}"
            tower.authorOnehot[tok] ?: 0.0
        } else {
            0.0
        }
        var numericSum = 0.0
        val numericItems = if (includeBreakdown && tower.numeric.isNotEmpty()) {
            ArrayList<Pair<String, Double>>(tower.numeric.size)
        } else {
            null
        }
        for (item in tower.numeric) {
            var v = feats[item.col] ?: 0.0
            if (item.log1p) {
                v = ln(1.0 + max(0.0, v))
            }
            val sc = if (item.scale == 0.0) 1.0 else item.scale
            val contrib = ((v - item.mean) / sc) * item.coef
            numericSum += contrib
            numericItems?.add(item.col to contrib)
        }
        var flagSum = 0.0
        val flagItems = if (includeBreakdown && tower.flags.isNotEmpty()) {
            ArrayList<Pair<String, Double>>(tower.flags.size)
        } else {
            null
        }
        for (item in tower.flags) {
            val contrib = (feats[item.col] ?: 0.0) * item.coef
            flagSum += contrib
            flagItems?.add(item.col to contrib)
        }
        val usedEmb = tower.titleEmb.isNotEmpty() &&
            titleEmbedding != null &&
            titleEmbedding.size == tower.titleEmb.size
        var titleEmbDot = 0.0
        if (usedEmb) {
            val te = titleEmbedding!!
            for (i in tower.titleEmb.indices) {
                titleEmbDot += te[i].toDouble() * tower.titleEmb[i].toDouble()
            }
        }
        val z = intercept + tagSum + pairSum + authorOnehot + numericSum + flagSum + titleEmbDot
        val prob = sigmoid(z)
        val breakdown = if (includeBreakdown) {
            val posTags = tagContribs.entries
                .asSequence()
                .filter { it.value > 0.0 && it.key.isNotEmpty() }
                .sortedByDescending { it.value }
                .take(6)
                .map { it.key to it.value }
                .toList()
            val negTags = tagContribs.entries
                .asSequence()
                .filter { it.value < 0.0 && it.key.isNotEmpty() }
                .sortedBy { it.value }
                .take(6)
                .map { it.key to it.value }
                .toList()
            val topTags = (posTags + negTags).sortedByDescending { kotlin.math.abs(it.second) }
            val topPairs = pairContribs.entries
                .asSequence()
                .filter { it.value != 0.0 && it.key.isNotEmpty() }
                .sortedByDescending { kotlin.math.abs(it.value) }
                .take(4)
                .map { it.key.replace(PAIR_SEP, " + ") to it.value }
                .toList()
            val logitCapped = if (logitCap > 0.0) min(logit(prob), logitCap) else z
            PnrTowerBreakdown(
                intercept = intercept,
                tagSum = tagSum,
                pairSum = pairSum,
                authorOnehot = authorOnehot,
                numericSum = numericSum,
                flagSum = flagSum,
                titleEmbDot = titleEmbDot,
                rawProb = prob,
                logitRaw = z,
                logitCapped = logitCapped,
                topTags = topTags,
                topPairs = topPairs,
                numericItems = numericItems ?: emptyList(),
                flagItems = flagItems ?: emptyList(),
            )
        } else {
            null
        }
        return TowerScoreOutput(prob = prob, tagContribs = tagContribs, usedTitleEmb = usedEmb, breakdown = breakdown)
    }

    companion object {
        const val TASTE_FEED_MIN_TEXT_LENGTH = 500
        private const val PAIR_SEP = "\u001e"
        private val USERS_BADGE_RE = Regex("(\\d{1,6})\\s*users入り")
        private val R18_TAG_RE = Regex("^r-?18g?$", RegexOption.IGNORE_CASE)
        private val HIRAGANA_RE = Regex("[\\u3041-\\u309f]")
        private val KATAKANA_RE = Regex("[\\u30a0-\\u30ff\\u31f0-\\u31ff\\uff66-\\uff9f]")
        private val CN_TAG_MARKERS = setOf(
            "中文", "中国语", "中國語", "中国語", "Chinese", "chinese",
            "中文小说", "中文小說", "中文同人", "中文原創", "中文原创",
        )

        private fun isHanCodePoint(cp: Int): Boolean =
            cp in 0x2E80..0x2EFF ||
                cp in 0x3400..0x4DBF ||
                cp in 0x4E00..0x9FFF ||
                cp in 0xF900..0xFAFF ||
                cp in 0x20000..0x2FA1F

        private fun countHan(text: String): Int {
            var count = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (isHanCodePoint(cp)) count++
                i += Character.charCount(cp)
            }
            return count
        }

        fun isR18Tag(tag: String): Boolean = R18_TAG_RE.matches(tag.trim())

        fun extractUsersBadge(tags: List<String>): Int {
            var best = 0
            for (t in tags) {
                val m = USERS_BADGE_RE.find(t) ?: continue
                val n = m.groupValues[1].toIntOrNull() ?: continue
                if (n > best) best = n
            }
            return best
        }

        fun splitTag(tag: String): List<String> {
            val t = tag.trim()
            if (t.isEmpty()) return emptyList()
            val out = ArrayList<String>()
            for (rawChunk in t.replace('＃', '#').split('#')) {
                val chunk = rawChunk.trim()
                if (chunk.isEmpty()) continue
                val parts = chunk.replace('／', '/').split('/').map { it.trim() }
                if (parts.size > 1 && parts.any { ' ' in it }) {
                    out.add(chunk)
                } else {
                    for (p in parts) {
                        if (p.isNotEmpty()) out.add(p)
                    }
                }
            }
            val dedup = ArrayList<String>(out.size)
            val seen = HashSet<String>(out.size)
            for (p in out) {
                if (seen.add(p)) dedup.add(p)
            }
            return dedup
        }

        fun expandTags(rawTags: List<String>): List<String> {
            val out = ArrayList<String>()
            val seen = HashSet<String>()
            for (t in rawTags) {
                for (p in splitTag(t)) {
                    if (seen.add(p)) out.add(p)
                }
            }
            return out
        }

        fun isChineseNovel(title: String, caption: String, rawTags: List<String>): Boolean {
            val text = "$title\n$caption"
            val hira = HIRAGANA_RE.findAll(text).count()
            val kata = KATAKANA_RE.findAll(text).count()
            val han = countHan(text)
            val cjk = hira + kata + han
            if (cjk == 0) {
                return title.isBlank() && caption.isBlank()
            }
            val titleHira = HIRAGANA_RE.findAll(title).count()
            val titleLooksJp = titleHira >= 2 || (titleHira >= 1 && KATAKANA_RE.containsMatchIn(title))
            val jp = (hira.toDouble() / cjk >= 0.25) ||
                ((hira + kata).toDouble() / cjk >= 0.5) ||
                titleLooksJp
            if (!jp) return true
            return rawTags.any { it.trim() in CN_TAG_MARKERS }
        }

        private fun buildTagPairs(contentTags: List<String>): List<String> {
            val ts = contentTags.filter { it.isNotEmpty() }.sorted()
            if (ts.size < 2) return emptyList()
            val out = ArrayList<String>(ts.size * (ts.size - 1) / 2)
            for (i in 0 until ts.size - 1) {
                for (j in i + 1 until ts.size) {
                    out.add("${ts[i]}$PAIR_SEP${ts[j]}")
                }
            }
            return out
        }

        private fun scoreTfidf(
            tokens: List<String>,
            table: Map<String, Pair<Double, Double>>,
        ): Pair<Double, Map<String, Double>> {
            if (table.isEmpty()) return 0.0 to emptyMap()
            val toks = if (tokens.isNotEmpty()) tokens else listOf("")
            val counts = HashMap<String, Int>()
            for (tok in toks) {
                counts[tok] = (counts[tok] ?: 0) + 1
            }
            val weighted = HashMap<String, Pair<Double, Double>>()
            var sqSum = 0.0
            for ((tok, tf) in counts) {
                val entry = table[tok] ?: continue
                val v = tf.toDouble() * entry.first
                weighted[tok] = v to entry.second
                sqSum += v * v
            }
            if (sqSum <= 0.0) return 0.0 to emptyMap()
            val invNorm = 1.0 / sqrt(sqSum)
            var total = 0.0
            val contribs = HashMap<String, Double>(weighted.size)
            for ((tok, pair) in weighted) {
                val c = (pair.first * invNorm) * pair.second
                total += c
                contribs[tok] = c
            }
            return total to contribs
        }

        private fun sigmoid(z: Double): Double =
            if (z >= 0.0) {
                val ez = exp(-z)
                1.0 / (1.0 + ez)
            } else {
                val ez = exp(z)
                ez / (1.0 + ez)
            }

        private fun logit(p: Double): Double {
            val cp = min(max(p, 1e-6), 1.0 - 1e-6)
            return ln(cp / (1.0 - cp))
        }

        fun boostProbability(prob: Double, oddsFactor: Double): Double {
            if (oddsFactor <= 0.0 || oddsFactor == 1.0) return prob
            val p = min(max(prob, 1e-6), 1.0 - 1e-6)
            val odds = (p / (1.0 - p)) * oddsFactor
            return min(max(odds / (1.0 + odds), 1e-6), 0.999)
        }

        private fun applyBoost(prob: Double, boostMap: Map<String, Double>, matched: List<String>): Double {
            if (matched.isEmpty()) return prob
            val p = min(max(prob, 1e-6), 1.0 - 1e-6)
            var odds = p / (1.0 - p)
            for (t in matched) {
                odds *= (boostMap[t] ?: 1.0)
            }
            return min(max(odds / (1.0 + odds), 1e-6), 0.999)
        }

        /** 同一系列只留分数最高的一章（输入须已按分数降序）。 */
        fun <T> dedupeSeries(
            items: List<T>,
            novelIdOf: (T) -> Long,
            seriesIdOf: (T) -> Long,
            seriesTitleOf: (T) -> String,
            authorOf: (T) -> String,
        ): List<T> {
            val titleToId = HashMap<Pair<String, String>, Long>()
            for (it in items) {
                val sid = seriesIdOf(it)
                val title = seriesTitleOf(it).trim()
                if (sid > 0L && title.isNotEmpty()) {
                    titleToId.putIfAbsent(title to authorOf(it), sid)
                }
            }
            val seen = HashSet<String>(items.size)
            val out = ArrayList<T>(items.size)
            for (it in items) {
                val title = seriesTitleOf(it).trim()
                val sid = seriesIdOf(it).takeIf { it > 0L } ?: titleToId[title to authorOf(it)] ?: 0L
                val key = when {
                    sid > 0L -> "id:$sid"
                    title.isNotEmpty() -> "title:$title\u0000${authorOf(it)}"
                    else -> "novel:${novelIdOf(it)}"
                }
                if (seen.add(key)) {
                    out.add(it)
                }
            }
            return out
        }

        /** slate 级重排：MMR 多样性 + 同作者配额（输入须已按分数降序）。 */
        fun <T> applyDiversity(
            candidates: List<T>,
            topN: Int,
            mmrLambda: Double,
            maxPerAuthor: Int,
            tagsOf: (T) -> Set<String>,
            authorOf: (T) -> String,
            scoreOf: (T) -> Double,
            authorIdOf: (T) -> Long = { 0L },
        ): List<T> {
            val n = candidates.size
            if (n == 0 || topN <= 0) return emptyList()
            val tagSets = candidates.map { tagsOf(it) }
            val authors = candidates.map { item ->
                val uid = authorIdOf(item)
                if (uid > 0L) {
                    "id:$uid"
                } else {
                    val name = authorOf(item).trim()
                    if (name.isNotEmpty()) "name:$name" else ""
                }
            }
            val scores = candidates.map { scoreOf(it) }
            val pen = DoubleArray(n)
            val alive = BooleanArray(n) { true }
            val picked = ArrayList<T>(min(topN, n))
            val authorCnt = HashMap<String, Int>()
            val limit = min(topN, n)
            for (step in 0 until limit) {
                var best = -1
                var bestVal = Double.NEGATIVE_INFINITY
                for (i in 0 until n) {
                    if (!alive[i]) continue
                    val a = authors[i]
                    if (maxPerAuthor > 0 && a.isNotEmpty() && (authorCnt[a] ?: 0) >= maxPerAuthor) {
                        continue
                    }
                    val v = mmrLambda * scores[i] - (1.0 - mmrLambda) * pen[i]
                    if (best < 0 || v > bestVal) {
                        best = i
                        bestVal = v
                    }
                }
                if (best < 0) {
                    best = (0 until n).first { alive[it] }
                }
                alive[best] = false
                val a = authors[best]
                if (a.isNotEmpty()) {
                    authorCnt[a] = (authorCnt[a] ?: 0) + 1
                }
                picked.add(candidates[best])
                val sb = tagSets[best]
                for (i in 0 until n) {
                    if (!alive[i]) continue
                    val si = tagSets[i]
                    var inter = 0
                    for (t in si) {
                        if (t in sb) inter++
                    }
                    val union = si.size + sb.size - inter
                    val jac = if (union > 0) inter.toDouble() / union else 0.0
                    val sim = 0.7 * jac + if (a.isNotEmpty() && authors[i] == a) 0.3 else 0.0
                    if (sim > pen[i]) pen[i] = sim
                }
            }
            return picked
        }

        fun matchesBlockedRule(tag: String, rule: String): Boolean {
            val t = tag.trim().lowercase(Locale.ROOT)
            val r = rule.trim().lowercase(Locale.ROOT)
            if (t.isEmpty() || r.isEmpty()) return false
            if ('*' !in r) return t == r
            if (r.all { it == '*' }) return false
            val parts = r.split('*')
            var pos = 0
            val first = parts.first()
            if (first.isNotEmpty()) {
                if (!t.startsWith(first)) return false
                pos = first.length
            }
            var endLimit = t.length
            val last = parts.last()
            if (last.isNotEmpty()) {
                if (!t.endsWith(last) || t.length - last.length < pos) return false
                endLimit = t.length - last.length
            }
            for (i in 1 until parts.size - 1) {
                val mid = parts[i]
                if (mid.isEmpty()) continue
                val idx = t.indexOf(mid, pos)
                if (idx < 0 || idx + mid.length > endLimit) return false
                pos = idx + mid.length
            }
            return true
        }

        fun matchedBlockedRules(tags: List<String>, rules: Iterable<String>): List<String> {
            if (tags.isEmpty()) return emptyList()
            val hits = ArrayList<String>()
            val seen = HashSet<String>()
            for (rawRule in rules) {
                val rule = rawRule.trim()
                if (rule.isEmpty() || !seen.add(rule)) continue
                if (tags.any { matchesBlockedRule(it, rule) }) {
                    hits.add(rule)
                }
            }
            return hits
        }

        fun matchesAnyBlockedRule(tag: String, rules: Iterable<String>): Boolean {
            if (tag.isBlank()) return false
            return rules.any { matchesBlockedRule(tag, it) }
        }

        fun tierFor(score: Double, poolScores: List<Double>): String {
            val n = poolScores.size
            if (n == 0) return "可看"
            var better = 0
            for (s in poolScores) {
                if (s > score) better++
            }
            val rank = better + 1
            if (rank <= max(1, ceil(n * 0.2).toInt())) return "强推"
            if (rank <= max(1, ceil(n * 0.5).toInt())) return "可看"
            return "略过"
        }

        fun fromJson(raw: String): PnrWeights {
            val root = JSONObject(raw)
            val schema = root.optInt("schema", 0)
            require(schema == 1) { "不支持的 weights.json schema 版本：$schema" }
            val modelType = root.optString("model_type", "two_tower")
            val seriesKeyMode = root.optString("series_key_mode", "title").trim().ifEmpty { "title" }
            val trainedAt = root.optString("trained_at", "")
            val revision = root.optString("revision", "")
            val metaObj = root.optJSONObject("meta")
            val temporalAuc = if (metaObj != null && metaObj.has("temporal_auc") && !metaObj.isNull("temporal_auc")) {
                metaObj.getDouble("temporal_auc")
            } else {
                null
            }

            val topAuthors = jsonArrayToSet(root.optJSONArray("top_authors"))

            val statsObj = root.getJSONObject("stats")
            val stats = PnrStats(
                prior = statsObj.optDouble("prior", 0.5),
                tagRates = jsonObjToDoubleMap(statsObj.optJSONObject("tag")),
                authorStats = jsonObjToAuthorStats(statsObj.optJSONObject("author")),
                seriesRates = jsonObjToDoubleMap(statsObj.optJSONObject("series")),
            )

            val seriesLikes = jsonObjToIntMap(root.optJSONObject("series_likes"))
            val authorLikes = jsonObjToIntMap(root.optJSONObject("author_likes"))

            val rObj = root.optJSONObject("rules") ?: JSONObject()
            val rules = PnrRules(
                nonContentTags = jsonArrayToSet(rObj.optJSONArray("non_content_tags")),
                wishTags = jsonArrayToSet(rObj.optJSONArray("wish_tags")),
                blockedTags = jsonArrayToList(rObj.optJSONArray("blocked_tags")),
                boostMap = jsonObjToDoubleMap(rObj.optJSONObject("boost_map")),
                minScore = rObj.optDouble("min_score", 0.0),
                diversity = rObj.optBoolean("diversity", true),
                mmrLambda = rObj.optDouble("mmr_lambda", 0.7),
                maxPerAuthor = rObj.optInt("max_per_author", 2),
                onlyChinese = rObj.optBoolean("only_chinese", true),
                minTextLength = rObj.optInt("min_text_length", 1000),
                minTextLengthSeries = rObj.optInt("min_text_length_series", 0),
                tagAliases = jsonObjToStringMap(rObj.optJSONObject("tag_aliases")),
            )

            val combiner = root.optJSONObject("combiner")?.let { c ->
                PnrCombiner(
                    a = c.getDouble("a"),
                    b = c.getDouble("b"),
                    c = c.getDouble("c"),
                    logitCap = c.optDouble("logit_cap", 0.0),
                )
            }
            val quality = root.optJSONObject("quality")?.let { parseTower(it) }
            val taste = root.optJSONObject("taste")?.let { parseTower(it) }
            val single = root.optJSONObject("single")?.let { parseTower(it) }
            val titleEncoder = root.optJSONObject("title_encoder")?.let { te ->
                PnrTitleEncoderSpec(
                    model = te.optString("model", "bge-small-zh-v1.5"),
                    dim = te.optInt("dim", 512),
                    maxLen = te.optInt("max_len", 64),
                    modelSha256 = te.optString("model_sha256", ""),
                    vocabSha256 = te.optString("vocab_sha256", ""),
                    modelSize = te.optLong("model_size", 0L),
                    vocabSize = te.optLong("vocab_size", 0L),
                    includeSeries = te.optBoolean("include_series", false),
                )
            }
            val sources = root.optJSONObject("sources")?.let { srcObj ->
                val subTags = jsonArrayToList(srcObj.optJSONArray("subscribe_tags"))
                val seriesArr = srcObj.optJSONArray("top_series")
                val topSeries = ArrayList<PnrSeriesSeed>(seriesArr?.length() ?: 0)
                if (seriesArr != null) {
                    for (i in 0 until seriesArr.length()) {
                        val item = seriesArr.optJSONObject(i) ?: continue
                        val sid = item.optLong("id", 0L)
                        if (sid <= 0L) continue
                        topSeries.add(
                            PnrSeriesSeed(
                                id = sid,
                                title = item.optString("title", ""),
                                pos = item.optInt("pos", 0),
                                total = item.optInt("total", 0),
                            )
                        )
                    }
                }
                PnrSourcesSpec(subscribeTags = subTags, topSeries = topSeries)
            } ?: PnrSourcesSpec()

            return PnrWeights(
                schema = schema,
                modelType = modelType,
                trainedAt = trainedAt,
                revision = revision,
                temporalAuc = temporalAuc,
                topAuthors = topAuthors,
                stats = stats,
                seriesLikes = seriesLikes,
                authorLikes = authorLikes,
                rules = rules,
                combiner = combiner,
                quality = quality,
                taste = taste,
                single = single,
                titleEncoder = titleEncoder,
                sources = sources,
                seriesKeyMode = seriesKeyMode,
            )
        }

        private fun parseTower(obj: JSONObject): PnrTower {
            val numericArr = obj.optJSONArray("numeric")
            val numeric = ArrayList<PnrNumericSpec>(numericArr?.length() ?: 0)
            if (numericArr != null) {
                for (i in 0 until numericArr.length()) {
                    val it = numericArr.getJSONObject(i)
                    numeric.add(
                        PnrNumericSpec(
                            col = it.getString("col"),
                            log1p = it.optBoolean("log1p", false),
                            mean = it.getDouble("mean"),
                            scale = it.getDouble("scale"),
                            coef = it.getDouble("coef"),
                        )
                    )
                }
            }
            val flagsArr = obj.optJSONArray("flags")
            val flags = ArrayList<PnrFlagSpec>(flagsArr?.length() ?: 0)
            if (flagsArr != null) {
                for (i in 0 until flagsArr.length()) {
                    val it = flagsArr.getJSONObject(i)
                    flags.add(PnrFlagSpec(col = it.getString("col"), coef = it.getDouble("coef")))
                }
            }
            val teArr = obj.optJSONArray("title_emb")
            val titleEmb = if (teArr != null && teArr.length() > 0) {
                FloatArray(teArr.length()) { idx -> teArr.getDouble(idx).toFloat() }
            } else {
                FloatArray(0)
            }
            return PnrTower(
                intercept = obj.getDouble("intercept"),
                tags = parseTfidfMap(obj.optJSONObject("tags")),
                tagPairs = parseTfidfMap(obj.optJSONObject("tag_pairs")),
                authorOnehot = jsonObjToDoubleMap(obj.optJSONObject("author_onehot")),
                numeric = numeric,
                flags = flags,
                titleEmb = titleEmb,
            )
        }

        private fun parseTfidfMap(obj: JSONObject?): Map<String, Pair<Double, Double>> {
            if (obj == null) return emptyMap()
            val out = HashMap<String, Pair<Double, Double>>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = obj.getJSONArray(k)
                out[k] = arr.getDouble(0) to arr.getDouble(1)
            }
            return out
        }

        private fun jsonArrayToList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) out.add(s)
            }
            return out
        }

        private fun jsonArrayToSet(arr: JSONArray?): Set<String> = jsonArrayToList(arr).toSet()

        private fun jsonObjToStringMap(obj: JSONObject?): Map<String, String> {
            if (obj == null) return emptyMap()
            val out = HashMap<String, String>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim()
                val v = obj.optString(k, "").trim()
                if (k.isNotEmpty() && v.isNotEmpty() && k != v) out[k] = v
            }
            return out
        }

        private fun jsonObjToDoubleMap(obj: JSONObject?): Map<String, Double> {
            if (obj == null) return emptyMap()
            val out = HashMap<String, Double>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = obj.getDouble(k)
            }
            return out
        }

        private fun jsonObjToIntMap(obj: JSONObject?): Map<String, Int> {
            if (obj == null) return emptyMap()
            val out = HashMap<String, Int>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k] = obj.optInt(k, 0)
            }
            return out
        }

        private fun jsonObjToAuthorStats(obj: JSONObject?): Map<String, Pair<Int, Double>> {
            if (obj == null) return emptyMap()
            val out = HashMap<String, Pair<Int, Double>>(obj.length())
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = obj.getJSONArray(k)
                out[k] = arr.getInt(0) to arr.getDouble(1)
            }
            return out
        }
    }
}
