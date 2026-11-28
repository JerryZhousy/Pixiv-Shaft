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
}
