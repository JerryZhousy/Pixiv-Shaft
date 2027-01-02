package ceui.pixiv.pnr

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.StaggeredGridLayoutManager
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.databinding.ItemPnrStatusHeaderBinding
import ceui.lisa.helper.IllustNovelFilter
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.chat.base.viewModels
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedPagingPolicy
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.ui.common.NovelFeedFragment
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.NovelMuteStore
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import ceui.pixiv.utils.ppppx
import ceui.pixiv.utils.setOnClick
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/** 保存当前选中的来源筛选 chip，横竖屏切换或配置变更后保持状态。 */
class PnrFilterStateViewModel : ViewModel() {
    var selectedSource: String? = null
}

private data class PnrStatusHeaderItem(
    val title: String,
    val subtitle: String,
    val totalMixedCount: Int = 0,
    val sourceCounts: List<Pair<String, Int>> = emptyList(),
    val mixedCards: List<NovelFeedItem> = emptyList(),
    val sourceCards: Map<String, List<NovelFeedItem>> = emptyMap(),
    val selectedSource: String? = null,
) : FeedItem {
    override val feedKey: Any get() = "pnr_status_header"
}

internal data class PnrScoredEntry(
    val novel: Novel,
    val input: PnrNovelInput,
    val result: PnrScoreResult,
    val isFollowing: Boolean = false,
    val source: String = PnrSources.RECOMMENDED,
    val fetchedAtMs: Long = 0L,
    val isExplore: Boolean = false,
)

/**
 * 「口味推荐」小说流：在手机端用电脑同步下来的 `weights.json` 对多通道候选（关注作者、同好收藏、
 * 高亲和同作者、系列续章、订阅标签、官方推荐与全站新作，外加局域网同步自电脑 `pixiv.db` 的存量池）
 * 做实时打分、屏蔽过滤、系列归并、来源保底配额与 MMR 多样性重排；尚未点开 / 阅读 / 评价的作品
 * 自动缓存在持久候选池，下拉刷新时分通道按预算轮换补货。
 */
class PnrNovelFeedFragment : NovelFeedFragment() {

    private var quietSyncTriggered = false
    private val filterState by viewModels { PnrFilterStateViewModel() }
    private var activeRecyclerView: RecyclerView? = null
    private val seenVisibleSources = HashMap<Long, String>()
    private val seenVisibleNovels = HashMap<Long, Novel>()
    private val reportedImpressionIds = HashSet<Long>()
    private val pendingImpressions = LinkedHashMap<Long, PnrImpressionItem>()

