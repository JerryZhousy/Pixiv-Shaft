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
    fun `taste feed enforces 500 char minimum word count floor for both single and series`() {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val wObj = JSONObject(raw).getJSONObject("weights")
        wObj.getJSONObject("rules").put("min_text_length", 1000)
        wObj.getJSONObject("rules").put("min_text_length_series", 0)
        val weights = PnrWeights.fromJson(wObj.toString())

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
        assertFalse("系列章节不足 500 字应被过滤", weights.meetsMinTextLength(base))
        assertFalse("系列章节不足 500 字 shouldKeep 应为 false", weights.shouldKeep(base))
        assertTrue("系列章节恰好 500 字应保留", weights.meetsMinTextLength(base.copy(textLength = 500)))
        assertTrue("字数未知(0)不误杀", weights.meetsMinTextLength(base.copy(textLength = 0)))
        assertFalse("单篇 800 字低于配置的 1000 字仍被过滤", weights.meetsMinTextLength(base.copy(isSeries = false, textLength = 800)))
    }
}
