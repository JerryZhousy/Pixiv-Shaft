package ceui.pixiv.pnr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.LruCache
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.LongBuffer
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import timber.log.Timber

/**
 * 与 HuggingFace `Xenova/bge-small-zh-v1.5` (`BertNormalizer(lowercase=false, handle_chinese_chars=True)`
 * + `BertPreTokenizer` + WordPiece) 1:1 对齐的纯 Kotlin 分词器。
 */
class BertWordPieceTokenizer(vocabLines: List<String>) {

    private val vocab: HashMap<String, Int> = HashMap(vocabLines.size * 2)
    val clsId: Int
    val sepId: Int
    val unkId: Int
    val padId: Int

    init {
        for ((idx, line) in vocabLines.withIndex()) {
            val tok = line.trimEnd('\r', '\n')
            vocab[tok] = idx
        }
        clsId = vocab["[CLS]"] ?: 101
        sepId = vocab["[SEP]"] ?: 102
        unkId = vocab["[UNK]"] ?: 100
        padId = vocab["[PAD]"] ?: 0
    }

    fun encode(text: String, maxLen: Int = DEFAULT_MAX_LEN): IntArray {
        val cleaned = cleanAndPadCjk(text)
        val limit = max(2, maxLen) - 1
        val ids = ArrayList<Int>(min(limit + 1, 64))
        ids.add(clsId)
        for (tok in preTokenize(cleaned)) {
            val wps = wordpiece(tok)
            for (wp in wps) {
                if (ids.size >= limit) break
                ids.add(wp)
            }
            if (ids.size >= limit) break
        }
        ids.add(sepId)
        return ids.toIntArray()
    }

    private fun cleanAndPadCjk(text: String): String {
        val out = StringBuilder(text.length * 2)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == 0 || cp == 0xFFFD || isControl(cp)) continue
            when {
                isWhitespace(cp) -> out.append(' ')
                isChineseChar(cp) -> {
                    out.append(' ')
                    out.appendCodePoint(cp)
                    out.append(' ')
                }
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString()
    }

    private fun preTokenize(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        val tokens = ArrayList<String>()
        for (word in trimmed.split(WHITESPACE_SPLIT_RE)) {
            if (word.isEmpty()) continue
            val cur = StringBuilder()
            var i = 0
            while (i < word.length) {
                val cp = word.codePointAt(i)
                val cc = Character.charCount(cp)
                if (isPunctuation(cp)) {
                    if (cur.isNotEmpty()) {
                        tokens.add(cur.toString())
                        cur.setLength(0)
                    }
                    tokens.add(word.substring(i, i + cc))
                } else {
                    cur.appendCodePoint(cp)
                }
                i += cc
            }
            if (cur.isNotEmpty()) {
                tokens.add(cur.toString())
            }
        }
        return tokens
    }

    private fun wordpiece(token: String): List<Int> {
        if (token.length > 100) return listOf(unkId)
        val ids = ArrayList<Int>(4)
        var start = 0
        val n = token.length
        while (start < n) {
            var end = n
            var found: Int? = null
            while (start < end) {
                val sub = if (start == 0) {
                    token.substring(start, end)
                } else {
                    "##" + token.substring(start, end)
                }
                val tid = vocab[sub]
                if (tid != null) {
                    found = tid
                    break
                }
                // 避免在代理对中间截断
                end = token.offsetByCodePoints(end, -1)
            }
            if (found == null) return listOf(unkId)
            ids.add(found)
            start = end
        }
        return ids
    }

