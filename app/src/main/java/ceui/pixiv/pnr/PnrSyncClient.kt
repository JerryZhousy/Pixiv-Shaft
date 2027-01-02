package ceui.pixiv.pnr

import com.google.gson.Gson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class PnrPingResult(
    val baseUrl: String,
    val revision: String,
    val modelTrainedAt: String,
    val weightsRevision: String,
    val titleEncoderReady: Boolean = false,
    val titleEncoderSha256: String = "",
)

data class PnrPushResult(
    val received: Int,
    val applied: Int,
    val doneIds: Set<String>,
    val succeededIds: Set<String> = doneIds,
    val errors: List<String> = emptyList(),
)

data class PnrRemoteCandidate(
    val novel: ceui.loxia.Novel,
    val source: String,
    val score: Double? = null,
)

data class PnrRemoteState(
    val marks: Map<Long, String>,
    val labeledIds: List<Long>,
    val blockedTags: List<String>,
    val hasBlockedTags: Boolean = true,
)

data class PnrRetrainStatus(
    val status: String,
    val step: String,
    val message: String,
    val revision: String,
    val alreadyRunning: Boolean = false,
)

class PnrHttpException(
    val code: Int,
    message: String,
) : IOException(message)

/**
 * 与电脑端 `server.py` 通信的轻量局域网 HTTP 客户端（直连，不走 Pixiv 代理拦截器）。
 */
