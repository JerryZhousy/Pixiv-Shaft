package ceui.pixiv.pnr

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import ceui.loxia.Novel
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import com.google.gson.Gson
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
 * - `feed_cache.json`：已抓取并打分排序、尚未被读过/翻过/点开的口味推荐缓存列表
 * - `consumed_novels.json`：已点开 / 已翻过 / 已读 / 已评价的作品 ID 记录（带时间窗淘汰）
 */
object PnrStore {

    private const val DIR_NAME = "pnr"
    private const val FILE_WEIGHTS = "weights.json"
    private const val FILE_OPS = "pending_ops.json"
    private const val FILE_MARKS = "local_marks.json"
    private const val FILE_BLOCKED = "local_blocked_tags.json"
    private const val FILE_FEED_CACHE = "feed_cache.json"
    private const val FILE_CONSUMED = "consumed_novels.json"
    private const val FILE_SCROLLED_PAST = "scrolled_novels.json"
    private const val FILE_LAST_CLICKED = "last_clicked_by_page.json"
    private const val MAX_QUEUED_OPS = 2000
    private const val MAX_CACHED_FEED = 200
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
    private var cachedConsumed: MutableMap<Long, Long>? = null

    @Volatile
    private var cachedScrolledPast: MutableMap<Long, Long>? = null

    @Volatile
    private var cachedLastClicked: MutableMap<String, Long>? = null

    private val prevMarksInSession = HashMap<Long, String?>()

    private val marksRevisionCounter = AtomicInteger()
    private val marksRevisionLiveData = MutableLiveData(0)

    val marksRevision: Int
        get() = marksRevisionCounter.get()

