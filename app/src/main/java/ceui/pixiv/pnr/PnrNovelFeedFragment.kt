package ceui.pixiv.pnr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.core.JavaAsync
import ceui.lisa.databinding.ItemPnrStatusHeaderBinding
import ceui.lisa.helper.IllustNovelFilter
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.NovelRecommendResponse
import ceui.pixiv.api.model.NovelResponse
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedPagingPolicy
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.feeds.pixiv.replayNextUrl
import ceui.pixiv.ui.common.NovelFeedFragment
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.NovelMuteStore
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import ceui.pixiv.utils.setOnClick
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt
import timber.log.Timber

private class PnrStatusHeaderItem(
    val title: String,
    val subtitle: String,
) : FeedItem {
    override val feedKey: Any get() = "pnr_status_header"
    override fun equals(other: Any?): Boolean =
        other is PnrStatusHeaderItem && other.title == title && other.subtitle == subtitle
    override fun hashCode(): Int = title.hashCode() * 31 + subtitle.hashCode()
}

internal data class PnrScoredEntry(
    val novel: Novel,
    val input: PnrNovelInput,
    val result: PnrScoreResult,
    val isFollowing: Boolean = false,
)

/**
 * 「口味推荐」小说流：在手机端用电脑同步下来的 `weights.json` 对多通道候选做实时打分、
 * 屏蔽过滤、系列归并与 MMR 多样性重排；尚未点开 / 阅读 / 翻过的作品会自动缓存在本地，
 * 下次打开优先继续展示未读推荐，下拉刷新时再与新抓候选合并重排。
 */
class PnrNovelFeedFragment : NovelFeedFragment() {

    private val scrolledPassedIds = LinkedHashSet<Long>()
    private var userHasScrolled = false
    private var maxPassedIndex = 1
    private var observedGeneration = -1
    private var quietSyncTriggered = false