    companion object {
        const val DEFAULT_MAX_LEN = 64
        private val WHITESPACE_SPLIT_RE = Regex("\\s+")

        private fun isWhitespace(cp: Int): Boolean {
            if (cp == 0x20 || cp == 0x09 || cp == 0x0A || cp == 0x0D) return true
            return Character.getType(cp) == Character.SPACE_SEPARATOR.toInt()
        }

        private fun isControl(cp: Int): Boolean {
            if (cp == 0x09 || cp == 0x0A || cp == 0x0D) return false
            val t = Character.getType(cp)
            return t == Character.CONTROL.toInt() || t == Character.FORMAT.toInt()
        }

        private fun isPunctuation(cp: Int): Boolean {
            if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
            return when (Character.getType(cp)) {
                Character.CONNECTOR_PUNCTUATION.toInt(),
                Character.DASH_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
                Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt() -> true
                else -> false
            }
        }

        private fun isChineseChar(cp: Int): Boolean =
            cp in 0x4E00..0x9FFF ||
                cp in 0x3400..0x4DBF ||
                cp in 0x20000..0x2A6DF ||
                cp in 0x2A700..0x2B73F ||
                cp in 0x2B740..0x2B81F ||
                cp in 0x2B820..0x2CEAF ||
                cp in 0xF900..0xFAFF ||
                cp in 0x2F800..0x2FA1F
    }
}

/**
 * 手机端标题语义向量推理器（`bge-small-zh-v1.5` int8 ONNX + BertWordPieceTokenizer）。
 *
 * 模型文件从电脑端 `server.py`（`/api/model/title_encoder/`）按需局域网拉取并缓存在
 * `filesDir/pnr/title_encoder/`；尚未下载时返回空映射，由 `PnrWeights.score` 平滑降级。
 */
object PnrTitleEmbedder {

    private const val DIR_NAME = "pnr/title_encoder"
    private const val MODEL_FILE = "model_int8.onnx"
    private const val VOCAB_FILE = "vocab.txt"
    private const val META_FILE = "meta.json"
    private const val EMB_CACHE_FILE = "emb_cache.bin"
    private const val EMB_CACHE_MAGIC = 0x504E5245 // "PNRE"
    private const val EMB_CACHE_VERSION = 1
    private const val MAX_DISK_CACHE = 2000
    private const val DEFAULT_DIM = 512
    private const val BATCH_SIZE = 32

    private val lock = Any()
    private val cacheLock = Any()
    private val diskWriteLock = Any()
    private val cache = LruCache<String, FloatArray>(1024)
    private val diskIndex = LinkedHashMap<String, FloatArray>(256, 0.75f, true)

    @Volatile
    private var diskCacheLoaded = false

    @Volatile
    private var diskCacheTag: String = ""

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var tokenizer: BertWordPieceTokenizer? = null

    @Volatile
    private var loadedModelPath: String? = null

    fun encoderDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

    fun modelFile(context: Context): File = File(encoderDir(context), MODEL_FILE)
    fun vocabFile(context: Context): File = File(encoderDir(context), VOCAB_FILE)
    private fun metaFile(context: Context): File = File(encoderDir(context), META_FILE)
    internal fun embCacheFile(context: Context): File = File(encoderDir(context), EMB_CACHE_FILE)

    fun isReady(context: Context, spec: PnrTitleEncoderSpec? = null): Boolean {
        val mp = modelFile(context)
        val vp = vocabFile(context)
        if (!mp.isFile || mp.length() <= 0L || !vp.isFile || vp.length() <= 0L) return false
        if (spec == null) return true
        if (spec.modelSize > 0L && mp.length() != spec.modelSize) return false
        if (spec.vocabSize > 0L && vp.length() != spec.vocabSize) return false
        val mf = metaFile(context)
        if (mf.isFile) {
            val meta = runCatching { JSONObject(mf.readText(Charsets.UTF_8)) }.getOrNull()
            if (meta != null) {
                if (spec.modelSha256.isNotEmpty() &&
                    meta.optString("model_sha256") != spec.modelSha256
                ) {
                    return false
                }
                if (spec.vocabSha256.isNotEmpty() &&
                    meta.optString("vocab_sha256") != spec.vocabSha256
                ) {
                    return false
                }
                val metaModel = meta.optString("model", "").trim()
                if (spec.model.isNotEmpty() && metaModel.isNotEmpty() && metaModel != spec.model) {
                    return false
                }
                val metaDim = meta.optInt("dim", 0)
                if (spec.dim > 0 && metaDim > 0 && metaDim != spec.dim) {
                    return false
                }
                if (spec.modelSha256.isEmpty() && spec.model.isNotEmpty() && metaModel.isEmpty()) {
                    return false
                }
                if (spec.modelSha256.isEmpty() && spec.dim > 0 && metaDim <= 0) {
                    return false
                }
                if ((spec.model.isNotEmpty() && metaModel.isEmpty()) ||
                    (spec.dim > 0 && metaDim <= 0)
                ) {
                    writeMeta(
                        context,
                        meta.optString("model_sha256"),
                        meta.optString("vocab_sha256"),
                        model = spec.model,
                        dim = spec.dim,
                    )
                }
                return true
            }
        }
        // meta.json 缺失时现场核对一次 sha256 并补写（含 model 与 dim）
        val mSha = sha256File(mp)
        val vSha = sha256File(vp)
        if (spec.modelSha256.isNotEmpty() && mSha != spec.modelSha256) return false
        if (spec.vocabSha256.isNotEmpty() && vSha != spec.vocabSha256) return false
        writeMeta(context, mSha, vSha, model = spec.model, dim = spec.dim)
        return true
    }

