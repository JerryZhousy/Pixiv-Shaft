package ceui.pixiv.pnr

import android.content.Context
import ceui.loxia.Novel
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 已消费记录（`consumed_novels.json`）、每页最后点击锚点（`last_clicked*.json`）、
 * 跨会话曝光去重（`reported_impressions.json`）及列表过滤判据。
 */
@Singleton
class PnrConsumptionStore @Inject constructor(
    private val io: PnrStoreIo,
    private val marksStore: PnrMarksStore,
) {
    @Volatile
    private var cachedConsumed: MutableMap<Long, Long>? = null

    @Volatile
    private var legacyScrolledCleared = false

    @Volatile
    private var cachedLastClicked: MutableMap<String, Long>? = null

    @Volatile
    private var cachedLastClickedTime: MutableMap<String, Long>? = null

    @Volatile
    private var cachedReportedImpressions: MutableMap<Long, Long>? = null

    private val clickedInSession = HashSet<Long>()
    private val reportedProgressInSession = HashMap<Long, Float>()

    fun markConsumed(
        context: Context,
        novelIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (novelIds.isEmpty()) return
        synchronized(io.lock) {
            markConsumedLocked(context, novelIds, nowMs)
        }
    }

    internal fun markConsumedLocked(
        context: Context,
        novelIds: Collection<Long>,
        nowMs: Long,
    ) {
        val map = loadConsumedLocked(context, nowMs)
        markTimestampMapLocked(context, FILE_CONSUMED, map, novelIds, nowMs)
    }

    internal fun removeConsumedLocked(context: Context, novelId: Long, nowMs: Long) {
        val consumed = loadConsumedLocked(context, nowMs)
        if (consumed.remove(novelId) != null) {
            saveTimestampMapLocked(context, FILE_CONSUMED, consumed)
        }
    }

    internal fun tryAddClickedSessionLocked(novelId: Long): Boolean = clickedInSession.add(novelId)

    internal fun markClickedSessionLocked(novelId: Long) {
        clickedInSession.add(novelId)
    }

    internal fun shouldRecordProgressLocked(novelId: Long, clamped: Float): Boolean {
        val prev = reportedProgressInSession[novelId]
        val crossedFinish = prev != null && prev < 0.70f && clamped >= 0.70f
        if (prev != null && !crossedFinish && clamped <= prev + 0.05f) {
            return false
        }
        reportedProgressInSession[novelId] = maxOf(prev ?: 0f, clamped)
        return true
    }

    fun isImpressionReported(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (novelId <= 0L) return false
        return synchronized(io.lock) {
            val map = loadReportedImpressionsLocked(context, nowMs)
            val ts = map[novelId] ?: return@synchronized false
            ts > 0L && nowMs - ts <= REPORTED_IMPRESSIONS_MAX_AGE_MS
        }
    }

    internal fun recordReportedImpressionsLocked(
        context: Context,
        novelIds: Collection<Long>,
        nowMs: Long,
    ) {
        if (novelIds.isEmpty()) return
        val map = loadReportedImpressionsLocked(context, nowMs)
        var changed = false
        for (id in novelIds) {
            if (id <= 0L) continue
            val prev = map[id]
            if (prev == null || prev < nowMs || nowMs - prev > 3_600_000L) {
                map[id] = nowMs
                changed = true
            }
        }
        if (!changed) return
        pruneBoundedTimestampMapLocked(map, nowMs, REPORTED_IMPRESSIONS_MAX_AGE_MS, MAX_REPORTED_IMPRESSIONS)
        saveTimestampMapLocked(context, FILE_REPORTED_IMPRESSIONS, map)
    }

    fun isOpenedOrRated(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(io.lock) {
        isOpenedOrRatedLocked(context, novelId, nowMs)
    }

    internal fun isOpenedOrRatedLocked(
        context: Context,
        novelId: Long,
        nowMs: Long,
    ): Boolean = marksStore.loadMarksLocked(context).containsKey(novelId) ||
        loadConsumedLocked(context, nowMs).containsKey(novelId)

    fun isConsumed(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = isOpenedOrRated(context, novelId, nowMs)

    fun shouldFilterByReadOrOpenedOrRated(
        context: Context,
        novel: Novel,
        keepLastClickedId: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (keepLastClickedId != null && novel.id == keepLastClickedId) {
            return marksStore.isHiddenByFeedback(context, novel.id)
        }
        return isOpenedOrRated(context, novel.id, nowMs) ||
            ReaderProgressStore.peekReadingPercent(novel.id, novel.text_length) != null
    }

    fun shouldFilterInTasteFeed(
        context: Context,
        novel: Novel,
        keepLastClickedId: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        synchronized(io.lock) {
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
        synchronized(io.lock) {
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
        return synchronized(io.lock) {
            loadLastClickedLocked(context)[pageKey]?.takeIf { it > 0L }
        }
    }

    fun getLastClickedNovelTimeMs(context: Context, pageKey: String): Long? {
        if (pageKey.isBlank()) return null
        return synchronized(io.lock) {
            loadLastClickedTimeLocked(context)[pageKey]?.takeIf { it > 0L }
        }
    }

    fun clearLastClickedNovel(context: Context, pageKey: String) {
        if (pageKey.isBlank()) return
        synchronized(io.lock) {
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
    ): Int = synchronized(io.lock) {
        clearLegacyScrolledCacheLocked(context)
        val union = HashSet<Long>(marksStore.loadMarksLocked(context).keys)
        union.addAll(loadConsumedLocked(context, nowMs).keys)
        union.size
    }

    internal fun clearConsumedLocked(context: Context) {
        cachedConsumed = HashMap()
        legacyScrolledCleared = true
        saveTimestampMapLocked(context, FILE_CONSUMED, emptyMap())
        saveTimestampMapLocked(context, FILE_SCROLLED_PAST, emptyMap())
    }

    internal fun clearLegacyScrolledCacheLocked(context: Context) {
        if (legacyScrolledCleared) return
        legacyScrolledCleared = true
        val f = File(io.dir(context), FILE_SCROLLED_PAST)
        if (!f.isFile) return
        val raw = runCatching { f.readText(Charsets.UTF_8).trim() }.getOrDefault("")
        if (raw.isNotEmpty() && raw != "{}") {
            saveTimestampMapLocked(context, FILE_SCROLLED_PAST, emptyMap())
            val emptyEnvelope = JSONObject().apply {
                put("savedAt", 0L)
                put("novels", JSONArray())
            }
            io.atomicWrite(File(io.dir(context), PnrStoreIo.FILE_FEED_CACHE), emptyEnvelope.toString())
            val emptyPool = JSONObject().apply {
                put("savedAt", 0L)
                put("items", JSONArray())
            }
            io.atomicWrite(File(io.dir(context), PnrStoreIo.FILE_CANDIDATE_POOL), emptyPool.toString())
        }
    }

    internal fun loadConsumedLocked(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): MutableMap<Long, Long> {
        cachedConsumed?.let { existing ->
            if (pruneBoundedTimestampMapLocked(existing, nowMs, CONSUMED_MAX_AGE_MS, MAX_CONSUMED_IDS)) {
                saveTimestampMapLocked(context, FILE_CONSUMED, existing)
            }
            return existing
        }
        return loadTimestampMapLocked(
            context,
            FILE_CONSUMED,
            nowMs,
            CONSUMED_MAX_AGE_MS,
            MAX_CONSUMED_IDS,
        ).also { cachedConsumed = it }
    }

    private fun loadReportedImpressionsLocked(
        context: Context,
        nowMs: Long,
    ): MutableMap<Long, Long> {
        cachedReportedImpressions?.let { existing ->
            if (pruneBoundedTimestampMapLocked(
                    existing,
                    nowMs,
                    REPORTED_IMPRESSIONS_MAX_AGE_MS,
                    MAX_REPORTED_IMPRESSIONS,
                )
            ) {
                saveTimestampMapLocked(context, FILE_REPORTED_IMPRESSIONS, existing)
            }
            return existing
        }
        return loadTimestampMapLocked(
            context,
            FILE_REPORTED_IMPRESSIONS,
            nowMs,
            REPORTED_IMPRESSIONS_MAX_AGE_MS,
            MAX_REPORTED_IMPRESSIONS,
        ).also { cachedReportedImpressions = it }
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
        pruneBoundedTimestampMapLocked(map, nowMs, CONSUMED_MAX_AGE_MS, MAX_CONSUMED_IDS)
        saveTimestampMapLocked(context, fileName, map)
    }

    private fun loadTimestampMapLocked(
        context: Context,
        fileName: String,
        nowMs: Long,
        maxAgeMs: Long,
        maxEntries: Int,
    ): MutableMap<Long, Long> {
        val map = HashMap<Long, Long>()
        val f = File(io.dir(context), fileName)
        var dirty = false
        if (f.isFile) {
            runCatching {
                val obj = JSONObject(f.readText(Charsets.UTF_8))
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val id = k.toLongOrNull() ?: continue
                    val ts = obj.optLong(k, 0L)
                    if (ts > 0L && nowMs - ts <= maxAgeMs) {
                        map[id] = ts
                    } else {
                        dirty = true
                    }
                }
            }.onFailure {
                Timber.w(it, "PNR load %s failed", fileName)
            }
        }
        if (pruneBoundedTimestampMapLocked(map, nowMs, maxAgeMs, maxEntries) || dirty) {
            saveTimestampMapLocked(context, fileName, map)
        }
        return map
    }

    private fun pruneBoundedTimestampMapLocked(
        map: MutableMap<Long, Long>,
        nowMs: Long,
        maxAgeMs: Long,
        maxEntries: Int,
    ): Boolean {
        var modified = false
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value <= 0L || nowMs - e.value > maxAgeMs) {
                it.remove()
                modified = true
            }
        }
        if (map.size > maxEntries) {
            val dropCount = map.size - maxEntries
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
        io.atomicWrite(File(io.dir(context), fileName), obj.toString())
    }

    private fun loadLastClickedLocked(context: Context): MutableMap<String, Long> {
        cachedLastClicked?.let { return it }
        val map = LinkedHashMap<String, Long>()
        val f = File(io.dir(context), FILE_LAST_CLICKED)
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
        io.atomicWrite(File(io.dir(context), FILE_LAST_CLICKED), obj.toString())
    }

    private fun loadLastClickedTimeLocked(context: Context): MutableMap<String, Long> {
        cachedLastClickedTime?.let { return it }
        val map = LinkedHashMap<String, Long>()
        val f = File(io.dir(context), FILE_LAST_CLICKED_TIME)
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
        io.atomicWrite(File(io.dir(context), FILE_LAST_CLICKED_TIME), obj.toString())
    }

    internal fun resetMemoryCacheForTests() {
        clickedInSession.clear()
        reportedProgressInSession.clear()
        cachedConsumed = null
        legacyScrolledCleared = false
        cachedLastClicked = null
        cachedLastClickedTime = null
        cachedReportedImpressions = null
    }

    companion object {
        private const val FILE_CONSUMED = "consumed_novels.json"
        private const val FILE_SCROLLED_PAST = "scrolled_novels.json"
        private const val FILE_LAST_CLICKED = "last_clicked_by_page.json"
        private const val FILE_LAST_CLICKED_TIME = "last_clicked_time_by_page.json"
        private const val FILE_REPORTED_IMPRESSIONS = "reported_impressions.json"
        private const val MAX_CONSUMED_IDS = 3000
        private const val MAX_LAST_CLICKED_PAGES = 100
        private const val MAX_REPORTED_IMPRESSIONS = 4000
        private const val CONSUMED_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L
        private const val REPORTED_IMPRESSIONS_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
    }
}
