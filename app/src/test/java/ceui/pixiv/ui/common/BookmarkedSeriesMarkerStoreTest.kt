package ceui.pixiv.ui.common

import ceui.loxia.Novel
import ceui.loxia.Series
import ceui.pixiv.db.mirror.MirroredSeriesWork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BookmarkedSeriesMarkerStore] 的系列判定、排除本篇、开关闸门、镜像刷新与切号隔离测试。
 */
class BookmarkedSeriesMarkerStoreTest {

    private fun novel(id: Long, seriesId: Long?): Novel =
        Novel(
            id = id,
            series = seriesId?.let { Series(id = it, title = "Series $it") },
        )

    @Test
    fun `无系列或镜像关闭时恒返回 0`() {
        var mirrorEnabled = false
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = BookmarkedSeriesMarkerStore(
                isMirrorEnabled = { mirrorEnabled },
                currentUidProvider = { 100L },
                loadSeriesWorks = { listOf(MirroredSeriesWork(seriesId = 10L, targetId = 1L)) },
                scope = scope,
            )

            assertEquals(0, store.bookmarkedOtherCount(novel(id = 2L, seriesId = 10L)))

            mirrorEnabled = true
            store.ensureStarted()
            assertEquals(0, store.bookmarkedOtherCount(null))
            assertEquals(0, store.bookmarkedOtherCount(novel(id = 2L, seriesId = null)))
            assertEquals(0, store.bookmarkedOtherCount(novel(id = 2L, seriesId = 0L)))
            assertEquals(1, store.bookmarkedOtherCount(novel(id = 2L, seriesId = 10L)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `统计同系列其他已收藏作品并排除本篇自身`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = BookmarkedSeriesMarkerStore(
                isMirrorEnabled = { true },
                currentUidProvider = { 100L },
                loadSeriesWorks = {
                    listOf(
                        MirroredSeriesWork(seriesId = 10L, targetId = 1L),
                        MirroredSeriesWork(seriesId = 10L, targetId = 2L),
                        MirroredSeriesWork(seriesId = 10L, targetId = 2L), // 公开/悄悄重复去重
                        MirroredSeriesWork(seriesId = 20L, targetId = 5L),
                    )
                },
                scope = scope,
            )
            store.ensureStarted()

            assertEquals(2, store.bookmarkedOtherCount(novel(id = 3L, seriesId = 10L)))
            assertEquals(1, store.bookmarkedOtherCount(novel(id = 1L, seriesId = 10L)))
            assertEquals(0, store.bookmarkedOtherCount(novel(id = 5L, seriesId = 20L)))
            assertEquals(1, store.bookmarkedOtherCount(novel(id = 6L, seriesId = 20L)))
            assertEquals(0, store.bookmarkedOtherCount(novel(id = 9L, seriesId = 30L)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `切换账号隔离旧快照且表失效通知触发刷新递增 revision`() {
        var uid = 100L
        var onInvalidated: (() -> Unit)? = null
        val worksByUid = mutableMapOf(
            100L to listOf(MirroredSeriesWork(seriesId = 10L, targetId = 1L)),
            200L to listOf(MirroredSeriesWork(seriesId = 20L, targetId = 2L)),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = BookmarkedSeriesMarkerStore(
                isMirrorEnabled = { true },
                currentUidProvider = { uid },
                loadSeriesWorks = { worksByUid[it].orEmpty() },
                registerMirrorObserver = { callback -> onInvalidated = callback },
                scope = scope,
            )
            store.ensureStarted()
            val rev1 = store.revision.value
            assertTrue(rev1 > 0L)
            assertEquals(1, store.bookmarkedOtherCount(novel(id = 99L, seriesId = 10L)))

            // 模拟 Room 写入新收藏并触发失效通知
            worksByUid[100L] = listOf(
                MirroredSeriesWork(seriesId = 10L, targetId = 1L),
                MirroredSeriesWork(seriesId = 10L, targetId = 3L),
            )
            onInvalidated?.invoke()
            val rev2 = store.revision.value
            assertTrue(rev2 > rev1)
            assertEquals(2, store.bookmarkedOtherCount(novel(id = 99L, seriesId = 10L)))

            // 切到账号 200：旧账号系列 10 失效，加载新账号系列 20
            uid = 200L
            assertEquals(0, store.bookmarkedOtherCount(novel(id = 99L, seriesId = 10L)))
            assertEquals(1, store.bookmarkedOtherCount(novel(id = 99L, seriesId = 20L)))
        } finally {
            scope.cancel()
        }
    }
}
