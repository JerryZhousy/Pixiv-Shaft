package ceui.pixiv.pnr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PnrScorerTest {

    @Test
    fun `kotlin scorer matches python sklearn golden fixture`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val weights = PnrWeights.fromJson(root.getJSONObject("weights").toString())
        val cases = root.getJSONArray("cases")
        val expectedRaw = root.getJSONArray("expected_raw_probs")
        val expectedBoost = root.getJSONArray("expected_boost_probs")
        val expectedWhys = root.getJSONArray("expected_whys")

        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val tagsArr = c.getJSONArray("tags")
            val rawTags = (0 until tagsArr.length()).map { tagsArr.getJSONObject(it).getString("name") }
            val sObj = c.optJSONObject("series")
            val input = PnrNovelInput(
                id = c.getLong("id"),
                title = c.getString("title"),
                caption = c.getString("caption"),
                userId = c.getJSONObject("user").getLong("id"),
                userName = c.getJSONObject("user").getString("name"),
                rawTags = rawTags,
                textLength = c.getInt("text_length"),
                totalBookmarks = c.getInt("total_bookmarks"),
                totalView = c.getInt("total_view"),
                isSeries = sObj != null,
                seriesId = sObj?.optLong("id") ?: 0L,
                seriesTitle = sObj?.optString("title") ?: "",
                isBookmarked = false,
                xRestrict = c.optInt("x_restrict", 0),
            )
            val res = weights.score(input)
            assertTrue(
                "case $i raw prob mismatch: kotlin=${res.rawScore} vs python=${expectedRaw.getDouble(i)}",
                abs(res.rawScore - expectedRaw.getDouble(i)) < 1e-5,
            )
            assertTrue(
                "case $i boost prob mismatch: kotlin=${res.finalScore} vs python=${expectedBoost.getDouble(i)}",
                abs(res.finalScore - expectedBoost.getDouble(i)) < 1e-5,
            )
            val expWhyArr = expectedWhys.getJSONArray(i)
            val expWhy = (0 until expWhyArr.length()).map { expWhyArr.getString(it) }
            assertEquals("case $i whyTags mismatch", expWhy, res.whyTags)
        }
    }

    @Test
    fun `chinese language filter and tag split match python rules`() {
        assertEquals(listOf("催眠", "洗脑", "改造"), PnrWeights.splitTag("催眠/洗脑#改造"))
        assertEquals(listOf("Fate/Grand Order"), PnrWeights.splitTag("Fate/Grand Order"))
        assertTrue(PnrWeights.isChineseNovel("异世界冒险", "这是一个中文故事", emptyList()))
        assertFalse(PnrWeights.isChineseNovel("これは日本語のタイトルです", "あらすじ", emptyList()))
        assertTrue(PnrWeights.isChineseNovel("甘いキス", "テスト", listOf("中文")))
    }

    @Test
    fun `wordpiece tokenizer matches python normalizer and cjk rules`() {
        val vocab = listOf(
            "[PAD]", "[UNK]", "[CLS]", "[SEP]",
            "异", "世", "界", "魔", "法", "少", "女",
            "F", "##ate", "/", "!", "1",
        )
        val tok = BertWordPieceTokenizer(vocab)
        assertEquals(
            listOf(2, 4, 5, 6, 7, 8, 9, 10, 15, 13, 11, 12, 14, 3),
            tok.encode("异世界魔法少女1/Fate!", maxLen = 64).toList(),
        )
        assertEquals(listOf(2, 3), tok.encode("   ", maxLen = 64).toList())
        assertEquals(listOf(2, 4, 5, 6, 3), tok.encode("异世界魔法", maxLen = 5).toList())
    }

    @Test
    fun `title embedding vector shifts score deterministically and degrades cleanly when null`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val wObj = root.getJSONObject("weights")
        wObj.put(
            "title_encoder",
            JSONObject().apply {
                put("model", "bge-small-zh-v1.5")
                put("dim", 4)
                put("max_len", 64)
            },
        )
        val tasteObj = wObj.getJSONObject("taste")
        tasteObj.put("title_emb", org.json.JSONArray(listOf(1.5, -0.5, 0.0, 0.0)))

        val weights = PnrWeights.fromJson(wObj.toString())
        assertTrue(weights.usesTitleEmbedding)

        val c = root.getJSONArray("cases").getJSONObject(1)
        val tagsArr = c.getJSONArray("tags")
        val input = PnrNovelInput(
            id = c.getLong("id"),
            title = c.getString("title"),
            caption = c.getString("caption"),
            userId = c.getJSONObject("user").getLong("id"),
            userName = c.getJSONObject("user").getString("name"),
            rawTags = (0 until tagsArr.length()).map { tagsArr.getJSONObject(it).getString("name") },
            textLength = c.getInt("text_length"),
            totalBookmarks = c.getInt("total_bookmarks"),
            totalView = c.getInt("total_view"),
            isSeries = false,
            seriesId = 0L,
            seriesTitle = "",
            isBookmarked = false,
        )
        val baseRes = weights.score(input, titleEmbedding = null)
        assertEquals(root.getJSONArray("expected_raw_probs").getDouble(1), baseRes.rawScore, 1e-5)

        val posRes = weights.score(input, titleEmbedding = floatArrayOf(1.0f, 0.0f, 0.0f, 0.0f))
        assertTrue("positive title embedding should lift score", posRes.rawScore > baseRes.rawScore)

        val negRes = weights.score(input, titleEmbedding = floatArrayOf(0.0f, 1.0f, 0.0f, 0.0f))
        assertTrue("negative title embedding should lower score", negRes.rawScore < baseRes.rawScore)
    }

    @Test
    fun `blocklist wildcard case-insensitive matching and order-independent tierFor`() {
        assertTrue(PnrWeights.matchesBlockedRule("NTR", "ntr"))
        assertTrue(PnrWeights.matchesBlockedRule("兽人小说控", "*兽人*"))
        assertTrue(PnrWeights.matchesBlockedRule("兽人向", "兽人*"))
        assertTrue(PnrWeights.matchesBlockedRule("暗黑NTR", "*ntr"))
        assertFalse(PnrWeights.matchesBlockedRule("奇幻", "*"))
        assertFalse(PnrWeights.matchesBlockedRule("纯爱", "*兽人*"))
        assertEquals(
            listOf("ntr", "*兽人*"),
            PnrWeights.matchedBlockedRules(listOf("NTR", "兽人系", "纯爱"), listOf("ntr", "*兽人*")),
        )

        // MMR 重排后的分数序列并非严格降序，tierFor 仍应按真实排名给出相同分档
        val unsortedScores = listOf(0.95, 0.50, 0.90, 0.20, 0.85, 0.10, 0.70, 0.60, 0.30, 0.40)
        assertEquals("强推", PnrWeights.tierFor(0.95, unsortedScores))
        assertEquals("强推", PnrWeights.tierFor(0.90, unsortedScores))
        assertEquals("可看", PnrWeights.tierFor(0.70, unsortedScores))
        assertEquals("略过", PnrWeights.tierFor(0.20, unsortedScores))
    }

    @Test
    fun `tag aliases and series title embedding text align with python contract`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val wObj = root.getJSONObject("weights")
        wObj.getJSONObject("rules").put(
            "tag_aliases",
            JSONObject().put("異世界", "异世界"),
        )
        wObj.put(
            "title_encoder",
            JSONObject().apply {
                put("model", "bge-small-zh-v1.5")
                put("dim", 4)
                put("max_len", 64)
                put("include_series", true)
            },
        )
        val weights = PnrWeights.fromJson(wObj.toString())

        val inputCanon = PnrNovelInput(
            id = 1L,
            title = "第三章",
            caption = "中文简介",
            userId = 10L,
            userName = "作者",
            rawTags = listOf("异世界"),
            textLength = 3000,
            totalBookmarks = 100,
            totalView = 1000,
            isSeries = true,
            seriesId = 99L,
            seriesTitle = "魔导物语",
            isBookmarked = false,
        )
        val inputAlias = inputCanon.copy(rawTags = listOf("異世界"))
        assertEquals(weights.score(inputCanon).rawScore, weights.score(inputAlias).rawScore, 1e-9)
        assertEquals("魔导物语 第三章", weights.titleTextForEmbedding(inputCanon))
        assertEquals(
            "魔导物语 第三章",
            weights.titleTextForEmbedding(inputCanon.copy(title = "魔导物语 第三章")),
        )
    }

    @Test
    fun `series min text length respects backend config below 500 while single enforces 500 floor`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val wObj = JSONObject(raw).getJSONObject("weights")
        wObj.getJSONObject("rules").put("min_text_length", 1000)
        wObj.getJSONObject("rules").put("min_text_length_series", 0)
        val weightsZero = PnrWeights.fromJson(wObj.toString())

        val base = PnrNovelInput(
            id = 10L,
            title = "中文作品",
            caption = "中文简介",
            userId = 1L,
            userName = "作者",
            rawTags = listOf("异世界"),
            textLength = 499,
            totalBookmarks = 10,
            totalView = 100,
            isSeries = true,
            seriesId = 99L,
            seriesTitle = "某系列",
            isBookmarked = false,
        )
        assertEquals(0, weightsZero.effectiveMinTextLength(isSeries = true))
        assertTrue("后端配 0 时系列短章应保留", weightsZero.meetsMinTextLength(base))
        assertTrue("后端配 0 时 shouldKeep 应保留", weightsZero.shouldKeep(base))
        assertTrue("字数未知(0)不误杀", weightsZero.meetsMinTextLength(base.copy(textLength = 0)))
        assertFalse("单篇 800 字低于配置的 1000 字仍被过滤", weightsZero.meetsMinTextLength(base.copy(isSeries = false, textLength = 800)))

        wObj.getJSONObject("rules").put("min_text_length", 100)
        wObj.getJSONObject("rules").put("min_text_length_series", 300)
        val weightsCustom = PnrWeights.fromJson(wObj.toString())
        assertEquals(300, weightsCustom.effectiveMinTextLength(isSeries = true))
        assertFalse(weightsCustom.meetsMinTextLength(base.copy(textLength = 299)))
        assertTrue(weightsCustom.meetsMinTextLength(base.copy(textLength = 300)))
        assertEquals(500, weightsCustom.effectiveMinTextLength(isSeries = false))

        wObj.getJSONObject("rules").put("min_text_length_series", -50)
        val weightsNeg = PnrWeights.fromJson(wObj.toString())
        assertEquals(0, weightsNeg.effectiveMinTextLength(isSeries = true))
    }

    @Test
    fun `chinese language filter recognizes CJK extension B to F code points`() {
        // U+20000 (𠀀) & U+2070E (𠜎) are CJK Unified Ideographs Ext B surrogate pairs in UTF-16
        assertTrue(PnrWeights.isChineseNovel("\uD840\uDC00\uD841\uDF0E", "", emptyList()))
        // Ext B Han chars alongside one katakana remain Chinese-dominant
        assertTrue(PnrWeights.isChineseNovel("\uD840\uDC00\uD840\uDC01\uD840\uDC02\uD840\uDC03ア", "", emptyList()))
    }

    @Test
    fun `applyDiversity keys author limits by userId when positive and falls back to userName`() {
        data class Item(val id: Long, val uid: Long, val name: String, val score: Double)

        val candidates = listOf(
            Item(1L, uid = 100L, name = "同名A", score = 0.99),
            Item(2L, uid = 100L, name = "改名A", score = 0.98),
            Item(3L, uid = 200L, name = "同名A", score = 0.97),
            Item(4L, uid = 0L, name = "无ID作者", score = 0.96),
            Item(5L, uid = 0L, name = "无ID作者", score = 0.95),
        )
        val picked = PnrWeights.applyDiversity(
            candidates = candidates,
            topN = 3,
            mmrLambda = 1.0,
            maxPerAuthor = 1,
            tagsOf = { emptySet() },
            authorOf = { it.name },
            scoreOf = { it.score },
            authorIdOf = { it.uid },
        )
        // id=2 shares uid=100 with id=1 despite rename, so it must be deferred;
        // id=3 has uid=200 (different author despite same name), so it must be kept.
        assertEquals(listOf(1L, 3L, 4L), picked.map { it.id })
    }

    @Test
    fun `two_tower breakdown sums match logitRaw tracks boostFactors and null when disabled`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(raw)
        val wObj = root.getJSONObject("weights")
        wObj.put(
            "title_encoder",
            JSONObject().apply {
                put("model", "bge-small-zh-v1.5")
                put("dim", 4)
                put("max_len", 64)
            },
        )
        wObj.getJSONObject("taste").put("title_emb", org.json.JSONArray(listOf(1.2, -0.4, 0.2, 0.0)))
        val rulesObj = wObj.getJSONObject("rules")
        val boostObj = rulesObj.optJSONObject("boost_map") ?: JSONObject().also { rulesObj.put("boost_map", it) }
        boostObj.put("boostTestTag", 1.8)
        boostObj.put("penaltyTestTag", 0.5)

        val weights = PnrWeights.fromJson(wObj.toString())
        val c = root.getJSONArray("cases").getJSONObject(0)
        val tagsArr = c.getJSONArray("tags")
        val baseTags = (0 until tagsArr.length()).map { tagsArr.getJSONObject(it).getString("name") }
        val input = PnrNovelInput(
            id = c.getLong("id"),
            title = c.getString("title"),
            caption = c.getString("caption"),
            userId = c.getJSONObject("user").getLong("id"),
            userName = c.getJSONObject("user").getString("name"),
            rawTags = baseTags + listOf("boostTestTag", "penaltyTestTag"),
            textLength = c.getInt("text_length"),
            totalBookmarks = c.getInt("total_bookmarks"),
            totalView = c.getInt("total_view"),
            isSeries = c.optJSONObject("series") != null,
            seriesId = c.optJSONObject("series")?.optLong("id") ?: 0L,
            seriesTitle = c.optJSONObject("series")?.optString("title") ?: "",
            isBookmarked = false,
            xRestrict = c.optInt("x_restrict", 0),
        )
        val tVec = floatArrayOf(0.5f, -0.5f, 0.5f, 0.0f)

        val withoutBd = weights.score(input, titleEmbedding = tVec, includeBreakdown = false)
        assertEquals(null, withoutBd.breakdown)

        val withBd = weights.score(input, titleEmbedding = tVec, includeBreakdown = true)
        assertEquals(withoutBd.rawScore, withBd.rawScore, 1e-12)
        assertEquals(withoutBd.finalScore, withBd.finalScore, 1e-12)
        val bd = withBd.breakdown!!
        assertEquals("two_tower", bd.modelType)
        assertTrue(bd.usedTitleEmb)
        assertEquals(
            listOf("奇幻" to 2.0, "boostTestTag" to 1.8, "penaltyTestTag" to 0.5),
            bd.boostFactors,
        )

        for (tower in listOf(bd.quality!!, bd.taste!!)) {
            val sum = tower.intercept + tower.tagSum + tower.pairSum +
                tower.authorOnehot + tower.numericSum + tower.flagSum + tower.titleEmbDot
            assertTrue(
                "tower sum=$sum vs logitRaw=${tower.logitRaw}",
                abs(sum - tower.logitRaw) < 1e-6,
            )
            val numSum = tower.numericItems.sumOf { it.second }
            val flagSum = tower.flagItems.sumOf { it.second }
            assertTrue("numericItems sum=$numSum vs ${tower.numericSum}", abs(numSum - tower.numericSum) < 1e-6)
            assertTrue("flagItems sum=$flagSum vs ${tower.flagSum}", abs(flagSum - tower.flagSum) < 1e-6)
            assertTrue(tower.topTags.count { it.second > 0.0 } <= 6)
            assertTrue(tower.topTags.count { it.second < 0.0 } <= 6)
            assertTrue(tower.topPairs.size <= 4)
        }
    }

    @Test
    fun `single model breakdown sums match logitRaw and series key lookup obeys series_key_mode`() {
        val singleJson = """
            {
              "schema": 1,
              "model_type": "logistic",
              "series_key_mode": "id_or_title",
              "stats": {
                "prior": 0.2,
                "series": {
                  "id:101": 0.9,
                  "同名系列": 0.85
                }
              },
              "series_likes": {
                "id:101": 5,
                "同名系列": 9
              },
              "author_likes": {
                "42": 3
              },
              "rules": {
                "only_chinese": false
              },
              "single": {
                "intercept": -0.5,
                "tags": {
                  "纯爱": [1.0, 0.8],
                  "科幻": [1.0, -0.6]
                },
                "numeric": [
                  {"col": "series_rate", "log1p": false, "mean": 0.2, "scale": 0.1, "coef": 0.25},
                  {"col": "series_likes", "log1p": false, "mean": 0.0, "scale": 1.0, "coef": 0.1}
                ],
                "flags": [
                  {"col": "is_series", "coef": 0.3}
                ]
              }
            }
        """.trimIndent()
        val idWeights = PnrWeights.fromJson(singleJson)
        assertEquals("id_or_title", idWeights.seriesKeyMode)

        // Same title with matching seriesId=101 hits "id:101"
        val matchById = PnrNovelInput(
            id = 1L,
            title = "第一章",
            caption = "中文简介",
            userId = 42L,
            userName = "作者",
            rawTags = listOf("纯爱", "科幻"),
            textLength = 3000,
            totalBookmarks = 100,
            totalView = 1000,
            isSeries = true,
            seriesId = 101L,
            seriesTitle = "同名系列",
            isBookmarked = false,
        )
        val resId = idWeights.score(matchById, includeBreakdown = true)
        val bdId = resId.breakdown!!
        assertEquals("logistic", bdId.modelType)
        assertEquals(null, bdId.quality)
        val tasteBd = bdId.taste!!
        val sum = tasteBd.intercept + tasteBd.tagSum + tasteBd.pairSum +
            tasteBd.authorOnehot + tasteBd.numericSum + tasteBd.flagSum + tasteBd.titleEmbDot
        assertTrue("single tower sum=$sum vs logitRaw=${tasteBd.logitRaw}", abs(sum - tasteBd.logitRaw) < 1e-6)
        assertEquals(5, bdId.seriesLikes)
        assertEquals(3, bdId.authorLikes)

        // Different seriesId=202 sharing the same title MUST NOT fall back to title key in id_or_title mode
        val colliding = matchById.copy(seriesId = 202L)
        val resCollide = idWeights.score(colliding, includeBreakdown = true)
        assertEquals(0, resCollide.breakdown!!.seriesLikes)
        assertTrue(resCollide.rawScore < resId.rawScore)
        val seriesRateContribCollide = resCollide.breakdown!!.taste!!.numericItems
            .first { it.first == "series_rate" }.second
        // Falls back to prior=0.2, mean=0.2 => contribution 0.0
        assertTrue(abs(seriesRateContribCollide) < 1e-9)

        // Missing seriesId (0) falls back to title key even in id_or_title mode
        val noSeriesId = matchById.copy(seriesId = 0L)
        val resNoId = idWeights.score(noSeriesId, includeBreakdown = true)
        assertEquals(9, resNoId.breakdown!!.seriesLikes)

        // Legacy mode ("title") allows seriesId=202 to fall back to title key
        val legacyObj = JSONObject(singleJson).apply { remove("series_key_mode") }
        val legacyWeights = PnrWeights.fromJson(legacyObj.toString())
        assertEquals("title", legacyWeights.seriesKeyMode)
        val resLegacyFallback = legacyWeights.score(colliding, includeBreakdown = true)
        assertEquals(9, resLegacyFallback.breakdown!!.seriesLikes)
        val seriesRateLegacy = resLegacyFallback.breakdown!!.taste!!.numericItems
            .first { it.first == "series_rate" }.second
        // Hits "同名系列"=0.85 => ((0.85 - 0.2) / 0.1) * 0.25 = 1.625
        assertTrue(abs(seriesRateLegacy - 1.625) < 1e-6)
    }

    @Test
    fun `breakdown topTags caps at 6 positive and 6 negative sorted by magnitude and respects logitCap`() {
        val tagsJson = JSONObject()
        for (i in 1..8) tagsJson.put("pos$i", org.json.JSONArray(listOf(1.0, i * 0.1)))
        for (i in 1..8) tagsJson.put("neg$i", org.json.JSONArray(listOf(1.0, -i * 0.15)))
        val json = JSONObject().apply {
            put("schema", 1)
            put("model_type", "two_tower")
            put("stats", JSONObject().put("prior", 0.5))
            put("rules", JSONObject().put("only_chinese", false))
            put(
                "combiner",
                JSONObject().apply {
                    put("a", 0.2)
                    put("b", 0.8)
                    put("c", 0.0)
                    put("logit_cap", 0.5)
                },
            )
            put("quality", JSONObject().put("intercept", 2.0))
            put(
                "taste",
                JSONObject().apply {
                    put("intercept", 0.0)
                    put("tags", tagsJson)
                },
            )
        }
        val weights = PnrWeights.fromJson(json.toString())
        val manyPosTags = (1..8).map { "pos$it" } + (1..8).map { "neg$it" }
        val input = PnrNovelInput(
            id = 77L,
            title = "测试",
            caption = "测试",
            userId = 1L,
            userName = "作者",
            rawTags = manyPosTags,
            textLength = 2000,
            totalBookmarks = 50,
            totalView = 500,
            isSeries = false,
            seriesId = 0L,
            seriesTitle = "",
            isBookmarked = false,
        )
        val res = weights.score(input, includeBreakdown = true)
        val bd = res.breakdown!!
        assertEquals(0.5, bd.logitCap, 1e-9)
        assertTrue(bd.quality!!.logitRaw > 0.5)
        assertEquals(0.5, bd.quality!!.logitCapped, 1e-9)

        val topTags = bd.taste!!.topTags
        assertEquals(12, topTags.size)
        assertEquals(6, topTags.count { it.second > 0.0 })
        assertEquals(6, topTags.count { it.second < 0.0 })
        // Sorted by |contrib| descending
        for (i in 0 until topTags.size - 1) {
            assertTrue(abs(topTags[i].second) >= abs(topTags[i + 1].second) - 1e-12)
        }
        // Strongest positive (pos8) and strongest negative (neg8) retained; weakest (pos1, neg1) dropped
        val keys = topTags.map { it.first }.toSet()
        assertTrue("pos8" in keys && "neg8" in keys)
        assertFalse("pos1" in keys || "neg1" in keys)
    }
}