    override val feedViewModel by feedViewModels(autoLoad = false) {
        val appCtx = requireContext().applicationContext
        val fetcher = PnrCandidateFetcher()
        object : FeedSource<String> {
            @Volatile
            private var pagedMixedCards: List<NovelFeedItem> = emptyList()

            override fun pagingPolicy(): FeedPagingPolicy = FeedPagingPolicy.Unlimited

            // 命中本地未读缓存就停留展示，不立即覆盖；用户下拉刷新时再抓新候选并保留未读项
            override fun refreshAfterCacheHit(): Boolean = false

            private fun slicePage(offset: Int): FeedPage<String> {
                if (filterState.selectedSource != null) {
                    return FeedPage(emptyList(), null)
                }
                val all = pagedMixedCards
                if (offset < 0 || offset >= all.size) {
                    return FeedPage(emptyList(), null)
                }
                val end = (offset + PAGE_SIZE).coerceAtMost(all.size)
                val keepLastClickedId = PnrStore.getLastClickedNovelId(
                    appCtx,
                    PnrNovelFeedFragment::class.java.name,
                )
                val slice = all.subList(offset, end).filter { card ->
                    val n = card.novel
                    !NovelMuteStore.isMuted(n.id) &&
                        !PnrStore.isHiddenByFeedback(appCtx, n.id) &&
                        !PnrStore.shouldFilterInTasteFeed(appCtx, n, keepLastClickedId)
                }
                val nextCursor = if (end < all.size) "$CURSOR_PREFIX$end" else null
                return FeedPage(slice, nextCursor)
            }

            override suspend fun loadFromCache(): FeedPage<String>? {
                ReaderProgressStore.ensureLoaded()
                val weights = PnrStore.getWeights(appCtx) ?: return null
                val cached = PnrStore.loadCandidatePool(appCtx)
                if (cached.isEmpty()) return null
                val pending = PnrStore.pendingCount(appCtx)
                val (header, allCards, remainingEntries) = withContext(Dispatchers.Default) {
                    buildRankedPage(
                        appCtx = appCtx,
                        candidates = cached,
                        weights = weights,
                        pending = pending,
                        fromCache = true,
                    )
                }
                if (remainingEntries.isEmpty()) {
                    pagedMixedCards = emptyList()
                    PnrStore.saveCandidatePool(appCtx, emptyList())
                    return null
                }
                if (remainingEntries.size != cached.size) {
                    PnrStore.saveCandidatePool(appCtx, remainingEntries)
                }
                pagedMixedCards = allCards
                val firstEnd = PAGE_SIZE.coerceAtMost(allCards.size)
                val nextCursor = if (firstEnd < allCards.size) "$CURSOR_PREFIX$firstEnd" else null
                return FeedPage(listOf(header) + allCards.subList(0, firstEnd), nextCursor)
            }

            override suspend fun load(cursor: String?): FeedPage<String> {
                if (cursor != null) {
                    val offset = cursor.removePrefix(CURSOR_PREFIX).toIntOrNull()
                    return if (offset != null) slicePage(offset) else FeedPage(emptyList(), null)
                }
                val initialWeights = PnrStore.getWeights(appCtx)
                if (initialWeights == null) {
                    // 尚未同步权重时先尝试连接电脑端拉取首份 weights.json
                    PnrSyncManager.syncIfReachable(appCtx)
                }
                val seedWeights = PnrStore.getWeights(appCtx)
                if (seedWeights == null) {
                    pagedMixedCards = emptyList()
                    val header = PnrStatusHeaderItem(
                        title = appCtx.getString(R.string.pnr_banner_no_weights_title),
                        subtitle = appCtx.getString(R.string.pnr_banner_no_weights_sub),
                    )
                    return FeedPage(listOf(header), null)
                }

                // 本地已有权重时，局域网同步与 Pixiv 多通道补货并发执行：
                // 电脑离线/不在家时 0ms 额外等待，在线时同时完成队列回传、权重检查与电脑候选池拉取
                val existingUnread = PnrStore.loadCandidatePool(appCtx)
                val report = coroutineScope {
                    val syncJob = if (initialWeights != null) {
                        async { PnrSyncManager.syncIfReachable(appCtx) }
                    } else {
                        null
                    }
                    val fetched = fetcher.fetchRefreshBatch(
                        appCtx = appCtx,
                        weights = seedWeights,
                        existingPool = existingUnread,
                    )
                    syncJob?.await()
                    fetched
                }

                val weights = PnrStore.getWeights(appCtx) ?: seedWeights
                val pending = PnrStore.pendingCount(appCtx)
                val latestUnread = PnrStore.loadCandidatePool(appCtx)
                // 新抓候选排在前面优先保鲜，随后并入之前抓取或刚刚从电脑同步的未读持久候选池
                val combined = ArrayList<PnrCandidateEntry>(report.entries.size + latestUnread.size)
                combined.addAll(report.entries)
                combined.addAll(latestUnread)

                val (header, allCards, cacheEntries) = withContext(Dispatchers.Default) {
                    buildRankedPage(
                        appCtx = appCtx,
                        candidates = combined,
                        weights = weights,
                        pending = pending,
                        fromCache = false,
                        followingNovelIds = report.followingNovelIds,
                    )
                }
                PnrStore.saveCandidatePool(appCtx, cacheEntries)
                pagedMixedCards = allCards
                val firstEnd = PAGE_SIZE.coerceAtMost(allCards.size)
                val nextCursor = if (firstEnd < allCards.size) "$CURSOR_PREFIX$firstEnd" else null
                return FeedPage(listOf(header) + allCards.subList(0, firstEnd), nextCursor)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val appCtx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                feedViewModel.uiState.collect { state ->
                    if (state.itemsFromCache && state.refresh is LoadState.Idle && !quietSyncTriggered) {
                        quietSyncTriggered = true
                        launch { PnrSyncManager.syncIfReachable(appCtx) }
                    }
                    val header = state.items.firstOrNull() as? PnrStatusHeaderItem
                    if (header != null && header.sourceCounts.isNotEmpty()) {
                        val wanted = filterState.selectedSource
                            ?.takeIf { src -> header.sourceCards.containsKey(src) }
                        if (wanted != filterState.selectedSource) {
                            filterState.selectedSource = wanted
                        }
                        if (header.selectedSource != wanted) {
                            applySourceFilter(wanted)
                        }
                    }
                }
            }
        }
    }

