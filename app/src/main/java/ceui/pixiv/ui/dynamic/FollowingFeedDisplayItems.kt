package ceui.pixiv.ui.dynamic

import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.ui.common.NovelFeedItem
import ceui.pixiv.ui.common.parseNovelCreateDateMs
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

internal data class FollowingDateHeaderItem(
    val dateKey: String,
    val label: String,
    val count: Int,
) : FeedItem {
    override val feedKey: Any get() = "following_date:$dateKey"
}

internal data class FollowingUnreadDividerItem(
    val unreadCount: Int,
    val exactMatch: Boolean,
) : FeedItem {
    override val feedKey: Any get() = "following_unread_divider"
}

internal data class FollowingDisplayPlan(
    val items: List<FeedItem>,
    val dimmedNovelIds: Set<Long>,
)

/**
 * 为「关注作者新作」列表构建展示条目：
 * - 按本地自然日插入轻分组标题（今天 / 昨天 / M月d日 周X · N 篇）；
 * - 在上次点击锚点（或已删除/隐藏时的时间边界）正上方插入未读分界线；
 * - 同步返回位于锚点以下的已读/旧作 ID 集合，保证分界线与卡片弱化口径 100% 一致。
 */
internal fun buildFollowingDisplayPlan(
    visibleItems: List<FeedItem>,
    anchorId: Long?,
    anchorTimeMs: Long?,
    today: LocalDate = LocalDate.now(),
    zoneId: ZoneId = ZoneId.systemDefault(),
    todayLabel: String = "今天",
    yesterdayLabel: String = "昨天",
): FollowingDisplayPlan {
    if (visibleItems.isEmpty()) {
        return FollowingDisplayPlan(visibleItems, emptySet())
    }

    val anchorIdx = if (anchorId != null && anchorId > 0L) {
        visibleItems.indexOfFirst { it is NovelFeedItem && it.novel.id == anchorId }
    } else {
        -1
    }

    var boundaryIdx = -1
    var exactMatch = false
    if (anchorIdx >= 0) {
        boundaryIdx = anchorIdx
        exactMatch = true
    } else if (anchorTimeMs != null && anchorTimeMs > 0L) {
        val candidate = visibleItems.indexOfFirst { item ->
            if (item !is NovelFeedItem) return@indexOfFirst false
            val ms = parseNovelCreateDateMs(item.novel.create_date)
            ms != null && ms <= anchorTimeMs
        }
        if (candidate >= 0) {
            boundaryIdx = candidate
            exactMatch = false
        }
    }

    val unreadCount = if (boundaryIdx >= 0) {
        visibleItems.subList(0, boundaryIdx).count { it is NovelFeedItem }
    } else {
        0
    }

    val dimmedIds = HashSet<Long>()
    if (boundaryIdx >= 0) {
        val dimStart = if (exactMatch) boundaryIdx + 1 else boundaryIdx
        for (i in dimStart until visibleItems.size) {
            val item = visibleItems[i]
            if (item is NovelFeedItem && item.novel.id != anchorId) {
                dimmedIds.add(item.novel.id)
            }
        }
    }

    val dateCounts = LinkedHashMap<LocalDate, Int>()
    val itemDates = arrayOfNulls<LocalDate>(visibleItems.size)
    for (i in visibleItems.indices) {
        val novel = (visibleItems[i] as? NovelFeedItem)?.novel ?: continue
        val date = parseLocalPublishDate(novel.create_date, zoneId) ?: continue
        itemDates[i] = date
        dateCounts[date] = (dateCounts[date] ?: 0) + 1
    }

    val out = ArrayList<FeedItem>(visibleItems.size + dateCounts.size + if (boundaryIdx >= 0) 1 else 0)
    var lastDate: LocalDate? = null
    for (i in visibleItems.indices) {
        val date = itemDates[i]
        if (date != null && date != lastDate) {
            lastDate = date
            out.add(
                FollowingDateHeaderItem(
                    dateKey = date.toString(),
                    label = formatFollowingDateLabel(date, today, todayLabel, yesterdayLabel),
                    count = dateCounts[date] ?: 1,
                ),
            )
        }
        if (i == boundaryIdx) {
            out.add(FollowingUnreadDividerItem(unreadCount = unreadCount, exactMatch = exactMatch))
        }
        out.add(visibleItems[i])
    }

    return FollowingDisplayPlan(items = out, dimmedNovelIds = dimmedIds)
}

internal fun parseLocalPublishDate(createDate: String?, zoneId: ZoneId = ZoneId.systemDefault()): LocalDate? {
    if (createDate.isNullOrBlank()) return null
    return runCatching {
        OffsetDateTime.parse(createDate).atZoneSameInstant(zoneId).toLocalDate()
    }.getOrNull()
}

internal fun formatFollowingDateLabel(
    date: LocalDate,
    today: LocalDate,
    todayLabel: String = "今天",
    yesterdayLabel: String = "昨天",
): String = when (date) {
    today -> todayLabel
    today.minusDays(1) -> yesterdayLabel
    else -> {
        val weekday = when (date.dayOfWeek) {
            DayOfWeek.MONDAY -> "周一"
            DayOfWeek.TUESDAY -> "周二"
            DayOfWeek.WEDNESDAY -> "周三"
            DayOfWeek.THURSDAY -> "周四"
            DayOfWeek.FRIDAY -> "周五"
            DayOfWeek.SATURDAY -> "周六"
            DayOfWeek.SUNDAY -> "周日"
        }
        if (date.year == today.year) {
            "${date.monthValue}月${date.dayOfMonth}日 $weekday"
        } else {
            "${date.year}年${date.monthValue}月${date.dayOfMonth}日 $weekday"
        }
    }
}