    @JvmOverloads
    fun writeMeta(
        context: Context,
        modelSha256: String,
        vocabSha256: String,
        model: String = "",
        dim: Int = 0,
    ) {
        val obj = JSONObject().apply {
            put("model_sha256", modelSha256)
            put("vocab_sha256", vocabSha256)
            if (model.isNotEmpty()) put("model", model)
            if (dim > 0) put("dim", dim)
        }
        synchronized(diskWriteLock) {
            runCatching {
                val target = metaFile(context)
                val parent = target.parentFile ?: return@runCatching
                if (!parent.exists()) parent.mkdirs()
                val tmp = File(parent, "${target.name}.tmp")
                tmp.writeText(obj.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    target.writeText(obj.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    fun resetSession(context: Context? = null) {
        synchronized(lock) {
            runCatching { session?.close() }
            session = null
            tokenizer = null
            loadedModelPath = null
        }
        synchronized(cacheLock) {
            cache.evictAll()
            diskIndex.clear()
            diskCacheLoaded = false
            diskCacheTag = ""
        }
        context?.let { runCatching { embCacheFile(it).delete() } }
    }

    private fun currentModelTag(context: Context): String {
        val mf = metaFile(context)
        if (mf.isFile) {
            val sha = runCatching { JSONObject(mf.readText(Charsets.UTF_8)).optString("model_sha256", "") }
                .getOrDefault("")
            if (sha.isNotEmpty()) return sha
        }
        val mp = modelFile(context)
        return if (mp.isFile) "${mp.length()}-${mp.lastModified()}" else "none"
    }

    internal fun ensureDiskCacheLoaded(context: Context, dim: Int) {
        val tag = currentModelTag(context)
        if (diskCacheLoaded && diskCacheTag == tag) return
        synchronized(cacheLock) {
            if (diskCacheLoaded && diskCacheTag == tag) return
            cache.evictAll()
            diskIndex.clear()
            diskCacheTag = tag
            diskCacheLoaded = true
            val f = embCacheFile(context)
            if (!f.isFile || f.length() < 16L) return
            runCatching {
                DataInputStream(BufferedInputStream(FileInputStream(f), 32768)).use { dis ->
                    val magic = dis.readInt()
                    val ver = dis.readInt()
                    if (magic != EMB_CACHE_MAGIC || ver != EMB_CACHE_VERSION) return@use
                    val fileTag = dis.readUTF()
                    val fileDim = dis.readInt()
                    if (fileTag != tag || fileDim != dim) return@use
                    val count = dis.readInt().coerceIn(0, MAX_DISK_CACHE)
                    for (i in 0 until count) {
                        val key = dis.readUTF()
                        val vec = FloatArray(fileDim) { dis.readFloat() }
                        diskIndex[key] = vec
                        cache.put(key, vec)
                    }
                }
            }.onFailure {
                Timber.tag("PNR").d("Title emb disk cache ignored: %s", it.message)
            }
        }
    }

    internal fun saveDiskCache(context: Context, dim: Int) {
        val snapshot: List<Pair<String, FloatArray>>
        val tag: String
        synchronized(cacheLock) {
            tag = diskCacheTag.ifEmpty { currentModelTag(context) }
            while (diskIndex.size > MAX_DISK_CACHE) {
                val oldestKey = diskIndex.keys.firstOrNull() ?: break
                diskIndex.remove(oldestKey)
            }
            snapshot = diskIndex.entries.map { it.key to it.value }
        }
        if (snapshot.isEmpty()) return
        val target = embCacheFile(context)
        synchronized(diskWriteLock) {
            val tmp = File(target.parentFile ?: return, "${target.name}.tmp")
            runCatching {
                DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 32768)).use { dos ->
                    dos.writeInt(EMB_CACHE_MAGIC)
                    dos.writeInt(EMB_CACHE_VERSION)
                    dos.writeUTF(tag)
                    dos.writeInt(dim)
                    dos.writeInt(snapshot.size)
                    for ((k, vec) in snapshot) {
                        dos.writeUTF(k)
                        for (d in 0 until dim) {
                            dos.writeFloat(if (d < vec.size) vec[d] else 0f)
                        }
                    }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }.onFailure {
                runCatching { tmp.delete() }
                Timber.tag("PNR").d("Save title emb disk cache skipped: %s", it.message)
            }
        }
    }

    internal fun putCachedVector(context: Context, maxLen: Int, title: String, vec: FloatArray) {
        val key = "$maxLen\u0000${title.trim()}"
        synchronized(cacheLock) {
            if (!diskCacheLoaded) {
                diskCacheTag = currentModelTag(context)
                diskCacheLoaded = true
            }
            cache.put(key, vec)
            diskIndex[key] = vec
        }
    }

    private fun ensureLoaded(context: Context): Pair<OrtSession, BertWordPieceTokenizer>? {
        val mp = modelFile(context)
        val vp = vocabFile(context)
        if (!mp.isFile || mp.length() <= 0L || !vp.isFile || vp.length() <= 0L) return null
        val path = mp.absolutePath
        session?.let { s ->
            tokenizer?.let { t ->
                if (loadedModelPath == path) return s to t
            }
        }
        synchronized(lock) {
            val sExisting = session
            val tExisting = tokenizer
            if (sExisting != null && tExisting != null && loadedModelPath == path) {
                return sExisting to tExisting
            }
            return runCatching {
                runCatching { sExisting?.close() }
                val tok = BertWordPieceTokenizer(vp.readLines(Charsets.UTF_8))
                val env = OrtEnvironment.getEnvironment()
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                }
                val ortSess = env.createSession(path, opts)
                session = ortSess
                tokenizer = tok
                loadedModelPath = path
                ortSess to tok
            }.onFailure {
                Timber.tag("PNR").w(it, "Load title encoder failed")
            }.getOrNull()
        }
    }

    /**
     * 批量计算非空标题的 L2 归一化向量（命中内存 LRU 缓存的直接复用）。
     */
    fun embedBatch(
        context: Context,
        titles: List<String>,
        maxLen: Int = BertWordPieceTokenizer.DEFAULT_MAX_LEN,
        dim: Int = DEFAULT_DIM,
    ): Map<String, FloatArray> = embedBatchInternal(
        context = context,
        titles = titles,
        maxLen = maxLen,
        dim = dim,
        ensureActive = {
            if (Thread.currentThread().isInterrupted) {
                throw CancellationException("Title embedding interrupted")
            }
        },
    )

    /**
     * 支持协程取消检查的批量向量计算版本（每个 batch 与结果回填循环前调用 `coroutineContext.ensureActive()`）。
     */
    suspend fun embedBatchCancellable(
        context: Context,
        titles: List<String>,
        maxLen: Int = BertWordPieceTokenizer.DEFAULT_MAX_LEN,
        dim: Int = DEFAULT_DIM,
    ): Map<String, FloatArray> {
        val ctx = coroutineContext
        return embedBatchInternal(
            context = context,
            titles = titles,
            maxLen = maxLen,
            dim = dim,
            ensureActive = { ctx.ensureActive() },
        )
    }

    private fun embedBatchInternal(
        context: Context,
        titles: List<String>,
        maxLen: Int,
        dim: Int,
        ensureActive: () -> Unit,
    ): Map<String, FloatArray> {
        if (titles.isEmpty()) return emptyMap()
        ensureActive()
        ensureDiskCacheLoaded(context, dim)
        val result = HashMap<String, FloatArray>(titles.size)
        val missing = ArrayList<String>()
        val seenMissing = HashSet<String>()
        for (raw in titles) {
            val t = raw.trim()
            if (t.isEmpty() || result.containsKey(t)) continue
            val cacheKey = "$maxLen\u0000$t"
            val cached = synchronized(cacheLock) { cache.get(cacheKey) ?: diskIndex[cacheKey] }
            if (cached != null) {
                result[t] = cached
            } else if (seenMissing.add(t)) {
                missing.add(t)
            }
        }
        if (missing.isEmpty()) return result

        ensureActive()
        val loaded = ensureLoaded(context) ?: return result
        val (ortSess, tok) = loaded
        val env = OrtEnvironment.getEnvironment()
        var newlyComputed = 0

        val tokenized = missing.map { it to tok.encode(it, maxLen) }
            .sortedBy { it.second.size }

        try {
            for (start in tokenized.indices step BATCH_SIZE) {
                ensureActive()
                val end = min(start + BATCH_SIZE, tokenized.size)
                val chunk = tokenized.subList(start, end)
                val b = chunk.size
                val seqLen = chunk.maxOf { it.second.size }
                val inputIds = LongArray(b * seqLen) { tok.padId.toLong() }
                val attnMask = LongArray(b * seqLen)
                val tokenTypeIds = LongArray(b * seqLen)
                for (r in chunk.indices) {
                    val ids = chunk[r].second
                    val base = r * seqLen
                    for (c in ids.indices) {
                        inputIds[base + c] = ids[c].toLong()
                        attnMask[base + c] = 1L
                    }
                }
                val shape = longArrayOf(b.toLong(), seqLen.toLong())
                val tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(inputIds), shape)
                val tMask = OnnxTensor.createTensor(env, LongBuffer.wrap(attnMask), shape)
                val tTypes = OnnxTensor.createTensor(env, LongBuffer.wrap(tokenTypeIds), shape)
                try {
                    val outputs = ortSess.run(
                        mapOf(
                            "input_ids" to tIds,
                            "attention_mask" to tMask,
                            "token_type_ids" to tTypes,
                        )
                    )
                    outputs.use { res ->
                        val outTensor = res[0] as OnnxTensor
                        val outShape = outTensor.info.shape
                        val outSeqLen = outShape[1].toInt()
                        val outDim = min(dim, outShape[2].toInt())
                        val buf = outTensor.floatBuffer
                        val rowStride = outSeqLen * outShape[2].toInt()
                        for (r in chunk.indices) {
                            ensureActive()
                            val vec = FloatArray(outDim)
                            val offset = r * rowStride
                            var sq = 0.0
                            for (d in 0 until outDim) {
                                val v = buf.get(offset + d)
                                vec[d] = v
                                sq += v.toDouble() * v.toDouble()
                            }
                            val norm = max(sqrt(sq), 1e-12)
                            val inv = (1.0 / norm).toFloat()
                            for (d in 0 until outDim) {
                                vec[d] *= inv
                            }
                            val titleKey = chunk[r].first
                            result[titleKey] = vec
                            val ck = "$maxLen\u0000$titleKey"
                            synchronized(cacheLock) {
                                cache.put(ck, vec)
                                diskIndex[ck] = vec
                            }
                            newlyComputed++
                        }
                    }
                } finally {
                    tIds.close()
                    tMask.close()
                    tTypes.close()
                }
            }
        } finally {
            if (newlyComputed > 0) {
                saveDiskCache(context, dim)
            }
        }
        return result
    }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
