package ceui.pixiv.pnr

import android.app.Application
import android.content.Context
import androidx.annotation.VisibleForTesting
import ceui.loxia.Novel
import dagger.hilt.android.EntryPointAccessors
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class PnrImpressionItem(
    val novelId: Long,
    val source: String = "",
    val novel: Novel? = null,
)

/**
 * 手机端推荐器本地持久化仓库薄门面：
 * 实际状态与持久化由 Hilt `@Singleton` 子 Store 承载（[PnrWeightsStore]、[PnrFeedbackQueue]、
 * [PnrMarksStore]、[PnrConsumptionStore]、[PnrCandidatePoolStore]），经 [PnrStoreEntryPoint]
 * 获取单例，非 Hilt 测试/纯 JVM 上下文自动回退至单一内存兜底图，避免跨调用方产生双份可变状态。
 */
object PnrStore {

    private const val MAX_IMPRESSION_BATCH = 30
    private const val MAX_LEGACY_IMPRESSION_BATCH = 500

    private class StoreGraph(
        val io: PnrStoreIo,
        val weights: PnrWeightsStore,
        val queue: PnrFeedbackQueue,
        val marks: PnrMarksStore,
        val consumption: PnrConsumptionStore,
        val pool: PnrCandidatePoolStore,
    ) {
        fun resetMemoryCacheForTests() {
            synchronized(io.lock) {
                weights.resetMemoryCacheForTests()
                marks.resetMemoryCacheForTests()
                consumption.resetMemoryCacheForTests()
                pool.resetMemoryCacheForTests()
            }
        }
    }

    private val graphLock = Any()

    @Volatile
    private var boundGraph: StoreGraph? = null

    @Volatile
    private var boundAppRef: WeakReference<Application>? = null

    private val fallbackGraph: StoreGraph by lazy {
        val io = PnrStoreIo()
        val weights = PnrWeightsStore(io)
        val queue = PnrFeedbackQueue(io)
        val marks = PnrMarksStore(io, weights, queue)
        val consumption = PnrConsumptionStore(io, marks)
        val pool = PnrCandidatePoolStore(io, marks, consumption)
        StoreGraph(io, weights, queue, marks, consumption, pool)
    }

    private val marksRevisionCounter = AtomicInteger()
    private val _marksRevision = MutableStateFlow(0)

    val marksRevision: Int
        get() = marksRevisionCounter.get()

    val marksRevisionFlow: StateFlow<Int> = _marksRevision.asStateFlow()

    internal fun syncMarksRevision(value: Int) {
        val next = marksRevisionCounter.accumulateAndGet(value, ::maxOf)
        _marksRevision.value = next
    }

    private fun graph(context: Context): StoreGraph {
        val app = context.applicationContext as? Application
        val existing = boundGraph
        if (existing != null && app != null && boundAppRef?.get() === app) {
            return existing
        }
        synchronized(graphLock) {
            val recheck = boundGraph
            if (recheck != null && app != null && boundAppRef?.get() === app) {
                return recheck
            }
            if (app != null) {
                val resolved = runCatching {
                    val ep = EntryPointAccessors.fromApplication(app, PnrStoreEntryPoint::class.java)
                    StoreGraph(
                        io = ep.io(),
                        weights = ep.weightsStore(),
                        queue = ep.feedbackQueue(),
                        marks = ep.marksStore(),
                        consumption = ep.consumptionStore(),
                        pool = ep.candidatePoolStore(),
                    )
                }.getOrNull()
                if (resolved != null) {
                    boundGraph = resolved
                    boundAppRef = WeakReference(app)
                    return resolved
                }
            }
            return fallbackGraph
        }
    }

    fun getWeights(context: Context): PnrWeights? = graph(context).weights.getWeights(context)

    fun saveWeights(context: Context, rawJson: String): PnrWeights {
        val g = graph(context)
        return g.weights.saveWeights(context, rawJson) { ctx ->
            // 新 weights.json 成为权威屏蔽基线，清理旧的远端增量快照（后续 reconcileRemoteState 会按需重写）
            g.marks.clearRemoteBlockedLocked(ctx)
        }
    }

    fun pendingCount(context: Context): Int = graph(context).queue.pendingCount(context)

    fun readPendingOps(context: Context): List<JSONObject> = graph(context).queue.readPendingOps(context)