object PnrSyncClient {

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val gson: Gson by lazy { Gson() }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** 局域网存活探测专用短超时客户端，避免电脑离线时拖慢候选地址轮询。 */
    private val pingClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(1000, TimeUnit.MILLISECONDS)
            .readTimeout(2500, TimeUnit.MILLISECONDS)
            .build()
    }

    fun ping(baseUrl: String): PnrPingResult {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/sync/ping")
            .get()
            .build()
        pingClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw PnrHttpException(resp.code, parseError(body, "HTTP ${resp.code}"))
            }
            val obj = JSONObject(body)
            if (!obj.optBoolean("ok", false)) {
                throw IOException("非推荐器服务端")
            }
            return PnrPingResult(
                baseUrl = baseUrl.trimEnd('/'),
                revision = obj.optString("revision", ""),
                modelTrainedAt = if (obj.isNull("model_trained_at")) "" else obj.optString("model_trained_at", ""),
                weightsRevision = if (obj.isNull("weights_revision")) "" else obj.optString("weights_revision", ""),
                titleEncoderReady = obj.optBoolean("title_encoder_ready", false),
                titleEncoderSha256 = if (obj.isNull("title_encoder_sha256")) "" else obj.optString("title_encoder_sha256", ""),
            )
        }
    }

    fun fetchWeights(baseUrl: String, password: String): String {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/model/weights")
            .header("X-PNR-Password", password)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw PnrHttpException(resp.code, parseError(body, "HTTP ${resp.code}"))
            }
            return body
        }
    }

    fun downloadTitleEncoderFile(
        baseUrl: String,
        password: String,
        path: String,
        destFile: File,
        expectedSha256: String = "",
    ): String {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}$path")
            .header("X-PNR-Password", password)
            .get()
            .build()
        val parent = destFile.parentFile ?: throw IOException("invalid dest path")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${destFile.name}.tmp")
        try {
            val sha = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    throw PnrHttpException(resp.code, parseError(err, "HTTP ${resp.code}"))
                }
                val body = resp.body ?: throw IOException("empty response body")
                val md = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(65536)
                var total = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            md.update(buf, 0, n)
                            output.write(buf, 0, n)
                            total += n
                        }
                    }
                }
                if (total <= 0L) throw IOException("downloaded empty file: $path")
                md.digest().joinToString("") { "%02x".format(it) }
            }
            if (expectedSha256.isNotEmpty() && sha != expectedSha256) {
                throw IOException("SHA-256 mismatch for $path")
            }
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
            return sha
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    fun pushOps(baseUrl: String, password: String, ops: List<JSONObject>): PnrPushResult {
        val payload = JSONObject().apply {
            put("ops", JSONArray(ops))
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/sync/push")
            .header("X-PNR-Password", password)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw PnrHttpException(resp.code, parseError(body, "HTTP ${resp.code}"))
            }
            val obj = JSONObject(body)
            val results = obj.optJSONArray("results") ?: JSONArray()
            val done = HashSet<String>(results.length())
            val succeeded = HashSet<String>(results.length())
            val errors = ArrayList<String>()
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val id = r.optString("id")
                val ok = r.optBoolean("ok", false)
                val permanent = r.optBoolean("permanent", false)
                if (!ok) {
                    val err = r.optString("error").trim()
                    if (err.isNotEmpty()) {
                        errors.add(if (id.isNotEmpty()) "$id: $err" else err)
                        Timber.tag("PNR").w(
                            "pushOps item failed id=%s permanent=%s error=%s",
                            id,
                            permanent,
                            err,
                        )
                    }
                }
                if (id.isNotEmpty() && ok) {
                    succeeded.add(id)
                }
                if (id.isNotEmpty() && (ok || permanent)) {
                    done.add(id)
                }
            }
            return PnrPushResult(
                received = obj.optInt("received", ops.size),
                applied = obj.optInt("applied", 0),
                doneIds = done,
                succeededIds = succeeded,
                errors = errors,
            )
        }
    }

    fun fetchCandidates(
        baseUrl: String,
        password: String,
        excludeIds: Collection<Long> = emptyList(),
        limit: Int = 250,
        perSource: Int = 60,
    ): List<PnrRemoteCandidate> {
        val exArr = JSONArray()
        for (id in excludeIds.asSequence().filter { it > 0L }.take(3000)) {
            exArr.put(id)
        }
        val payload = JSONObject().apply {
            put("limit", limit)
            put("per_source", perSource)
            put("exclude_ids", exArr)
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/sync/candidates")
            .header("X-PNR-Password", password)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 404) {
                // 兼容尚未升级 /api/sync/candidates 的旧版 server.py
                return emptyList()
            }
            if (!resp.isSuccessful) {
                throw PnrHttpException(resp.code, parseError(body, "HTTP ${resp.code}"))
            }
            val obj = JSONObject(body)
            val arr = obj.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<PnrRemoteCandidate>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val novelObj = item.optJSONObject("novel") ?: continue
                val novel = runCatching {
                    gson.fromJson(novelObj.toString(), ceui.loxia.Novel::class.java)
                }.getOrNull() ?: continue
                if (novel.id <= 0L) continue
                val src = PnrSources.normalize(item.optString("source", PnrSources.RECOMMENDED))
                val score = if (item.has("score") && !item.isNull("score")) {
                    item.optDouble("score")
                } else {
                    null
                }
                out.add(PnrRemoteCandidate(novel = novel, source = src, score = score))
            }
            return out
        }
    }

    fun fetchState(
        baseUrl: String,
        password: String,
        limit: Int = 5000,
    ): PnrRemoteState? {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/sync/state?limit=$limit")
            .header("X-PNR-Password", password)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 404) return null
            if (!resp.isSuccessful) {
                throw PnrHttpException(resp.code, parseError(body, "HTTP ${resp.code}"))
            }
            val obj = JSONObject(body)
            val marksObj = obj.optJSONObject("marks")
            val marks = HashMap<Long, String>()
            if (marksObj != null) {
                val keys = marksObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val id = k.toLongOrNull() ?: continue
                    val v = marksObj.optString(k).trim()
                    if (id > 0L && v.isNotEmpty()) marks[id] = v
                }
            }
            val labArr = obj.optJSONArray("labeled_ids")
            val labeledIds = ArrayList<Long>(labArr?.length() ?: 0)
            if (labArr != null) {
                for (i in 0 until labArr.length()) {
                    val id = labArr.optLong(i, 0L)
                    if (id > 0L) labeledIds.add(id)
                }
            }
            val hasBlockedTags = obj.has("blocked_tags") && !obj.isNull("blocked_tags")
            val blkArr = obj.optJSONArray("blocked_tags")
            val blocked = ArrayList<String>(blkArr?.length() ?: 0)
            if (blkArr != null) {
                for (i in 0 until blkArr.length()) {
                    val t = blkArr.optString(i).trim()
                    if (t.isNotEmpty()) blocked.add(t)
                }
            }
            return PnrRemoteState(
                marks = marks,
                labeledIds = labeledIds,
                blockedTags = blocked,
                hasBlockedTags = hasBlockedTags && blkArr != null,
            )
        }
    }

    fun triggerRetrain(
        baseUrl: String,
        password: String,
        collect: Boolean = true,
        tune: Boolean = true,
        train: Boolean = true,
    ): PnrRetrainStatus {
        val payload = JSONObject().apply {
            put("collect", collect)
            put("tune", tune)
            put("train", train)
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/admin/retrain")
            .header("X-PNR-Password", password)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw PnrHttpException(resp.code, parseError(body, "HTTP ${resp.code}"))
            }
            val obj = JSONObject(body)
            return PnrRetrainStatus(
                status = obj.optString("status", "running"),
                step = obj.optString("step", ""),
                message = obj.optString("message", ""),
                revision = obj.optString("revision", ""),
                alreadyRunning = obj.optBoolean("already_running", false),
            )
        }
    }

    fun fetchRetrainStatus(baseUrl: String, password: String): PnrRetrainStatus {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/admin/retrain/status")
            .header("X-PNR-Password", password)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw PnrHttpException(resp.code, parseError(body, "HTTP ${resp.code}"))
            }
            val obj = JSONObject(body)
            return PnrRetrainStatus(
                status = obj.optString("status", "idle"),
                step = obj.optString("step", ""),
                message = obj.optString("message", ""),
                revision = obj.optString("revision", ""),
            )
        }
    }

    private fun parseError(body: String, fallback: String): String {
        return runCatching {
            JSONObject(body).optString("error").takeIf { it.isNotBlank() } ?: fallback
        }.getOrDefault(fallback)
    }
}
