package ceui.pixiv.pnr

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * 显式评价（`local_marks.json`）、撤销历史栈（`local_mark_history.json`）、
 * 本地/远端屏蔽标签（`local_blocked_tags.json` / `remote_blocked_tags.json`）及修订流管理。
 */
@Singleton
class PnrMarksStore @Inject constructor(
    private val io: PnrStoreIo,
    private val weightsStore: PnrWeightsStore,
    private val feedbackQueue: PnrFeedbackQueue,
) {
    internal data class MarkPrevEntry(
        val verdict: String?,
        val statSource: String,
    )

    internal class MarkHistoryState(
        val statSource: LinkedHashMap<Long, String> = LinkedHashMap(),
        val prevStack: LinkedHashMap<Long, ArrayDeque<MarkPrevEntry>> = LinkedHashMap(),
    )

    @Volatile
    private var cachedMarks: MutableMap<Long, String>? = null

    @Volatile
    private var cachedBlockedTags: MutableSet<String>? = null

    @Volatile
    private var cachedUnblockedTags: MutableSet<String>? = null

    @Volatile
    private var cachedRemoteBlockedTags: MutableSet<String>? = null

    @Volatile
    private var cachedRemoteBlockedLoaded = false

    @Volatile
    private var cachedMarkHistory: MarkHistoryState? = null

    internal val prevMarksInSession = HashMap<Long, String?>()

    private val marksRevisionCounter = AtomicInteger()
    private val _marksRevision = MutableStateFlow(0)

    val marksRevision: Int
        get() = marksRevisionCounter.get()

    val marksRevisionFlow: StateFlow<Int> = _marksRevision.asStateFlow()

    internal fun bumpRevision(): Int {
        val next = marksRevisionCounter.incrementAndGet()
        _marksRevision.value = next
        PnrStore.syncMarksRevision(next)
        return next
    }

    fun getMark(context: Context, novelId: Long): String? = synchronized(io.lock) {
        loadMarksLocked(context)[novelId]
    }

    fun isHiddenByFeedback(context: Context, novelId: Long): Boolean = synchronized(io.lock) {
        isHiddenByFeedbackLocked(context, novelId)
    }

    internal fun isHiddenByFeedbackLocked(context: Context, novelId: Long): Boolean {
        val v = loadMarksLocked(context)[novelId] ?: return false
        return v == "dislike" || v == "not_interested"
    }

    fun enqueueTagBlock(
        context: Context,
        add: List<String> = emptyList(),
        remove: List<String> = emptyList(),
    ) {
        val addClean = add.map { it.trim() }.filter { it.isNotEmpty() }
        val remClean = remove.map { it.trim() }.filter { it.isNotEmpty() }
        if (addClean.isEmpty() && remClean.isEmpty()) return
        synchronized(io.lock) {
            val set = loadBlockedLocked(context)
            set.addAll(addClean)
            set.removeAll(remClean.toSet())
            saveBlockedLocked(context, set)

            val unblocked = loadUnblockedLocked(context)
            unblocked.addAll(remClean)
            unblocked.removeAll(addClean.toSet())

            val op = JSONObject().apply {
                put("id", feedbackQueue.newOpId("blk"))
                put("kind", "tag_block")
                put("ts", System.currentTimeMillis())
                if (addClean.isNotEmpty()) put("add", JSONArray(addClean))
                if (remClean.isNotEmpty()) put("remove", JSONArray(remClean))
            }
            feedbackQueue.appendOpLocked(context, op)
        }
        bumpRevision()
    }

    fun pendingRemovedBlockedTags(context: Context): Set<String> = synchronized(io.lock) {
        val out = LinkedHashSet<String>(loadUnblockedLocked(context))
        val remote = loadRemoteBlockedLocked(context)
        if (remote != null) {
            val weightsBase = weightsStore.getWeightsLocked(context)?.rules?.blockedTags.orEmpty()
            val pendingAdd = loadBlockedLocked(context)
            for (t in weightsBase) {
                val clean = t.trim()
                if (clean.isNotEmpty() && clean !in remote && clean !in pendingAdd) {
                    out.add(clean)
                }
            }
        }
        out
    }

    fun effectiveBlockedTags(context: Context, weights: PnrWeights? = weightsStore.getWeights(context)): List<String> =
        synchronized(io.lock) {
            val removed = loadUnblockedLocked(context)
            val base = loadRemoteBlockedLocked(context) ?: weights?.rules?.blockedTags.orEmpty()
            val out = LinkedHashSet<String>()
            for (t in base) {
                val clean = t.trim()
                if (clean.isNotEmpty() && clean !in removed) out.add(clean)
            }
            for (t in loadBlockedLocked(context)) {
                val clean = t.trim()
                if (clean.isNotEmpty() && clean !in removed) out.add(clean)
            }
            out.toList()
        }

    fun extraBlockedTags(context: Context): Set<String> = synchronized(io.lock) {
        val out = LinkedHashSet<String>()
        val remote = loadRemoteBlockedLocked(context)
        if (remote != null) {
            val weightsBase = weightsStore.getWeightsLocked(context)?.rules?.blockedTags?.toSet().orEmpty()
            val removed = loadUnblockedLocked(context)
            for (t in remote) {
                if (t !in weightsBase && t !in removed) out.add(t)
            }
        }
        out.addAll(loadBlockedLocked(context))
        out
    }

    internal fun clearRemoteBlockedLocked(context: Context) {
        cachedRemoteBlockedTags = null
        cachedRemoteBlockedLoaded = true
        File(io.dir(context), FILE_REMOTE_BLOCKED).delete()
    }

    internal fun updateRemoteBlockedLocked(context: Context, remoteBlockedTags: List<String>): Boolean {
        val normalized = LinkedHashSet<String>(remoteBlockedTags.size)
        for (t in remoteBlockedTags) {
            val clean = t.trim()
            if (clean.isNotEmpty()) normalized.add(clean)
        }
        val prevRemote = loadRemoteBlockedLocked(context)
        if (prevRemote != null && prevRemote == normalized) return false
        cachedRemoteBlockedTags = normalized
        cachedRemoteBlockedLoaded = true
        io.atomicWrite(
            File(io.dir(context), FILE_REMOTE_BLOCKED),
            JSONArray(normalized.toList()).toString(),
        )
        return true
    }

    /** 按仍未同步的 tag_block 队列重建本机增量屏蔽/解屏集合：已回传电脑的项以权威规则为准。 */
    internal fun rebuildPendingTagBlocksLocked(context: Context, remainingOps: JSONArray) {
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

    internal fun loadMarksLocked(context: Context): MutableMap<Long, String> {
        cachedMarks?.let { return it }
        val map = HashMap<Long, String>()
        val f = File(io.dir(context), FILE_MARKS)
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

    internal fun saveMarksLocked(context: Context, map: Map<Long, String>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k.toString(), v)
        io.atomicWrite(File(io.dir(context), FILE_MARKS), obj.toString())
    }

    internal fun loadBlockedLocked(context: Context): MutableSet<String> {
        cachedBlockedTags?.let { return it }
        val set = LinkedHashSet<String>()
        val f = File(io.dir(context), FILE_BLOCKED)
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

    internal fun loadUnblockedLocked(context: Context): MutableSet<String> {
        cachedUnblockedTags?.let { return it }
        val set = LinkedHashSet<String>()
        val ops = feedbackQueue.readOpsArrayLocked(context)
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
        io.atomicWrite(File(io.dir(context), FILE_BLOCKED), JSONArray(set.toList()).toString())
    }

    private fun loadRemoteBlockedLocked(context: Context): MutableSet<String>? {
        if (cachedRemoteBlockedLoaded) return cachedRemoteBlockedTags
        cachedRemoteBlockedLoaded = true
        val f = File(io.dir(context), FILE_REMOTE_BLOCKED)
        if (!f.isFile) {
            cachedRemoteBlockedTags = null
            return null
        }
        val parsed = runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val set = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val t = arr.optString(i).trim()
                if (t.isNotEmpty()) set.add(t)
            }
            set
        }.getOrNull()
        cachedRemoteBlockedTags = parsed
        return parsed
    }

    internal fun loadMarkHistoryLocked(context: Context): MarkHistoryState {
        cachedMarkHistory?.let { return it }
        val state = MarkHistoryState()
        val f = File(io.dir(context), FILE_MARK_HISTORY)
        if (f.isFile) {
            runCatching {
                val root = JSONObject(f.readText(Charsets.UTF_8))
                val srcObj = root.optJSONObject("stat_sources")
                if (srcObj != null) {
                    val keys = srcObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val id = k.toLongOrNull() ?: continue
                        val s = srcObj.optString(k).trim()
                        if (id > 0L && s.isNotEmpty()) state.statSource[id] = s
                    }
                }
                val prevObj = root.optJSONObject("prev_stacks")
                if (prevObj != null) {
                    val keys = prevObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val id = k.toLongOrNull() ?: continue
                        val arr = prevObj.optJSONArray(k) ?: continue
                        val deque = ArrayDeque<MarkPrevEntry>()
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val v = item.optString("v").trim().takeIf { it.isNotEmpty() }
                            val s = item.optString("s").trim()
                            deque.addLast(MarkPrevEntry(v, s))
                        }
                        if (id > 0L && deque.isNotEmpty()) state.prevStack[id] = deque
                    }
                }
            }.onFailure {
                Timber.w(it, "PNR load mark history failed")
            }
        }
        cachedMarkHistory = state
        return state
    }

    internal fun pushMarkPrevLocked(state: MarkHistoryState, novelId: Long, entry: MarkPrevEntry) {
        val deque = state.prevStack.remove(novelId) ?: ArrayDeque()
        deque.addLast(entry)
        while (deque.size > MAX_MARK_PREV_DEPTH) {
            deque.removeFirst()
        }
        state.prevStack[novelId] = deque
        while (state.prevStack.size > MAX_MARK_HISTORY) {
            val oldest = state.prevStack.keys.firstOrNull() ?: break
            state.prevStack.remove(oldest)
        }
        while (state.statSource.size > MAX_MARK_HISTORY) {
            val oldest = state.statSource.keys.firstOrNull() ?: break
            state.statSource.remove(oldest)
        }
    }

    internal fun popMarkPrevLocked(state: MarkHistoryState, novelId: Long): MarkPrevEntry? {
        val deque = state.prevStack[novelId] ?: return null
        if (deque.isEmpty()) {
            state.prevStack.remove(novelId)
            return null
        }
        val popped = deque.removeLast()
        if (deque.isEmpty()) {
            state.prevStack.remove(novelId)
        }
        return popped
    }

    internal fun saveMarkHistoryLocked(context: Context, state: MarkHistoryState) {
        val srcObj = JSONObject()
        for ((id, s) in state.statSource) {
            if (id > 0L && s.isNotEmpty()) srcObj.put(id.toString(), s)
        }
        val prevObj = JSONObject()
        for ((id, deque) in state.prevStack) {
            if (id <= 0L || deque.isEmpty()) continue
            val arr = JSONArray()
            for (e in deque) {
                arr.put(
                    JSONObject().apply {
                        put("v", e.verdict.orEmpty())
                        put("s", e.statSource)
                    }
                )
            }
            prevObj.put(id.toString(), arr)
        }
        val root = JSONObject().apply {
            put("stat_sources", srcObj)
            put("prev_stacks", prevObj)
        }
        io.atomicWrite(File(io.dir(context), FILE_MARK_HISTORY), root.toString())
    }

    internal fun resetMemoryCacheForTests() {
        prevMarksInSession.clear()
        cachedMarks = null
        cachedMarkHistory = null
        cachedBlockedTags = null
        cachedUnblockedTags = null
        cachedRemoteBlockedTags = null
        cachedRemoteBlockedLoaded = false
    }

    companion object {
        private const val FILE_MARKS = "local_marks.json"
        private const val FILE_MARK_HISTORY = "local_mark_history.json"
        private const val FILE_BLOCKED = "local_blocked_tags.json"
        private const val FILE_REMOTE_BLOCKED = "remote_blocked_tags.json"
        private const val MAX_MARK_PREV_DEPTH = 5
        private const val MAX_MARK_HISTORY = 1000
    }
}
