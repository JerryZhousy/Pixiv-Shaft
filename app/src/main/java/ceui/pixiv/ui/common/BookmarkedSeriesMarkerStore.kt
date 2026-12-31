package ceui.pixiv.ui.common

import android.content.Context
import androidx.room.InvalidationTracker
import ceui.lisa.database.AppDatabase
import ceui.loxia.Novel
import ceui.pixiv.db.mirror.BookmarkMirrorDao
import ceui.pixiv.db.mirror.MirroredSeriesWork
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.session.SessionManager
import dagger.Lazy
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 关注动态小说列表「同系列已收藏」标记的状态解析与刷新中枢。
 *
 * - 数据来源：本地小说收藏镜像表（`bookmark_mirror_table` 公开+悄悄两架），只投影
 *   `(seriesId, targetId)` 并走 `(shelfKey, seriesId)` 复合索引；零额外网络请求、零表结构迁移。
 * - 绑定热路径**零 IO**：快照只在后台 IO 线程预热，并在 Room 表失效通知到达时异步刷新，
 *   刷新完成后递增 [revision] 通知活跃列表用局部 payload 重绘胶囊。
 */
@Singleton
class BookmarkedSeriesMarkerStore internal constructor(
    private val isMirrorEnabled: () -> Boolean,
    private val currentUidProvider: () -> Long,
    private val loadSeriesWorks: (Long) -> Collection<MirroredSeriesWork>,
    private val registerMirrorObserver: ((onInvalidated: () -> Unit) -> Unit)? = null,
    private val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, t -> Timber.tag(TAG).w(t, "系列收藏标记中枢后台任务异常") },
    ),
) {

    @Inject
    constructor(
        databaseLazy: Lazy<AppDatabase>,
        mirrorDaoLazy: Lazy<BookmarkMirrorDao>,
        settingsProvider: SettingsProvider,
        sessionManager: SessionManager,
    ) : this(
        isMirrorEnabled = { settingsProvider.current()?.isBookmarkMirrorEnabled == true },
        currentUidProvider = {
            try {
                sessionManager.loggedInUid
            } catch (_: Throwable) {
                0L
            }
        },
        loadSeriesWorks = { uid -> mirrorDaoLazy.get().allMirroredNovelSeriesWorks(uid) },
        registerMirrorObserver = { onInvalidated ->
            databaseLazy.get().invalidationTracker.addObserver(
                object : InvalidationTracker.Observer("bookmark_mirror_table") {
                    override fun onInvalidated(tables: Set<String>) = onInvalidated()
                },
            )
        },
    )

    private data class MirrorSnapshot(
        val ownerUid: Long,
        val novelIdsBySeries: Map<Long, Set<Long>>,
    )

    private val observerRegistered = AtomicBoolean(false)
    private val refreshRunning = AtomicBoolean(false)
    private val refreshPending = AtomicBoolean(false)

    @Volatile
    private var snapshot: MirrorSnapshot? = null

    private val revisionCounter = AtomicLong(0L)
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    /** 幂等启动：注册 Room 表监听并在后台异步预热当前账号的系列收藏索引。 */
    fun ensureStarted() {
        val uid = currentUidProvider()
        if (uid <= 0L || !isMirrorEnabled()) return
        ensureMirrorObserver()
        if (snapshot?.ownerUid != uid) {
            scheduleRefresh(uid)
        }
    }

    /**
     * 返回 [novel] 所属系列中「除本篇外」已收藏的作品数量。纯内存 O(1)，零 IO。
     * 不属于任何系列、镜像未启用/未就绪、或仅本篇自身被收藏时返回 0。
     */
    fun bookmarkedOtherCount(novel: Novel?): Int {
        if (novel == null || !isMirrorEnabled()) return 0
        val seriesId = novel.series?.id?.takeIf { it > 0L } ?: return 0
        val uid = currentUidProvider()
        if (uid <= 0L) return 0
        val current = snapshot
        if (current == null || current.ownerUid != uid) {
            ensureMirrorObserver()
            scheduleRefresh(uid)
            return 0
        }
        val bookmarkedIds = current.novelIdsBySeries[seriesId] ?: return 0
        var count = bookmarkedIds.size
        if (novel.id in bookmarkedIds) count--
        return count.coerceAtLeast(0)
    }

    private fun ensureMirrorObserver() {
        if (registerMirrorObserver == null || !isMirrorEnabled()) return
        if (observerRegistered.compareAndSet(false, true)) {
            scope.launch {
                try {
                    registerMirrorObserver.invoke {
                        val uid = currentUidProvider()
                        if (uid > 0L) scheduleRefresh(uid)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    observerRegistered.set(false)
                    Timber.tag(TAG).w(t, "注册系列收藏镜像监听失败")
                }
            }
        }
    }

    private fun scheduleRefresh(uid: Long) {
        if (uid <= 0L || !isMirrorEnabled()) return
        refreshPending.set(true)
        if (!refreshRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                while (refreshPending.getAndSet(false)) {
                    val activeUid = currentUidProvider()
                    if (activeUid <= 0L || !isMirrorEnabled()) break
                    val grouped = HashMap<Long, MutableSet<Long>>()
                    for (work in loadSeriesWorks(activeUid)) {
                        if (work.seriesId <= 0L || work.targetId <= 0L) continue
                        grouped.getOrPut(work.seriesId) { HashSet() }.add(work.targetId)
                    }
                    val frozen = grouped.mapValues { (_, ids) -> ids.toSet() }
                    val prev = snapshot
                    val changed = prev == null || prev.ownerUid != activeUid || prev.novelIdsBySeries != frozen
                    snapshot = MirrorSnapshot(activeUid, frozen)
                    if (changed) {
                        _revision.value = revisionCounter.incrementAndGet()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag(TAG).w(t, "异步刷新系列收藏镜像快照失败")
            } finally {
                refreshRunning.set(false)
                val activeUid = currentUidProvider()
                if (refreshPending.get() && activeUid > 0L && isMirrorEnabled()) {
                    scheduleRefresh(activeUid)
                }
            }
        }
    }

    private companion object {
        const val TAG = "BookmarkedSeriesMarker"
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface BookmarkedSeriesMarkerEntryPoint {
    fun bookmarkedSeriesMarkerStore(): BookmarkedSeriesMarkerStore
}

internal fun Context.bookmarkedSeriesMarkerStoreOrNull(): BookmarkedSeriesMarkerStore? = runCatching {
    EntryPointAccessors.fromApplication(
        applicationContext,
        BookmarkedSeriesMarkerEntryPoint::class.java,
    ).bookmarkedSeriesMarkerStore()
}.getOrNull()
