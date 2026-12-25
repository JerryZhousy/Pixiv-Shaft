package ceui.pixiv.pnr

import android.content.Context
import ceui.lisa.database.AppDatabase
import ceui.lisa.helper.IllustNovelFilter
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.NovelRecommendResponse
import ceui.pixiv.api.model.NovelResponse
import ceui.pixiv.api.model.NovelSeriesResp
import ceui.pixiv.api.model.UserPreviewResponse
import ceui.pixiv.api.model.WatchlistResponse
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.feeds.pixiv.replayNextUrl
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.NovelMuteStore
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import com.google.gson.Gson
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import timber.log.Timber
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit

/**
 * 端侧多源采集依赖的 Pixiv API 抽象，方便生产直连 [Client.appApi] 并在单测中无网注入桩实现。
 */
interface PnrNovelApiGateway {
    val selfUserId: Long
    suspend fun getFollowingNovels(restrict: String = "all"): NovelResponse
    suspend fun getFollowingNovelsNext(nextUrl: String): NovelResponse
    suspend fun getRecommendedNovels(): NovelRecommendResponse
    suspend fun getRecommendedNovelsNext(nextUrl: String): NovelRecommendResponse
    suspend fun getNewNovels(maxNovelId: Long? = null): NovelResponse
    suspend fun getRecommendedUsers(): UserPreviewResponse
    suspend fun getRecommendedUsersNext(nextUrl: String): UserPreviewResponse
    suspend fun getUserBookmarkedNovels(userId: Long, restrict: String = "public"): NovelResponse
    suspend fun getUserCreatedNovels(userId: Long): NovelResponse
    suspend fun getFollowingUsers(userId: Long, restrict: String): UserPreviewResponse
    suspend fun getFollowingUsersNext(nextUrl: String): UserPreviewResponse
    suspend fun getWatchlistNovel(): WatchlistResponse
    suspend fun getNovelSeries(seriesId: Long): NovelSeriesResp
    suspend fun getNovelSeriesNext(nextUrl: String): NovelSeriesResp
    suspend fun searchNovelByTag(tag: String, startDate: String): NovelResponse
    fun localFollowedUserIds(context: Context): Set<Long>
}

private class AppApiPnrGateway(
    private val gson: Gson = Gson(),
) : PnrNovelApiGateway {
    override val selfUserId: Long
        get() = SessionManager.loggedInUid

    override suspend fun getFollowingNovels(restrict: String): NovelResponse =
        Client.appApi.getFollowingNovels(restrict)

    override suspend fun getFollowingNovelsNext(nextUrl: String): NovelResponse =
        replayNextUrl(gson, nextUrl, NovelResponse::class.java)

    override suspend fun getRecommendedNovels(): NovelRecommendResponse =
        Client.appApi.getRecommendedNovelsWithRanking()

    override suspend fun getRecommendedNovelsNext(nextUrl: String): NovelRecommendResponse =
        replayNextUrl(gson, nextUrl, NovelRecommendResponse::class.java)

    override suspend fun getNewNovels(maxNovelId: Long?): NovelResponse =
        Client.appApi.getNewNovels(max_novel_id = maxNovelId)

    override suspend fun getRecommendedUsers(): UserPreviewResponse =
        Client.appApi.recommendedUsers()

    override suspend fun getRecommendedUsersNext(nextUrl: String): UserPreviewResponse =
        replayNextUrl(gson, nextUrl, UserPreviewResponse::class.java)

    override suspend fun getUserBookmarkedNovels(userId: Long, restrict: String): NovelResponse =
        Client.appApi.getUserBookmarkedNovels(user_id = userId, restrict = restrict)

    override suspend fun getUserCreatedNovels(userId: Long): NovelResponse =
        Client.appApi.getUserCreatedNovels(user_id = userId)

    override suspend fun getFollowingUsers(userId: Long, restrict: String): UserPreviewResponse =
        Client.appApi.getFollowingUsers(user_id = userId, restrict = restrict)

    override suspend fun getFollowingUsersNext(nextUrl: String): UserPreviewResponse =
        replayNextUrl(gson, nextUrl, UserPreviewResponse::class.java)

    override suspend fun getWatchlistNovel(): WatchlistResponse =
        Client.appApi.getWatchlistNovel()

    override suspend fun getNovelSeries(seriesId: Long): NovelSeriesResp =
        Client.appApi.getNovelSeries(series_id = seriesId)

    override suspend fun getNovelSeriesNext(nextUrl: String): NovelSeriesResp =
        replayNextUrl(gson, nextUrl, NovelSeriesResp::class.java)

    override suspend fun searchNovelByTag(tag: String, startDate: String): NovelResponse =
        Client.appApi.searchNovel(
            word = tag,
            sort = "date_desc",
            search_target = "exact_match_for_tags",
            merge_plain_keyword_results = false,
            include_translated_tag_results = false,
            start_date = startDate,
        )

    override fun localFollowedUserIds(context: Context): Set<Long> {
        val appCtx = context.applicationContext
        val mirrorEnabled = runCatching {
            EntryPointAccessors.fromApplication(appCtx, PnrSettingsEntryPoint::class.java)
                .settingsProvider()
                .current()
                ?.isBookmarkMirrorEnabled == true
        }.getOrDefault(false)
        if (!mirrorEnabled) return emptySet()
        val uid = selfUserId
        if (uid <= 0L) return emptySet()
        return runCatching {
            val dao = AppDatabase.getAppDatabase(appCtx).bookmarkMirrorDao()
            val pub = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PUBLIC).key
            val pri = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PRIVATE).key
            dao.followedUserIds(pub, pri).toSet()
        }.getOrDefault(emptySet())
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface PnrSettingsEntryPoint {
    fun settingsProvider(): SettingsProvider
}

