package ceui.pixiv.pnr

import ceui.loxia.Novel
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PnrSourcesAndQuotaTest {

    private data class ScoredStub(
        val id: Long,
        val source: String,
        val author: String,
        val score: Double,
        val isExplore: Boolean = false,
    )

    @Test
    fun `weights parses sources seeds and prefers explicit subscribe tags over boost fallback`() {
        val json = """
            {
              "schema": 1,
              "mode": "two_tower",
              "stats": {},
              "rules": {
                "only_chinese": true,
                "boost_map": {
                  "冷门回退标签": 1.6,
                  "低权重标签": 1.1
                }
              },
              "sources": {
                "subscribe_tags": ["原神", "星穹铁道", "原神"],
                "top_series": [
                  {"id": 9001, "title": "提瓦特长篇", "pos": 4, "total": 12},
                  {"id": 9002, "title": "短篇合集", "pos": 2, "total": 0}
                ]
              }
            }
        """.trimIndent()

        val weights = PnrWeights.fromJson(json)
        assertEquals(listOf("原神", "星穹铁道", "原神"), weights.sources.subscribeTags)
        assertEquals(2, weights.sources.topSeries.size)
        assertEquals(9001L, weights.sources.topSeries[0].id)
        assertEquals("提瓦特长篇", weights.sources.topSeries[0].title)
        assertEquals(4, weights.sources.topSeries[0].pos)
        assertEquals(12, weights.sources.topSeries[0].total)

        assertEquals(listOf("原神", "星穹铁道"), weights.effectiveSubscribeTags(maxTags = 10))
    }

    @Test
    fun `weights falls back to strong boost tags when legacy json omits sources`() {
        val legacyJson = """
            {
              "schema": 1,
              "mode": "logistic",
              "stats": {},
              "rules": {
                "boost_map": {
                  "高权重A": 2.1,
                  "临界B": 1.3,
                  "普通C": 1.25
                }
              }
            }
        """.trimIndent()

        val weights = PnrWeights.fromJson(legacyJson)
        assertTrue(weights.sources.subscribeTags.isEmpty())
        assertTrue(weights.sources.topSeries.isEmpty())

        val fallbackTags = weights.effectiveSubscribeTags(maxTags = 5)
        assertEquals(listOf("高权重A", "临界B"), fallbackTags)
    }

    @Test
    fun `applySourceQuota protects floors without breaking other quota sources`() {
        val pool = mutableListOf<ScoredStub>()
        for (i in 1..6) {
            pool.add(ScoredStub(id = i.toLong(), source = PnrSources.RECOMMENDED, author = "rec$i", score = 1.0 - i * 0.01))
        }
        // 新作仅有 1 部高分，另一部需要由配额从较低分位置捞上来（作者同名，测第二轮放宽）
        pool.add(ScoredStub(id = 101L, source = PnrSources.SERIES, author = "same", score = 0.72))
        pool.add(ScoredStub(id = 102L, source = PnrSources.SERIES, author = "same", score = 0.70))
        pool.add(ScoredStub(id = 201L, source = PnrSources.NEW, author = "new1", score = 0.995))
        pool.add(ScoredStub(id = 202L, source = PnrSources.NEW, author = "new2", score = 0.65))

        val sortedPool = pool.sortedByDescending { it.score }
        val initialTop7 = sortedPool.take(7)
        // initialTop7 = [201(NEW,0.995), 1..6(REC,0.99..0.94)] -> SERIES=0, NEW=1

        val quotas = mapOf(
            PnrSources.SERIES to 2,
            PnrSources.NEW to 1,
        )
        val reranked = PnrSources.applySourceQuota(
            poolSortedDesc = sortedPool,
            selected = initialTop7,
            quotas = quotas,
            maxPerAuthor = 1,
            idOf = { it.id },
            sourceOf = { it.source },
            authorOf = { it.author },
            scoreOf = { it.score },
        )

        assertEquals(7, reranked.size)
        assertEquals(2, reranked.count { it.source == PnrSources.SERIES })
        assertEquals(1, reranked.count { it.source == PnrSources.NEW })
        assertTrue(reranked.any { it.id == 101L })
        assertTrue(reranked.any { it.id == 102L })
        // 最高分 NEW(201) 受配额保护不能被踢掉
        assertTrue(reranked.any { it.id == 201L })
        // 被替换的是最低分无保底的 RECOMMENDED(5, 6)
        assertFalse(reranked.any { it.id == 5L })
        assertFalse(reranked.any { it.id == 6L })
    }

    @Test
    fun `pickExplorationItems selects from 30 to 70 percentile excluding shown`() {
        val pool = (1L..20L).map { idx ->
            ScoredStub(id = idx, source = PnrSources.RECOMMENDED, author = "a$idx", score = 1.0 - idx * 0.01)
        }
        val shown = pool.take(5)
        // ceil(20*0.3)=6 .. ceil(20*0.7)=14
        val explore = PnrSources.pickExplorationItems(
            poolSortedDesc = pool,
            selected = shown,
            slots = 4,
            idOf = { it.id },
        )
        assertEquals(listOf(6L, 7L, 8L, 9L), explore.map { it.id })
    }

    @Test
    fun `mergePreferredNovel preserves rich images and raises priority source`() {
        val gson = Gson()
        val appNovel = gson.fromJson(
            """
            {
              "id": 500,
              "title": "测试作品",
              "total_bookmarks": 50,
              "image_urls": {"large": "https://i.pximg.net/cover-500.jpg"},
              "user": {"id": 99, "name": "作者", "is_followed": false}
            }
            """.trimIndent(),
            Novel::class.java,
        )
        val pcNovel = gson.fromJson(
            """
            {
              "id": 500,
              "title": "测试作品",
              "total_bookmarks": 180,
              "total_view": 600,
              "user": {"id": 99, "name": "作者", "is_followed": true}
            }
            """.trimIndent(),
            Novel::class.java,
        )

        val merged = PnrSources.mergePreferredNovel(appNovel, pcNovel)
        assertEquals("https://i.pximg.net/cover-500.jpg", merged.image_urls?.large)
        assertEquals(180, merged.total_bookmarks)
        assertEquals(600, merged.total_view)
        assertEquals(true, merged.user?.is_followed)

        assertEquals(PnrSources.SERIES, PnrSources.pickPrimarySource(PnrSources.RECOMMENDED, PnrSources.SERIES))
        assertEquals(PnrSources.FOLLOW, PnrSources.pickPrimarySource(PnrSources.FOLLOW, PnrSources.NEW))
        assertEquals("同好收藏", PnrSources.badgeLabel(PnrSources.PEER))
        assertEquals("系列续章", PnrSources.badgeLabel(PnrSources.SERIES))
    }

    @Test
    fun `applySourceQuota preserves upstream MMR order and interleaves explore slots`() {
        // 模拟 MMR 已经交错排好：第 2 位分数(0.80)故意低于第 3 位(0.92)，测试保序不被重排打散
        val mmrSelected = listOf(
            ScoredStub(id = 1L, source = PnrSources.RECOMMENDED, author = "a1", score = 0.99),
            ScoredStub(id = 2L, source = PnrSources.RECOMMENDED, author = "a2", score = 0.80),
            ScoredStub(id = 3L, source = PnrSources.RECOMMENDED, author = "a3", score = 0.92),
            ScoredStub(id = 4L, source = PnrSources.RECOMMENDED, author = "a4", score = 0.60),
        )
        val pool = (mmrSelected + ScoredStub(id = 99L, source = PnrSources.SERIES, author = "s1", score = 0.70))
            .sortedByDescending { it.score }

        val result = PnrSources.applySourceQuota(
            poolSortedDesc = pool,
            selected = mmrSelected,
            quotas = mapOf(PnrSources.SERIES to 1),
            maxPerAuthor = 2,
            idOf = { it.id },
            sourceOf = { it.source },
            authorOf = { it.author },
            scoreOf = { it.score },
        )

        // 最低分的 id=4 被原地替换成 99，前 3 位保留 MMR 原序 [1, 2, 3]
        assertEquals(listOf(1L, 2L, 3L, 99L), result.map { it.id })

        val main = (1L..25L).toList()
        val interleaved = PnrSources.interleaveExplorationItems(main, listOf(101L, 102L), startOffset = 5, stride = 10)
        assertEquals(27, interleaved.size)
        assertEquals(101L, interleaved[5])
        assertEquals(102L, interleaved[16])
    }

    @Test
    fun `computeAdaptiveQuotas respects cold start floor and adjusts by smoothed reward`() {
        val base = mapOf(
            PnrSources.SERIES to 4,
            PnrSources.PEER to 10,
            PnrSources.SUBSCRIPTION to 8,
            PnrSources.NEW to 3,
        )
        // 冷启动（样本不足 30 曝光）应原样回落到 baseQuotas
        val cold = PnrSources.computeAdaptiveQuotas(
            stats = mapOf(
                PnrSources.PEER to PnrChannelStat(impressions = 10, clicks = 5, likes = 2),
                PnrSources.NEW to PnrChannelStat(impressions = 10, clicks = 0, likes = 0),
            ),
            baseQuotas = base,
        )
        assertEquals(base, cold)

        // 达标后：高表现 PEER 适当加席（封顶 base + maxBoost），低表现 NEW 守住探索下限 minFloor=2
        val warm = PnrSources.computeAdaptiveQuotas(
            stats = mapOf(
                PnrSources.PEER to PnrChannelStat(impressions = 100, clicks = 20, likes = 8),
                PnrSources.SUBSCRIPTION to PnrChannelStat(impressions = 100, clicks = 5, likes = 0),
                PnrSources.NEW to PnrChannelStat(impressions = 100, clicks = 0, likes = 0, dislikes = 5),
            ),
            baseQuotas = base,
        )
        assertTrue((warm[PnrSources.PEER] ?: 0) > (base[PnrSources.PEER] ?: 0))
        assertTrue((warm[PnrSources.PEER] ?: 0) <= (base[PnrSources.PEER] ?: 0) + 4)
        assertEquals(2, warm[PnrSources.NEW])
        // 未达标的 SERIES 维持基础配额
        assertEquals(4, warm[PnrSources.SERIES])
    }

    @Test
    fun `spreadAuthors separates consecutive works from the same author`() {
        val items = listOf(
            ScoredStub(1L, PnrSources.RECOMMENDED, "甲", 0.90),
            ScoredStub(2L, PnrSources.RECOMMENDED, "甲", 0.89),
            ScoredStub(3L, PnrSources.RECOMMENDED, "甲", 0.88),
            ScoredStub(4L, PnrSources.RECOMMENDED, "乙", 0.85),
            ScoredStub(5L, PnrSources.RECOMMENDED, "丙", 0.84),
            ScoredStub(6L, PnrSources.RECOMMENDED, "丁", 0.83),
        )
        val spread = PnrSources.spreadAuthors(items, maxRunPerAuthor = 1, window = 2) { it.author }
        assertEquals(items.size, spread.size)
        // 首部先排甲，紧接着应插开乙/丙，避免甲连刷三部
        assertEquals("甲", spread[0].author)
        assertEquals("乙", spread[1].author)
        assertEquals("丙", spread[2].author)
        assertEquals("甲", spread[3].author)
    }

    @Test
    fun `collectExitedAboveViewport only reports seen cards fully scrolled past top`() {
        // index 0 是状态头（0L），index 1..4 为小说卡
        val items = listOf(0L, 101L, 102L, 103L, 104L)
        val seen = mapOf(
            101L to PnrSources.PEER,
            102L to PnrSources.SERIES,
            103L to PnrSources.RECOMMENDED,
            104L to PnrSources.FOLLOW,
        )
        // firstVisible=0/1 时没有任何小说卡从顶端消失
        assertTrue(
            PnrNovelFeedFragment.collectExitedAboveViewport(
                items = items,
                firstVisiblePosition = 1,
                seenSources = seen,
                alreadyReported = emptySet(),
            ).isEmpty()
        )
        // firstVisible=3 时仅 101L、102L 在屏幕顶端上方；假设 102L 是锚点被跳过，103L/104L 仍在屏内不报
        val exited = PnrNovelFeedFragment.collectExitedAboveViewport(
            items = items,
            firstVisiblePosition = 3,
            seenSources = seen,
            alreadyReported = emptySet(),
            skipIds = { it == 102L },
        )
        assertEquals(mapOf(101L to PnrSources.PEER), exited)
        // 已上报过的 101L 不会重复上报
        assertTrue(
            PnrNovelFeedFragment.collectExitedAboveViewport(
                items = items,
                firstVisiblePosition = 3,
                seenSources = seen,
                alreadyReported = setOf(101L),
                skipIds = { it == 102L },
            ).isEmpty()
        )
        // 从未出现在 seenSources 中的 ID（例如快速跳过或插队项）不误报
        assertTrue(
            PnrNovelFeedFragment.collectExitedAboveViewport(
                items = listOf(0L, 999L, 103L),
                firstVisiblePosition = 2,
                seenSources = mapOf(103L to PnrSources.RECOMMENDED),
                alreadyReported = emptySet(),
            ).isEmpty()
        )
    }
}
