package ceui.pixiv.pnr

import ceui.loxia.Novel
import kotlin.math.ceil
import kotlin.math.max

/**
 * 口味推荐（PNR）候选来源常量、中文展示标签、来源优先级与混排配额算法。
 *
 * 来源字符串与电脑端 `pixiv-novel-recommender/core/sync.py` 的 `_ALLOWED_META_SOURCES`
 * 保持 1:1 对齐，确保手机端采集、展示徽标与回传重训使用同一套口径。
 */
object PnrSources {
    const val FOLLOW = "follow_recent"
    const val PEER = "peer_recent"
    const val AUTHOR = "author_recent"
    const val SERIES = "series_recent"
    const val SUBSCRIPTION = "subscription"
    const val RECOMMENDED = "recommended_recent"
    const val NEW = "new_recent"

    val ALL_ORDERED = listOf(
        SERIES,
        FOLLOW,
        PEER,
        AUTHOR,
        SUBSCRIPTION,
        RECOMMENDED,
        NEW,
    )

    /** 混排保底配额（下限而非上限）：防质量塔把刚发布、尚未攒收藏的新作或小众续章全部挤出首屏。 */
    val DEFAULT_QUOTAS: Map<String, Int> = mapOf(
        SERIES to 4,
        FOLLOW to 6,
        SUBSCRIPTION to 8,
        PEER to 12,
        NEW to 3,
    )

    /**
     * 基于端侧累计的各通道曝光/点击/显式反馈，用 Beta 先验平滑估算转化率并温和调整保底配额。
     * 遵循「数据不足绝不饿死通道」原则：
     * - 某通道累计曝光低于 [minImpressions] 时平滑回落至 [baseQuotas]；
     * - 达标后仅在 [minFloor, base + maxBoost] 区间微调，避免单批噪声垄断首屏。
     */
    fun computeAdaptiveQuotas(
        stats: Map<String, PnrChannelStat>,
        baseQuotas: Map<String, Int> = DEFAULT_QUOTAS,
        minImpressions: Int = 30,
        priorStrength: Double = 30.0,
        minFloor: Int = 2,
        maxBoost: Int = 4,
    ): Map<String, Int> {
        if (stats.isEmpty() || baseQuotas.isEmpty()) return baseQuotas
        var totalImp = 0.0
        var totalReward = 0.0
        for (src in baseQuotas.keys) {
            val st = stats[src] ?: continue
            totalImp += st.impressions.coerceAtLeast(0)
            totalReward += st.effectiveReward()
        }
        if (totalImp < minImpressions) return baseQuotas
        val globalRate = (totalReward + 1.0) / (totalImp + 20.0)
        if (globalRate <= 1e-6) return baseQuotas

        val out = LinkedHashMap<String, Int>(baseQuotas.size)
        for ((src, base) in baseQuotas) {
            if (base <= 0) {
                out[src] = 0
                continue
            }
            val st = stats[src]
            if (st == null || st.impressions < minImpressions) {
                out[src] = base
                continue
            }
            val smoothed = (st.effectiveReward() + priorStrength * globalRate) /
                (st.impressions.toDouble() + priorStrength)
            val ratio = (smoothed / globalRate).coerceIn(0.6, 1.5)
            val scaled = kotlin.math.round(base * ratio).toInt()
            val floor = minOf(minFloor, base)
            val cap = base + maxBoost
            out[src] = scaled.coerceIn(floor, cap)
        }
        return out
    }

    /**
     * 对翻页尾部（第 101+ 条）做轻量同作者打散：在不改动整体分数趋势的前提下，
     * 避免连续出现同一作者的多部作品刷屏。
     */
    fun <T> spreadAuthors(
        items: List<T>,
        maxRunPerAuthor: Int = 1,
        window: Int = 6,
        authorOf: (T) -> String,
    ): List<T> {
        if (items.size <= 2 || maxRunPerAuthor <= 0) return items
        val remaining = items.toMutableList()
        val out = ArrayList<T>(items.size)
        while (remaining.isNotEmpty()) {
            val recentAuthors = out.takeLast(window).map { authorOf(it) }.filter { it.isNotEmpty() }
            var pickIdx = -1
            for (i in remaining.indices) {
                val a = authorOf(remaining[i])
                if (a.isEmpty() || recentAuthors.count { it == a } < maxRunPerAuthor) {
                    pickIdx = i
                    break
                }
            }
            if (pickIdx < 0) pickIdx = 0
            out.add(remaining.removeAt(pickIdx))
        }
        return out
    }