    fun removeOpsByIds(context: Context, doneIds: Set<String>) {
        val g = graph(context)
        g.queue.removeOpsByIds(context, doneIds) { ctx, remaining ->
            g.marks.rebuildPendingTagBlocksLocked(ctx, remaining)
        }
    }

    fun enqueueFeedback(
        context: Context,
        novel: Novel,
        verdict: String,
        source: String = "recommended_recent",
    ) {
        val g = graph(context)
        val now = System.currentTimeMillis()
        synchronized(g.io.lock) {
            val marks = g.marks.loadMarksLocked(context)
            val hist = g.marks.loadMarkHistoryLocked(context)
            val prevVerdict = marks[novel.id]
            val prevStatSource = hist.statSource[novel.id].orEmpty()
            val resolvedSource = g.pool.resolveSourceLocked(context, novel.id, source)

            val preservePrevSource = resolvedSource == PnrStoreIo.SOURCE_BOOKMARK &&
                prevVerdict == verdict &&
                prevStatSource.isNotEmpty()
            val nextStatSource = when {
                preservePrevSource -> prevStatSource
                resolvedSource == PnrStoreIo.SOURCE_BOOKMARK -> ""
                else -> resolvedSource
            }

            if (!preservePrevSource) {
                if (prevVerdict != null && prevStatSource.isNotEmpty()) {
                    g.pool.applyVerdictStatDeltaLocked(context, prevStatSource, prevVerdict, -1)
                }
                if (nextStatSource.isNotEmpty()) {
                    g.pool.applyVerdictStatDeltaLocked(context, nextStatSource, verdict, +1)
                }
            }

            hist.statSource.remove(novel.id)
            if (nextStatSource.isNotEmpty()) {
                hist.statSource[novel.id] = nextStatSource
            }
            g.marks.pushMarkPrevLocked(
                hist,
                novel.id,
                PnrMarksStore.MarkPrevEntry(prevVerdict, prevStatSource),
            )
            g.marks.saveMarkHistoryLocked(context, hist)

            g.marks.prevMarksInSession[novel.id] = prevVerdict
            marks[novel.id] = verdict
            g.marks.saveMarksLocked(context, marks)
            g.consumption.markConsumedLocked(context, listOf(novel.id), now)

            val op = JSONObject().apply {
                put("id", g.queue.newOpId("fb"))
                put("kind", "feedback")
                put("novel_id", novel.id)
                put("verdict", verdict)
                if (prevVerdict != null) put("prev_verdict", prevVerdict)
                put("ts", now)
                put("source", resolvedSource)
                put("novel", g.queue.novelToSyncJson(novel))
            }
            g.queue.appendOpLocked(context, op)
        }
        g.marks.bumpRevision()
    }

