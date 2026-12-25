package ceui.pixiv.pnr

import android.content.Context
import androidx.annotation.VisibleForTesting
import ceui.loxia.Novel
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 手机端推荐器本地持久化仓库：
 * - `weights.json`：电脑端训练导出的轻量化模型权重（带内存缓存）
 * - `pending_ops.json`：离线打分 / 点击阅读 / 屏蔽标签 / 稍后再看的操作队列（幂等回传电脑重训）
 * - `local_marks.json`：本机已打分作品映射（即时隐藏 👎/🚫 或展示当前评价）
 * - `local_blocked_tags.json`：本机新增待同步的屏蔽标签
 * - `feed_cache.json`：已抓取并打分排序、尚未被读过/点开/评价的口味推荐缓存列表
 * - `consumed_novels.json`：已点开 / 已读 / 已评价的作品 ID 记录（带时间窗淘汰）
 */
object PnrStore {

    private const val DIR_NAME = "pnr"
    private const val FILE_WEIGHTS = "weights.json"
    private const val FILE_OPS = "pending_ops.json"
    private const val FILE_MARKS = "local_marks.json"
    private const val FILE_BLOCKED = "local_blocked_tags.json"
    private const val FILE_FEED_CACHE = "feed_cache.json"
    private const val FILE_CANDIDATE_POOL = "candidate_pool.json"
    private const val FILE_SOURCE_STATE = "source_state.json"
    private const val FILE_NOVEL_SOURCES = "novel_sources.json"
    private const val FILE_CHANNEL_STATS = "channel_stats.json"
    private const val FILE_CONSUMED = "consumed_novels.json"
    private const val FILE_SCROLLED_PAST = "scrolled_novels.json"
    private const val FILE_LAST_CLICKED = "last_clicked_by_page.json"
    private const val FILE_LAST_CLICKED_TIME = "last_clicked_time_by_page.json"
    private const val MAX_QUEUED_OPS = 2000
    private const val MAX_CACHED_FEED = 600
    private const val MAX_NOVEL_SOURCES = 4000
    private const val MAX_CONSUMED_IDS = 3000
    private const val MAX_LAST_CLICKED_PAGES = 100
    private const val FEED_CACHE_MAX_AGE_MS = 14L * 24L * 60L * 60L * 1000L
    private const val CONSUMED_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L

    private val lock = Any()
    private val feedGson: Gson by lazy { Gson() }

    @Volatile
    private var cachedWeights: PnrWeights? = null

    @Volatile
    private var cachedWeightsLoaded = false

    @Volatile
    private var cachedMarks: MutableMap<Long, String>? = null

    @Volatile
    private var cachedBlockedTags: MutableSet<String>? = null

    @Volatile
    private var cachedUnblockedTags: MutableSet<String>? = null

    @Volatile
    private var cachedConsumed: MutableMap<Long, Long>? = null

    @Volatile
    private var legacyScrolledCleared = false

    @Volatile
    private var cachedLastClicked: MutableMap<String, Long>? = null
    private var cachedLastClickedTime: MutableMap<String, Long>? = null

    @Volatile
    private var cachedNovelSources: MutableMap<Long, String>? = null

    @Volatile
    private var cachedChannelStats: MutableMap<String, PnrChannelStat>? = null

    private val prevMarksInSession = HashMap<Long, String?>()
    private val clickedInSession = HashSet<Long>()
    private val reportedProgressInSession = HashMap<Long, Float>()

    private val marksRevisionCounter = AtomicInteger()
    private val _marksRevision = MutableStateFlow(0)

    val marksRevision: Int
        get() = marksRevisionCounter.get()

    val marksRevisionFlow: StateFlow<Int> = _marksRevision.asStateFlow()

    private fun dir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

