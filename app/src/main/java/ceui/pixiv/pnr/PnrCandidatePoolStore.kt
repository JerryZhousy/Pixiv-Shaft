package ceui.pixiv.pnr

import android.content.Context
import ceui.loxia.Novel
import ceui.pixiv.ui.novel.reader.ReaderProgressStore
import com.google.gson.Gson
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * 持久候选池（`candidate_pool.json` / 旧 `feed_cache.json`）、通道冷却状态（`source_state.json`）、
 * 作品来源映射（`novel_sources.json`）与通道统计（`channel_stats.json`）。
 */
@Singleton
class PnrCandidatePoolStore @Inject constructor(
    private val io: PnrStoreIo,
    private val marksStore: PnrMarksStore,
    private val consumptionStore: PnrConsumptionStore,
) {
    private val feedGson: Gson by lazy { Gson() }

    @Volatile
    private var cachedNovelSources: MutableMap<Long, String>? = null

    @Volatile
    private var cachedChannelStats: MutableMap<String, PnrChannelStat>? = null

    fun saveFeedCache(
        context: Context,
        novels: List<Novel>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val entries = synchronized(io.lock) {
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
        synchronized(io.lock) {
            saveCandidatePoolLocked(context, entries, nowMs)
        }
    }

    internal fun saveCandidatePoolLocked(
        context: Context,
        entries: List<PnrCandidateEntry>,
        nowMs: Long,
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
        recordNovelSourcesLocked(
            context,
            trimmed.associate { it.novel.id to it.source },
        )
        io.atomicWrite(File(io.dir(context), PnrStoreIo.FILE_CANDIDATE_POOL), envelope.toString())
    }

    fun loadCandidatePool(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PnrCandidateEntry> = synchronized(io.lock) {
        loadCandidatePoolLocked(context, nowMs)
    }

    internal fun loadCandidatePoolLocked(
        context: Context,
        nowMs: Long,
    ): List<PnrCandidateEntry> {
        consumptionStore.clearLegacyScrolledCacheLocked(context)
        val poolFile = File(io.dir(context), PnrStoreIo.FILE_CANDIDATE_POOL)
        if (poolFile.isFile) {
            return runCatching {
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
        return loadLegacyFeedCacheLocked(context, nowMs)
    }

    private fun loadLegacyFeedCacheLocked(context: Context, nowMs: Long): List<PnrCandidateEntry> {
        val f = File(io.dir(context), PnrStoreIo.FILE_FEED_CACHE)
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

    fun mergeCandidates(
        context: Context,
        incoming: List<PnrCandidateEntry>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        if (incoming.isEmpty()) return 0
        return synchronized(io.lock) {
            val existing = loadCandidatePoolLocked(context, nowMs)
            val existingIds = existing.mapTo(HashSet(existing.size)) { it.novel.id }
            val filteredIncoming = ArrayList<PnrCandidateEntry>(incoming.size)
            var newlyAdded = 0
            for (entry in incoming) {
                val id = entry.novel.id
                if (id <= 0L) continue
                if (entry.novel.is_muted == true) continue
                if (marksStore.isHiddenByFeedbackLocked(context, id) ||
                    consumptionStore.isOpenedOrRatedLocked(context, id, nowMs)
                ) {
                    continue
                }
                if (ReaderProgressStore.peekReadingPercent(id, entry.novel.text_length) != null) continue
                filteredIncoming.add(entry)
                if (id !in existingIds) {
                    newlyAdded++
                }
            }
            if (filteredIncoming.isEmpty()) return@synchronized 0
            saveCandidatePoolLocked(context, filteredIncoming + existing, nowMs)
            newlyAdded
        }
    }

    fun readCandidateExcludeIds(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Long> = synchronized(io.lock) {
        val poolIds = loadCandidatePoolLocked(context, nowMs).map { it.novel.id }
        val out = LinkedHashSet<Long>(poolIds.size + 128)
        out.addAll(poolIds)
        val recentConsumed = consumptionStore.loadConsumedLocked(context, nowMs)
            .entries
            .sortedByDescending { it.value }
        for ((id, _) in recentConsumed) {
            out.add(id)
        }
        out.addAll(marksStore.loadMarksLocked(context).keys)
        out.toList()
    }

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

    fun loadChannelStats(context: Context): Map<String, PnrChannelStat> = synchronized(io.lock) {
        loadChannelStatsLocked(context).toMap()
    }

    fun recordNovelSources(context: Context, entries: Map<Long, String>) {
        if (entries.isEmpty()) return
        synchronized(io.lock) {
            recordNovelSourcesLocked(context, entries)
        }
    }

    fun getNovelSource(context: Context, novelId: Long): String? = synchronized(io.lock) {
        getNovelSourceLocked(context, novelId)
    }

    internal fun getNovelSourceLocked(context: Context, novelId: Long): String? =
        loadNovelSourcesLocked(context)[novelId]

    internal fun resolveSourceLocked(context: Context, novelId: Long, requested: String): String {
        val clean = requested.trim()
        if (clean == PnrStoreIo.SOURCE_BOOKMARK) {
            return loadNovelSourcesLocked(context)[novelId] ?: PnrStoreIo.SOURCE_BOOKMARK
        }
        if (clean.isNotEmpty() && clean != PnrSources.RECOMMENDED) {
            return clean
        }
        return loadNovelSourcesLocked(context)[novelId] ?: PnrSources.RECOMMENDED
    }

    fun loadSourceState(context: Context): PnrSourceState = synchronized(io.lock) {
        val f = File(io.dir(context), FILE_SOURCE_STATE)
        if (!f.isFile) return@synchronized PnrSourceState()
        return@synchronized runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            PnrSourceState(
                lastPeersFetchAt = obj.optLong("lastPeersFetchAt", 0L),
                cachedPeerIds = io.jsonArrayToLongList(obj.optJSONArray("cachedPeerIds")),
                peerFetchedAt = io.jsonObjToLongLongMap(obj.optJSONObject("peerFetchedAt")),
                authorFetchedAt = io.jsonObjToLongLongMap(obj.optJSONObject("authorFetchedAt")),
                seriesFetchedAt = io.jsonObjToLongLongMap(obj.optJSONObject("seriesFetchedAt")),
                lastWatchlistFetchAt = obj.optLong("lastWatchlistFetchAt", 0L),
                watchlistSeriesIds = io.jsonArrayToLongList(obj.optJSONArray("watchlistSeriesIds")),
                tagFetchedAt = io.jsonObjToStringLongMap(obj.optJSONObject("tagFetchedAt")),
                tagCursor = obj.optInt("tagCursor", 0),
                followedUsersSyncedAt = obj.optLong("followedUsersSyncedAt", 0L),
                followedUserIds = io.jsonArrayToLongList(obj.optJSONArray("followedUserIds")).toSet(),
            )
        }.onFailure {
            Timber.w(it, "PNR load source state failed")
        }.getOrElse { PnrSourceState() }
    }

    fun saveSourceState(context: Context, state: PnrSourceState) {
        val obj = JSONObject().apply {
            put("lastPeersFetchAt", state.lastPeersFetchAt)
            put("cachedPeerIds", JSONArray(state.cachedPeerIds))
            put("peerFetchedAt", io.longMapToJson(state.peerFetchedAt))
            put("authorFetchedAt", io.longMapToJson(state.authorFetchedAt))
            put("seriesFetchedAt", io.longMapToJson(state.seriesFetchedAt))
            put("lastWatchlistFetchAt", state.lastWatchlistFetchAt)
            put("watchlistSeriesIds", JSONArray(state.watchlistSeriesIds))
            put("tagFetchedAt", io.stringLongMapToJson(state.tagFetchedAt))
            put("tagCursor", state.tagCursor)
            put("followedUsersSyncedAt", state.followedUsersSyncedAt)
            put("followedUserIds", JSONArray(state.followedUserIds.toList()))
        }
        synchronized(io.lock) {
            io.atomicWrite(File(io.dir(context), FILE_SOURCE_STATE), obj.toString())
        }
    }

    internal fun clearPoolAndSourceStateLocked(context: Context) {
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
        io.atomicWrite(File(io.dir(context), FILE_SOURCE_STATE), "{}")
    }

    private fun loadNovelSourcesLocked(context: Context): MutableMap<Long, String> {
        cachedNovelSources?.let { return it }
        val map = LinkedHashMap<Long, String>()
        val f = File(io.dir(context), FILE_NOVEL_SOURCES)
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
        io.atomicWrite(File(io.dir(context), FILE_NOVEL_SOURCES), obj.toString())
    }

    private fun loadChannelStatsLocked(context: Context): MutableMap<String, PnrChannelStat> {
        cachedChannelStats?.let { return it }
        val map = LinkedHashMap<String, PnrChannelStat>()
        val f = File(io.dir(context), FILE_CHANNEL_STATS)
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

    internal fun bumpChannelStatLocked(
        context: Context,
        rawSource: String,
        impressionsDelta: Int = 0,
        clicksDelta: Int = 0,
        likesDelta: Int = 0,
        dislikesDelta: Int = 0,
    ) {
        if (rawSource.trim() == PnrStoreIo.SOURCE_BOOKMARK) return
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
        io.atomicWrite(File(io.dir(context), FILE_CHANNEL_STATS), obj.toString())
    }

    internal fun applyVerdictStatDeltaLocked(
        context: Context,
        source: String,
        verdict: String,
        delta: Int,
    ) {
        when (verdict) {
            "like" -> bumpChannelStatLocked(context, source, likesDelta = delta)
            "dislike", "not_interested" -> bumpChannelStatLocked(context, source, dislikesDelta = delta)
        }
    }

    internal fun resetMemoryCacheForTests() {
        cachedNovelSources = null
        cachedChannelStats = null
    }

    companion object {
        private const val FILE_SOURCE_STATE = "source_state.json"
        private const val FILE_NOVEL_SOURCES = "novel_sources.json"
        private const val FILE_CHANNEL_STATS = "channel_stats.json"
        private const val MAX_CACHED_FEED = 600
        private const val MAX_NOVEL_SOURCES = 4000
        private const val FEED_CACHE_MAX_AGE_MS = 14L * 24L * 60L * 60L * 1000L
    }
}
