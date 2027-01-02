package ceui.pixiv.pnr

import android.app.Application
import android.content.Context
import ceui.loxia.Novel
import ceui.loxia.Series
import ceui.loxia.Tag
import ceui.loxia.User
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PnrStoreCacheTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        PnrStore.resetMemoryCacheForTests()
        PnrStore.clearFeedAndConsumedCache(ctx)
    }

    private fun sampleNovel(id: Long, title: String = "Novel $id"): Novel = Novel(
        id = id,
        title = title,
        caption = "desc",
        user = User(id = 100L + id, name = "Author $id"),
        tags = listOf(Tag(name = "中文"), Tag(name = "原创")),
        series = Series(id = 500L + id, title = "Series $id"),
        text_length = 4200,
        total_bookmarks = 88,
        total_view = 1000,
    )

    @Test
    fun `saveFeedCache and loadFeedCache roundtrip novels and expire stale entries`() {
        val t0 = 1_700_000_000_000L
        val novels = listOf(sampleNovel(101L, "First"), sampleNovel(102L, "Second"))
        PnrStore.saveFeedCache(ctx, novels, nowMs = t0)

        val restored = PnrStore.loadFeedCache(ctx, nowMs = t0 + 60_000L)
        assertEquals(2, restored.size)
        assertEquals(101L, restored[0].id)
        assertEquals("First", restored[0].title)
        assertEquals("Author 102", restored[1].user?.name)
        assertEquals(listOf("中文", "原创"), restored[0].tags?.map { it.name })

        // 超过 14 天后过期失效
        val expired = PnrStore.loadFeedCache(ctx, nowMs = t0 + 15L * 86_400_000L)
        assertTrue(expired.isEmpty())
    }

    @Test
    fun `consumed novels filter opened and rated items while restoring legacy scrolled entries`() {
        val t0 = System.currentTimeMillis()
        val n1 = sampleNovel(201L)
        val n2 = sampleNovel(202L)
        val n3 = sampleNovel(203L)

        // 模拟老版本留下的「已翻过」记录与旧缓存（重启进程后首次加载）
        val pnrDir = java.io.File(ctx.filesDir, "pnr").apply { mkdirs() }
        java.io.File(pnrDir, "scrolled_novels.json").writeText("""{"${n1.id}":$t0}""", Charsets.UTF_8)
        PnrStore.saveFeedCache(ctx, listOf(n1), nowMs = t0)
        PnrStore.resetMemoryCacheForTests()

        // 点开标记 / 打分标记
        PnrStore.enqueueClick(ctx, n2)
        PnrStore.enqueueFeedback(ctx, n3, "like")

        // 加载缓存时自动清理历史 scrolled_novels.json 与旧推荐缓存，使先前被「已翻过」过滤的作品可重抓恢复
        assertTrue(PnrStore.loadFeedCache(ctx, nowMs = t0 + 1_000L).isEmpty())
        assertEquals("{}", java.io.File(pnrDir, "scrolled_novels.json").readText(Charsets.UTF_8))

        // 口味推荐页：不再过滤单纯已翻过的 n1，仅过滤已点开 / 已评价
        assertFalse(PnrStore.shouldFilterInTasteFeed(ctx, n1, nowMs = t0 + 1_000L))
        assertFalse(PnrStore.isConsumed(ctx, n1.id, nowMs = t0 + 1_000L))
        assertTrue(PnrStore.isConsumed(ctx, n2.id, nowMs = t0 + 1_000L))
        assertTrue(PnrStore.isConsumed(ctx, n3.id, nowMs = t0 + 1_000L))
        assertFalse(PnrStore.isConsumed(ctx, 299L, nowMs = t0 + 1_000L))

        // 常规推荐小说页与口味推荐页口径一致：均过滤已点开 / 已评价
        assertFalse(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n1, nowMs = t0 + 1_000L))
        assertTrue(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n2, nowMs = t0 + 1_000L))
        assertTrue(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n3, nowMs = t0 + 1_000L))

        // 清空缓存与过滤记录
        PnrStore.clearFeedAndConsumedCache(ctx)
        assertFalse(PnrStore.isConsumed(ctx, n2.id, nowMs = t0 + 1_000L))
        // 已评价记录（local_marks）保留其已评价属性
        assertTrue(PnrStore.isConsumed(ctx, n3.id, nowMs = t0 + 1_000L))
        assertEquals(0, PnrStore.feedCacheCount(ctx))
    }

    @Test
    fun `bookmarking a novel automatically queues like rating without overwriting if already liked`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val weightsJson = org.json.JSONObject(raw).getJSONObject("weights").toString()
        PnrStore.saveWeights(ctx, weightsJson)
        val n = sampleNovel(301L)

        ceui.pixiv.actions.PixivActions.autoRateNovelLikedFor(ctx, n)
        assertEquals("like", PnrStore.getMark(ctx, n.id))
        val opsAfterFirst = PnrStore.readPendingOps(ctx)
        assertEquals(1, opsAfterFirst.size)
        assertEquals("bookmark", opsAfterFirst[0].optString("source"))
        assertEquals("like", opsAfterFirst[0].optString("verdict"))

        // 已评价为喜欢后再次触发收藏不会重复入队
        ceui.pixiv.actions.PixivActions.autoRateNovelLikedFor(ctx, n)
        assertEquals(1, PnrStore.readPendingOps(ctx).size)
    }

    @Test
    fun `followed author works blend into normal ranking with score boost instead of pinning at front`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val weights = PnrWeights.fromJson(org.json.JSONObject(raw).getJSONObject("weights").toString())

        fun entry(id: Long, score: Double, following: Boolean): PnrScoredEntry {
            val novel = sampleNovel(id).copy(
                series = null,
                user = User(id = 1000L + id, name = "Author $id", is_followed = following),
            )
            val input = PnrStore.novelToPnrInput(novel)
            val boosted = if (following) PnrWeights.boostProbability(score, 2.0) else score
            val res = PnrScoreResult(
                rawScore = score,
                finalScore = boosted,
                scorePct = (boosted * 100).toInt(),
                whyTags = emptyList(),
                boostTags = emptyList(),
                penaltyTags = emptyList(),
                blockedBy = emptyList(),
                contentTags = emptyList(),
                expandedTags = emptyList(),
            )
            return PnrScoredEntry(novel, input, res, isFollowing = following)
        }

        val fLow = entry(401L, 0.25, following = true)     // boost(0.25, 2.0) ≈ 0.40
        val fHigh = entry(402L, 0.70, following = true)    // boost(0.70, 2.0) ≈ 0.824
        val dMid = entry(403L, 0.75, following = false)    // 0.75 (below boosted 402, above boosted 401)
        val dTop = entry(404L, 0.95, following = false)    // 0.95 (stays #1!)

        val (ranked, _) = PnrNovelFeedFragment.rankEntries(
            scored = listOf(fLow, fHigh, dMid, dTop),
            weights = weights,
            limit = 10,
        )
        assertEquals(listOf(404L, 402L, 403L, 401L), ranked.map { it.novel.id })
        assertTrue(
            PnrNovelFeedFragment.formatPnrBadge(fHigh.result, "A", null, isFollowing = true)
                .startsWith("★ 关注作者")
        )
    }

    @Test
    fun `last clicked novel per feed page persists and is exempted from consumed filtering`() {
        val pageA = "ceui.pixiv.ui.home.RecmdNovelFeedFragment"
        val pageB = "ceui.pixiv.pnr.PnrNovelFeedFragment"
        val n1 = sampleNovel(501L)
        val n2 = sampleNovel(502L)

        PnrStore.enqueueClick(ctx, n1)
        PnrStore.enqueueClick(ctx, n2)
        PnrStore.setLastClickedNovelId(ctx, pageA, n1.id)
        PnrStore.setLastClickedNovelId(ctx, pageB, n2.id)

        PnrStore.resetMemoryCacheForTests()
        assertEquals(n1.id, PnrStore.getLastClickedNovelId(ctx, pageA))
        assertEquals(n2.id, PnrStore.getLastClickedNovelId(ctx, pageB))

        // 页面 A 上 n1 是上次点击的最后一个作品 → 保留不被过滤；n2 不是 → 被过滤
        assertFalse(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n1, keepLastClickedId = n1.id))
        assertTrue(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n2, keepLastClickedId = n1.id))
        // 上次点击锚点在刷新后保留，即便给出了正向评价也不消失；直到主动点踩或点击新作品覆盖
        assertFalse(PnrStore.shouldFilterInTasteFeed(ctx, n2, keepLastClickedId = n2.id))
        PnrStore.enqueueFeedback(ctx, n2, "like")
        assertFalse(PnrStore.shouldFilterInTasteFeed(ctx, n2, keepLastClickedId = n2.id))
        assertFalse(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n2, keepLastClickedId = n2.id))

        // 非锚点卡片只要评价（含正向 👍/😐），刷新/下次进入一律过滤不再显示
        val n3 = sampleNovel(503L)
        PnrStore.enqueueFeedback(ctx, n1, "like")
        PnrStore.enqueueFeedback(ctx, n3, "mid")
        assertTrue(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n1, keepLastClickedId = n2.id))
        assertTrue(PnrStore.shouldFilterInTasteFeed(ctx, n1, keepLastClickedId = n2.id))
        assertTrue(PnrStore.shouldFilterByReadOrOpenedOrRated(ctx, n3, keepLastClickedId = n2.id))
        assertTrue(PnrStore.shouldFilterInTasteFeed(ctx, n3, keepLastClickedId = n2.id))

        PnrStore.enqueueFeedback(ctx, n2, "dislike")
        assertTrue(PnrStore.shouldFilterInTasteFeed(ctx, n2, keepLastClickedId = n2.id))
    }

    @Test
    fun `undo feedback removes queued op and restores prior mark or clears unrated state`() {
        val n1 = sampleNovel(601L)
        PnrStore.enqueueFeedback(ctx, n1, "dislike")
        assertEquals("dislike", PnrStore.getMark(ctx, n1.id))
        assertEquals(1, PnrStore.pendingCount(ctx))
        assertTrue(PnrStore.shouldFilterInTasteFeed(ctx, n1))

        val restoredNull = PnrStore.undoFeedback(ctx, n1.id)
        assertNull(restoredNull)
        assertNull(PnrStore.getMark(ctx, n1.id))
        assertEquals(0, PnrStore.pendingCount(ctx))
        assertFalse(PnrStore.shouldFilterInTasteFeed(ctx, n1))

        val n2 = sampleNovel(602L)
        PnrStore.enqueueFeedback(ctx, n2, "like")
        PnrStore.enqueueFeedback(ctx, n2, "not_interested")
        assertEquals("not_interested", PnrStore.getMark(ctx, n2.id))
        assertEquals(2, PnrStore.pendingCount(ctx))

        val restoredLike = PnrStore.undoFeedback(ctx, n2.id)
        assertEquals("like", restoredLike)
        assertEquals("like", PnrStore.getMark(ctx, n2.id))
        assertEquals(1, PnrStore.pendingCount(ctx))
        assertEquals("like", PnrStore.readPendingOps(ctx).first().optString("verdict"))
    }

    @Test
    fun `candidate pool merges priority source preserves covers and respects 14 day ttl`() {
        val gson = com.google.gson.Gson()
        val richNovel = gson.fromJson(
            """
            {
              "id": 701,
              "title": "富元数据小说",
              "total_bookmarks": 120,
              "total_view": 800,
              "is_bookmarked": false,
              "image_urls": {"large": "https://i.pximg.net/novel-cover-701.jpg"},
              "user": {
                "id": 11,
                "name": "作者甲",
                "is_followed": true,
                "profile_image_urls": {"medium": "https://i.pximg.net/user-11.jpg"}
              }
            }
            """.trimIndent(),
            ceui.loxia.Novel::class.java,
        )
        val minimalSeriesNovel = gson.fromJson(
            """
            {
              "id": 701,
              "title": "富元数据小说",
              "total_bookmarks": 950,
              "total_view": 2400,
              "is_bookmarked": false,
              "user": {"id": 11, "name": "作者甲"}
            }
            """.trimIndent(),
            ceui.loxia.Novel::class.java,
        )

        val t0 = 1_700_000_000_000L
        PnrStore.saveCandidatePool(
            ctx,
            listOf(
                PnrCandidateEntry(
                    novel = richNovel,
                    source = PnrSources.RECOMMENDED,
                    fetchedAtMs = t0,
                    isFollowing = false,
                )
            ),
            nowMs = t0,
        )

        val updatedExistingCount = PnrStore.mergeCandidates(
            ctx,
            listOf(
                PnrCandidateEntry(
                    novel = minimalSeriesNovel,
                    source = PnrSources.SERIES,
                    fetchedAtMs = t0 + 60_000L,
                    isFollowing = false,
                ),
                PnrCandidateEntry(
                    novel = sampleNovel(702L),
                    source = PnrSources.PEER,
                    fetchedAtMs = t0 + 60_000L,
                    isFollowing = false,
                ),
            ),
            nowMs = t0 + 60_000L,
        )
        // mergeCandidates 返回「新增」进池的 ID 数量：701 更新不计新增，702 计 1
        assertEquals(1, updatedExistingCount)
        val excludeIds = PnrStore.readCandidateExcludeIds(ctx, nowMs = t0 + 60_000L)
        assertTrue(701L in excludeIds)
        assertTrue(702L in excludeIds)

        PnrStore.resetMemoryCacheForTests()
        val reloaded = PnrStore.loadCandidatePool(ctx, nowMs = t0 + 60_000L)
        assertEquals(2, reloaded.size)
        val item = reloaded.first { it.novel.id == 701L }
        assertEquals(PnrSources.SERIES, item.source)
        assertEquals(950, item.novel.total_bookmarks)
        assertEquals(2400, item.novel.total_view)
        assertEquals("https://i.pximg.net/novel-cover-701.jpg", item.novel.image_urls?.large)
        assertEquals("https://i.pximg.net/user-11.jpg", item.novel.user?.profile_image_urls?.medium)
        assertEquals(true, item.novel.user?.is_followed)

        // 超过 14 天 TTL 后候选池应自动过期清空
        val expired = PnrStore.loadCandidatePool(ctx, nowMs = t0 + 15L * 86_400_000L)
        assertTrue(expired.isEmpty())
    }

    @Test
    fun `source attribution auto resolves for click feedback and bookmark without polluting recommended stats`() {
        PnrStore.recordNovelSources(
            ctx,
            mapOf(
                801L to PnrSources.PEER,
                802L to PnrSources.SERIES,
            ),
        )
        PnrStore.resetMemoryCacheForTests()
        assertEquals(PnrSources.PEER, PnrStore.getNovelSource(ctx, 801L))
        assertEquals(PnrSources.SERIES, PnrStore.getNovelSource(ctx, 802L))

        val nPeer = sampleNovel(801L)
        val nSeries = sampleNovel(802L)
        val nUnknown = sampleNovel(803L)

        PnrStore.enqueueClick(ctx, nPeer)
        PnrStore.enqueueFeedback(ctx, nSeries, "like")
        PnrStore.enqueueFeedback(ctx, nSeries, "like", source = "bookmark")
        PnrStore.enqueueFeedback(ctx, nUnknown, "like", source = "bookmark")

        val ops = PnrStore.readPendingOps(ctx)
        assertEquals(4, ops.size)
        assertEquals("click", ops[0].optString("kind"))
        assertEquals(PnrSources.PEER, ops[0].optString("source"))
        assertEquals("feedback", ops[1].optString("kind"))
        assertEquals(PnrSources.SERIES, ops[1].optString("source"))
        assertEquals(PnrSources.SERIES, ops[2].optString("source"))
        assertEquals("bookmark", ops[3].optString("source"))

        val stats = PnrStore.loadChannelStats(ctx)
        assertEquals(1, stats[PnrSources.SERIES]?.likes)
        assertEquals(0, stats[PnrSources.RECOMMENDED]?.likes ?: 0)
    }

    @Test
    fun `source state round trip persists cooldowns cursor and followed users`() {
        val state = PnrSourceState(
            lastPeersFetchAt = 1234L,
            cachedPeerIds = listOf(101L, 202L, 303L),
            peerFetchedAt = mapOf(101L to 2000L),
            authorFetchedAt = mapOf(55L to 3000L),
            seriesFetchedAt = mapOf(9001L to 4000L),
            lastWatchlistFetchAt = 4500L,
            watchlistSeriesIds = listOf(9001L, 9002L),
            tagFetchedAt = mapOf("原神" to 5000L),
            tagCursor = 3,
            followedUsersSyncedAt = 6000L,
            followedUserIds = setOf(77L, 88L),
        )
        PnrStore.saveSourceState(ctx, state)
        PnrStore.resetMemoryCacheForTests()

        val loaded = PnrStore.loadSourceState(ctx)
        assertEquals(state, loaded)
    }

    @Test
    fun `read progress deduplicates, synced undo queues undo_feedback, and tag_block reconciles after push`() {
        val n1 = sampleNovel(901L)
        PnrStore.enqueueReadProgress(ctx, n1, 0.10f)
        PnrStore.enqueueReadProgress(ctx, n1, 0.12f) // 推进不足 5% 跳过
        PnrStore.enqueueReadProgress(ctx, n1, 0.72f) // 跨过 70% 读完阈值入队
        val prgOps = PnrStore.readPendingOps(ctx).filter { it.optString("kind") == "read_progress" }
        assertEquals(2, prgOps.size)
        assertEquals(0.10, prgOps[0].optDouble("progress"), 1e-3)
        assertEquals(0.72, prgOps[1].optDouble("progress"), 1e-3)

        // 评价同步后再撤回：由于本地 pending_ops 已被清空，应自动补发 undo_feedback
        val n2 = sampleNovel(902L)
        PnrStore.enqueueFeedback(ctx, n2, "dislike")
        val fbIds = PnrStore.readPendingOps(ctx).map { it.optString("id") }.toSet()
        PnrStore.removeOpsByIds(ctx, fbIds)
        assertEquals(0, PnrStore.pendingCount(ctx))
        assertNull(PnrStore.undoFeedback(ctx, n2.id))
        val undoOps = PnrStore.readPendingOps(ctx).filter { it.optString("kind") == "undo_feedback" }
        assertEquals(1, undoOps.size)
        assertEquals(n2.id, undoOps[0].optLong("novel_id"))

        // 标签屏蔽同步成功后清空本机增量，避免电脑端解屏后手机端仍锁死
        PnrStore.enqueueTagBlock(ctx, add = listOf("测试屏蔽"))
        assertTrue("测试屏蔽" in PnrStore.extraBlockedTags(ctx))
        val blkIds = PnrStore.readPendingOps(ctx)
            .filter { it.optString("kind") == "tag_block" }
            .map { it.optString("id") }
            .toSet()
        PnrStore.removeOpsByIds(ctx, blkIds)
        assertFalse("同步完成后本地增量屏蔽应被清理", "测试屏蔽" in PnrStore.extraBlockedTags(ctx))
    }

    @Test
    fun `reconcileRemoteState purges PC labeled novels and smart eviction protects high-priority sources`() {
        val now = System.currentTimeMillis()
        PnrStore.saveCandidatePool(
            ctx,
            listOf(
                PnrCandidateEntry(sampleNovel(1001L), PnrSources.RECOMMENDED, now),
                PnrCandidateEntry(sampleNovel(1002L), PnrSources.PEER, now),
                PnrCandidateEntry(sampleNovel(1003L), PnrSources.SERIES, now),
            ),
            nowMs = now,
        )
        // 本地对 1002 有未同步打分，不应被远端旧状态覆盖
        PnrStore.enqueueFeedback(ctx, sampleNovel(1002L), "like")

        val pruned = PnrStore.reconcileRemoteState(
            ctx,
            remoteMarks = mapOf(1001L to "dislike", 1002L to "mid"),
            remoteLabeledIds = listOf(1001L),
            nowMs = now,
        )
        assertEquals(1, pruned)
        assertEquals("dislike", PnrStore.getMark(ctx, 1001L))
        assertEquals("like", PnrStore.getMark(ctx, 1002L))
        val poolIds = PnrStore.loadCandidatePool(ctx, now).map { it.novel.id }
        assertFalse(1001L in poolIds)
        assertTrue(1003L in poolIds)

        // 智能候选池淘汰：大量新作排在前面时，高优先级的 SERIES 候选仍受保留名额保护
        val bulk = ArrayList<PnrCandidateEntry>()
        for (i in 1..620) {
            bulk.add(PnrCandidateEntry(sampleNovel(2000L + i), PnrSources.NEW, now))
        }
        bulk.add(PnrCandidateEntry(sampleNovel(9999L), PnrSources.SERIES, now))
        val kept = PnrStore.evictCandidatePool(bulk, limit = 600)
        assertEquals(600, kept.size)
        assertTrue("高价值 SERIES 候选不应被大批量 NEW 挤出候选池", kept.any { it.novel.id == 9999L })

        // 标题向量磁盘缓存往返验证（冷启动无需重跑 ONNX）
        PnrTitleEmbedder.resetSession(ctx)
        PnrTitleEmbedder.writeMeta(ctx, "sha-model-test", "sha-vocab-test")
        val vec = floatArrayOf(0.5f, -0.5f, 0.5f, 0.5f)
        PnrTitleEmbedder.putCachedVector(ctx, 64, "测试系列 第一章", vec)
        PnrTitleEmbedder.saveDiskCache(ctx, dim = 4)
        // 仅清空内存，保留磁盘文件
        PnrTitleEmbedder.resetSession(context = null)
        val reloaded = PnrTitleEmbedder.embedBatch(ctx, listOf("测试系列 第一章"), maxLen = 64, dim = 4)
        assertEquals(1, reloaded.size)
        assertEquals(0.5f, reloaded["测试系列 第一章"]!![0], 1e-6f)
        assertEquals(-0.5f, reloaded["测试系列 第一章"]!![1], 1e-6f)
        PnrTitleEmbedder.resetSession(ctx)
    }

    @Test
    fun `evictCandidatePool prefers unscored and higher scored items and impressions stay visible`() {
        val now = 1_764_300_000_000L
        val pool = listOf(
            PnrCandidateEntry(sampleNovel(3001L), PnrSources.RECOMMENDED, now, lastScore = 0.20),
            PnrCandidateEntry(sampleNovel(3002L), PnrSources.RECOMMENDED, now, lastScore = 0.85),
            PnrCandidateEntry(sampleNovel(3003L), PnrSources.RECOMMENDED, now, lastScore = null),
            PnrCandidateEntry(sampleNovel(3004L), PnrSources.RECOMMENDED, now, lastScore = 0.15),
        )
        val kept = PnrStore.evictCandidatePool(pool, limit = 2).map { it.novel.id }.toSet()
        assertEquals(setOf(3002L, 3003L), kept)

        PnrStore.saveCandidatePool(
            ctx,
            listOf(
                PnrCandidateEntry(sampleNovel(3101L), PnrSources.PEER, now, lastScore = 0.78),
                PnrCandidateEntry(sampleNovel(3102L), PnrSources.SUBSCRIPTION, now, lastScore = 0.62),
            ),
            nowMs = now,
        )
        PnrStore.enqueueImpressions(
            ctx,
            mapOf(3101L to PnrSources.PEER, 3102L to PnrSources.SUBSCRIPTION),
        )
        // 曝光不写入 consumed，不应隐藏作品，但会写入跨会话 reported_impressions 记录
        assertFalse(PnrStore.isOpenedOrRated(ctx, 3101L, now))
        assertTrue(PnrStore.isImpressionReported(ctx, 3101L))
        assertEquals(1, PnrStore.pendingCount(ctx))
        val op = PnrStore.readPendingOps(ctx).first()
        assertEquals("impression", op.optString("kind"))
        assertEquals(2, op.optJSONArray("novel_ids")?.length())

        val stats = PnrStore.loadChannelStats(ctx)
        assertEquals(1, stats[PnrSources.PEER]?.impressions)
        assertEquals(1, stats[PnrSources.SUBSCRIPTION]?.impressions)
        // 磁盘往返验证 lastScore 字段
        PnrStore.resetMemoryCacheForTests()
        val loaded = PnrStore.loadCandidatePool(ctx, now).associateBy { it.novel.id }
        assertEquals(0.78, loaded[3101L]?.lastScore ?: -1.0, 1e-6)
    }
}