    private fun atomicWrite(target: File, text: String) {
        val parent = target.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun getWeights(context: Context): PnrWeights? {
        if (cachedWeightsLoaded) return cachedWeights
        synchronized(lock) {
            if (cachedWeightsLoaded) return cachedWeights
            val f = File(dir(context), FILE_WEIGHTS)
            cachedWeights = if (f.isFile) {
                runCatching { PnrWeights.fromJson(f.readText(Charsets.UTF_8)) }
                    .onFailure { Timber.w(it, "PNR load weights failed") }
                    .getOrNull()
            } else {
                null
            }
            cachedWeightsLoaded = true
            return cachedWeights
        }
    }

    fun saveWeights(context: Context, rawJson: String): PnrWeights {
        val parsed = PnrWeights.fromJson(rawJson)
        synchronized(lock) {
            atomicWrite(File(dir(context), FILE_WEIGHTS), rawJson)
            cachedWeights = parsed
            cachedWeightsLoaded = true
        }
        return parsed
    }

    fun pendingCount(context: Context): Int = synchronized(lock) {
        readOpsArray(context).length()
    }

    fun readPendingOps(context: Context): List<JSONObject> = synchronized(lock) {
        val arr = readOpsArray(context)
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(it) }
        }
        out
    }

    fun removeOpsByIds(context: Context, doneIds: Set<String>) {
        if (doneIds.isEmpty()) return
        synchronized(lock) {
            val arr = readOpsArray(context)
            val kept = JSONArray()
            var removedTagBlock = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") !in doneIds) {
                    kept.put(obj)
                } else if (obj.optString("kind") == "tag_block") {
                    removedTagBlock = true
                }
            }
            atomicWrite(File(dir(context), FILE_OPS), kept.toString())
            if (removedTagBlock) {
                rebuildPendingTagBlocksLocked(context, kept)
            }
        }
    }

    /** 按仍未同步的 tag_block 队列重建本机增量屏蔽/解屏集合：已回传电脑的项以 weights.json 为准，避免电脑解屏后手机仍锁死。 */
    private fun rebuildPendingTagBlocksLocked(context: Context, remainingOps: JSONArray) {
        val added = LinkedHashSet<String>()
        val removed = LinkedHashSet<String>()
        for (i in 0 until remainingOps.length()) {
            val obj = remainingOps.optJSONObject(i) ?: continue
            if (obj.optString("kind") != "tag_block") continue
            val addArr = obj.optJSONArray("add")
            if (addArr != null) {
                for (j in 0 until addArr.length()) {
                    val t = addArr.optString(j).trim()
                    if (t.isNotEmpty()) {
                        added.add(t)
                        removed.remove(t)
                    }
                }
            }
            val remArr = obj.optJSONArray("remove")
            if (remArr != null) {
                for (j in 0 until remArr.length()) {
                    val t = remArr.optString(j).trim()
                    if (t.isNotEmpty()) {
                        removed.add(t)
                        added.remove(t)
                    }
                }
            }
        }
        cachedBlockedTags = added
        cachedUnblockedTags = removed
        saveBlockedLocked(context, added)
    }

    fun enqueueFeedback(
        context: Context,
        novel: Novel,
        verdict: String,
        source: String = "recommended_recent",
    ) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val marks = loadMarksLocked(context)
            prevMarksInSession[novel.id] = marks[novel.id]
            marks[novel.id] = verdict
            saveMarksLocked(context, marks)
            markConsumedLocked(context, listOf(novel.id), now)

            val resolvedSource = resolveSourceLocked(context, novel.id, source)
            when (verdict) {
                "like" -> bumpChannelStatLocked(context, resolvedSource, likesDelta = 1)
                "dislike", "not_interested" -> bumpChannelStatLocked(context, resolvedSource, dislikesDelta = 1)
            }
            val op = JSONObject().apply {
                put("id", newOpId("fb"))
                put("kind", "feedback")
                put("novel_id", novel.id)
                put("verdict", verdict)
                put("ts", now)
                put("source", resolvedSource)
                put("novel", novelToSyncJson(novel))
            }
            appendOpLocked(context, op)
        }
        _marksRevision.value = marksRevisionCounter.incrementAndGet()
    }

    /**
     * 撤回最近一次针对 [novelId] 的评价：
     * - 恢复为评价前在本地保存的旧评价（若先前未评则清除）
     * - 从待同步队列移除最后一条该作品的 feedback 操作
     * - 若恢复后既无评价也无点击操作，将其从已消费列表移除
     */
    fun undoFeedback(context: Context, novelId: Long): String? {
        val now = System.currentTimeMillis()
        val restored: String?
        synchronized(lock) {
            val marks = loadMarksLocked(context)
            restored = if (prevMarksInSession.containsKey(novelId)) {
                prevMarksInSession.remove(novelId)
            } else {
                null
            }
            if (restored == null) {
                marks.remove(novelId)
            } else {
                marks[novelId] = restored
            }
            saveMarksLocked(context, marks)

            val arr = readOpsArray(context)
            var dropIdx = -1
            for (i in arr.length() - 1 downTo 0) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("kind") == "feedback" && obj.optLong("novel_id", 0L) == novelId) {
                    dropIdx = i
                    break
                }
            }
            var hasClickOp = false
            val kept = JSONArray()
            for (i in 0 until arr.length()) {
                if (i == dropIdx) continue
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("kind") == "click" && obj.optLong("novel_id", 0L) == novelId) {
                    hasClickOp = true
                }
                kept.put(obj)
            }
            if (dropIdx >= 0) {
                atomicWrite(File(dir(context), FILE_OPS), kept.toString())
            } else {
                // 该评价已同步到电脑端：追加 undo_feedback 操作在下次同步时还原服务端标签
                val undoOp = JSONObject().apply {
                    put("id", newOpId("und"))
                    put("kind", "undo_feedback")
                    put("novel_id", novelId)
                    put("prev_verdict", restored.orEmpty())
                    put("ts", now)
                }
                appendOpLocked(context, undoOp)
            }

            if (restored == null && !hasClickOp) {
                val consumed = loadConsumedLocked(context, now)
                if (consumed.remove(novelId) != null) {
                    saveTimestampMapLocked(context, FILE_CONSUMED, consumed)
                }
            }
        }
        _marksRevision.value = marksRevisionCounter.incrementAndGet()
        return restored
    }

    fun enqueueClick(
        context: Context,
        novel: Novel,
        source: String = PnrSources.RECOMMENDED,
    ) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            markConsumedLocked(context, listOf(novel.id), now)
            if (!clickedInSession.add(novel.id)) return
            val resolvedSource = resolveSourceLocked(context, novel.id, source)
            bumpChannelStatLocked(context, resolvedSource, clicksDelta = 1)
            val op = JSONObject().apply {
                put("id", newOpId("clk"))
                put("kind", "click")
                put("novel_id", novel.id)
                put("ts", now)
                put("source", resolvedSource)
                put("novel", novelToSyncJson(novel))
            }
            appendOpLocked(context, op)
        }
    }

    /**
     * 批量上报推荐流真实曝光（id -> source）。
     * - 只写 `impressions` 曝光队列与本地通道统计，绝不隐藏卡片或写入 `consumed`。
     */
    fun enqueueImpressions(context: Context, exposures: Map<Long, String>) {
        if (exposures.isEmpty()) return
        val now = System.currentTimeMillis()
        val ids = JSONArray()
        val bySource = HashMap<String, Int>()
        var count = 0
        for ((id, rawSrc) in exposures) {
            if (id <= 0L) continue
            if (count >= 500) break
            ids.put(id)
            val normSrc = PnrSources.normalize(rawSrc)
            bySource[normSrc] = (bySource[normSrc] ?: 0) + 1
            count++
        }
        if (count == 0) return
        synchronized(lock) {
            for ((src, delta) in bySource) {
                bumpChannelStatLocked(context, src, impressionsDelta = delta)
            }
            val op = JSONObject().apply {
                put("id", newOpId("imp"))
                put("kind", "impression")
                put("novel_ids", ids)
                put("ts", now)
            }
            appendOpLocked(context, op)
        }
    }

    /** 上报阅读进度（0f..1f），按会话内最高进度去重，仅在首次或显著推进/跨过读完阈值时入队。 */
    fun enqueueReadProgress(
        context: Context,
        novel: Novel,
        progress: Float,
        source: String = PnrSources.RECOMMENDED,
    ) {
        if (novel.id <= 0L) return
        val clamped = progress.coerceIn(0f, 1f)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val prev = reportedProgressInSession[novel.id]
            val crossedFinish = prev != null && prev < 0.70f && clamped >= 0.70f
            if (prev != null && !crossedFinish && clamped <= prev + 0.05f) {
                return
            }
            reportedProgressInSession[novel.id] = maxOf(prev ?: 0f, clamped)
            clickedInSession.add(novel.id)
            markConsumedLocked(context, listOf(novel.id), now)
            val resolvedSource = resolveSourceLocked(context, novel.id, source)
            val op = JSONObject().apply {
                put("id", newOpId("prg"))
                put("kind", "read_progress")
                put("novel_id", novel.id)
                put("progress", (clamped * 1000f).toInt() / 1000.0)
                put("ts", now)
                put("source", resolvedSource)
                put("novel", novelToSyncJson(novel))
            }
            appendOpLocked(context, op)
        }
    }

    fun enqueueTagBlock(
        context: Context,
        add: List<String> = emptyList(),
        remove: List<String> = emptyList(),
    ) {
        val addClean = add.map { it.trim() }.filter { it.isNotEmpty() }
        val remClean = remove.map { it.trim() }.filter { it.isNotEmpty() }
        if (addClean.isEmpty() && remClean.isEmpty()) return
        synchronized(lock) {
            val set = loadBlockedLocked(context)
            set.addAll(addClean)
            set.removeAll(remClean.toSet())
            saveBlockedLocked(context, set)

            val unblocked = loadUnblockedLocked(context)
            unblocked.addAll(remClean)
            unblocked.removeAll(addClean.toSet())

            val op = JSONObject().apply {
                put("id", newOpId("blk"))
                put("kind", "tag_block")
                put("ts", System.currentTimeMillis())
                if (addClean.isNotEmpty()) put("add", JSONArray(addClean))
                if (remClean.isNotEmpty()) put("remove", JSONArray(remClean))
            }
            appendOpLocked(context, op)
        }
    }

    fun pendingRemovedBlockedTags(context: Context): Set<String> = synchronized(lock) {
        loadUnblockedLocked(context).toSet()
    }

    /** 合并电脑端权威屏蔽规则与本机尚未同步的增删变更。 */
    fun effectiveBlockedTags(context: Context, weights: PnrWeights? = getWeights(context)): List<String> =
        synchronized(lock) {
            val removed = loadUnblockedLocked(context)
            val out = LinkedHashSet<String>()
            for (t in weights?.rules?.blockedTags.orEmpty()) {
                val clean = t.trim()
                if (clean.isNotEmpty() && clean !in removed) out.add(clean)
            }
            for (t in loadBlockedLocked(context)) {
                val clean = t.trim()
                if (clean.isNotEmpty() && clean !in removed) out.add(clean)
            }
            out.toList()
        }

    /**
     * 双向状态对账：将电脑端显式评价与近期已标注（含收藏/打分/老化）ID 同步回本机，
     * 避免电脑端已收藏或已处理的作品继续停留在手机未读候选池中。
     */
    fun reconcileRemoteState(
        context: Context,
        remoteMarks: Map<Long, String>,
        remoteLabeledIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        var prunedFromPool = 0
        val marksChanged: Boolean
        synchronized(lock) {
            val pending = readOpsArray(context)
            val pendingFbIds = HashSet<Long>()
            for (i in 0 until pending.length()) {
                val obj = pending.optJSONObject(i) ?: continue
                val kind = obj.optString("kind")
                if (kind == "feedback" || kind == "undo_feedback") {
                    val nid = obj.optLong("novel_id", 0L)
                    if (nid > 0L) pendingFbIds.add(nid)
                }
            }
            val marks = loadMarksLocked(context)
            var mDirty = false
            for ((nid, verdict) in remoteMarks) {
                if (nid <= 0L || nid in pendingFbIds) continue
                if (marks[nid] != verdict) {
                    marks[nid] = verdict
                    mDirty = true
                }
            }
            if (mDirty) saveMarksLocked(context, marks)
            marksChanged = mDirty

            if (remoteLabeledIds.isNotEmpty()) {
                val toConsume = remoteLabeledIds.filter { it > 0L && it !in pendingFbIds }
                if (toConsume.isNotEmpty()) {
                    markConsumedLocked(context, toConsume, nowMs)
                }
            }
        }
        if (remoteLabeledIds.isNotEmpty()) {
            val dropSet = remoteLabeledIds.toHashSet()
            val pool = loadCandidatePool(context, nowMs)
            if (pool.isNotEmpty()) {
                val kept = pool.filter { it.novel.id !in dropSet }
                prunedFromPool = pool.size - kept.size
                if (prunedFromPool > 0) {
                    saveCandidatePool(context, kept, nowMs)
                }
            }
        }
        if (marksChanged) {
            _marksRevision.value = marksRevisionCounter.incrementAndGet()
        }
        return prunedFromPool
    }

    fun getMark(context: Context, novelId: Long): String? = synchronized(lock) {
        loadMarksLocked(context)[novelId]
    }

    fun isHiddenByFeedback(context: Context, novelId: Long): Boolean {
        val v = getMark(context, novelId) ?: return false
        return v == "dislike" || v == "not_interested"
    }

    fun extraBlockedTags(context: Context): Set<String> = synchronized(lock) {
        loadBlockedLocked(context).toSet()
    }

    fun markConsumed(
        context: Context,
        novelIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (novelIds.isEmpty()) return
        synchronized(lock) {
            markConsumedLocked(context, novelIds, nowMs)
        }
    }

    /** 点开或已评价（不含单纯在列表中翻过）。 */
    fun isOpenedOrRated(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        loadMarksLocked(context).containsKey(novelId) ||
            loadConsumedLocked(context, nowMs).containsKey(novelId)
    }

    /** 已消费状态：已评价 / 已点开（不再包含单纯在列表中翻过）。 */
    fun isConsumed(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = isOpenedOrRated(context, novelId, nowMs)

    /** 常规「推荐小说」流过滤：仅过滤已读 / 已点开 / 已评价（保留本页上次点击的最后一个作品以便标出），不过滤单纯翻过的作品。 */
    fun shouldFilterByReadOrOpenedOrRated(
        context: Context,
        novel: Novel,
        keepLastClickedId: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (keepLastClickedId != null && novel.id == keepLastClickedId) {
            return isHiddenByFeedback(context, novel.id)
        }
        return isOpenedOrRated(context, novel.id, nowMs) ||
            ReaderProgressStore.peekReadingPercent(novel.id, novel.text_length) != null
    }

    /** 「口味推荐」流过滤：过滤已读 / 已点开 / 已评价（保留本页上次点击的最后一个作品以便下次标出），不再过滤已翻过作品。 */
    fun shouldFilterInTasteFeed(
        context: Context,
        novel: Novel,
        keepLastClickedId: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        synchronized(lock) {
            clearLegacyScrolledCacheLocked(context)
        }
        return shouldFilterByReadOrOpenedOrRated(context, novel, keepLastClickedId, nowMs)
    }

    fun setLastClickedNovelId(
        context: Context,
        pageKey: String,
        novelId: Long,
        createDateMs: Long? = null,
    ) {
        if (pageKey.isBlank() || novelId <= 0L) return
        synchronized(lock) {
            val map = loadLastClickedLocked(context)
            val timeMap = loadLastClickedTimeLocked(context)
            val sameId = map[pageKey] == novelId
            val nextTime = createDateMs?.takeIf { it > 0L }
            val sameTime = nextTime == null || timeMap[pageKey] == nextTime
            if (sameId && sameTime) return
            if (!sameId) {
                map.remove(pageKey)
                map[pageKey] = novelId
                while (map.size > MAX_LAST_CLICKED_PAGES) {
                    val oldestKey = map.keys.firstOrNull() ?: break
                    map.remove(oldestKey)
                    timeMap.remove(oldestKey)
                }
                saveLastClickedLocked(context, map)
            }
            if (nextTime != null && timeMap[pageKey] != nextTime) {
                timeMap.remove(pageKey)
                timeMap[pageKey] = nextTime
                while (timeMap.size > MAX_LAST_CLICKED_PAGES) {
                    val oldestKey = timeMap.keys.firstOrNull() ?: break
                    timeMap.remove(oldestKey)
                }
                saveLastClickedTimeLocked(context, timeMap)
            } else if (nextTime == null && timeMap.remove(pageKey) != null) {
                saveLastClickedTimeLocked(context, timeMap)
            }
        }
    }

    fun getLastClickedNovelId(context: Context, pageKey: String): Long? {
        if (pageKey.isBlank()) return null
        return synchronized(lock) {
            loadLastClickedLocked(context)[pageKey]?.takeIf { it > 0L }
        }
    }

    fun getLastClickedNovelTimeMs(context: Context, pageKey: String): Long? {
        if (pageKey.isBlank()) return null
        return synchronized(lock) {
            loadLastClickedTimeLocked(context)[pageKey]?.takeIf { it > 0L }
        }
    }

    fun clearLastClickedNovel(context: Context, pageKey: String) {
        if (pageKey.isBlank()) return
        synchronized(lock) {
            val map = loadLastClickedLocked(context)
            val timeMap = loadLastClickedTimeLocked(context)
            if (map.remove(pageKey) != null) {
                saveLastClickedLocked(context, map)
            }
            if (timeMap.remove(pageKey) != null) {
                saveLastClickedTimeLocked(context, timeMap)
            }
        }
    }

    fun consumedCount(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = synchronized(lock) {
        clearLegacyScrolledCacheLocked(context)
        val union = HashSet<Long>(loadMarksLocked(context).keys)
        union.addAll(loadConsumedLocked(context, nowMs).keys)
        union.size
    }

    fun saveFeedCache(
        context: Context,
        novels: List<Novel>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val entries = synchronized(lock) {
            val srcMap = loadNovelSourcesLocked(context)
            novels.mapNotNull { n ->
                if (n.id <= 0L) return@mapNotNull null
                val src = srcMap[n.id] ?: PnrSources.RECOMMENDED
                val following = n.user?.is_followed == true
                PnrCandidateEntry(novel = n, source = src, fetchedAtMs = nowMs, isFollowing = following)
            }
        }
        saveCandidatePool(context, entries, nowMs)
    }

    fun loadFeedCache(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Novel> = loadCandidatePool(context, nowMs).map { it.novel }

    fun feedCacheCount(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = loadCandidatePool(context, nowMs).size

    fun saveCandidatePool(
        context: Context,
        entries: List<PnrCandidateEntry>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val deduped = LinkedHashMap<Long, PnrCandidateEntry>(entries.size)
        for (entry in entries) {
            val n = entry.novel
            if (n.id <= 0L) continue
            val ts = if (entry.fetchedAtMs > 0L) entry.fetchedAtMs else nowMs
            if (nowMs - ts > FEED_CACHE_MAX_AGE_MS) continue
            val normSrc = PnrSources.normalize(entry.source)
            val prev = deduped[n.id]
            if (prev == null) {
                deduped[n.id] = entry.copy(source = normSrc, fetchedAtMs = ts)
            } else {
                deduped[n.id] = PnrCandidateEntry(
                    novel = PnrSources.mergePreferredNovel(prev.novel, n),
                    source = PnrSources.pickPrimarySource(prev.source, normSrc),
                    fetchedAtMs = maxOf(prev.fetchedAtMs, ts),
                    isFollowing = prev.isFollowing || entry.isFollowing,
                    lastScore = entry.lastScore ?: prev.lastScore,
                )
            }
        }
        val trimmed = evictCandidatePool(deduped.values.toList(), MAX_CACHED_FEED)
        val novelsJson = runCatching { feedGson.toJson(trimmed.map { it.novel }) }.getOrNull() ?: return
        val novelsArr = runCatching { JSONArray(novelsJson) }.getOrNull() ?: return
        val itemsArr = JSONArray()
        for (i in trimmed.indices) {
            val entry = trimmed[i]
            val novelObj = novelsArr.optJSONObject(i) ?: continue
            itemsArr.put(
                JSONObject().apply {
                    put("source", entry.source)
                    put("fetchedAt", entry.fetchedAtMs)
                    put("isFollowing", entry.isFollowing)
                    if (entry.lastScore != null) put("lastScore", entry.lastScore)
                    put("novel", novelObj)
                }
            )
        }
        val envelope = JSONObject().apply {
            put("savedAt", nowMs)
            put("items", itemsArr)
        }
        synchronized(lock) {
            recordNovelSourcesLocked(
                context,
                trimmed.associate { it.novel.id to it.source },
            )
            atomicWrite(File(dir(context), FILE_CANDIDATE_POOL), envelope.toString())
        }
    }

    fun loadCandidatePool(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PnrCandidateEntry> = synchronized(lock) {
        clearLegacyScrolledCacheLocked(context)
        val poolFile = File(dir(context), FILE_CANDIDATE_POOL)
        if (poolFile.isFile) {
            return@synchronized runCatching {
                val obj = JSONObject(poolFile.readText(Charsets.UTF_8))
                val savedAt = obj.optLong("savedAt", 0L)
                if (savedAt <= 0L || nowMs - savedAt > FEED_CACHE_MAX_AGE_MS) {
                    return@runCatching emptyList()
                }
                val arr = obj.optJSONArray("items") ?: return@runCatching emptyList()
                val out = ArrayList<PnrCandidateEntry>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val novelObj = item.optJSONObject("novel") ?: continue
                    val novel = feedGson.fromJson(novelObj.toString(), Novel::class.java) ?: continue
                    if (novel.id <= 0L) continue
                    val fetchedAt = item.optLong("fetchedAt", savedAt).takeIf { it > 0L } ?: savedAt
                    if (nowMs - fetchedAt > FEED_CACHE_MAX_AGE_MS) continue
                    val lastScore = if (item.has("lastScore") && !item.isNull("lastScore")) {
                        item.optDouble("lastScore").takeIf { it.isFinite() }
                    } else {
                        null
                    }
                    out.add(
                        PnrCandidateEntry(
                            novel = novel,
                            source = PnrSources.normalize(item.optString("source", PnrSources.RECOMMENDED)),
                            fetchedAtMs = fetchedAt,
                            isFollowing = item.optBoolean("isFollowing", novel.user?.is_followed == true),
                            lastScore = lastScore,
                        )
                    )
                }
                out
            }.onFailure {
                Timber.w(it, "PNR load candidate pool failed")
            }.getOrElse { emptyList() }
        }
        return@synchronized loadLegacyFeedCacheLocked(context, nowMs)
    }

    private fun loadLegacyFeedCacheLocked(context: Context, nowMs: Long): List<PnrCandidateEntry> {
        val f = File(dir(context), FILE_FEED_CACHE)
        if (!f.isFile) return emptyList()
        return runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val savedAt = obj.optLong("savedAt", 0L)
            if (savedAt <= 0L || nowMs - savedAt > FEED_CACHE_MAX_AGE_MS) {
                return@runCatching emptyList()
            }
            val arr = obj.optJSONArray("novels") ?: return@runCatching emptyList()
            val decoded = feedGson.fromJson(arr.toString(), Array<Novel>::class.java).orEmpty()
            val srcMap = loadNovelSourcesLocked(context)
            decoded.filter { it.id > 0L }.map { n ->
                PnrCandidateEntry(
                    novel = n,
                    source = srcMap[n.id] ?: PnrSources.RECOMMENDED,
                    fetchedAtMs = savedAt,
                    isFollowing = n.user?.is_followed == true,
                )
            }
        }.onFailure {
            Timber.w(it, "PNR load legacy feed cache failed")
        }.getOrElse { emptyList() }
    }

    /** 将新拉取或同步到的候选合并进持久候选池（去重、提权并淘汰已消费条目），返回新增条数。 */
    fun mergeCandidates(
        context: Context,
        incoming: List<PnrCandidateEntry>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        if (incoming.isEmpty()) return 0
        val existing = loadCandidatePool(context, nowMs)
        val existingIds = existing.mapTo(HashSet(existing.size)) { it.novel.id }
        val filteredIncoming = ArrayList<PnrCandidateEntry>(incoming.size)
        var newlyAdded = 0
        for (entry in incoming) {
            val id = entry.novel.id
            if (id <= 0L) continue
            if (isHiddenByFeedback(context, id) || isOpenedOrRated(context, id, nowMs)) continue
            filteredIncoming.add(entry)
            if (id !in existingIds) {
                newlyAdded++
            }
        }
        if (filteredIncoming.isEmpty()) return 0
        // 新候选放在前面优先保留，老的未读候选紧随其后一起去重合并
        saveCandidatePool(context, filteredIncoming + existing, nowMs)
        return newlyAdded
    }

    /**
     * 按优先级顺序返回需要排除的候选 ID（避免超过 3000 上限时被 HashSet 随机截断）：
     * 1) 当前候选池内 ID → 2) 最近消费 ID（按时间倒序）→ 3) 已显式评价 ID。
     */
    fun readCandidateExcludeIds(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Long> {
        val poolIds = loadCandidatePool(context, nowMs).map { it.novel.id }
        return synchronized(lock) {
            val out = LinkedHashSet<Long>(poolIds.size + 128)
            out.addAll(poolIds)
            val recentConsumed = loadConsumedLocked(context, nowMs)
                .entries
                .sortedByDescending { it.value }
            for ((id, _) in recentConsumed) {
                out.add(id)
            }
            out.addAll(loadMarksLocked(context).keys)
            out.toList()
        }
    }

    /**
     * 智能候选池淘汰：超出上限时优先为高价值通道保留保底名额（系列/关注/同作者/同好/订阅），
     * 并按「未打分新候选优先 → 已打分高分优先 → 新鲜度」排序择优保留，
     * 防止新抓一批低分候选把池子里高分老候选挤出缓存。
     */
    internal fun evictCandidatePool(
        entries: List<PnrCandidateEntry>,
        limit: Int = MAX_CACHED_FEED,
    ): List<PnrCandidateEntry> {
        if (entries.size <= limit) return entries
        val rankedIndices = entries.indices.sortedWith(
            compareByDescending<Int> { entries[it].lastScore == null }
                .thenByDescending { entries[it].lastScore ?: -1.0 }
                .thenByDescending { entries[it].fetchedAtMs }
                .thenBy { it }
        )
        val reservedCaps = mapOf(
            PnrSources.SERIES to 60,
            PnrSources.FOLLOW to 80,
            PnrSources.AUTHOR to 80,
            PnrSources.PEER to 120,
            PnrSources.SUBSCRIPTION to 100,
        )
        val selectedIndices = LinkedHashSet<Int>(limit)
        for ((src, cap) in reservedCaps) {
            var count = 0
            for (idx in rankedIndices) {
                if (count >= cap || selectedIndices.size >= limit) break
                if (entries[idx].source == src && selectedIndices.add(idx)) {
                    count++
                }
            }
        }
        for (idx in rankedIndices) {
            if (selectedIndices.size >= limit) break
            selectedIndices.add(idx)
        }
        return selectedIndices.sorted().map { entries[it] }
    }

    fun loadChannelStats(context: Context): Map<String, PnrChannelStat> = synchronized(lock) {
        loadChannelStatsLocked(context).toMap()
    }

    fun recordNovelSources(context: Context, entries: Map<Long, String>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            recordNovelSourcesLocked(context, entries)
        }
    }

    fun getNovelSource(context: Context, novelId: Long): String? = synchronized(lock) {
        loadNovelSourcesLocked(context)[novelId]
    }

    fun loadSourceState(context: Context): PnrSourceState = synchronized(lock) {
        val f = File(dir(context), FILE_SOURCE_STATE)
        if (!f.isFile) return@synchronized PnrSourceState()
        return@synchronized runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            PnrSourceState(
                lastPeersFetchAt = obj.optLong("lastPeersFetchAt", 0L),
                cachedPeerIds = jsonArrayToLongList(obj.optJSONArray("cachedPeerIds")),
                peerFetchedAt = jsonObjToLongLongMap(obj.optJSONObject("peerFetchedAt")),
                authorFetchedAt = jsonObjToLongLongMap(obj.optJSONObject("authorFetchedAt")),
                seriesFetchedAt = jsonObjToLongLongMap(obj.optJSONObject("seriesFetchedAt")),
                lastWatchlistFetchAt = obj.optLong("lastWatchlistFetchAt", 0L),
                watchlistSeriesIds = jsonArrayToLongList(obj.optJSONArray("watchlistSeriesIds")),
                tagFetchedAt = jsonObjToStringLongMap(obj.optJSONObject("tagFetchedAt")),
                tagCursor = obj.optInt("tagCursor", 0),
                followedUsersSyncedAt = obj.optLong("followedUsersSyncedAt", 0L),
                followedUserIds = jsonArrayToLongList(obj.optJSONArray("followedUserIds")).toSet(),
            )
        }.onFailure {
            Timber.w(it, "PNR load source state failed")
        }.getOrElse { PnrSourceState() }
    }

    fun saveSourceState(context: Context, state: PnrSourceState) {
        val obj = JSONObject().apply {
            put("lastPeersFetchAt", state.lastPeersFetchAt)
            put("cachedPeerIds", JSONArray(state.cachedPeerIds))
            put("peerFetchedAt", longMapToJson(state.peerFetchedAt))
            put("authorFetchedAt", longMapToJson(state.authorFetchedAt))
            put("seriesFetchedAt", longMapToJson(state.seriesFetchedAt))
            put("lastWatchlistFetchAt", state.lastWatchlistFetchAt)
            put("watchlistSeriesIds", JSONArray(state.watchlistSeriesIds))
            put("tagFetchedAt", stringLongMapToJson(state.tagFetchedAt))
            put("tagCursor", state.tagCursor)
            put("followedUsersSyncedAt", state.followedUsersSyncedAt)
            put("followedUserIds", JSONArray(state.followedUserIds.toList()))
        }
        synchronized(lock) {
            atomicWrite(File(dir(context), FILE_SOURCE_STATE), obj.toString())
        }
    }

    fun clearFeedAndConsumedCache(context: Context) {
        synchronized(lock) {
            prevMarksInSession.clear()
            cachedConsumed = HashMap()
            legacyScrolledCleared = true
            saveTimestampMapLocked(context, FILE_CONSUMED, emptyMap())
            saveTimestampMapLocked(context, FILE_SCROLLED_PAST, emptyMap())
            val emptyEnvelope = JSONObject().apply {
                put("savedAt", 0L)
                put("novels", JSONArray())
            }
            atomicWrite(File(dir(context), FILE_FEED_CACHE), emptyEnvelope.toString())
            val emptyPool = JSONObject().apply {
                put("savedAt", 0L)
                put("items", JSONArray())
            }
            atomicWrite(File(dir(context), FILE_CANDIDATE_POOL), emptyPool.toString())
            atomicWrite(File(dir(context), FILE_SOURCE_STATE), "{}")
        }
    }

    @VisibleForTesting
    internal fun resetMemoryCacheForTests() {
        synchronized(lock) {
            prevMarksInSession.clear()
            clickedInSession.clear()
            reportedProgressInSession.clear()
            cachedWeights = null
            cachedWeightsLoaded = false
            cachedMarks = null
            cachedBlockedTags = null
            cachedUnblockedTags = null
            cachedConsumed = null
            legacyScrolledCleared = false
            cachedLastClicked = null
            cachedNovelSources = null
            cachedChannelStats = null
        }
    }

    fun novelToSyncJson(novel: Novel): JSONObject {
        val tagsArr = JSONArray()
        for (t in novel.tags.orEmpty()) {
            val name = t.name?.trim()
            if (!name.isNullOrEmpty()) {
                tagsArr.put(JSONObject().put("name", name))
            }
        }
        val userObj = JSONObject().apply {
            put("id", novel.user?.id ?: 0L)
            put("name", novel.user?.name ?: "")
        }
        val seriesObj = novel.series?.takeIf { it.id != 0L || !it.title.isNullOrBlank() }?.let { s ->
            JSONObject().apply {
                put("id", s.id)
                put("title", s.title ?: "")
            }
        }
        return JSONObject().apply {
            put("id", novel.id)
            put("title", novel.title ?: "")
            put("caption", novel.caption ?: "")
            put("user", userObj)
            put("tags", tagsArr)
            put("text_length", novel.text_length ?: 0)
            put("total_bookmarks", novel.total_bookmarks ?: 0)
            put("total_view", novel.total_view ?: 0)
            if (seriesObj != null) put("series", seriesObj)
            put("create_date", novel.create_date ?: "")
            put("is_bookmarked", novel.is_bookmarked == true)
        }
    }

    fun novelToPnrInput(novel: Novel): PnrNovelInput {
        val s = novel.series
        val isSeries = s != null && (s.id != 0L || !s.title.isNullOrBlank())
        return PnrNovelInput(
            id = novel.id,
            title = novel.title ?: "",
            caption = novel.caption ?: "",
            userId = novel.user?.id ?: 0L,
            userName = novel.user?.name ?: "",
            rawTags = novel.tags.orEmpty().mapNotNull { it.name?.trim() }.filter { it.isNotEmpty() },
            textLength = novel.text_length ?: 0,
            totalBookmarks = novel.total_bookmarks ?: 0,
            totalView = novel.total_view ?: 0,
            isSeries = isSeries,
            seriesId = s?.id ?: 0L,
            seriesTitle = s?.title ?: "",
            isBookmarked = novel.is_bookmarked == true,
            xRestrict = novel.x_restrict ?: if (novel.is_x_restricted == true) 1 else 0,
        )
    }

    private fun newOpId(prefix: String): String =
        "$prefix-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"

    private fun readOpsArray(context: Context): JSONArray {
        val f = File(dir(context), FILE_OPS)
        if (!f.isFile) return JSONArray()
        return runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrElse { JSONArray() }
    }

    private fun appendOpLocked(context: Context, op: JSONObject) {
        val arr = readOpsArray(context)
        arr.put(op)
        // 超限丢弃最老的条目，避免无限膨胀
        val trimmed = if (arr.length() > MAX_QUEUED_OPS) {
            val start = arr.length() - MAX_QUEUED_OPS
            JSONArray().apply {
                for (i in start until arr.length()) put(arr.get(i))
            }
        } else {
            arr
        }
        atomicWrite(File(dir(context), FILE_OPS), trimmed.toString())
    }

    private fun loadMarksLocked(context: Context): MutableMap<Long, String> {
        cachedMarks?.let { return it }
        val map = HashMap<Long, String>()
        val f = File(dir(context), FILE_MARKS)
        if (f.isFile) {
            runCatching {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    k.toLongOrNull()?.let { map[it] = obj.optString(k) }
                }
            }
        }
        cachedMarks = map
        return map
    }

    private fun saveMarksLocked(context: Context, map: Map<Long, String>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k.toString(), v)
        atomicWrite(File(dir(context), FILE_MARKS), obj.toString())
    }

    private fun loadBlockedLocked(context: Context): MutableSet<String> {
        cachedBlockedTags?.let { return it }
        val set = LinkedHashSet<String>()
        val f = File(dir(context), FILE_BLOCKED)
        if (f.isFile) {
            runCatching {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty()) set.add(t)
                }
            }
        }
        cachedBlockedTags = set
        return set
    }

    private fun loadUnblockedLocked(context: Context): MutableSet<String> {
        cachedUnblockedTags?.let { return it }
        val set = LinkedHashSet<String>()
        val ops = readOpsArray(context)
        for (i in 0 until ops.length()) {
            val obj = ops.optJSONObject(i) ?: continue
            if (obj.optString("kind") != "tag_block") continue
            val remArr = obj.optJSONArray("remove")
            if (remArr != null) {
                for (j in 0 until remArr.length()) {
                    val t = remArr.optString(j).trim()
                    if (t.isNotEmpty()) set.add(t)
                }
            }
            val addArr = obj.optJSONArray("add")
            if (addArr != null) {
                for (j in 0 until addArr.length()) {
                    val t = addArr.optString(j).trim()
                    if (t.isNotEmpty()) set.remove(t)
                }
            }
        }
        cachedUnblockedTags = set
        return set
    }

    private fun saveBlockedLocked(context: Context, set: Set<String>) {
        atomicWrite(File(dir(context), FILE_BLOCKED), JSONArray(set.toList()).toString())
    }

    private fun markConsumedLocked(
        context: Context,
        novelIds: Collection<Long>,
        nowMs: Long,
    ) {
        val map = loadConsumedLocked(context, nowMs)
        markTimestampMapLocked(context, FILE_CONSUMED, map, novelIds, nowMs)
    }

    private fun markTimestampMapLocked(
        context: Context,
        fileName: String,
        map: MutableMap<Long, Long>,
        novelIds: Collection<Long>,
        nowMs: Long,
    ) {
        var changed = false
        for (id in novelIds) {
            if (id <= 0L) continue
            val prev = map[id]
            if (prev == null || nowMs - prev > 3_600_000L) {
                map[id] = nowMs
                changed = true
            }
        }
        if (!changed) return
        pruneConsumedLocked(map, nowMs)
        saveTimestampMapLocked(context, fileName, map)
    }

    private fun loadConsumedLocked(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): MutableMap<Long, Long> {
        cachedConsumed?.let { existing ->
            if (pruneConsumedLocked(existing, nowMs)) {
                saveTimestampMapLocked(context, FILE_CONSUMED, existing)
            }
            return existing
        }
        return loadTimestampMapLocked(context, FILE_CONSUMED, nowMs).also {
            cachedConsumed = it
        }
    }

    private fun clearLegacyScrolledCacheLocked(context: Context) {
        if (legacyScrolledCleared) return
        legacyScrolledCleared = true
        val f = File(dir(context), FILE_SCROLLED_PAST)
        if (!f.isFile) return
        val raw = runCatching { f.readText(Charsets.UTF_8).trim() }.getOrDefault("")
        if (raw.isNotEmpty() && raw != "{}") {
            saveTimestampMapLocked(context, FILE_SCROLLED_PAST, emptyMap())
            // 清掉旧推荐缓存与候选池，使先前因「已翻过」被剔除的作品能在下次打开时重新拉取恢复
            val emptyEnvelope = JSONObject().apply {
                put("savedAt", 0L)
                put("novels", JSONArray())
            }
            atomicWrite(File(dir(context), FILE_FEED_CACHE), emptyEnvelope.toString())
            val emptyPool = JSONObject().apply {
                put("savedAt", 0L)
                put("items", JSONArray())
            }
            atomicWrite(File(dir(context), FILE_CANDIDATE_POOL), emptyPool.toString())
        }
    }

    private fun loadTimestampMapLocked(
        context: Context,
        fileName: String,
        nowMs: Long,
    ): MutableMap<Long, Long> {
        val map = HashMap<Long, Long>()
        val f = File(dir(context), fileName)
        var dirty = false
        if (f.isFile) {
            runCatching {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val id = k.toLongOrNull() ?: continue
                    val ts = obj.optLong(k, 0L)
                    if (ts > 0L && nowMs - ts <= CONSUMED_MAX_AGE_MS) {
                        map[id] = ts
                    } else {
                        dirty = true
                    }
                }
            }.onFailure {
                Timber.w(it, "PNR load %s failed", fileName)
            }
        }
        if (pruneConsumedLocked(map, nowMs) || dirty) {
            saveTimestampMapLocked(context, fileName, map)
        }
        return map
    }

    private fun pruneConsumedLocked(map: MutableMap<Long, Long>, nowMs: Long): Boolean {
        var modified = false
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value <= 0L || nowMs - e.value > CONSUMED_MAX_AGE_MS) {
                it.remove()
                modified = true
            }
        }
        if (map.size > MAX_CONSUMED_IDS) {
            val dropCount = map.size - MAX_CONSUMED_IDS
            val oldest = map.entries.sortedBy { it.value }.take(dropCount)
            for (e in oldest) {
                map.remove(e.key)
            }
            modified = true
        }
        return modified
    }

    private fun saveTimestampMapLocked(
        context: Context,
        fileName: String,
        map: Map<Long, Long>,
    ) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k.toString(), v)
        atomicWrite(File(dir(context), fileName), obj.toString())
    }

    private fun loadLastClickedLocked(context: Context): MutableMap<String, Long> {
        cachedLastClicked?.let { return it }
        val map = LinkedHashMap<String, Long>()
        val f = File(dir(context), FILE_LAST_CLICKED)
        if (f.isFile) {
            runCatching {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optLong(k, 0L)
                    if (k.isNotBlank() && v > 0L) {
                        map[k] = v
                    }
                }
            }.onFailure {
                Timber.w(it, "PNR load last clicked failed")
            }
        }
        cachedLastClicked = map
        return map
    }

    private fun saveLastClickedLocked(context: Context, map: Map<String, Long>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        atomicWrite(File(dir(context), FILE_LAST_CLICKED), obj.toString())
    }

    private fun loadLastClickedTimeLocked(context: Context): MutableMap<String, Long> {
        cachedLastClickedTime?.let { return it }
        val map = LinkedHashMap<String, Long>()
        val f = File(dir(context), FILE_LAST_CLICKED_TIME)
        if (f.isFile) {
            runCatching {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optLong(k, 0L)
                    if (k.isNotBlank() && v > 0L) {
                        map[k] = v
                    }
                }
            }.onFailure {
                Timber.w(it, "PNR load last clicked time failed")
            }
        }
        cachedLastClickedTime = map
        return map
    }

    private fun saveLastClickedTimeLocked(context: Context, map: Map<String, Long>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        atomicWrite(File(dir(context), FILE_LAST_CLICKED_TIME), obj.toString())
    }

    private fun resolveSourceLocked(context: Context, novelId: Long, requested: String): String {
        val clean = requested.trim()
        if (clean.isNotEmpty() && clean != PnrSources.RECOMMENDED) {
            return clean
        }
        return loadNovelSourcesLocked(context)[novelId] ?: PnrSources.RECOMMENDED
    }

    private fun loadNovelSourcesLocked(context: Context): MutableMap<Long, String> {
        cachedNovelSources?.let { return it }
        val map = LinkedHashMap<Long, String>()
        val f = File(dir(context), FILE_NOVEL_SOURCES)
        if (f.isFile) {
            runCatching {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val id = k.toLongOrNull() ?: continue
                    val src = obj.optString(k).trim()
                    if (id > 0L && src.isNotEmpty()) {
                        map[id] = PnrSources.normalize(src)
                    }
                }
            }.onFailure {
                Timber.w(it, "PNR load novel sources failed")
            }
        }
        cachedNovelSources = map
        return map
    }

    private fun recordNovelSourcesLocked(context: Context, entries: Map<Long, String>) {
        if (entries.isEmpty()) return
        val map = loadNovelSourcesLocked(context)
        var changed = false
        for ((id, rawSrc) in entries) {
            if (id <= 0L) continue
            val src = PnrSources.normalize(rawSrc)
            val prev = map[id]
            val merged = if (prev == null) src else PnrSources.pickPrimarySource(prev, src)
            if (prev != merged) {
                map.remove(id)
                map[id] = merged
                changed = true
            }
        }
        if (!changed) return
        while (map.size > MAX_NOVEL_SOURCES) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k.toString(), v)
        atomicWrite(File(dir(context), FILE_NOVEL_SOURCES), obj.toString())
    }

    private fun loadChannelStatsLocked(context: Context): MutableMap<String, PnrChannelStat> {
        cachedChannelStats?.let { return it }
        val map = LinkedHashMap<String, PnrChannelStat>()
        val f = File(dir(context), FILE_CHANNEL_STATS)
        if (f.isFile) {
            runCatching {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val item = obj.optJSONObject(k) ?: continue
                    val norm = PnrSources.normalize(k)
                    map[norm] = PnrChannelStat(
                        impressions = item.optInt("impressions", 0).coerceAtLeast(0),
                        clicks = item.optInt("clicks", 0).coerceAtLeast(0),
                        likes = item.optInt("likes", 0).coerceAtLeast(0),
                        dislikes = item.optInt("dislikes", 0).coerceAtLeast(0),
                    )
                }
            }.onFailure {
                Timber.w(it, "PNR load channel stats failed")
            }
        }
        cachedChannelStats = map
        return map
    }

    private fun bumpChannelStatLocked(
        context: Context,
        rawSource: String,
        impressionsDelta: Int = 0,
        clicksDelta: Int = 0,
        likesDelta: Int = 0,
        dislikesDelta: Int = 0,
    ) {
        val src = PnrSources.normalize(rawSource)
        val map = loadChannelStatsLocked(context)
        val cur = map[src] ?: PnrChannelStat()
        map[src] = cur.copy(
            impressions = (cur.impressions + impressionsDelta).coerceAtLeast(0),
            clicks = (cur.clicks + clicksDelta).coerceAtLeast(0),
            likes = (cur.likes + likesDelta).coerceAtLeast(0),
            dislikes = (cur.dislikes + dislikesDelta).coerceAtLeast(0),
        )
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(
                k,
                JSONObject().apply {
                    put("impressions", v.impressions)
                    put("clicks", v.clicks)
                    put("likes", v.likes)
                    put("dislikes", v.dislikes)
                },
            )
        }
        atomicWrite(File(dir(context), FILE_CHANNEL_STATS), obj.toString())
    }

    private fun jsonArrayToLongList(arr: JSONArray?): List<Long> {
        if (arr == null) return emptyList()
        val out = ArrayList<Long>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optLong(i, 0L)
            if (v > 0L) out.add(v)
        }
        return out
    }

    private fun jsonObjToLongLongMap(obj: JSONObject?): MutableMap<Long, Long> {
        val out = HashMap<Long, Long>()
        if (obj == null) return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val id = k.toLongOrNull() ?: continue
            val v = obj.optLong(k, 0L)
            if (id > 0L && v > 0L) out[id] = v
        }
        return out
    }

    private fun jsonObjToStringLongMap(obj: JSONObject?): MutableMap<String, Long> {
        val out = HashMap<String, Long>()
        if (obj == null) return out
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optLong(k, 0L)
            if (k.isNotBlank() && v > 0L) out[k] = v
        }
        return out
    }

    private fun longMapToJson(map: Map<Long, Long>): JSONObject = JSONObject().apply {
        for ((k, v) in map) {
            if (k > 0L && v > 0L) put(k.toString(), v)
        }
    }

    private fun stringLongMapToJson(map: Map<String, Long>): JSONObject = JSONObject().apply {
        for ((k, v) in map) {
            if (k.isNotBlank() && v > 0L) put(k, v)
        }
    }
}