    /**
     * 撤回最近一次针对 [novelId] 的评价：
     * - 恢复为评价前保存的旧评价与通道统计归属（持久化，支持跨进程撤销与多条待同步评价）
     * - 从待同步队列移除最后一条该作品的 feedback 操作；若已同步则追加 undo_feedback
     * - 若恢复后既无评价也无点击/阅读进度操作，将其从已消费列表移除
     */
    fun undoFeedback(context: Context, novelId: Long): String? {
        val g = graph(context)
        val now = System.currentTimeMillis()
        val restored: String?
        synchronized(g.io.lock) {
            val marks = g.marks.loadMarksLocked(context)
            val hist = g.marks.loadMarkHistoryLocked(context)
            val curVerdict = marks[novelId]
            val curStatSource = hist.statSource.remove(novelId).orEmpty()

            val arr = g.queue.readOpsArrayLocked(context)
            var dropIdx = -1
            for (i in arr.length() - 1 downTo 0) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("kind") == "feedback" && obj.optLong("novel_id", 0L) == novelId) {
                    dropIdx = i
                    break
                }
            }
            var remainingLastFb: JSONObject? = null
            var hasClickOp = false
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                if (i == dropIdx) continue
                val obj = arr.optJSONObject(i) ?: continue
                val kind = obj.optString("kind")
                if ((kind == "click" || kind == "read_progress") &&
                    obj.optLong("novel_id", 0L) == novelId
                ) {
                    hasClickOp = true
                }
                if (kind == "feedback" && obj.optLong("novel_id", 0L) == novelId) {
                    remainingLastFb = obj
                }
                kept.put(obj)
            }

            val popped = g.marks.popMarkPrevLocked(hist, novelId)
            val prevStatSource: String
            if (popped != null) {
                restored = popped.verdict
                prevStatSource = popped.statSource
                if (hist.prevStack[novelId]?.isEmpty() != false) {
                    g.marks.prevMarksInSession.remove(novelId)
                } else {
                    g.marks.prevMarksInSession[novelId] = hist.prevStack[novelId]?.lastOrNull()?.verdict
                }
            } else if (g.marks.prevMarksInSession.containsKey(novelId)) {
                restored = g.marks.prevMarksInSession.remove(novelId)
                prevStatSource = ""
            } else if (remainingLastFb != null) {
                restored = remainingLastFb.optString("verdict").trim().takeIf { it.isNotEmpty() }
                val remSrc = remainingLastFb.optString("source").trim()
                prevStatSource = if (remSrc.isNotEmpty() && remSrc != PnrStoreIo.SOURCE_BOOKMARK) remSrc else ""
            } else {
                restored = null
                prevStatSource = ""
            }

            if (curVerdict != null && curStatSource.isNotEmpty()) {
                g.pool.applyVerdictStatDeltaLocked(context, curStatSource, curVerdict, -1)
            }
            if (restored != null && prevStatSource.isNotEmpty()) {
                g.pool.applyVerdictStatDeltaLocked(context, prevStatSource, restored, +1)
                hist.statSource[novelId] = prevStatSource
            }
            g.marks.saveMarkHistoryLocked(context, hist)

            if (restored == null) {
                marks.remove(novelId)
            } else {
                marks[novelId] = restored
            }
            g.marks.saveMarksLocked(context, marks)

            if (dropIdx >= 0) {
                g.queue.writeOpsArrayLocked(context, kept)
            } else {
                val undoOp = JSONObject().apply {
                    put("id", g.queue.newOpId("und"))
                    put("kind", "undo_feedback")
                    put("novel_id", novelId)
                    put("prev_verdict", restored.orEmpty())
                    put("ts", now)
                }
                g.queue.appendOpLocked(context, undoOp)
            }

            if (restored == null && !hasClickOp) {
                g.consumption.removeConsumedLocked(context, novelId, now)
            }
        }
        g.marks.bumpRevision()
        return restored
    }

    fun enqueueClick(
        context: Context,
        novel: Novel,
        source: String = PnrSources.RECOMMENDED,
    ) {
        val g = graph(context)
        val now = System.currentTimeMillis()
        synchronized(g.io.lock) {
            g.consumption.markConsumedLocked(context, listOf(novel.id), now)
            if (!g.consumption.tryAddClickedSessionLocked(novel.id)) return
            val resolvedSource = g.pool.resolveSourceLocked(context, novel.id, source)
            g.pool.bumpChannelStatLocked(context, resolvedSource, clicksDelta = 1)
            val op = JSONObject().apply {
                put("id", g.queue.newOpId("clk"))
                put("kind", "click")
                put("novel_id", novel.id)
                put("ts", now)
                put("source", resolvedSource)
                put("novel", g.queue.novelToSyncJson(novel))
            }
            g.queue.appendOpLocked(context, op)
        }
    }

    fun isImpressionReported(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = graph(context).consumption.isImpressionReported(context, novelId, nowMs)

    /**
     * 批量上报推荐流曝光（带可选来源与轻量元数据，省略 `caption` 并保留 `x_restrict`）：
     * - 持久化写入 `reported_impressions.json`（7 天 TTL、上限 4000 条）
     * - 按每批最多 30 条切片，同时输出 `novel_ids` 与 `items` 以兼容旧/新服务端
     */
    fun enqueueImpressionBatch(
        context: Context,
        items: List<PnrImpressionItem>,
        ts: Long = System.currentTimeMillis(),
    ) {
        if (items.isEmpty()) return
        val g = graph(context)
        val deduped = LinkedHashMap<Long, PnrImpressionItem>(items.size)
        for (item in items) {
            if (item.novelId <= 0L) continue
            val prev = deduped[item.novelId]
            if (prev == null) {
                deduped[item.novelId] = item
            } else {
                val mergedNovel = item.novel ?: prev.novel
                val mergedSource = when {
                    prev.source.isBlank() -> item.source
                    item.source.isBlank() -> prev.source
                    else -> PnrSources.pickPrimarySource(
                        PnrSources.normalize(prev.source),
                        PnrSources.normalize(item.source),
                    )
                }
                deduped[item.novelId] = PnrImpressionItem(
                    novelId = item.novelId,
                    source = mergedSource,
                    novel = mergedNovel,
                )
            }
        }
        if (deduped.isEmpty()) return
        synchronized(g.io.lock) {
            val resolvedSources = HashMap<Long, String>(deduped.size)
            val bySource = HashMap<String, Int>()
            for ((nid, item) in deduped) {
                val raw = item.source.trim()
                val src = if (raw.isNotEmpty() && raw != PnrStoreIo.SOURCE_BOOKMARK) {
                    PnrSources.normalize(raw)
                } else {
                    g.pool.getNovelSourceLocked(context, nid) ?: PnrSources.RECOMMENDED
                }
                resolvedSources[nid] = src
                bySource[src] = (bySource[src] ?: 0) + 1
            }
            g.consumption.recordReportedImpressionsLocked(context, deduped.keys, ts)
            for ((src, delta) in bySource) {
                g.pool.bumpChannelStatLocked(context, src, impressionsDelta = delta)
            }
            for (chunk in deduped.values.toList().chunked(MAX_IMPRESSION_BATCH)) {
                val idsArr = JSONArray()
                val itemsArr = JSONArray()
                for (entry in chunk) {
                    idsArr.put(entry.novelId)
                    val src = resolvedSources[entry.novelId] ?: PnrSources.RECOMMENDED
                    itemsArr.put(
                        JSONObject().apply {
                            put("novel_id", entry.novelId)
                            put("source", src)
                            if (entry.novel != null) {
                                put("novel", g.queue.novelToSyncJson(entry.novel, includeCaption = false))
                            }
                        }
                    )
                }
                val op = JSONObject().apply {
                    put("id", g.queue.newOpId("imp"))
                    put("kind", "impression")
                    put("novel_ids", idsArr)
                    put("items", itemsArr)
                    put("ts", ts)
                }
                g.queue.appendOpLocked(context, op)
            }
        }
    }

    /**
     * 兼容旧接口：批量上报推荐流真实曝光（id -> source）。
     * - 同步写入 `reported_impressions.json`、曝光队列与本地通道统计，绝不隐藏卡片或写入 `consumed`。
     */
    fun enqueueImpressions(context: Context, exposures: Map<Long, String>) {
        if (exposures.isEmpty()) return
        val g = graph(context)
        val now = System.currentTimeMillis()
        val ids = JSONArray()
        val validIds = ArrayList<Long>()
        val bySource = HashMap<String, Int>()
        var count = 0
        for ((id, rawSrc) in exposures) {
            if (id <= 0L) continue
            if (count >= MAX_LEGACY_IMPRESSION_BATCH) break
            ids.put(id)
            validIds.add(id)
            val normSrc = PnrSources.normalize(rawSrc)
            bySource[normSrc] = (bySource[normSrc] ?: 0) + 1
            count++
        }
        if (count == 0) return
        synchronized(g.io.lock) {
            g.consumption.recordReportedImpressionsLocked(context, validIds, now)
            for ((src, delta) in bySource) {
                g.pool.bumpChannelStatLocked(context, src, impressionsDelta = delta)
            }
            val op = JSONObject().apply {
                put("id", g.queue.newOpId("imp"))
                put("kind", "impression")
                put("novel_ids", ids)
                put("ts", now)
            }
            g.queue.appendOpLocked(context, op)
        }
    }

    /** 上报阅读进度（0f..1f），按会话内最高进度去重，忽略 <=0 的跳出噪声，仅在首次或显著推进/跨过读完阈值时入队。 */
    fun enqueueReadProgress(
        context: Context,
        novel: Novel,
        progress: Float,
        source: String = PnrSources.RECOMMENDED,
    ) {
        if (novel.id <= 0L || !progress.isFinite()) return
        val clamped = progress.coerceIn(0f, 1f)
        if (clamped <= 0f) return
        val g = graph(context)
        val now = System.currentTimeMillis()
        synchronized(g.io.lock) {
            if (!g.consumption.shouldRecordProgressLocked(novel.id, clamped)) return
            g.consumption.markClickedSessionLocked(novel.id)
            g.consumption.markConsumedLocked(context, listOf(novel.id), now)
            val resolvedSource = g.pool.resolveSourceLocked(context, novel.id, source)
            val op = JSONObject().apply {
                put("id", g.queue.newOpId("prg"))
                put("kind", "read_progress")
                put("novel_id", novel.id)
                put("progress", (clamped * 1000f).toInt() / 1000.0)
                put("ts", now)
                put("source", resolvedSource)
                put("novel", g.queue.novelToSyncJson(novel))
            }
            g.queue.appendOpLocked(context, op)
        }
    }

    fun enqueueTagBlock(
        context: Context,
        add: List<String> = emptyList(),
        remove: List<String> = emptyList(),
    ) = graph(context).marks.enqueueTagBlock(context, add, remove)

    fun pendingRemovedBlockedTags(context: Context): Set<String> =
        graph(context).marks.pendingRemovedBlockedTags(context)

    fun effectiveBlockedTags(context: Context, weights: PnrWeights? = getWeights(context)): List<String> =
        graph(context).marks.effectiveBlockedTags(context, weights)

    /**
     * 双向状态对账：将电脑端显式评价、近期已标注（含收藏/打分/老化）ID 与权威屏蔽规则同步回本机，
     * 全程在锁内原子执行，并保护存在未同步反馈（`pendingFbIds`）的本地作品不被误删或覆盖。
     */
    fun reconcileRemoteState(
        context: Context,
        remoteMarks: Map<Long, String>,
        remoteLabeledIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
        remoteBlockedTags: List<String>? = null,
    ): Int {
        val g = graph(context)
        var prunedFromPool = 0
        val marksChanged: Boolean
        var blockedChanged = false
        synchronized(g.io.lock) {
            val pending = g.queue.readOpsArrayLocked(context)
            val pendingFbIds = HashSet<Long>()
            for (i in 0 until pending.length()) {
                val obj = pending.optJSONObject(i) ?: continue
                val kind = obj.optString("kind")
                if (kind == "feedback" || kind == "undo_feedback") {
                    val nid = obj.optLong("novel_id", 0L)
                    if (nid > 0L) pendingFbIds.add(nid)
                }
            }
            val marks = g.marks.loadMarksLocked(context)
            var mDirty = false
            for ((nid, verdict) in remoteMarks) {
                if (nid <= 0L || nid in pendingFbIds) continue
                if (marks[nid] != verdict) {
                    marks[nid] = verdict
                    mDirty = true
                }
            }
            if (mDirty) g.marks.saveMarksLocked(context, marks)
            marksChanged = mDirty

            if (remoteBlockedTags != null) {
                blockedChanged = g.marks.updateRemoteBlockedLocked(context, remoteBlockedTags)
            }

            if (remoteLabeledIds.isNotEmpty()) {
                val dropSet = remoteLabeledIds.filterTo(HashSet()) { it > 0L && it !in pendingFbIds }
                if (dropSet.isNotEmpty()) {
                    g.consumption.markConsumedLocked(context, dropSet, nowMs)
                    val pool = g.pool.loadCandidatePoolLocked(context, nowMs)
                    if (pool.isNotEmpty()) {
                        val kept = pool.filter { it.novel.id !in dropSet }
                        prunedFromPool = pool.size - kept.size
                        if (prunedFromPool > 0) {
                            g.pool.saveCandidatePoolLocked(context, kept, nowMs)
                        }
                    }
                }
            }
        }
        if (marksChanged || blockedChanged) {
            g.marks.bumpRevision()
        }
        return prunedFromPool
    }

    fun getMark(context: Context, novelId: Long): String? = graph(context).marks.getMark(context, novelId)

    fun isHiddenByFeedback(context: Context, novelId: Long): Boolean =
        graph(context).marks.isHiddenByFeedback(context, novelId)

    fun extraBlockedTags(context: Context): Set<String> = graph(context).marks.extraBlockedTags(context)

    fun markConsumed(
        context: Context,
        novelIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) = graph(context).consumption.markConsumed(context, novelIds, nowMs)

    fun isOpenedOrRated(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = graph(context).consumption.isOpenedOrRated(context, novelId, nowMs)

    fun isConsumed(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = graph(context).consumption.isConsumed(context, novelId, nowMs)

    fun shouldFilterByReadOrOpenedOrRated(
        context: Context,
        novel: Novel,
        keepLastClickedId: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = graph(context).consumption.shouldFilterByReadOrOpenedOrRated(
        context,
        novel,
        keepLastClickedId,
        nowMs
    )

    fun shouldFilterInTasteFeed(
        context: Context,
        novel: Novel,
        keepLastClickedId: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = graph(context).consumption.shouldFilterInTasteFeed(
        context,
        novel,
        keepLastClickedId,
        nowMs
    )

    fun setLastClickedNovelId(
        context: Context,
        pageKey: String,
        novelId: Long,
        createDateMs: Long? = null,
    ) = graph(context).consumption.setLastClickedNovelId(context, pageKey, novelId, createDateMs)

    fun getLastClickedNovelId(context: Context, pageKey: String): Long? =
        graph(context).consumption.getLastClickedNovelId(context, pageKey)

    fun getLastClickedNovelTimeMs(context: Context, pageKey: String): Long? =
        graph(context).consumption.getLastClickedNovelTimeMs(context, pageKey)

    fun clearLastClickedNovel(context: Context, pageKey: String) =
        graph(context).consumption.clearLastClickedNovel(context, pageKey)

    fun consumedCount(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = graph(context).consumption.consumedCount(context, nowMs)

    fun saveFeedCache(
        context: Context,
        novels: List<Novel>,
        nowMs: Long = System.currentTimeMillis(),
    ) = graph(context).pool.saveFeedCache(context, novels, nowMs)

    fun loadFeedCache(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Novel> = graph(context).pool.loadFeedCache(context, nowMs)

    fun feedCacheCount(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = graph(context).pool.feedCacheCount(context, nowMs)

    fun saveCandidatePool(
        context: Context,
        entries: List<PnrCandidateEntry>,
        nowMs: Long = System.currentTimeMillis(),
    ) = graph(context).pool.saveCandidatePool(context, entries, nowMs)

    fun loadCandidatePool(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PnrCandidateEntry> = graph(context).pool.loadCandidatePool(context, nowMs)

    fun mergeCandidates(
        context: Context,
        incoming: List<PnrCandidateEntry>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = graph(context).pool.mergeCandidates(context, incoming, nowMs)

    fun readCandidateExcludeIds(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Long> = graph(context).pool.readCandidateExcludeIds(context, nowMs)

    internal fun evictCandidatePool(
        entries: List<PnrCandidateEntry>,
        limit: Int = 600,
    ): List<PnrCandidateEntry> = fallbackGraph.pool.evictCandidatePool(entries, limit)

    fun loadChannelStats(context: Context): Map<String, PnrChannelStat> =
        graph(context).pool.loadChannelStats(context)

    fun recordNovelSources(context: Context, entries: Map<Long, String>) =
        graph(context).pool.recordNovelSources(context, entries)

    fun getNovelSource(context: Context, novelId: Long): String? =
        graph(context).pool.getNovelSource(context, novelId)

    fun loadSourceState(context: Context): PnrSourceState =
        graph(context).pool.loadSourceState(context)

    fun saveSourceState(context: Context, state: PnrSourceState) =
        graph(context).pool.saveSourceState(context, state)

    fun clearFeedAndConsumedCache(context: Context) {
        val g = graph(context)
        synchronized(g.io.lock) {
            g.marks.prevMarksInSession.clear()
            g.consumption.clearConsumedLocked(context)
            g.pool.clearPoolAndSourceStateLocked(context)
        }
    }

    @VisibleForTesting
    internal fun resetMemoryCacheForTests() {
        synchronized(graphLock) {
            boundGraph?.resetMemoryCacheForTests()
            boundGraph = null
            boundAppRef = null
        }
        fallbackGraph.resetMemoryCacheForTests()
    }

    fun novelToSyncJson(novel: Novel): JSONObject = fallbackGraph.queue.novelToSyncJson(novel)

    fun novelToPnrInput(novel: Novel): PnrNovelInput = fallbackGraph.queue.novelToPnrInput(novel)
}