    override fun onListReady(listView: RecyclerView) {
        super.onListReady(listView)
        activeRecyclerView = listView
        listView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                trackVisibleCards(recyclerView)
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    trackVisibleCards(recyclerView)
                    collectTopExitedImpressions(recyclerView)
                }
            }
        })
    }

    override fun onPause() {
        activeRecyclerView?.let { rv ->
            trackVisibleCards(rv)
            collectTopExitedImpressions(rv)
        }
        flushPendingImpressions()
        super.onPause()
    }

    override fun onDestroyView() {
        activeRecyclerView = null
        seenVisibleSources.clear()
        seenVisibleNovels.clear()
        super.onDestroyView()
    }

    private fun visibleBoundsOf(recyclerView: RecyclerView): Pair<Int, Int>? {
        val lm = recyclerView.layoutManager ?: return null
        val first: Int
        val last: Int
        when (lm) {
            is LinearLayoutManager -> {
                first = lm.findFirstVisibleItemPosition()
                last = lm.findLastVisibleItemPosition()
            }
            is StaggeredGridLayoutManager -> {
                first = lm.findFirstVisibleItemPositions(null).minOrNull() ?: RecyclerView.NO_POSITION
                last = lm.findLastVisibleItemPositions(null).maxOrNull() ?: RecyclerView.NO_POSITION
            }
            else -> return null
        }
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION || last < first) {
            return null
        }
        return first to last
    }

    private fun trackVisibleCards(recyclerView: RecyclerView) {
        if (filterState.selectedSource != null) return
        val (first, last) = visibleBoundsOf(recyclerView) ?: return
        val items = feedViewModel.uiState.value.items
        val ctx = context?.applicationContext ?: return
        for (pos in first..last) {
            val item = items.getOrNull(pos) as? NovelFeedItem ?: continue
            val nid = item.novel.id
            if (nid <= 0L || nid in seenVisibleSources || nid in reportedImpressionIds) continue
            if (PnrStore.isImpressionReported(ctx, nid)) {
                reportedImpressionIds.add(nid)
                continue
            }
            seenVisibleSources[nid] = PnrStore.getNovelSource(ctx, nid) ?: PnrSources.RECOMMENDED
            seenVisibleNovels[nid] = item.novel
        }
    }

    private fun collectTopExitedImpressions(recyclerView: RecyclerView) {
        if (filterState.selectedSource != null) return
        val (firstVisible, _) = visibleBoundsOf(recyclerView) ?: return
        if (firstVisible <= 0 || seenVisibleSources.isEmpty()) return
        val ctx = context?.applicationContext ?: return
        val items = feedViewModel.uiState.value.items
        val keepLastClickedId = PnrStore.getLastClickedNovelId(
            ctx,
            PnrNovelFeedFragment::class.java.name,
        )
        val exited = collectExitedAboveViewport(
            items = items.map { (it as? NovelFeedItem)?.novel?.id ?: 0L },
            firstVisiblePosition = firstVisible,
            seenSources = seenVisibleSources,
            alreadyReported = reportedImpressionIds,
            skipIds = { nid ->
                (keepLastClickedId != null && nid == keepLastClickedId) ||
                    PnrStore.isOpenedOrRated(ctx, nid) ||
                    PnrStore.isHiddenByFeedback(ctx, nid) ||
                    PnrStore.isImpressionReported(ctx, nid)
            },
        )
        for ((nid, src) in exited) {
            reportedImpressionIds.add(nid)
            seenVisibleSources.remove(nid)
            val novel = seenVisibleNovels.remove(nid)
                ?: (items.firstOrNull { (it as? NovelFeedItem)?.novel?.id == nid } as? NovelFeedItem)?.novel
            pendingImpressions[nid] = PnrImpressionItem(
                novelId = nid,
                source = src,
                novel = novel,
            )
        }
        if (pendingImpressions.size >= IMPRESSION_FLUSH_BATCH) {
            flushPendingImpressions()
        }
    }

    private fun flushPendingImpressions() {
        if (pendingImpressions.isEmpty()) return
        val ctx = context?.applicationContext ?: return
        val keepLastClickedId = PnrStore.getLastClickedNovelId(
            ctx,
            PnrNovelFeedFragment::class.java.name,
        )
        val batch = ArrayList<PnrImpressionItem>(pendingImpressions.size)
        for ((nid, item) in pendingImpressions) {
            if (keepLastClickedId != null && nid == keepLastClickedId) continue
            if (PnrStore.isOpenedOrRated(ctx, nid) || PnrStore.isHiddenByFeedback(ctx, nid)) continue
            if (PnrStore.isImpressionReported(ctx, nid)) continue
            batch.add(item)
        }
        pendingImpressions.clear()
        if (batch.isNotEmpty()) {
            PnrStore.enqueueImpressionBatch(ctx, batch)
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
        bindSourceFilterBar(cell.binding, item)
    }

    private fun bindSourceFilterBar(b: ItemPnrStatusHeaderBinding, item: PnrStatusHeaderItem) {
        val counts = item.sourceCounts
        if (counts.isEmpty()) {
            b.pnrSourceScroll.isVisible = false
            b.pnrSourceChips.removeAllViews()
            return
        }
        b.pnrSourceScroll.isVisible = true
        val container = b.pnrSourceChips
        container.removeAllViews()

        val ctx = b.root.context
        val palette = V3Palette.from(ctx)
        val density = ctx.resources.displayMetrics.density

        fun addChip(sourceKey: String?, label: String) {
            val selected = item.selectedSource == sourceKey
            val wrapper = FrameLayout(ctx).apply {
                minimumHeight = 48.ppppx
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    48.ppppx,
                ).apply {
                    marginEnd = 8.ppppx
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectSourceFilter(sourceKey)
                }
            }
            val pill = TextView(ctx).apply {
                text = label
                textSize = 12f
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) palette.textAccent else ctx.color(R.color.v3_text_2))
                setPadding(14.ppppx, 6.ppppx, 14.ppppx, 6.ppppx)
                gravity = Gravity.CENTER
                background = buildSourceChipDrawable(palette, selected, density)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL,
                )
            }
            wrapper.addView(pill)
            container.addView(wrapper)
        }

        addChip(null, "${ctx.getString(R.string.pnr_source_all)} (${item.totalMixedCount})")
        for ((src, count) in counts) {
            addChip(src, "${PnrSources.badgeLabel(src)} ($count)")
        }
    }

    private fun selectSourceFilter(source: String?) {
        if (filterState.selectedSource == source) return
        filterState.selectedSource = source
        applySourceFilter(source)
    }

    private fun applySourceFilter(source: String?) {
        val appCtx = context?.applicationContext ?: return
        val keepLastClickedId = PnrStore.getLastClickedNovelId(
            appCtx,
            PnrNovelFeedFragment::class.java.name,
        )
        feedViewModel.mutateItems(structural = true) { current ->
            val header = current.firstOrNull() as? PnrStatusHeaderItem ?: return@mutateItems current
            val baseCards = if (source == null) {
                header.mixedCards
            } else {
                header.sourceCards[source].orEmpty()
            }
            val visibleCards = baseCards.filter { card ->
                val n = card.novel
                !NovelMuteStore.isMuted(n.id) &&
                    !PnrStore.isHiddenByFeedback(appCtx, n.id) &&
                    !PnrStore.shouldFilterInTasteFeed(appCtx, n, keepLastClickedId)
            }
            val updatedHeader = header.copy(selectedSource = source)
            listOf(updatedHeader) + visibleCards
        }
    }

    private fun buildSourceChipDrawable(
        palette: V3Palette,
        selected: Boolean,
        density: Float,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 999f * density
        if (selected) {
            setColor(palette.alpha20)
            setStroke((1f * density).toInt().coerceAtLeast(1), palette.alpha30)
        } else {
            setColor(palette.alpha08)
        }
    }

    companion object {
        private const val DISPLAY_LIMIT = 100
        private const val PAGE_SIZE = 50
        private const val CURSOR_PREFIX = "offset:"
        private const val SOURCE_VIEW_LIMIT = 50
        private const val EXPLORE_SLOTS = 4
        private const val FOLLOW_BOOST_ODDS = 2.0
        private const val FOLLOW_BOOST_MIN_SCORE = 0.15
        private const val IMPRESSION_FLUSH_BATCH = 24

        /**
         * 仅回收已经进入过可见区（[seenSources]）、且当前整张卡片已位于屏幕顶端上方
         * （索引 `< firstVisiblePosition`）的作品，避免停在首屏或滑到一半的卡片被误标为负样本。
         */
        internal fun collectExitedAboveViewport(
            items: List<Long>,
            firstVisiblePosition: Int,
            seenSources: Map<Long, String>,
            alreadyReported: Set<Long>,
            skipIds: (Long) -> Boolean = { false },
        ): Map<Long, String> {
            if (firstVisiblePosition <= 0 || seenSources.isEmpty()) return emptyMap()
            val end = firstVisiblePosition.coerceAtMost(items.size)
            val exited = LinkedHashMap<Long, String>()
            for (pos in 0 until end) {
                val nid = items[pos]
                if (nid <= 0L || nid in alreadyReported) continue
                val src = seenSources[nid] ?: continue
                if (skipIds(nid)) continue
                exited[nid] = src
            }
            return exited
        }

        private fun isFollowedAuthorWork(
            novel: Novel,
            followingNovelIds: Set<Long>,
            entryFollowing: Boolean,
        ): Boolean {
            if (entryFollowing || novel.id in followingNovelIds) return true
            val u = novel.user ?: return false
            if (u.is_followed == true) return true
            if (u.id > 0L && ObjectPool.current<User>(u.id)?.is_followed == true) return true
            return false
        }

        private fun buildRankedPage(
            appCtx: Context,
            candidates: List<PnrCandidateEntry>,
            weights: PnrWeights,
            pending: Int,
            fromCache: Boolean,
            followingNovelIds: Set<Long> = emptySet(),
        ): Triple<PnrStatusHeaderItem, List<NovelFeedItem>, List<PnrCandidateEntry>> {
            val extraBlocked = PnrStore.extraBlockedTags(appCtx)
            val removedBlocked = PnrStore.pendingRemovedBlockedTags(appCtx)
            val keepLastClickedId = PnrStore.getLastClickedNovelId(
                appCtx,
                PnrNovelFeedFragment::class.java.name,
            )

            // 按 novel.id 去重：合并来自 App API 的丰富封面/头像与更高优先级来源
            val uniqueMap = LinkedHashMap<Long, PnrCandidateEntry>(candidates.size)
            for (raw in candidates) {
                val n = raw.novel
                if (n.id <= 0L) continue
                val prev = uniqueMap[n.id]
                if (prev == null) {
                    uniqueMap[n.id] = raw
                } else {
                    uniqueMap[n.id] = PnrCandidateEntry(
                        novel = PnrSources.mergePreferredNovel(prev.novel, n),
                        source = PnrSources.pickPrimarySource(prev.source, raw.source),
                        fetchedAtMs = maxOf(prev.fetchedAtMs, raw.fetchedAtMs),
                        isFollowing = prev.isFollowing || raw.isFollowing,
                    )
                }
            }

            val pendingInputs = ArrayList<Triple<PnrCandidateEntry, PnrNovelInput, Boolean>>()
            for (entry in uniqueMap.values) {
                val n = entry.novel
                val base = if (fromCache) {
                    val pooled = ObjectPool.current<Novel>(n.id)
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
                val isFollowed = isFollowedAuthorWork(base, followingNovelIds, entry.isFollowing)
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
                // 保留原始来源通道，避免把碰巧由关注作者发布的推荐流/同好作品误归入 FOLLOW 污染统计与配额
                pendingInputs.add(
                    Triple(
                        entry.copy(novel = effective, isFollowing = isFollowed),
                        input,
                        isFollowed,
                    )
                )
            }

            val titleVecs = if (weights.usesTitleEmbedding && pendingInputs.isNotEmpty()) {
                val te = weights.titleEncoder
                PnrTitleEmbedder.embedBatch(
                    appCtx,
                    pendingInputs.map { weights.titleTextForEmbedding(it.second) },
                    maxLen = te?.maxLen ?: BertWordPieceTokenizer.DEFAULT_MAX_LEN,
                    dim = te?.dim ?: 512,
                )
            } else {
                emptyMap()
            }

            val scored = ArrayList<PnrScoredEntry>(pendingInputs.size)
            for ((entry, input, isFollowed) in pendingInputs) {
                val titleKey = weights.titleTextForEmbedding(input)
                val tVec = if (titleVecs.isNotEmpty()) titleVecs[titleKey] else null
                val rawRes = weights.score(
                    input,
                    extraBlocked,
                    titleEmbedding = tVec,
                    removedBlockedTags = removedBlocked,
                )
                if (rawRes.blockedBy.isNotEmpty()) continue

                if (!weights.meetsMinTextLength(input)) continue
                if (!isFollowed && !weights.shouldKeep(input, extraBlocked, removedBlocked)) continue
                val res = if (isFollowed && rawRes.finalScore >= FOLLOW_BOOST_MIN_SCORE) {
                    val bs = PnrWeights.boostProbability(rawRes.finalScore, FOLLOW_BOOST_ODDS)
                    rawRes.copy(finalScore = bs, scorePct = (bs * 100.0).roundToInt())
                } else {
                    rawRes
                }
                if (res.finalScore < weights.rules.minScore &&
                    !(isFollowed && rawRes.finalScore >= FOLLOW_BOOST_MIN_SCORE)
                ) {
                    continue
                }
                scored.add(
                    PnrScoredEntry(
                        novel = entry.novel,
                        input = input,
                        result = res,
                        isFollowing = isFollowed,
                        source = entry.source,
                        fetchedAtMs = entry.fetchedAtMs,
                    )
                )
            }

            val adaptiveQuotas = PnrSources.computeAdaptiveQuotas(PnrStore.loadChannelStats(appCtx))
            val exploreSeed = exploreRotationSeedFor(weights.revision)
            val (ranked, pool) = rankEntries(
                scored,
                weights,
                DISPLAY_LIMIT,
                quotas = adaptiveQuotas,
                exploreRotationSeed = exploreSeed,
            )
            val followedCount = ranked.count { it.isFollowing }

            val scoreList = pool.map { it.result.finalScore }
            val allMixedCards = pool.map { entry ->
                val tier = PnrWeights.tierFor(entry.result.finalScore, scoreList)
                val mark = PnrStore.getMark(appCtx, entry.novel.id)
                val badge = formatPnrBadge(
                    entry.result,
                    tier,
                    mark,
                    isFollowing = entry.isFollowing,
                    source = entry.source,
                    isExplore = entry.isExplore,
                )
                NovelFeedItem(entry.novel, pnrBadge = badge)
            }

            // 为每个实际出现的来源通道预构建自己的 top N 榜单（独立计算通道内分档）
            val grouped = pool.groupBy { it.source }
            val sourceCards = LinkedHashMap<String, List<NovelFeedItem>>()
            val sourceCounts = ArrayList<Pair<String, Int>>()
            for (src in PnrSources.ALL_ORDERED) {
                val list = grouped[src]?.take(SOURCE_VIEW_LIMIT) ?: continue
                if (list.isEmpty()) continue
                val srcScores = list.map { it.result.finalScore }
                sourceCounts.add(src to list.size)
                sourceCards[src] = list.map { entry ->
                    val tier = PnrWeights.tierFor(entry.result.finalScore, srcScores)
                    val mark = PnrStore.getMark(appCtx, entry.novel.id)
                    val badge = formatPnrBadge(
                        entry.result,
                        tier,
                        mark,
                        isFollowing = entry.isFollowing,
                        source = entry.source,
                        isExplore = false,
                    )
                    NovelFeedItem(entry.novel, pnrBadge = badge)
                }
            }

            val aucStr = weights.temporalAuc?.let { String.format(Locale.US, "AUC %.3f", it) }
                ?: weights.modelType
            val subRes = if (fromCache) R.string.pnr_banner_cached_ready_sub else R.string.pnr_banner_ready_sub
            val displayedCount = ranked.size
            val totalPoolCount = allMixedCards.size
            val baseTitle = if (followedCount > 0) {
                appCtx.getString(R.string.pnr_banner_ready_with_follow_title, followedCount, displayedCount)
            } else {
                appCtx.getString(R.string.pnr_banner_ready_title, displayedCount)
            }
            val title = if (totalPoolCount > displayedCount) {
                "$baseTitle · 候选池 $totalPoolCount 部"
            } else {
                baseTitle
            }
            val header = PnrStatusHeaderItem(
                title = title,
                subtitle = appCtx.getString(
                    subRes,
                    aucStr,
                    weights.trainedAt.ifEmpty { weights.revision },
                    pending,
                ),
                totalMixedCount = totalPoolCount,
                sourceCounts = sourceCounts,
                mixedCards = allMixedCards,
                sourceCards = sourceCards,
                selectedSource = null,
            )
            val cacheEntries = pool.map { e ->
                PnrCandidateEntry(
                    novel = e.novel,
                    source = e.source,
                    fetchedAtMs = e.fetchedAtMs,
                    isFollowing = e.isFollowing,
                    lastScore = e.result.finalScore,
                )
            }
            return Triple(header, allMixedCards, cacheEntries)
        }

        private fun authorKeyOf(input: PnrNovelInput): String = when {
            input.userId > 0L -> "id:${input.userId}"
            input.userName.isNotEmpty() -> "name:${input.userName}"
            else -> ""
        }

        private fun exploreRotationSeedFor(weightsRevision: String): Long {
            val epochDay = System.currentTimeMillis() / 86_400_000L
            return epochDay * 31L + weightsRevision.hashCode().toLong()
        }

        private fun <T> pickRotatedExplorationItems(
            poolSortedDesc: List<T>,
            selected: List<T>,
            slots: Int,
            rotationSeed: Long,
            idOf: (T) -> Long,
        ): List<T> {
            val n = poolSortedDesc.size
            if (n < 5 || slots <= 0) return emptyList()
            val lo = maxOf(1, kotlin.math.ceil(n * 0.3).toInt())
            val hi = maxOf(1, kotlin.math.ceil(n * 0.7).toInt())
            val shownIds = selected.mapTo(HashSet(selected.size)) { idOf(it) }
            val band = ArrayList<T>()
            for ((idx, item) in poolSortedDesc.withIndex()) {
                val rank = idx + 1
                if (rank in lo..hi && idOf(item) !in shownIds) {
                    band.add(item)
                }
            }
            if (band.size <= slots) return band
            val start = ((rotationSeed % band.size.toLong()) + band.size.toLong()).toInt() % band.size
            val stride = (band.size / slots).coerceAtLeast(1)
            val picks = ArrayList<T>(slots)
            val pickedIndices = HashSet<Int>(slots)
            var offset = 0
            while (picks.size < slots && offset < band.size) {
                val idx = (start + offset * stride) % band.size
                if (pickedIndices.add(idx)) {
                    picks.add(band[idx])
                } else {
                    for (probe in 1 until band.size) {
                        val nextIdx = (idx + probe) % band.size
                        if (pickedIndices.add(nextIdx)) {
                            picks.add(band[nextIdx])
                            break
                        }
                    }
                }
                offset++
            }
            return picks
        }

        internal fun rankEntries(
            scored: List<PnrScoredEntry>,
            weights: PnrWeights,
            limit: Int = DISPLAY_LIMIT,
            quotas: Map<String, Int> = PnrSources.DEFAULT_QUOTAS,
            exploreSlots: Int = EXPLORE_SLOTS,
            exploreRotationSeed: Long = 0L,
        ): Pair<List<PnrScoredEntry>, List<PnrScoredEntry>> {
            val sorted = scored.sortedByDescending { it.result.finalScore }
            // 系列续章保护：同一系列若同时有 series_recent 未读下一章，优先保留该续章而非其他通道的旧章
            val seriesPreferred = sorted.sortedWith(
                compareByDescending<PnrScoredEntry> { it.source == PnrSources.SERIES }
                    .thenByDescending { it.result.finalScore }
            )
            val deduped = PnrWeights.dedupeSeries(
                seriesPreferred,
                novelIdOf = { it.novel.id },
                seriesIdOf = { it.input.seriesId },
                seriesTitleOf = { it.input.seriesTitle },
                authorOf = { authorKeyOf(it.input) },
            ).sortedByDescending { it.result.finalScore }

            val effExplore = if (deduped.size > limit && exploreSlots > 0) {
                exploreSlots.coerceAtMost(limit / 2)
            } else {
                0
            }
            val mainLimit = if (effExplore > 0) (limit - effExplore).coerceAtLeast(1) else limit

            val diversified = if (weights.rules.diversity) {
                PnrWeights.applyDiversity(
                    deduped,
                    topN = deduped.size.coerceAtMost(mainLimit),
                    mmrLambda = weights.rules.mmrLambda,
                    maxPerAuthor = weights.rules.maxPerAuthor,
                    tagsOf = { it.result.contentTags.toSet() },
                    authorOf = { it.input.userName },
                    authorIdOf = { it.input.userId },
                    scoreOf = { it.result.finalScore },
                )
            } else {
                deduped.take(mainLimit)
            }

            val quotaApplied = if (deduped.size > diversified.size && quotas.isNotEmpty()) {
                PnrSources.applySourceQuota(
                    poolSortedDesc = deduped,
                    selected = diversified,
                    quotas = quotas,
                    maxPerAuthor = weights.rules.maxPerAuthor,
                    idOf = { it.novel.id },
                    sourceOf = { it.source },
                    authorOf = { authorKeyOf(it.input) },
                    scoreOf = { it.result.finalScore },
                    isExploreOf = { it.isExplore },
                )
            } else {
                diversified
            }

            val ranked = if (effExplore > 0) {
                val picks = pickRotatedExplorationItems(
                    poolSortedDesc = deduped,
                    selected = quotaApplied,
                    slots = effExplore,
                    rotationSeed = exploreRotationSeed,
                    idOf = { it.novel.id },
                ).map { it.copy(isExplore = true) }
                PnrSources.interleaveExplorationItems(quotaApplied, picks)
            } else {
                quotaApplied
            }

            val rankedIds = ranked.mapTo(HashSet(ranked.size)) { it.novel.id }
            val tail = deduped.filter { it.novel.id !in rankedIds }
            val diversifiedTail = if (weights.rules.diversity && tail.size > 2) {
                PnrSources.spreadAuthors(
                    tail,
                    maxRunPerAuthor = 1,
                    window = 6,
                    authorOf = { authorKeyOf(it.input) },
                )
            } else {
                tail
            }
            val pool = ArrayList<PnrScoredEntry>(ranked.size + diversifiedTail.size)
            pool.addAll(ranked)
            pool.addAll(diversifiedTail)
            return ranked to pool
        }

        fun formatPnrBadge(
            res: PnrScoreResult,
            tier: String,
            mark: String?,
            isFollowing: Boolean = false,
            source: String = PnrSources.RECOMMENDED,
            isExplore: Boolean = false,
        ): String = buildString {
            append(if (isFollowing) "★ 关注作者 · " else "★ ")
            append(res.scorePct).append("% ").append(tier)
            if (!isFollowing || source != PnrSources.FOLLOW) {
                append(" · ").append(PnrSources.badgeLabel(source))
            }
            if (isExplore) {
                append(" · 探索")
            }
            val topWhy = res.whyTags.take(2)
            if (topWhy.isNotEmpty()) {
                append(" · 命中 ").append(topWhy.joinToString("/"))
            }
            val extraBoost = res.boostTags.filter { it !in topWhy }.take(2)
            if (extraBoost.isNotEmpty()) {
                append(" · 加权 ").append(extraBoost.joinToString("/"))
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