    override val feedViewModel by feedViewModels(autoLoad = false) {
        val appCtx = requireContext().applicationContext
        val gson = Gson()
        object : FeedSource<String> {
            override fun pagingPolicy(): FeedPagingPolicy = FeedPagingPolicy.Unlimited

            // 命中本地未读缓存就停留展示，不立即覆盖；用户下拉刷新时再抓新候选并保留未读项
            override fun refreshAfterCacheHit(): Boolean = false

            override suspend fun loadFromCache(): FeedPage<String>? {
                ReaderProgressStore.ensureLoaded()
                val weights = PnrStore.getWeights(appCtx) ?: return null
                val cached = PnrStore.loadFeedCache(appCtx)
                if (cached.isEmpty()) return null
                val pending = PnrStore.pendingCount(appCtx)
                val (items, remainingNovels) = withContext(Dispatchers.Default) {
                    buildRankedPage(
                        appCtx = appCtx,
                        candidates = cached,
                        weights = weights,
                        pending = pending,
                        fromCache = true,
                    )
                }
                if (remainingNovels.isEmpty()) {
                    // 缓存里的作品已经全部读完 / 翻过 / 点开，清理空壳让框架自动拉取一批新的
                    PnrStore.saveFeedCache(appCtx, emptyList())
                    return null
                }
                if (remainingNovels.size != cached.size) {
                    PnrStore.saveFeedCache(appCtx, remainingNovels)
                }
                return FeedPage(items, null)
            }

            override suspend fun load(cursor: String?): FeedPage<String> {
                if (cursor != null) {
                    return FeedPage(emptyList(), null)
                }
                // Wi-Fi/局域网连着电脑时先静默回传队列并检查权重更新（超时 2.5s 快速跳过）
                PnrSyncManager.syncIfReachable(appCtx)

                val weights = PnrStore.getWeights(appCtx)
                val pending = PnrStore.pendingCount(appCtx)
                if (weights == null) {
                    val header = PnrStatusHeaderItem(
                        title = appCtx.getString(R.string.pnr_banner_no_weights_title),
                        subtitle = appCtx.getString(R.string.pnr_banner_no_weights_sub),
                    )
                    return FeedPage(listOf(header), null)
                }

                // 1. 专属已关注作者新作通道（/v1/novel/follow，最多拉取前 3 页，优先排在最前）
                val candidates = ArrayList<Novel>()
                val followingNovelIds = HashSet<Long>()
                runCatching {
                    val f1 = Client.appApi.getFollowingNovels("all")
                    for (n in f1.novels) {
                        if (n.id > 0L) followingNovelIds.add(n.id)
                        candidates.add(n)
                    }
                    var next = f1.next_url
                    var page = 1
                    while (!next.isNullOrEmpty() && page < 3) {
                        val more = replayNextUrl(gson, next, NovelResponse::class.java)
                        for (n in more.novels) {
                            if (n.id > 0L) followingNovelIds.add(n.id)
                            candidates.add(n)
                        }
                        next = more.next_url
                        page++
                    }
                }.onFailure { Timber.tag("PNR").d("fetch following novels skipped: %s", it.message) }

                // 2. Pixiv 官方推荐流前 3 页 + 全站新作通道
                runCatching {
                    val rec1 = Client.appApi.getRecommendedNovelsWithRanking()
                    candidates.addAll(rec1.novels)
                    var next = rec1.next_url
                    var page = 1
                    while (!next.isNullOrEmpty() && page < 3) {
                        val more = replayNextUrl(gson, next, NovelRecommendResponse::class.java)
                        candidates.addAll(more.novels)
                        next = more.next_url
                        page++
                    }
                }.onFailure { Timber.tag("PNR").w(it, "fetch recommended novels failed") }

                runCatching {
                    candidates.addAll(Client.appApi.getNewNovels().novels)
                }.onFailure { Timber.tag("PNR").d("fetch new novels skipped: %s", it.message) }

                // 新抓候选排在前面优先保鲜，随后并入之前抓取但尚未读 / 翻过 / 点开的缓存列表
                val previousUnread = PnrStore.loadFeedCache(appCtx)
                if (previousUnread.isNotEmpty()) {
                    candidates.addAll(previousUnread)
                }

                val (items, cachePool) = withContext(Dispatchers.Default) {
                    buildRankedPage(
                        appCtx = appCtx,
                        candidates = candidates,
                        weights = weights,
                        pending = pending,
                        fromCache = false,
                        followingNovelIds = followingNovelIds,
                    )
                }
                PnrStore.saveFeedCache(appCtx, cachePool)
                return FeedPage(items, null)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val appCtx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                feedViewModel.uiState.collect { state ->
                    if (state.refreshGeneration != observedGeneration) {
                        if (observedGeneration != -1) {
                            flushScrolledPassed()
                        }
                        observedGeneration = state.refreshGeneration
                        maxPassedIndex = 1
                        userHasScrolled = false
                    }
                    if (state.itemsFromCache && state.refresh is LoadState.Idle && !quietSyncTriggered) {
                        quietSyncTriggered = true
                        launch { PnrSyncManager.syncIfReachable(appCtx) }
                    }
                }
            }
        }
    }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    userHasScrolled = true
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    flushScrolledPassed()
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!userHasScrolled || dy <= 0) return
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val firstVisible = lm.findFirstVisibleItemPosition()
                if (firstVisible <= maxPassedIndex) return
                val list = feedAdapter?.currentList ?: return
                val end = firstVisible.coerceAtMost(list.size)
                for (i in maxPassedIndex until end) {
                    val item = list[i]
                    if (item is NovelFeedItem) {
                        scrolledPassedIds.add(item.novel.id)
                    }
                }
                maxPassedIndex = end
            }
        })
    }

    override fun onPause() {
        flushScrolledPassed()
        super.onPause()
    }

    private fun flushScrolledPassed() {
        if (scrolledPassedIds.isEmpty()) return
        val appCtx = context?.applicationContext ?: return
        val batch = scrolledPassedIds.toList()
        scrolledPassedIds.clear()
        JavaAsync.appScope.launch(Dispatchers.IO) {
            PnrStore.markScrolledPast(appCtx, batch)
        }
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> {
        return listOf(pnrHeaderRenderer(), novelCardRenderer(showPnrActions = true))
    }

    private fun pnrHeaderRenderer() = feedRenderer<PnrStatusHeaderItem, ItemPnrStatusHeaderBinding>(
        inflate = ItemPnrStatusHeaderBinding::inflate,
        fullSpan = true,
        create = { cell ->
            cell.binding.pnrBannerCard.setOnClick {
                startActivity(Intent(requireContext(), TemplateActivity::class.java).apply {
                    putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.PNR_SETTINGS.key)
                })
            }
        },
    ) { cell ->
        val item = cell.item
        cell.binding.pnrBannerTitle.text = item.title
        cell.binding.pnrBannerSubtitle.text = item.subtitle
    }

    companion object {
        private const val DISPLAY_LIMIT = 100
        private const val FOLLOW_BOOST_ODDS = 2.0

        private fun isFollowedAuthorWork(novel: Novel, followingNovelIds: Set<Long>): Boolean {
            if (novel.id in followingNovelIds) return true
            val u = novel.user ?: return false
            if (u.is_followed == true) return true
            if (u.id > 0L && ObjectPool.get<User>(u.id).value?.is_followed == true) return true
            return false
        }

        private fun buildRankedPage(
            appCtx: Context,
            candidates: List<Novel>,
            weights: PnrWeights,
            pending: Int,
            fromCache: Boolean,
            followingNovelIds: Set<Long> = emptySet(),
        ): Pair<List<FeedItem>, List<Novel>> {
            val extraBlocked = PnrStore.extraBlockedTags(appCtx)
            val keepLastClickedId = PnrStore.getLastClickedNovelId(
                appCtx,
                PnrNovelFeedFragment::class.java.name,
            )
            val seen = HashSet<Long>(candidates.size)
            val unique = ArrayList<Novel>(candidates.size)
            for (n in candidates) {
                if (n.id > 0L && seen.add(n.id)) {
                    unique.add(n)
                }
            }

            val pendingInputs = ArrayList<Triple<Novel, PnrNovelInput, Boolean>>()
            for (n in unique) {
                val base = if (fromCache) {
                    val pooled = ObjectPool.get<Novel>(n.id).value
                    if (pooled != null) {
                        n.copy(
                            is_bookmarked = pooled.is_bookmarked ?: n.is_bookmarked,
                            total_bookmarks = pooled.total_bookmarks ?: n.total_bookmarks,
                        )
                    } else {
                        ObjectPool.update(n)
                        n
                    }
                } else {
                    ObjectPool.update(n)
                    n
                }
                val isFollowed = isFollowedAuthorWork(base, followingNovelIds)
                // 缓存持久化时记住关注状态，冷启恢复后仍保留关注作者加权
                val effective = if (isFollowed && base.user != null && base.user?.is_followed != true) {
                    base.copy(user = base.user?.copy(is_followed = true))
                } else {
                    base
                }
                if (effective.is_bookmarked == true && effective.id != keepLastClickedId) continue
                if (NovelMuteStore.isMuted(effective.id)) continue
                if (PnrStore.isHiddenByFeedback(appCtx, effective.id)) continue
                if (PnrStore.shouldFilterInTasteFeed(appCtx, effective, keepLastClickedId)) continue
                if (IllustNovelFilter.judge(effective)) continue

                val input = PnrStore.novelToPnrInput(effective)
                if (weights.rules.onlyChinese &&
                    !PnrWeights.isChineseNovel(input.title, input.caption, input.rawTags)
                ) {
                    continue
                }
                pendingInputs.add(Triple(effective, input, isFollowed))
            }

            val titleVecs = if (weights.usesTitleEmbedding && pendingInputs.isNotEmpty()) {
                val te = weights.titleEncoder
                PnrTitleEmbedder.embedBatch(
                    appCtx,
                    pendingInputs.map { it.second.title },
                    maxLen = te?.maxLen ?: BertWordPieceTokenizer.DEFAULT_MAX_LEN,
                    dim = te?.dim ?: 512,
                )
            } else {
                emptyMap()
            }

            val scored = ArrayList<PnrScoredEntry>(pendingInputs.size)
            for ((effective, input, isFollowed) in pendingInputs) {
                val tVec = if (titleVecs.isNotEmpty()) titleVecs[input.title.trim()] else null
                val rawRes = weights.score(input, extraBlocked, titleEmbedding = tVec)
                if (rawRes.blockedBy.isNotEmpty()) continue

                if (!isFollowed && !weights.shouldKeep(input, extraBlocked)) continue
                val res = if (isFollowed) {
                    val bs = PnrWeights.boostProbability(rawRes.finalScore, FOLLOW_BOOST_ODDS)
                    rawRes.copy(finalScore = bs, scorePct = (bs * 100.0).roundToInt())
                } else {
                    rawRes
                }
                if (!isFollowed && res.finalScore < weights.rules.minScore) continue
                scored.add(PnrScoredEntry(effective, input, res, isFollowing = isFollowed))
            }

            val (ranked, pool) = rankEntries(scored, weights, DISPLAY_LIMIT)
            val followedCount = ranked.count { it.isFollowing }

            val scoreList = ranked.map { it.result.finalScore }
            val cards = ranked.map { entry ->
                val tier = PnrWeights.tierFor(entry.result.finalScore, scoreList)
                val mark = PnrStore.getMark(appCtx, entry.novel.id)
                val badge = formatPnrBadge(entry.result, tier, mark, entry.isFollowing)
                NovelFeedItem(entry.novel, pnrBadge = badge)
            }

            val aucStr = weights.temporalAuc?.let { String.format(Locale.US, "AUC %.3f", it) }
                ?: weights.modelType
            val subRes = if (fromCache) R.string.pnr_banner_cached_ready_sub else R.string.pnr_banner_ready_sub
            val title = if (followedCount > 0) {
                appCtx.getString(R.string.pnr_banner_ready_with_follow_title, followedCount, cards.size)
            } else {
                appCtx.getString(R.string.pnr_banner_ready_title, cards.size)
            }
            val header = PnrStatusHeaderItem(
                title = title,
                subtitle = appCtx.getString(
                    subRes,
                    aucStr,
                    weights.trainedAt.ifEmpty { weights.revision },
                    pending,
                ),
            )
            return (listOf(header) + cards) to pool.map { it.novel }
        }

        internal fun rankEntries(
            scored: List<PnrScoredEntry>,
            weights: PnrWeights,
            limit: Int = DISPLAY_LIMIT,
        ): Pair<List<PnrScoredEntry>, List<PnrScoredEntry>> {
            val sorted = scored.sortedByDescending { it.result.finalScore }
            val deduped = PnrWeights.dedupeSeries(
                sorted,
                novelIdOf = { it.novel.id },
                seriesIdOf = { it.input.seriesId },
                seriesTitleOf = { it.input.seriesTitle },
                authorOf = { it.input.userName },
            )

            val ranked = if (weights.rules.diversity) {
                PnrWeights.applyDiversity(
                    deduped,
                    topN = deduped.size.coerceAtMost(limit),
                    mmrLambda = weights.rules.mmrLambda,
                    maxPerAuthor = weights.rules.maxPerAuthor,
                    tagsOf = { it.result.expandedTags.toSet() },
                    authorOf = { it.input.userName },
                    scoreOf = { it.result.finalScore },
                )
            } else {
                deduped.take(limit)
            }

            val rankedIds = ranked.mapTo(HashSet(ranked.size)) { it.novel.id }
            val pool = ArrayList<PnrScoredEntry>(deduped.size)
            pool.addAll(ranked)
            for (e in deduped) {
                if (e.novel.id !in rankedIds) pool.add(e)
            }
            return ranked to pool
        }

        fun formatPnrBadge(
            res: PnrScoreResult,
            tier: String,
            mark: String?,
            isFollowing: Boolean = false,
        ): String = buildString {
            append(if (isFollowing) "★ 关注作者 · " else "★ ")
            append(res.scorePct).append("% · ").append(tier)
            if (res.whyTags.isNotEmpty()) {
                append(" · 命中: ").append(res.whyTags.joinToString(", "))
            }
            if (res.boostTags.isNotEmpty()) {
                append(" · 加权: ").append(res.boostTags.joinToString(", "))
            }
            if (!mark.isNullOrEmpty()) {
                append(" · 已评: ").append(verdictLabel(mark))
            }
        }

        fun verdictLabel(verdict: String): String = when (verdict) {
            "like" -> "👍"
            "mid" -> "😐"
            "dislike" -> "👎"
            "not_interested" -> "🚫"
            else -> verdict
        }

        fun verdictText(verdict: String): String = when (verdict) {
            "like" -> "👍 喜欢"
            "mid" -> "😐 一般"
            "dislike" -> "👎 不喜欢"
            "not_interested" -> "🚫 不看"
            else -> verdict
        }
    }
}
