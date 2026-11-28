package ceui.pixiv.pnr

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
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

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun ping(baseUrl: String): PnrPingResult {
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/sync/ping")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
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
            for (i in 0 until results.length()) {
                val r = results.optJSONObject(i) ?: continue
                val id = r.optString("id")
                if (id.isNotEmpty() && (r.optBoolean("ok", false) || r.optBoolean("permanent", false))) {
                    done.add(id)
                }
            }
            return PnrPushResult(
                received = obj.optInt("received", ops.size),
                applied = obj.optInt("applied", 0),
                doneIds = done,
            )
        }
    }

    private fun parseError(body: String, fallback: String): String {
        return runCatching {
            JSONObject(body).optString("error").takeIf { it.isNotBlank() } ?: fallback
        }.getOrDefault(fallback)
    }
}