    /**
     * 对齐电脑端 `recommend.apply_source_quota`：按渠道设置保底席位（下限），
     * 仅在该来源入选数低于下限时从候选池补足，并原地替换分数最低且未触发保底的普通项，
     * 完整保留上游 MMR 多样性重排出的交错顺序（不再重按分数降序把 MMR 打散）。
     */
    fun <T> applySourceQuota(
        poolSortedDesc: List<T>,
        selected: List<T>,
        quotas: Map<String, Int> = DEFAULT_QUOTAS,
        maxPerAuthor: Int = 2,
        idOf: (T) -> Long,
        sourceOf: (T) -> String,
        authorOf: (T) -> String,
        scoreOf: (T) -> Double,
        isExploreOf: (T) -> Boolean = { false },
    ): List<T> {
        if (quotas.isEmpty() || selected.isEmpty()) return selected
        val order = selected.toMutableList()

        fun countSource(src: String): Int = order.count { sourceOf(it) == src }

        fun pickVictimIndex(): Int {
            var bestIdx = -1
            var bestScore = Double.POSITIVE_INFINITY
            for (i in order.indices) {
                val it = order[i]
                if (isExploreOf(it)) continue
                val src = sourceOf(it)
                val need = quotas[src] ?: 0
                if (need > 0 && countSource(src) <= need) continue
                val sc = scoreOf(it)
                if (bestIdx < 0 || sc < bestScore) {
                    bestIdx = i
                    bestScore = sc
                }
            }
            return bestIdx
        }

        for ((src, need) in quotas) {
            if (need <= 0) continue
            var missing = need - countSource(src)
            if (missing <= 0) continue
            val chosenIds = order.mapTo(HashSet(order.size)) { idOf(it) }
            val cands = poolSortedDesc.filter { sourceOf(it) == src && idOf(it) !in chosenIds }
            if (cands.isEmpty()) continue
            for (respectAuthor in listOf(true, false)) {
                for (cand in cands) {
                    if (missing <= 0) break
                    val cid = idOf(cand)
                    if (cid in chosenIds) continue
                    val author = authorOf(cand)
                    if (respectAuthor && maxPerAuthor > 0 && author.isNotEmpty() &&
                        order.count { authorOf(it) == author } >= maxPerAuthor
                    ) {
                        continue
                    }
                    val victimIdx = pickVictimIndex()
                    if (victimIdx < 0) {
                        missing = 0
                        break
                    }
                    val victim = order[victimIdx]
                    order[victimIdx] = cand
                    chosenIds.remove(idOf(victim))
                    chosenIds.add(cid)
                    missing--
                }
                if (missing <= 0) break
            }
        }
        return order
    }

    /**
     * 将探索位均匀穿插进主列表（默认约第 16、36、56…位），避免沉底无人翻到，
     * 同时不干扰首屏前十几部最高匹配作品。
     */
    fun <T> interleaveExplorationItems(
        main: List<T>,
        explore: List<T>,
        startOffset: Int = 15,
        stride: Int = 20,
    ): List<T> {
        if (explore.isEmpty()) return main
        if (main.isEmpty()) return explore
        val out = main.toMutableList()
        val effStep = max(1, stride)
        val effStart = startOffset.coerceIn(0, out.size)
        var insertPos = effStart
        for (item in explore) {
            val pos = insertPos.coerceAtMost(out.size)
            out.add(pos, item)
            insertPos = pos + effStep + 1
        }
        return out
    }

    /**
     * 探索位：从候选池 30%–70% 分位区间抽若干部补进尾部，避免头部闭环。
     */
    fun <T> pickExplorationItems(
        poolSortedDesc: List<T>,
        selected: List<T>,
        slots: Int,
        idOf: (T) -> Long,
    ): List<T> {
        val n = poolSortedDesc.size
        if (n < 5 || slots <= 0) return emptyList()
        val lo = maxOf(1, ceil(n * 0.3).toInt())
        val hi = maxOf(1, ceil(n * 0.7).toInt())
        val shownIds = selected.mapTo(HashSet(selected.size)) { idOf(it) }
        val picks = ArrayList<T>(slots)
        for ((idx, item) in poolSortedDesc.withIndex()) {
            val rank = idx + 1
            if (picks.size >= slots) break
            if (rank !in lo..hi) continue
            if (idOf(item) in shownIds) continue
            picks.add(item)
        }
        return picks
    }