data class PnrFetchReport(
    val entries: List<PnrCandidateEntry>,
    val followingNovelIds: Set<Long>,
    val hitRateLimit: Boolean = false,
)

/**
 * 多通道轮换候选采集器：每次刷新控制额外探索请求预算（默认 ~10-15 次，带节流间隔），
 * 并利用 [PnrSourceState] 对同好 / 同作者 / 系列 / 订阅标签做冷却与轮换，
 * 避免重复翻同一页或触发 Pixiv 429 限流。
 */
class PnrCandidateFetcher(
    private val api: PnrNovelApiGateway = AppApiPnrGateway(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val todayFn: () -> LocalDate = LocalDate::now,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val isNovelFiltered: (Context, Novel, PnrWeights) -> Boolean = ::defaultPreFilter,
    private val seriesLastNovelId: (Long) -> Long = { sid ->
        runCatching { ReaderProgressStore.loadSeriesLastNovel(sid) }.getOrDefault(0L)
    },
) {

    suspend fun fetchRefreshBatch(
        appCtx: Context,
        weights: PnrWeights,
        existingPool: List<PnrCandidateEntry> = emptyList(),
    ): PnrFetchReport = withContext(Dispatchers.IO) {
        val now = clockMs()
        val today = todayFn()
        var state = PnrStore.loadSourceState(appCtx)
        val collected = LinkedHashMap<Long, PnrCandidateEntry>()
        val followingIds = HashSet<Long>()
        var rateLimited = false

        fun addCandidate(novel: Novel, source: String, isFollowing: Boolean = false): Boolean {
            if (novel.id <= 0L) return false
            if (isNovelFiltered(appCtx, novel, weights)) return false
            val normSrc = PnrSources.normalize(source)
            val prev = collected[novel.id]
            val incoming = PnrCandidateEntry(
                novel = novel,
                source = normSrc,
                fetchedAtMs = now,
                isFollowing = isFollowing,
            )
            collected[novel.id] = if (prev == null) {
                incoming
            } else {
                PnrCandidateEntry(
                    novel = PnrSources.mergePreferredNovel(prev.novel, novel),
                    source = PnrSources.pickPrimarySource(prev.source, normSrc),
                    fetchedAtMs = now,
                    isFollowing = prev.isFollowing || isFollowing,
                )
            }
            return prev == null
        }

        // 1. 关注作者新作（前 2 页）
        runCatching {
            val f1 = api.getFollowingNovels("all")
            for (n in f1.novels) {
                if (n.id > 0L) followingIds.add(n.id)
                addCandidate(n, PnrSources.FOLLOW, isFollowing = true)
            }
            var next = f1.next_url
            var page = 1
            while (!next.isNullOrEmpty() && page < FOLLOW_MAX_PAGES) {
                pace()
                val more = api.getFollowingNovelsNext(next)
                for (n in more.novels) {
                    if (n.id > 0L) followingIds.add(n.id)
                    addCandidate(n, PnrSources.FOLLOW, isFollowing = true)
                }
                next = more.next_url
                page++
            }
        }.onFailure {
            if (it is CancellationException) throw it
            if (isRateLimitError(it)) rateLimited = true
            else Timber.tag(TAG).d("follow channel skipped: %s", it.message)
        }

        // 2. Pixiv 官方推荐流（前 2 页，实测深翻重复率 86%，省下预算给高质量通道）
        if (!rateLimited) {
            runCatching {
                val r1 = api.getRecommendedNovels()
                for (n in r1.novels) {
                    addCandidate(n, PnrSources.RECOMMENDED, isFollowing = n.user?.is_followed == true)
                }
                var next = r1.next_url
                var page = 1
                while (!next.isNullOrEmpty() && page < RECOMMENDED_MAX_PAGES) {
                    pace()
                    val more = api.getRecommendedNovelsNext(next)
                    for (n in more.novels) {
                        addCandidate(n, PnrSources.RECOMMENDED, isFollowing = n.user?.is_followed == true)
                    }
                    next = more.next_url
                    page++
                }
            }.onFailure {
                if (it is CancellationException) throw it
                if (isRateLimitError(it)) rateLimited = true
                else Timber.tag(TAG).w(it, "recommended channel failed")
            }
        }

        // 3. 全站新作（最多 2 页，按最小 novel_id 游标翻页）
        if (!rateLimited) {
            runCatching {
                val n1 = api.getNewNovels(null)
                for (n in n1.novels) {
                    addCandidate(n, PnrSources.NEW, isFollowing = n.user?.is_followed == true)
                }
                val minId = n1.novels.mapNotNull { it.id.takeIf { id -> id > 0L } }.minOrNull()
                if (minId != null && NEW_MAX_PAGES > 1) {
                    pace()
                    val n2 = api.getNewNovels(minId)
                    for (n in n2.novels) {
                        addCandidate(n, PnrSources.NEW, isFollowing = n.user?.is_followed == true)
                    }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                if (isRateLimitError(it)) rateLimited = true
                else Timber.tag(TAG).d("new novels channel skipped: %s", it.message)
            }
        }

        // 4. 同好收藏通道（每次轮换最多 5 位同好 × 1 页公开收藏）
        if (!rateLimited) {
            state = runCatching {
                fetchPeerChannel(appCtx, weights, state, existingPool, now, ::addCandidate)
            }.getOrElse {
                if (it is CancellationException) throw it
                if (isRateLimitError(it)) rateLimited = true
                else Timber.tag(TAG).d("peer channel skipped: %s", it.message)
                state
            }
        }

        // 5. 系列续章通道（追更列表 + 收藏过的系列，每次最多 3 个系列）
        if (!rateLimited) {
            state = runCatching {
                fetchSeriesChannel(appCtx, weights, state, now, ::addCandidate)
            }.getOrElse {
                if (it is CancellationException) throw it
                if (isRateLimitError(it)) rateLimited = true
                else Timber.tag(TAG).d("series channel skipped: %s", it.message)
                state
            }
        }

        // 6. 订阅高价值标签新作（每次轮换最多 3 个标签 × 1 页）
        if (!rateLimited) {
            state = runCatching {
                fetchSubscriptionChannel(weights, state, now, today, ::addCandidate)
            }.getOrElse {
                if (it is CancellationException) throw it
                if (isRateLimitError(it)) rateLimited = true
                else Timber.tag(TAG).d("subscription channel skipped: %s", it.message)
                state
            }
        }

        // 7. 高亲和未关注同作者近期作品（每次轮换最多 4 位作者 × 1 页）
        if (!rateLimited) {
            state = runCatching {
                fetchAuthorChannel(appCtx, weights, state, existingPool, now, today, ::addCandidate)
            }.getOrElse {
                if (it is CancellationException) throw it
                if (isRateLimitError(it)) rateLimited = true
                else Timber.tag(TAG).d("author channel skipped: %s", it.message)
                state
            }
        }

        PnrStore.saveSourceState(appCtx, pruneSourceState(state, now))
        PnrFetchReport(
            entries = collected.values.toList(),
            followingNovelIds = followingIds,
            hitRateLimit = rateLimited,
        )
    }

    private suspend fun fetchPeerChannel(
        appCtx: Context,
        weights: PnrWeights,
        initialState: PnrSourceState,
        existingPool: List<PnrCandidateEntry>,
        now: Long,
        addCandidate: (Novel, String, Boolean) -> Boolean,
    ): PnrSourceState {
        var state = initialState
        if (state.cachedPeerIds.isEmpty() || now - state.lastPeersFetchAt >= PEER_LIST_TTL_MS) {
            pace()
            val peerIds = LinkedHashSet<Long>()
            val p1 = api.getRecommendedUsers()
            for (u in p1.user_previews) {
                u.user?.id?.takeIf { it > 0L }?.let { peerIds.add(it) }
            }
            val next = p1.next_url
            if (!next.isNullOrEmpty() && peerIds.size < 45) {
                pace()
                runCatching { api.getRecommendedUsersNext(next) }
                    .onSuccess { p2 ->
                        for (u in p2.user_previews) {
                            u.user?.id?.takeIf { it > 0L }?.let { peerIds.add(it) }
                        }
                    }
                    .onFailure {
                        if (it is CancellationException || isRateLimitError(it)) throw it
                    }
            }
            if (peerIds.isNotEmpty()) {
                state = state.copy(
                    lastPeersFetchAt = now,
                    cachedPeerIds = peerIds.toList(),
                )
            }
        }

        val candidates = state.cachedPeerIds
            .filter { pid -> now - (state.peerFetchedAt[pid] ?: 0L) >= PEER_COOLDOWN_MS }
            .sortedBy { pid -> state.peerFetchedAt[pid] ?: 0L }
            .take(PEERS_PER_REFRESH)
        if (candidates.isEmpty()) return state

        val updatedMap = HashMap(state.peerFetchedAt)
        val alreadyFromPeersCount = existingPool.count { it.source == PnrSources.PEER }
        if (alreadyFromPeersCount >= MAX_PENDING_PEER_POOL) {
            return state
        }

        for (peerId in candidates) {
            pace()
            val resp = try {
                api.getUserBookmarkedNovels(peerId, "public")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isRateLimitError(t)) throw t
                Timber.tag(TAG).d("peer %d skipped: %s", peerId, t.message)
                updatedMap[peerId] = now
                continue
            }
            updatedMap[peerId] = now
            var addedForPeer = 0
            for (n in resp.novels) {
                if (addedForPeer >= MAX_PER_PEER_PER_FETCH) break
                if (isNovelFiltered(appCtx, n, weights)) continue
                if (addCandidate(n, PnrSources.PEER, n.user?.is_followed == true)) {
                    addedForPeer++
                }
            }
        }
        return state.copy(peerFetchedAt = updatedMap)
    }

    private suspend fun fetchSeriesChannel(
        appCtx: Context,
        weights: PnrWeights,
        initialState: PnrSourceState,
        now: Long,
        addCandidate: (Novel, String, Boolean) -> Boolean,
    ): PnrSourceState {
        var state = initialState
        if (state.watchlistSeriesIds.isEmpty() || now - state.lastWatchlistFetchAt >= WATCHLIST_TTL_MS) {
            pace()
            runCatching { api.getWatchlistNovel() }
                .onSuccess { wl ->
                    val ids = wl.series
                        .filter { !it.isMasked && it.id > 0L }
                        .map { it.id }
                        .distinct()
                    state = state.copy(
                        lastWatchlistFetchAt = now,
                        watchlistSeriesIds = ids,
                    )
                }
                .onFailure {
                    if (it is CancellationException || isRateLimitError(it)) throw it
                    Timber.tag(TAG).d("watchlist fetch skipped: %s", it.message)
                }
        }

        val orderedSeriesIds = LinkedHashSet<Long>()
        orderedSeriesIds.addAll(state.watchlistSeriesIds)
        for (seed in weights.sources.topSeries) {
            if (seed.id > 0L && (seed.total <= 0 || seed.pos < seed.total)) {
                orderedSeriesIds.add(seed.id)
            }
        }
        val targets = orderedSeriesIds
            .filter { sid -> now - (state.seriesFetchedAt[sid] ?: 0L) >= SERIES_COOLDOWN_MS }
            .sortedBy { sid -> state.seriesFetchedAt[sid] ?: 0L }
            .take(SERIES_PER_REFRESH)
        if (targets.isEmpty()) return state

        val updatedSeries = HashMap(state.seriesFetchedAt)
        for (sid in targets) {
            pace()
            val resp = try {
                api.getNovelSeries(sid)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isRateLimitError(t)) throw t
                Timber.tag(TAG).d("series %d skipped: %s", sid, t.message)
                updatedSeries[sid] = now
                continue
            }
            updatedSeries[sid] = now

            val chapters = ArrayList<Novel>()
            resp.novels.orEmpty().let { chapters.addAll(it) }
            val lastReadId = seriesLastNovelId(sid)
            var next = resp.next_url
            var pagesFetched = 1
            // 长篇连载最多顺着游标翻 4 页：当前页全已收藏/过滤，或尚未看到本地最后阅读章时继续翻
            while (!next.isNullOrEmpty() && pagesFetched < SERIES_MAX_PAGES) {
                val hasUnreadAfterAnchor = hasUnreadSeriesChapter(appCtx, weights, chapters, lastReadId)
                if (hasUnreadAfterAnchor) break
                pace()
                val more = runCatching { api.getNovelSeriesNext(next) }
                    .onFailure {
                        if (it is CancellationException || isRateLimitError(it)) throw it
                    }
                    .getOrNull() ?: break
                chapters.addAll(more.novels.orEmpty())
                next = more.next_url
                pagesFetched++
            }
            // 若已知本地阅读到的最后章节且在列表内，则从其后一章开始找最早未收藏未读续章
            val anchorIdx = if (lastReadId > 0L) chapters.indexOfFirst { it.id == lastReadId } else -1
            val startIdx = if (anchorIdx >= 0) anchorIdx + 1 else 0
            val slice = if (startIdx in 0 until chapters.size) chapters.subList(startIdx, chapters.size) else chapters
            // 取尚未收藏且未读的**最早下一章**（追更阅读顺序），最多保留 1-2 章防同系列占屏
            var picked = 0
            for (ch in slice) {
                if (ch.is_bookmarked == true) continue
                if (isNovelFiltered(appCtx, ch, weights)) continue
                if (addCandidate(ch, PnrSources.SERIES, ch.user?.is_followed == true)) {
                    picked++
                    if (picked >= MAX_CHAPTERS_PER_SERIES) break
                }
            }
        }
        return state.copy(seriesFetchedAt = updatedSeries)
    }

    private suspend fun fetchSubscriptionChannel(
        weights: PnrWeights,
        initialState: PnrSourceState,
        now: Long,
        today: LocalDate,
        addCandidate: (Novel, String, Boolean) -> Boolean,
    ): PnrSourceState {
        val tags = weights.effectiveSubscribeTags(maxTags = 20)
        if (tags.isEmpty()) return initialState

        val startDate = today.minusDays(SUBSCRIBE_LOOKBACK_DAYS).toString()
        val pickedTags = ArrayList<String>(TAGS_PER_REFRESH)
        var cursor = if (tags.isEmpty()) 0 else (initialState.tagCursor % tags.size)
        for (offset in tags.indices) {
            if (pickedTags.size >= TAGS_PER_REFRESH) break
            val idx = (cursor + offset) % tags.size
            val tag = tags[idx]
            if (now - (initialState.tagFetchedAt[tag] ?: 0L) >= TAG_COOLDOWN_MS) {
                pickedTags.add(tag)
            }
        }
        if (pickedTags.isEmpty()) return initialState

        val updatedTags = HashMap(initialState.tagFetchedAt)
        for (tag in pickedTags) {
            pace()
            val resp = try {
                api.searchNovelByTag(tag, startDate)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isRateLimitError(t)) throw t
                Timber.tag(TAG).d("subscription tag %s skipped: %s", tag, t.message)
                updatedTags[tag] = now
                continue
            }
            updatedTags[tag] = now
            for (n in resp.novels) {
                addCandidate(n, PnrSources.SUBSCRIPTION, n.user?.is_followed == true)
            }
        }
        cursor = (cursor + pickedTags.size) % tags.size
        return initialState.copy(tagFetchedAt = updatedTags, tagCursor = cursor)
    }

    private suspend fun fetchAuthorChannel(
        appCtx: Context,
        weights: PnrWeights,
        initialState: PnrSourceState,
        existingPool: List<PnrCandidateEntry>,
        now: Long,
        today: LocalDate,
        addCandidate: (Novel, String, Boolean) -> Boolean,
    ): PnrSourceState {
        var state = initialState
        val mirrorFollowed = api.localFollowedUserIds(appCtx)
        val knownFollowed = HashSet<Long>(state.followedUserIds)
        knownFollowed.addAll(mirrorFollowed)
        val selfUid = api.selfUserId
        if (mirrorFollowed.isEmpty() && selfUid > 0L && now - state.followedUsersSyncedAt >= FOLLOWED_SYNC_TTL_MS) {
            val fetchedFollowed = HashSet<Long>()
            for (restrict in listOf("public", "private")) {
                pace()
                runCatching {
                    val f1 = api.getFollowingUsers(selfUid, restrict)
                    for (u in f1.user_previews) {
                        u.user?.id?.takeIf { it > 0L }?.let { fetchedFollowed.add(it) }
                    }
                    var next = f1.next_url
                    var page = 1
                    while (!next.isNullOrEmpty() && page < 3) {
                        pace()
                        val more = api.getFollowingUsersNext(next)
                        for (u in more.user_previews) {
                            u.user?.id?.takeIf { it > 0L }?.let { fetchedFollowed.add(it) }
                        }
                        next = more.next_url
                        page++
                    }
                }.onFailure {
                    if (it is CancellationException || isRateLimitError(it)) throw it
                }
            }
            knownFollowed.addAll(fetchedFollowed)
            state = state.copy(
                followedUsersSyncedAt = now,
                followedUserIds = knownFollowed.toSet(),
            )
        }

        val pendingByAuthor = HashMap<Long, Int>()
        for (e in existingPool) {
            val uid = e.novel.user?.id ?: 0L
            if (uid > 0L) pendingByAuthor[uid] = (pendingByAuthor[uid] ?: 0) + 1
        }

        // 综合「收藏部数」与「作者平滑收藏率」挑出未关注的高亲和作者
        val rankedAuthorIds = weights.authorLikes.entries
            .asSequence()
            .mapNotNull { (uidStr, likes) ->
                val uid = uidStr.toLongOrNull() ?: return@mapNotNull null
                if (uid <= 0L || likes < AUTHOR_MIN_LIKES) return@mapNotNull null
                val statRate = weights.stats.authorStats[uidStr]?.second ?: weights.stats.prior
                Triple(uid, likes, statRate)
            }
            .filter { (uid, _, _) ->
                uid !in knownFollowed &&
                    ObjectPool.get<User>(uid).value?.is_followed != true &&
                    (pendingByAuthor[uid] ?: 0) < MAX_PENDING_PER_AUTHOR &&
                    now - (state.authorFetchedAt[uid] ?: 0L) >= AUTHOR_COOLDOWN_MS
            }
            .sortedWith(compareByDescending<Triple<Long, Int, Double>> { it.second }.thenByDescending { it.third })
            .map { it.first }
            .take(AUTHORS_PER_REFRESH)
            .toList()

        if (rankedAuthorIds.isEmpty()) return state

        val updatedAuthors = HashMap(state.authorFetchedAt)
        val updatedFollowed = HashSet(knownFollowed)
        for (authorId in rankedAuthorIds) {
            pace()
            val resp = try {
                api.getUserCreatedNovels(authorId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isRateLimitError(t)) throw t
                Timber.tag(TAG).d("author %d skipped: %s", authorId, t.message)
                updatedAuthors[authorId] = now
                continue
            }
            updatedAuthors[authorId] = now
            var addedForAuthor = 0
            for (n in resp.novels) {
                val isFollowed = n.user?.is_followed == true
                if (isFollowed) updatedFollowed.add(authorId)
                if (!isRecentPublish(n.create_date, today, AUTHOR_MAX_AGE_DAYS)) continue
                if (addedForAuthor >= MAX_PER_AUTHOR_PER_FETCH) break
                val src = if (isFollowed) PnrSources.FOLLOW else PnrSources.AUTHOR
                if (addCandidate(n, src, isFollowed)) {
                    addedForAuthor++
                }
            }
        }
        return state.copy(
            authorFetchedAt = updatedAuthors,
            followedUserIds = updatedFollowed,
        )
    }

    private fun hasUnreadSeriesChapter(
        appCtx: Context,
        weights: PnrWeights,
        chapters: List<Novel>,
        lastReadId: Long,
    ): Boolean {
        val anchorIdx = if (lastReadId > 0L) chapters.indexOfFirst { it.id == lastReadId } else -1
        // 若已知本地最后阅读章但尚未翻到该章，继续向后翻页定位锚点
        if (lastReadId > 0L && anchorIdx < 0) return false
        val startIdx = if (anchorIdx >= 0) anchorIdx + 1 else 0
        for (i in startIdx until chapters.size) {
            val ch = chapters[i]
            if (ch.is_bookmarked != true && !isNovelFiltered(appCtx, ch, weights)) {
                return true
            }
        }
        return false
    }

    private suspend fun pace() {
        delayFn(INTER_REQUEST_DELAY_MS)
    }

    private fun pruneSourceState(state: PnrSourceState, now: Long): PnrSourceState {
        val cutoff = now - STATE_RETENTION_MS
        return state.copy(
            peerFetchedAt = state.peerFetchedAt.filterValues { it >= cutoff },
            authorFetchedAt = state.authorFetchedAt.filterValues { it >= cutoff },
            seriesFetchedAt = state.seriesFetchedAt.filterValues { it >= cutoff },
            tagFetchedAt = state.tagFetchedAt.filterValues { it >= cutoff },
        )
    }

    companion object {
        private const val TAG = "PNR"
        private const val INTER_REQUEST_DELAY_MS = 400L

        private const val FOLLOW_MAX_PAGES = 2
        private const val RECOMMENDED_MAX_PAGES = 2
        private const val NEW_MAX_PAGES = 2

        private const val PEER_LIST_TTL_MS = 24L * 3600_000L
        private const val PEER_COOLDOWN_MS = 24L * 3600_000L
        private const val PEERS_PER_REFRESH = 5
        private const val MAX_PER_PEER_PER_FETCH = 15
        private const val MAX_PENDING_PEER_POOL = 220

        private const val WATCHLIST_TTL_MS = 12L * 3600_000L
        private const val SERIES_COOLDOWN_MS = 12L * 3600_000L
        private const val SERIES_PER_REFRESH = 3
        private const val SERIES_MAX_PAGES = 4
        private const val MAX_CHAPTERS_PER_SERIES = 1

        private const val TAG_COOLDOWN_MS = 6L * 3600_000L
        private const val TAGS_PER_REFRESH = 3
        private const val SUBSCRIBE_LOOKBACK_DAYS = 30L

        private const val FOLLOWED_SYNC_TTL_MS = 24L * 3600_000L
        private const val AUTHOR_COOLDOWN_MS = 24L * 3600_000L
        private const val AUTHORS_PER_REFRESH = 4
        private const val AUTHOR_MIN_LIKES = 2
        private const val AUTHOR_MAX_AGE_DAYS = 365L
        private const val MAX_PENDING_PER_AUTHOR = 6
        private const val MAX_PER_AUTHOR_PER_FETCH = 6

        private const val STATE_RETENTION_MS = 14L * 24L * 3600_000L

        internal fun isRateLimitError(t: Throwable): Boolean {
            if (t is HttpException && t.code() == 429) return true
            val msg = t.message.orEmpty()
            return msg.contains("rate limit", ignoreCase = true) || msg.contains("429")
        }

        internal fun isRecentPublish(createDate: String?, today: LocalDate, maxAgeDays: Long): Boolean {
            if (createDate.isNullOrBlank() || maxAgeDays <= 0L) return true
            val publishedDate = runCatching {
                OffsetDateTime.parse(createDate).toLocalDate()
            }.getOrElse {
                runCatching { LocalDate.parse(createDate.take(10)) }.getOrNull()
            } ?: return true
            val age = ChronoUnit.DAYS.between(publishedDate, today)
            return age <= maxAgeDays
        }

        private fun defaultPreFilter(appCtx: Context, novel: Novel, weights: PnrWeights): Boolean {
            if (novel.id <= 0L) return true
            if (novel.is_bookmarked == true) return true
            if (NovelMuteStore.isMuted(novel.id)) return true
            if (PnrStore.isHiddenByFeedback(appCtx, novel.id)) return true
            if (PnrStore.isOpenedOrRated(appCtx, novel.id)) return true
            if (ReaderProgressStore.peekReadingPercent(novel.id, novel.text_length) != null) return true
            if (IllustNovelFilter.judge(novel)) return true
            val input = PnrStore.novelToPnrInput(novel)
            if (weights.rules.onlyChinese &&
                !PnrWeights.isChineseNovel(input.title, input.caption, input.rawTags)
            ) {
                return true
            }
            if (!weights.meetsMinTextLength(input)) {
                return true
            }
            return false
        }
    }
}
