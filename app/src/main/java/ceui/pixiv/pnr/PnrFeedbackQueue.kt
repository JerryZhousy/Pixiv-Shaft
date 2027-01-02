package ceui.pixiv.pnr

import android.content.Context
import ceui.loxia.Novel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 离线回传操作队列（`pending_ops.json`）与作品同步序列化。
 */
@Singleton
class PnrFeedbackQueue @Inject constructor(
    private val io: PnrStoreIo,
) {
    fun newOpId(prefix: String): String =
        "$prefix-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"

    fun pendingCount(context: Context): Int = synchronized(io.lock) {
        readOpsArrayLocked(context).length()
    }

    fun readPendingOps(context: Context): List<JSONObject> = synchronized(io.lock) {
        val arr = readOpsArrayLocked(context)
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(it) }
        }
        out
    }

    fun removeOpsByIds(
        context: Context,
        doneIds: Set<String>,
        onTagBlockRemovedLocked: ((Context, JSONArray) -> Unit)? = null,
    ) {
        if (doneIds.isEmpty()) return
        synchronized(io.lock) {
            val arr = readOpsArrayLocked(context)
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
            writeOpsArrayLocked(context, kept)
            if (removedTagBlock) {
                onTagBlockRemovedLocked?.invoke(context, kept)
            }
        }
    }

    internal fun readOpsArrayLocked(context: Context): JSONArray {
        val f = File(io.dir(context), FILE_OPS)
        if (!f.isFile) return JSONArray()
        return runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrElse { JSONArray() }
    }

    internal fun writeOpsArrayLocked(context: Context, arr: JSONArray) {
        io.atomicWrite(File(io.dir(context), FILE_OPS), arr.toString())
    }

    internal fun appendOpLocked(context: Context, op: JSONObject) {
        val arr = readOpsArrayLocked(context)
        arr.put(op)
        // 超限时按优先级淘汰最老的低价值操作（impression → click/read_progress → 其余高价值操作）
        val trimmed = if (arr.length() > MAX_QUEUED_OPS) {
            val dropNeeded = arr.length() - MAX_QUEUED_OPS
            val dropIndices = HashSet<Int>(dropNeeded)
            for (tier in 0..2) {
                if (dropIndices.size >= dropNeeded) break
                for (i in 0 until arr.length()) {
                    if (dropIndices.size >= dropNeeded) break
                    val item = arr.optJSONObject(i) ?: continue
                    if (opEvictionPriority(item) == tier) {
                        dropIndices.add(i)
                    }
                }
            }
            JSONArray().apply {
                for (i in 0 until arr.length()) {
                    if (i !in dropIndices) put(arr.get(i))
                }
            }
        } else {
            arr
        }
        writeOpsArrayLocked(context, trimmed)
    }

    fun novelToSyncJson(novel: Novel, includeCaption: Boolean = true): JSONObject {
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
            if (includeCaption) {
                put("caption", novel.caption ?: "")
            }
            put("user", userObj)
            put("tags", tagsArr)
            put("text_length", novel.text_length ?: 0)
            put("total_bookmarks", novel.total_bookmarks ?: 0)
            put("total_view", novel.total_view ?: 0)
            if (seriesObj != null) put("series", seriesObj)
            put("create_date", novel.create_date ?: "")
            put("is_bookmarked", novel.is_bookmarked == true)
            put("x_restrict", maxOf(novel.x_restrict ?: 0, if (novel.is_x_restricted == true) 1 else 0))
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
            xRestrict = maxOf(novel.x_restrict ?: 0, if (novel.is_x_restricted == true) 1 else 0),
        )
    }

    private fun opEvictionPriority(obj: JSONObject): Int = when (obj.optString("kind")) {
        "impression" -> 0
        "click", "read_progress" -> 1
        else -> 2
    }

    companion object {
        private const val FILE_OPS = "pending_ops.json"
        private const val MAX_QUEUED_OPS = 2000
    }
}
