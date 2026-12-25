package ceui.pixiv.ui.common

import ceui.loxia.Novel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LastClickedAdvanceTest {

    private fun novel(id: Long, createDate: String? = null): Novel =
        Novel(id = id, create_date = createDate)

    private fun item(id: Long, createDate: String? = null): NovelFeedItem =
        NovelFeedItem(novel(id, createDate))

    @Test
    fun allowsWhenNoPreviousAnchor() {
        assertTrue(shouldAdvanceLastClicked(null, novel(100), emptyList()))
        assertTrue(shouldAdvanceLastClicked(0L, novel(100), emptyList()))
    }

    @Test
    fun rejectsSameNovelId() {
        val list = listOf(item(100))
        assertFalse(shouldAdvanceLastClicked(100L, novel(100), list))
    }

    @Test
    fun usesListOrderWhenBothLoaded_allowsNewerAndBlocksOlder() {
        val newest = novel(90, "2026-12-23T12:00:00+09:00")
        val current = novel(200, "2026-12-23T11:00:00+09:00")
        val older = novel(300, "2026-12-23T10:00:00+09:00")
        val list = listOf(NovelFeedItem(newest), NovelFeedItem(current), NovelFeedItem(older))

        // Draft published at top (smaller ID, smaller index) still counts as newer.
        assertTrue(shouldAdvanceLastClicked(current.id, newest, list))
        // Item further down (even with larger ID) counts as older and must not move anchor back.
        assertFalse(shouldAdvanceLastClicked(current.id, older, list))
    }

    @Test
    fun fallsBackToCreateDateWhenPreviousNotLoaded() {
        val prevMs = parseNovelCreateDateMs("2026-12-23T10:00:00+09:00")
        val newerDraft = novel(50, "2026-12-23T12:00:00+09:00")
        val olderWork = novel(500, "2026-12-23T09:00:00+09:00")

        assertTrue(shouldAdvanceLastClicked(200L, newerDraft, listOf(NovelFeedItem(newerDraft)), prevMs))
        assertFalse(shouldAdvanceLastClicked(200L, olderWork, listOf(NovelFeedItem(olderWork)), prevMs))
    }

    @Test
    fun fallsBackToNovelIdWhenDatesMissingOrEqual() {
        val sameTime = "2026-12-23T10:00:00+09:00"
        val prevMs = parseNovelCreateDateMs(sameTime)

        assertTrue(shouldAdvanceLastClicked(200L, novel(250), emptyList(), null))
        assertFalse(shouldAdvanceLastClicked(200L, novel(150), emptyList(), null))
        assertTrue(shouldAdvanceLastClicked(200L, novel(250, sameTime), emptyList(), prevMs))
        assertFalse(shouldAdvanceLastClicked(200L, novel(150, sameTime), emptyList(), prevMs))
    }

    @Test
    fun parseNovelCreateDateMsHandlesInvalidAndBlank() {
        assertNull(parseNovelCreateDateMs(null))
        assertNull(parseNovelCreateDateMs(""))
        assertNull(parseNovelCreateDateMs("not-a-date"))
        assertEquals(
            parseNovelCreateDateMs("2026-12-23T01:00:00Z"),
            parseNovelCreateDateMs("2026-12-23T10:00:00+09:00"),
        )
    }
}
