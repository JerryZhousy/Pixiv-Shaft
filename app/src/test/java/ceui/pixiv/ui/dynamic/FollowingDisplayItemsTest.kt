package ceui.pixiv.ui.dynamic

import ceui.loxia.Novel
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.computeSkippedUnreadCount
import ceui.pixiv.ui.common.findCrossedTimestampBoundary
import ceui.pixiv.ui.common.parseNovelCreateDateMs
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowingDisplayItemsTest {

    private fun novelItem(id: Long, createDate: String): NovelFeedItem =
        NovelFeedItem(Novel(id = id, create_date = createDate))

    @Test
    fun insertsDateHeadersUnreadDividerAndDimsBelowAnchor() {
        val today = LocalDate.of(2026, 12, 23)
        val items = listOf(
            novelItem(10, "2026-12-23T12:00:00Z"),
            novelItem(9, "2026-12-23T08:00:00Z"),
            novelItem(8, "2026-12-22T20:00:00Z"),
            novelItem(7, "2026-12-22T15:00:00Z"),
        )
        val plan = buildFollowingDisplayPlan(
            visibleItems = items,
            anchorId = 8L,
            anchorTimeMs = null,
            today = today,
            zoneId = ZoneOffset.UTC,
        )

        val dateHeaders = plan.items.filterIsInstance<FollowingDateHeaderItem>()
        assertEquals(2, dateHeaders.size)
        assertEquals("今天", dateHeaders[0].label)
        assertEquals(2, dateHeaders[0].count)
        assertEquals("昨天", dateHeaders[1].label)
        assertEquals(2, dateHeaders[1].count)

        val dividerIdx = plan.items.indexOfFirst { it is FollowingUnreadDividerItem }
        val anchorIdx = plan.items.indexOfFirst { it is NovelFeedItem && it.novel.id == 8L }
        assertEquals(anchorIdx - 1, dividerIdx)
        val divider = plan.items[dividerIdx] as FollowingUnreadDividerItem
        assertEquals(2, divider.unreadCount)
        assertTrue(divider.exactMatch)

        assertEquals(setOf(7L), plan.dimmedNovelIds)
    }

    @Test
    fun fallsBackToTimestampBoundaryWhenAnchorDeleted() {
        val today = LocalDate.of(2026, 12, 23)
        val items = listOf(
            novelItem(10, "2026-12-23T12:00:00Z"),
            novelItem(9, "2026-12-22T18:00:00Z"),
            novelItem(7, "2026-12-21T10:00:00Z"),
        )
        val anchorMs = parseNovelCreateDateMs("2026-12-22T15:00:00Z")
        val plan = buildFollowingDisplayPlan(
            visibleItems = items,
            anchorId = 8L,
            anchorTimeMs = anchorMs,
            today = today,
            zoneId = ZoneOffset.UTC,
        )

        val divider = plan.items.filterIsInstance<FollowingUnreadDividerItem>().single()
        assertEquals(2, divider.unreadCount)
        assertEquals(false, divider.exactMatch)
        assertEquals(setOf(7L), plan.dimmedNovelIds)
    }

    @Test
    fun crossedTimestampBoundaryStopsEarlyWhenMarginPassed() {
        val anchorMs = parseNovelCreateDateMs("2026-12-22T15:00:00Z")!!
        val stillNewer = listOf(
            novelItem(10, "2026-12-23T12:00:00Z"),
            novelItem(9, "2026-12-22T14:00:00Z"),
        )
        assertNull(findCrossedTimestampBoundary(stillNewer, anchorMs))

        val crossed = stillNewer + novelItem(7, "2026-12-22T10:00:00Z")
        val boundary = findCrossedTimestampBoundary(crossed, anchorMs)
        assertNotNull(boundary)
        assertEquals(9L, boundary?.id)
    }

    @Test
    fun computeSkippedUnreadCountCountsCardsBetweenAnchorAndTarget() {
        val items = listOf(
            novelItem(10, "2026-12-23T12:00:00Z"),
            novelItem(9, "2026-12-23T11:00:00Z"),
            novelItem(8, "2026-12-23T10:00:00Z"),
            novelItem(7, "2026-12-23T09:00:00Z"),
        )
        assertEquals(3, computeSkippedUnreadCount(prevId = 7L, tappedId = 10L, items = items))
        assertNull(computeSkippedUnreadCount(prevId = 10L, tappedId = 7L, items = items))
        assertNull(computeSkippedUnreadCount(prevId = 999L, tappedId = 10L, items = items))
    }
}