    fun normalize(raw: String?): String = when (raw?.trim()) {
        FOLLOW, PEER, AUTHOR, SERIES, SUBSCRIPTION, RECOMMENDED, NEW -> raw.trim()
        else -> RECOMMENDED
    }

    fun badgeLabel(source: String): String = when (source) {
        FOLLOW -> "关注作者"
        PEER -> "同好收藏"
        AUTHOR -> "同作者"
        SERIES -> "系列续章"
        SUBSCRIPTION -> "订阅标签"
        NEW -> "全站新作"
        RECOMMENDED -> "推荐流"
        else -> "推荐流"
    }

    /** 来源优先级：用户显式圈定/强信号通道优先于泛推荐通道。 */
    fun priorityOf(source: String): Int = when (source) {
        SERIES -> 7
        FOLLOW -> 6
        AUTHOR -> 5
        PEER -> 4
        SUBSCRIPTION -> 3
        RECOMMENDED -> 2
        NEW -> 1
        else -> 0
    }

    /** 合并同一作品的两个来源标签，保留信号更强的来源。 */
    fun pickPrimarySource(first: String, second: String): String =
        if (priorityOf(second) > priorityOf(first)) second else first

    /**
     * 合并同一作品的不同来源快照：保留更高优先级的来源，同时尽量保留来自 App API 的封面与头像信息
     * （电脑端 /api/sync/candidates 下发的轻量元数据不含图片地址）。
     */
    fun mergePreferredNovel(existing: Novel, incoming: Novel): Novel {
        val base = if (incoming.image_urls != null || existing.image_urls == null) incoming else existing
        val other = if (base === incoming) existing else incoming
        val mergedUser = when {
            base.user == null -> other.user
            base.user?.profile_image_urls == null && other.user?.profile_image_urls != null -> {
                base.user?.copy(
                    profile_image_urls = other.user?.profile_image_urls,
                    is_followed = (base.user?.is_followed == true || other.user?.is_followed == true),
                )
            }
            base.user?.is_followed != true && other.user?.is_followed == true -> {
                base.user?.copy(is_followed = true)
            }
            else -> base.user
        }
        return base.copy(
            user = mergedUser,
            is_bookmarked = (existing.is_bookmarked == true || incoming.is_bookmarked == true),
            total_bookmarks = max(existing.total_bookmarks ?: 0, incoming.total_bookmarks ?: 0),
            total_view = max(existing.total_view ?: 0, incoming.total_view ?: 0),
        )
    }
}

data class PnrCandidateEntry(
    val novel: Novel,
    val source: String = PnrSources.RECOMMENDED,
    val fetchedAtMs: Long = 0L,
    val isFollowing: Boolean = false,
    val lastScore: Double? = null,
)

data class PnrChannelStat(
    val impressions: Int = 0,
    val clicks: Int = 0,
    val likes: Int = 0,
    val dislikes: Int = 0,
) {
    /** 综合正向回报：点击记 1，显式喜欢/收藏记 2，显式不喜欢/不看按 0.5 扣减并下限钳到 0。 */
    fun effectiveReward(): Double =
        (clicks.coerceAtLeast(0) + likes.coerceAtLeast(0) * 2.0 - dislikes.coerceAtLeast(0) * 0.5)
            .coerceAtLeast(0.0)
}

data class PnrSourceState(
    val lastPeersFetchAt: Long = 0L,
    val cachedPeerIds: List<Long> = emptyList(),
    val peerFetchedAt: Map<Long, Long> = emptyMap(),
    val authorFetchedAt: Map<Long, Long> = emptyMap(),
    val seriesFetchedAt: Map<Long, Long> = emptyMap(),
    val lastWatchlistFetchAt: Long = 0L,
    val watchlistSeriesIds: List<Long> = emptyList(),
    val tagFetchedAt: Map<String, Long> = emptyMap(),
    val tagCursor: Int = 0,
    val followedUsersSyncedAt: Long = 0L,
    val followedUserIds: Set<Long> = emptySet(),
)
