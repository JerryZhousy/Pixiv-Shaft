package ceui.pixiv.pnr

import android.content.Context
import ceui.loxia.Novel
import ceui.pixiv.api.model.NovelRecommendResponse
import ceui.pixiv.api.model.NovelResponse
import ceui.pixiv.api.model.NovelSeriesResp
import ceui.pixiv.api.model.UserPreviewResponse
import ceui.pixiv.api.model.WatchlistResponse
import com.google.gson.Gson
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PnrCandidateFetcherTest {

    private lateinit var ctx: Context
    private val gson = Gson()

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        File(ctx.filesDir, "pnr").deleteRecursively()
        PnrStore.resetMemoryCacheForTests()
    }

    @After
    fun tearDown() {
        File(ctx.filesDir, "pnr").deleteRecursively()
        PnrStore.resetMemoryCacheForTests()
    }

    private fun novelJson(
        id: Long,
        title: String = "小说$id",
        authorId: Long = 1000L + id,
        authorName: String = "作者$authorId",
        bookmarked: Boolean = false,
        followed: Boolean = false,
        createDate: String = "2026-11-20T12:00:00+09:00",
    ): Novel = gson.fromJson(
        """
        {
          "id": $id,
          "title": "$title",
          "text_length": 4500,
          "is_bookmarked": $bookmarked,
          "create_date": "$createDate",
          "user": {
            "id": $authorId,
            "name": "$authorName",
            "is_followed": $followed
          },
          "tags": [{"name": "原创", "translated_name": null}]
        }
        """.trimIndent(),
        Novel::class.java,
    )

    private fun novelResp(novels: List<Novel>, nextUrl: String? = null): NovelResponse =
        gson.fromJson(
            gson.toJson(mapOf("novels" to novels, "next_url" to nextUrl)),
            NovelResponse::class.java,
        )

    private fun recResp(novels: List<Novel>, nextUrl: String? = null): NovelRecommendResponse =
        gson.fromJson(
            gson.toJson(mapOf("novels" to novels, "next_url" to nextUrl)),
            NovelRecommendResponse::class.java,
        )

    private fun seriesResp(novels: List<Novel>, nextUrl: String? = null): NovelSeriesResp =
        gson.fromJson(
            gson.toJson(mapOf("novels" to novels, "next_url" to nextUrl)),
            NovelSeriesResp::class.java,
        )

    private fun usersResp(ids: List<Long>, nextUrl: String? = null): UserPreviewResponse {
        val previews = ids.map { uid -> mapOf("user" to mapOf("id" to uid, "name" to "用户$uid")) }
        return gson.fromJson(
            gson.toJson(mapOf("user_previews" to previews, "next_url" to nextUrl)),
            UserPreviewResponse::class.java,
        )
    }

    private fun watchlistResp(seriesIds: List<Long>): WatchlistResponse {
        val list = seriesIds.map { sid -> mapOf("id" to sid, "title" to "系列$sid") }
        return gson.fromJson(
            gson.toJson(mapOf("series" to list)),
            WatchlistResponse::class.java,
        )
    }

    private fun sampleWeights(
        subscribeTags: List<String> = listOf("标签A", "标签B", "标签C", "标签D"),
        authorLikes: Map<String, Int> = mapOf("501" to 4, "502" to 5),
        topSeries: List<Long> = listOf(9002L),
    ): PnrWeights {
        val seriesJson = topSeries.map { sid ->
            mapOf("id" to sid, "title" to "种子系列$sid", "pos" to 1, "total" to 10)
        }
        val json = gson.toJson(
            mapOf(
                "schema" to 1,
                "mode" to "logistic",
                "rules" to mapOf("only_chinese" to false),
                "author_likes" to authorLikes,
                "stats" to mapOf(
                    "prior" to 0.25,
                    "author" to mapOf("501" to listOf(4, 10), "502" to listOf(5, 10)),
                ),
                "sources" to mapOf(
                    "subscribe_tags" to subscribeTags,
                    "top_series" to seriesJson,
                ),
            )
        )
        return PnrWeights.fromJson(json)
    }

    private open class FakePnrApiGateway(
        override val selfUserId: Long = 9999L,
    ) : PnrNovelApiGateway {
        var followingCalls = 0
        var newMaxIds = mutableListOf<Long?>()
        val peerBookmarkCalls = mutableListOf<Long>()
        val seriesCalls = mutableListOf<Long>()
        val seriesNextCalls = mutableListOf<String>()
        val tagSearches = mutableListOf<String>()
        val authorCalls = mutableListOf<Long>()
        var localFollowed = emptySet<Long>()
        var remotePublicFollowed = emptyList<Long>()
        var remotePrivateFollowed = emptyList<Long>()

        var onRecommendedNovels: suspend () -> NovelRecommendResponse = {
            NovelRecommendResponse()
        }
        var seriesHandler: (Long) -> NovelSeriesResp = { _ -> NovelSeriesResp() }
        var seriesNextHandler: (String) -> NovelSeriesResp = { _ -> NovelSeriesResp() }
        var followNovelsPage1: NovelResponse = NovelResponse()
        var newNovelsHandler: (Long?) -> NovelResponse = { _ -> NovelResponse() }
        var recommendedUsersPage1: UserPreviewResponse = UserPreviewResponse()
        var userBookmarksHandler: (Long) -> NovelResponse = { _ -> NovelResponse() }
        var watchlist: WatchlistResponse = WatchlistResponse()
        var tagSearchHandler: (String) -> NovelResponse = { _ -> NovelResponse() }
        var userCreatedHandler: (Long) -> NovelResponse = { _ -> NovelResponse() }

        override suspend fun getFollowingNovels(restrict: String): NovelResponse {
            followingCalls++
            return followNovelsPage1
        }

        override suspend fun getFollowingNovelsNext(nextUrl: String): NovelResponse = NovelResponse()

        override suspend fun getRecommendedNovels(): NovelRecommendResponse = onRecommendedNovels()

        override suspend fun getRecommendedNovelsNext(nextUrl: String): NovelRecommendResponse = NovelRecommendResponse()

        override suspend fun getNewNovels(maxNovelId: Long?): NovelResponse {
            newMaxIds.add(maxNovelId)
            return newNovelsHandler(maxNovelId)
        }

        override suspend fun getRecommendedUsers(): UserPreviewResponse = recommendedUsersPage1

        override suspend fun getRecommendedUsersNext(nextUrl: String): UserPreviewResponse = UserPreviewResponse()

        override suspend fun getUserBookmarkedNovels(userId: Long, restrict: String): NovelResponse {
            peerBookmarkCalls.add(userId)
            return userBookmarksHandler(userId)
        }

        override suspend fun getUserCreatedNovels(userId: Long): NovelResponse {
            authorCalls.add(userId)
            return userCreatedHandler(userId)
        }

        override suspend fun getFollowingUsers(userId: Long, restrict: String): UserPreviewResponse {
            val ids = if (restrict == "public") remotePublicFollowed else remotePrivateFollowed
            return gsonLocalUsers(ids)
        }

        override suspend fun getFollowingUsersNext(nextUrl: String): UserPreviewResponse = UserPreviewResponse()

        override suspend fun getWatchlistNovel(): WatchlistResponse = watchlist

        override suspend fun getNovelSeries(seriesId: Long): NovelSeriesResp {
            seriesCalls.add(seriesId)
            return seriesHandler(seriesId)
        }

        override suspend fun getNovelSeriesNext(nextUrl: String): NovelSeriesResp {
            seriesNextCalls.add(nextUrl)
            return seriesNextHandler(nextUrl)
        }

        override suspend fun searchNovelByTag(tag: String, startDate: String): NovelResponse {
            tagSearches.add(tag)
            return tagSearchHandler(tag)
        }

        override fun localFollowedUserIds(context: Context): Set<Long> = localFollowed

        private fun gsonLocalUsers(ids: List<Long>): UserPreviewResponse {
            val gson = Gson()
            val previews = ids.map { uid -> mapOf("user" to mapOf("id" to uid, "name" to "关注$uid")) }
            return gson.fromJson(gson.toJson(mapOf("user_previews" to previews)), UserPreviewResponse::class.java)
        }
    }

    @Test
    fun `fetchRefreshBatch aggregates all 7 channels and picks unread series continuation across pages`() = runTest {
        var now = 1_764_300_000_000L
        val fake = FakePnrApiGateway().apply {
            localFollowed = setOf(502L) // 502 已被关注，不应再进 author_recent
            followNovelsPage1 = novelResp(listOf(novelJson(10L, authorId = 502L, followed = true)))
            onRecommendedNovels = { recResp(listOf(novelJson(20L))) }
            newNovelsHandler = { maxId ->
                if (maxId == null) novelResp(listOf(novelJson(32L), novelJson(30L)))
                else novelResp(listOf(novelJson(29L)))
            }
            recommendedUsersPage1 = usersResp(listOf(7001L))
            userBookmarksHandler = { _ -> novelResp(listOf(novelJson(40L))) }
            watchlist = watchlistResp(listOf(9001L))
            seriesHandler = { sid ->
                if (sid == 9001L) {
                    // 第一页全已收藏，触发翻页取未读最早一章 51L
                    seriesResp(
                        listOf(novelJson(50L, bookmarked = true)),
                        nextUrl = "https://app-api.pixiv.net/v2/novel/series?last_order=1",
                    )
                } else {
                    seriesResp(listOf(novelJson(59L)))
                }
            }
            seriesNextHandler = { _ ->
                seriesResp(listOf(novelJson(51L, bookmarked = false), novelJson(52L, bookmarked = false)))
            }
            tagSearchHandler = { tag ->
                val idx = listOf("标签A", "标签B", "标签C", "标签D").indexOf(tag).coerceAtLeast(0)
                novelResp(listOf(novelJson(60L + idx)))
            }
            userCreatedHandler = { uid ->
                novelResp(
                    listOf(
                        novelJson(70L, authorId = uid, createDate = "2026-10-01T00:00:00+09:00"),
                        novelJson(71L, authorId = uid, createDate = "2024-01-01T00:00:00+09:00"), // 超 365 天应跳过
                    )
                )
            }
        }

        val fetcher = PnrCandidateFetcher(
            api = fake,
            clockMs = { now },
            todayFn = { LocalDate.of(2026, 11, 28) },
            delayFn = {},
            isNovelFiltered = { _, _, _ -> false },
        )

        val report = fetcher.fetchRefreshBatch(ctx, sampleWeights())
        assertFalse(report.hitRateLimit)
        assertTrue(10L in report.followingNovelIds)
        assertEquals(listOf(null, 30L), fake.newMaxIds)
        assertEquals(listOf(7001L), fake.peerBookmarkCalls)
        assertEquals(listOf(9001L, 9002L), fake.seriesCalls)
        assertEquals(1, fake.seriesNextCalls.size)
        assertEquals(listOf("标签A", "标签B", "标签C"), fake.tagSearches)
        // 502 在 localFollowed 中，所以只拉 501
        assertEquals(listOf(501L), fake.authorCalls)

        val byId = report.entries.associateBy { it.novel.id }
        assertEquals(PnrSources.FOLLOW, byId[10L]?.source)
        assertEquals(PnrSources.RECOMMENDED, byId[20L]?.source)
        assertEquals(PnrSources.NEW, byId[29L]?.source)
        assertEquals(PnrSources.PEER, byId[40L]?.source)
        // 系列 9001 仅保留最早未读章 51L（不重复灌入 52L）
        assertEquals(PnrSources.SERIES, byId[51L]?.source)
        assertFalse(52L in byId)
        assertEquals(PnrSources.SERIES, byId[59L]?.source)
        assertEquals(PnrSources.AUTHOR, byId[70L]?.source)
        assertFalse(71L in byId)

        // 冷却期内二次刷新：同好/系列/同作者已全扫完故静默，标签通道轮转采出尚未拉过的第 4 个标签「标签D」
        fake.peerBookmarkCalls.clear()
        fake.seriesCalls.clear()
        fake.tagSearches.clear()
        fake.authorCalls.clear()
        now += 60_000L
        val r2 = fetcher.fetchRefreshBatch(ctx, sampleWeights(), report.entries)
        assertTrue(fake.peerBookmarkCalls.isEmpty())
        assertTrue(fake.seriesCalls.isEmpty())
        assertEquals(listOf("标签D"), fake.tagSearches)
        assertTrue(fake.authorCalls.isEmpty())

        // 三次刷新：所有 4 个标签均仍在 6 小时冷却期内，标签通道彻底静默
        fake.tagSearches.clear()
        now += 60_000L
        fetcher.fetchRefreshBatch(ctx, sampleWeights(), r2.entries)
        assertTrue(fake.tagSearches.isEmpty())

        // 7 小时后（越过 TAG_COOLDOWN_MS = 6h，未到 AUTHOR/PEER 24h）：标签重新从头轮转
        now += 7L * 3600_000L
        fetcher.fetchRefreshBatch(ctx, sampleWeights(), r2.entries)
        assertEquals(listOf("标签A", "标签B", "标签C"), fake.tagSearches)
        assertTrue(fake.peerBookmarkCalls.isEmpty())
        assertTrue(fake.authorCalls.isEmpty())
    }

    @Test
    fun `fetchAuthorChannel falls back to remote following users when mirror is empty`() = runTest {
        val now = 1_764_300_000_000L
        val fake = FakePnrApiGateway().apply {
            localFollowed = emptySet()
            remotePublicFollowed = listOf(502L)
            userCreatedHandler = { uid -> novelResp(listOf(novelJson(700L + uid, authorId = uid))) }
        }
        val fetcher = PnrCandidateFetcher(
            api = fake,
            clockMs = { now },
            todayFn = { LocalDate.of(2026, 11, 28) },
            delayFn = {},
            isNovelFiltered = { _, _, _ -> false },
        )

        fetcher.fetchRefreshBatch(ctx, sampleWeights(subscribeTags = emptyList(), topSeries = emptyList()))
        assertEquals(listOf(501L), fake.authorCalls)
        assertTrue(502L in PnrStore.loadSourceState(ctx).followedUserIds)
    }

    @Test
    fun `rate limit 429 halts downstream channels while preserving collected items`() = runTest {
        val fake = FakePnrApiGateway().apply {
            followNovelsPage1 = novelResp(listOf(novelJson(10L)))
            onRecommendedNovels = {
                val body = "{}".toResponseBody("application/json".toMediaType())
                throw HttpException(Response.error<Any>(429, body))
            }
        }
        val fetcher = PnrCandidateFetcher(
            api = fake,
            clockMs = { 1_764_300_000_000L },
            todayFn = { LocalDate.of(2026, 11, 28) },
            delayFn = {},
            isNovelFiltered = { _, _, _ -> false },
        )

        val report = fetcher.fetchRefreshBatch(ctx, sampleWeights())
        assertTrue(report.hitRateLimit)
        assertEquals(listOf(10L), report.entries.map { it.novel.id })
        assertTrue(fake.newMaxIds.isEmpty())
        assertTrue(fake.tagSearches.isEmpty())
    }

    @Test
    fun `fetchSeriesChannel follows anchor beyond second page for long series`() = runTest {
        val fake = FakePnrApiGateway().apply {
            watchlist = watchlistResp(listOf(9500L))
            seriesHandler = { sid ->
                if (sid == 9500L) {
                    seriesResp(
                        listOf(novelJson(1001L, bookmarked = false), novelJson(1002L, bookmarked = false)),
                        nextUrl = "page-2",
                    )
                } else {
                    seriesResp(emptyList())
                }
            }
            seriesNextHandler = { url ->
                when (url) {
                    "page-2" -> seriesResp(
                        listOf(novelJson(1003L, bookmarked = false), novelJson(1004L, bookmarked = false)),
                        nextUrl = "page-3",
                    )
                    "page-3" -> seriesResp(
                        listOf(novelJson(1005L, bookmarked = false), novelJson(1006L, bookmarked = false)),
                        nextUrl = null,
                    )
                    else -> seriesResp(emptyList())
                }
            }
        }
        val fetcher = PnrCandidateFetcher(
            api = fake,
            clockMs = { 1_764_300_000_000L },
            todayFn = { LocalDate.of(2026, 11, 28) },
            delayFn = {},
            isNovelFiltered = { _, _, _ -> false },
            seriesLastNovelId = { sid -> if (sid == 9500L) 1004L else 0L },
        )
        val report = fetcher.fetchRefreshBatch(ctx, sampleWeights(subscribeTags = emptyList(), topSeries = emptyList()))
        assertEquals(listOf("page-2", "page-3"), fake.seriesNextCalls)
        val seriesPicks = report.entries.filter { it.source == PnrSources.SERIES }.map { it.novel.id }
        assertEquals(listOf(1005L), seriesPicks)
    }
}
