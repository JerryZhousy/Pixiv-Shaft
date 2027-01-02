package ceui.pixiv.pnr

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 共享的 PNR 本地文件读写锁、原子写入与 JSON 转换工具。
 * 所有子 Store 复用同一把 [lock]，确保跨表事务（打分/撤回/对账/合并候选）完全原子且无死锁。
 */
@Singleton
class PnrStoreIo @Inject constructor() {

    val lock: Any = Any()

    fun dir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

    fun atomicWrite(target: File, text: String) {
        val parent = target.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun jsonArrayToLongList(arr: JSONArray?): List<Long> {
        if (arr == null) return emptyList()
        val out = ArrayList<Long>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optLong(i, 0L)
            if (v > 0L) out.add(v)
        }
        return out
    }

    fun jsonObjToLongLongMap(obj: JSONObject?): MutableMap<Long, Long> {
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

    fun jsonObjToStringLongMap(obj: JSONObject?): MutableMap<String, Long> {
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

    fun longMapToJson(map: Map<Long, Long>): JSONObject = JSONObject().apply {
        for ((k, v) in map) {
            if (k > 0L && v > 0L) put(k.toString(), v)
        }
    }

    fun stringLongMapToJson(map: Map<String, Long>): JSONObject = JSONObject().apply {
        for ((k, v) in map) {
            if (k.isNotBlank() && v > 0L) put(k, v)
        }
    }

    companion object {
        const val DIR_NAME = "pnr"
        const val SOURCE_BOOKMARK = "bookmark"
        const val FILE_FEED_CACHE = "feed_cache.json"
        const val FILE_CANDIDATE_POOL = "candidate_pool.json"
    }
}