    val marksRevisionLive: LiveData<Int>
        get() = marksRevisionLiveData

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
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") !in doneIds) {
                    kept.put(obj)
                }
            }
            atomicWrite(File(dir(context), FILE_OPS), kept.toString())
        }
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

            val op = JSONObject().apply {
                put("id", newOpId("fb"))
                put("kind", "feedback")
                put("novel_id", novel.id)
                put("verdict", verdict)
                put("ts", now)
                put("source", source)
                put("novel", novelToSyncJson(novel))
            }
            appendOpLocked(context, op)
        }
        marksRevisionLiveData.postValue(marksRevisionCounter.incrementAndGet())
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
            }

            if (restored == null && !hasClickOp) {
                val consumed = loadConsumedLocked(context, now)
                if (consumed.remove(novelId) != null) {
                    saveTimestampMapLocked(context, FILE_CONSUMED, consumed)
                }
            }
        }
        marksRevisionLiveData.postValue(marksRevisionCounter.incrementAndGet())
        return restored
    }

    fun enqueueClick(
        context: Context,
        novel: Novel,
        source: String = "recommended_recent",
    ) {
        val now = System.currentTimeMillis()
        val op = JSONObject().apply {
            put("id", newOpId("clk"))
            put("kind", "click")
            put("novel_id", novel.id)
            put("ts", now)
            put("source", source)
            put("novel", novelToSyncJson(novel))
        }
        synchronized(lock) {
            markConsumedLocked(context, listOf(novel.id), now)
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

    fun markScrolledPast(
        context: Context,
        novelIds: Collection<Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (novelIds.isEmpty()) return
        synchronized(lock) {
            val map = loadScrolledLocked(context, nowMs)
            markTimestampMapLocked(context, FILE_SCROLLED_PAST, map, novelIds, nowMs)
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

    /** 任意已消费状态：已评价 / 已点开 / 已在口味推荐流中翻过。 */
    fun isConsumed(
        context: Context,
        novelId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = synchronized(lock) {
        loadMarksLocked(context).containsKey(novelId) ||
            loadConsumedLocked(context, nowMs).containsKey(novelId) ||
            loadScrolledLocked(context, nowMs).containsKey(novelId)
    }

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

    /** 「口味推荐」流过滤：过滤已读 / 已翻过 / 已点开 / 已评价（保留本页上次点击的最后一个作品以便下次标出）。 */
    fun shouldFilterInTasteFeed(
        context: Context,
        novel: Novel,
        keepLastClickedId: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (keepLastClickedId != null && novel.id == keepLastClickedId) {
            return isHiddenByFeedback(context, novel.id)
        }
        return isConsumed(context, novel.id, nowMs) ||
            ReaderProgressStore.peekReadingPercent(novel.id, novel.text_length) != null
    }

    fun setLastClickedNovelId(context: Context, pageKey: String, novelId: Long) {
        if (pageKey.isBlank() || novelId <= 0L) return
        synchronized(lock) {
            val map = loadLastClickedLocked(context)
            if (map[pageKey] == novelId) return
            map.remove(pageKey)
            map[pageKey] = novelId
            while (map.size > MAX_LAST_CLICKED_PAGES) {
                val oldestKey = map.keys.firstOrNull() ?: break
                map.remove(oldestKey)
            }
            saveLastClickedLocked(context, map)
        }
    }

    fun getLastClickedNovelId(context: Context, pageKey: String): Long? {
        if (pageKey.isBlank()) return null
        return synchronized(lock) {
            loadLastClickedLocked(context)[pageKey]?.takeIf { it > 0L }
        }
    }

    fun consumedCount(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = synchronized(lock) {
        val union = HashSet(loadConsumedLocked(context, nowMs).keys)
        union.addAll(loadScrolledLocked(context, nowMs).keys)
        union.size
    }

    fun saveFeedCache(
        context: Context,
        novels: List<Novel>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val trimmed = novels.take(MAX_CACHED_FEED)
        val arrJson = runCatching { feedGson.toJson(trimmed) }.getOrNull() ?: return
        val envelope = JSONObject().apply {
            put("savedAt", nowMs)
            put("novels", JSONArray(arrJson))
        }
        synchronized(lock) {
            atomicWrite(File(dir(context), FILE_FEED_CACHE), envelope.toString())
        }
    }

    fun loadFeedCache(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Novel> = synchronized(lock) {
        val f = File(dir(context), FILE_FEED_CACHE)
        if (!f.isFile) return@synchronized emptyList()
        return@synchronized runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val savedAt = obj.optLong("savedAt", 0L)
            if (savedAt <= 0L || nowMs - savedAt > FEED_CACHE_MAX_AGE_MS) {
                return@runCatching emptyList()
            }
            val arr = obj.optJSONArray("novels") ?: return@runCatching emptyList()
            val decoded = feedGson.fromJson(arr.toString(), Array<Novel>::class.java)
            decoded?.filter { it.id > 0L }.orEmpty()
        }.onFailure {
            Timber.w(it, "PNR load feed cache failed")
        }.getOrElse { emptyList() }
    }

    fun feedCacheCount(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = loadFeedCache(context, nowMs).size

    fun clearFeedAndConsumedCache(context: Context) {
        synchronized(lock) {
            prevMarksInSession.clear()
            cachedConsumed = HashMap()
            cachedScrolledPast = HashMap()
            saveTimestampMapLocked(context, FILE_CONSUMED, emptyMap())
            saveTimestampMapLocked(context, FILE_SCROLLED_PAST, emptyMap())
            val emptyEnvelope = JSONObject().apply {
                put("savedAt", 0L)
                put("novels", JSONArray())
            }
            atomicWrite(File(dir(context), FILE_FEED_CACHE), emptyEnvelope.toString())
        }
    }

    @VisibleForTesting
    internal fun resetMemoryCacheForTests() {
        synchronized(lock) {
            prevMarksInSession.clear()
            cachedWeights = null
            cachedWeightsLoaded = false
            cachedMarks = null
            cachedBlockedTags = null
            cachedConsumed = null
            cachedScrolledPast = null
            cachedLastClicked = null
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

    private fun loadScrolledLocked(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): MutableMap<Long, Long> {
        cachedScrolledPast?.let { existing ->
            if (pruneConsumedLocked(existing, nowMs)) {
                saveTimestampMapLocked(context, FILE_SCROLLED_PAST, existing)
            }
            return existing
        }
        return loadTimestampMapLocked(context, FILE_SCROLLED_PAST, nowMs).also {
            cachedScrolledPast = it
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
}
