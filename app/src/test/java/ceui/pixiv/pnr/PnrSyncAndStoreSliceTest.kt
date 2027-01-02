package ceui.pixiv.pnr

import android.app.Application
import android.content.Context
import ceui.loxia.Novel
import ceui.loxia.Series
import ceui.loxia.Tag
import ceui.loxia.User
import com.tencent.mmkv.MMKV
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = Application::class,
    shadows = [PnrSyncAndStoreSliceTest.PnrMemoryMMKV::class],
)
class PnrSyncAndStoreSliceTest {

    private lateinit var ctx: Context
    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        PnrMemoryMMKV.reset(rootDir = ctx.filesDir.absolutePath)
        PnrStore.resetMemoryCacheForTests()
        PnrStore.clearFeedAndConsumedCache(ctx)
        File(ctx.filesDir, "pnr").deleteRecursively()
        PnrTitleEmbedder.resetSession(ctx)
    }

    @After
    fun tearDown() {
        server?.shutdown()
        server = null
        PnrMemoryMMKV.reset(rootDir = ctx.filesDir.absolutePath)
    }

    private fun sampleNovel(
        id: Long,
        xRestrict: Int = 0,
        isXRestricted: Boolean? = null,
        isMuted: Boolean = false,
    ): Novel = Novel(
        id = id,
        title = "Novel $id",
        caption = "desc",
        user = User(id = 100L + id, name = "Author $id"),
        tags = listOf(Tag(name = "中文")),
        series = Series(id = 500L + id, title = "Series $id"),
        text_length = 3000,
        total_bookmarks = 50,
        total_view = 500,
        x_restrict = xRestrict,
        is_x_restricted = isXRestricted,
        is_muted = isMuted,
    )

    private fun goldenWeightsJson(
        revision: String = "rev-1",
        blockedTags: List<String> = emptyList(),
        titleEncoder: JSONObject? = null,
    ): String {
        val raw = javaClass.classLoader!!.getResourceAsStream("pnr_golden.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val wObj = JSONObject(raw).getJSONObject("weights")
        wObj.put("revision", revision)
        wObj.getJSONObject("rules").put("blocked_tags", JSONArray(blockedTags))
        if (titleEncoder != null) {
            wObj.put("title_encoder", titleEncoder)
        }
        return wObj.toString()
    }

    @Test
    fun `queue eviction at 2000 drops oldest impressions before clicks and preserves high-value ops`() {
        PnrStore.enqueueFeedback(ctx, sampleNovel(1L), "like")
        PnrStore.enqueueTagBlock(ctx, add = listOf("屏蔽词"))
        PnrStore.enqueueReadProgress(ctx, sampleNovel(2L), 0.4f)
        PnrStore.enqueueClick(ctx, sampleNovel(3L))
        // 已同步评价后再撤回产生 undo_feedback
        val fbId = PnrStore.readPendingOps(ctx).first { it.optString("kind") == "feedback" }.optString("id")
        PnrStore.removeOpsByIds(ctx, setOf(fbId))
        PnrStore.undoFeedback(ctx, 1L)

        // 写入 2002 条 impression（远超 2000 上限）
        for (i in 1..2002) {
            PnrStore.enqueueImpressions(ctx, mapOf(10_000L + i to PnrSources.NEW))
        }

        val ops = PnrStore.readPendingOps(ctx)
        assertEquals(2000, ops.size)
        val kinds = ops.map { it.optString("kind") }
        assertTrue("tag_block must survive", "tag_block" in kinds)
        assertTrue("undo_feedback must survive", "undo_feedback" in kinds)
        assertTrue("read_progress must survive", "read_progress" in kinds)
        assertTrue("click must survive", "click" in kinds)
        val firstImpId = ops.first { it.optString("kind") == "impression" }
            .getJSONArray("novel_ids").getLong(0)
        assertEquals(10_007L, firstImpId)
    }

    @Test
    fun `reconcileRemoteState protects pendingFbIds from pool pruning and applies remoteBlockedTags`() {
        val now = System.currentTimeMillis()
        PnrStore.saveWeights(ctx, goldenWeightsJson(revision = "r1", blockedTags = listOf("旧屏蔽")))
        PnrStore.saveCandidatePool(
            ctx,
            listOf(
                PnrCandidateEntry(sampleNovel(2001L), PnrSources.RECOMMENDED, now),
                PnrCandidateEntry(sampleNovel(2002L), PnrSources.PEER, now),
            ),
            nowMs = now,
        )
        PnrStore.enqueueFeedback(ctx, sampleNovel(2002L), "like")
        val revBefore = PnrStore.marksRevision

        val pruned = PnrStore.reconcileRemoteState(
            ctx,
            remoteMarks = mapOf(2001L to "dislike", 2002L to "not_interested"),
            remoteLabeledIds = listOf(2001L, 2002L),
            nowMs = now,
            remoteBlockedTags = listOf("新电脑屏蔽"),
        )
        assertEquals(1, pruned)
        assertTrue(PnrStore.marksRevision > revBefore)
        val poolIds = PnrStore.loadCandidatePool(ctx, now).map { it.novel.id }
        assertFalse(2001L in poolIds)
        assertTrue("pendingFbIds must not be dropped from candidate pool", 2002L in poolIds)
        assertEquals("like", PnrStore.getMark(ctx, 2002L))

        assertEquals(listOf("新电脑屏蔽"), PnrStore.effectiveBlockedTags(ctx))
        assertTrue("新电脑屏蔽" in PnrStore.extraBlockedTags(ctx))
        assertTrue("旧屏蔽" in PnrStore.pendingRemovedBlockedTags(ctx))
    }

    @Test
    fun `enqueueTagBlock bumps marksRevisionFlow immediately`() {
        val before = PnrStore.marksRevisionFlow.value
        PnrStore.enqueueTagBlock(ctx, add = listOf("即时屏蔽"))
        assertEquals(before + 1, PnrStore.marksRevisionFlow.value)
        assertEquals(before + 1, PnrStore.marksRevision)
    }

    @Test
    fun `feedback avoids double counting, rolls back channel stats across restart, and respects bookmark source`() {
        val n = sampleNovel(3001L)
        PnrStore.recordNovelSources(ctx, mapOf(n.id to PnrSources.PEER))

        PnrStore.enqueueFeedback(ctx, n, "like")
        assertEquals(1, PnrStore.loadChannelStats(ctx)[PnrSources.PEER]?.likes)
        // 重复评价同一档位不重复累加
        PnrStore.enqueueFeedback(ctx, n, "like")
        assertEquals(1, PnrStore.loadChannelStats(ctx)[PnrSources.PEER]?.likes)
        // 改评扣旧加新
        PnrStore.enqueueFeedback(ctx, n, "dislike")
        assertEquals(0, PnrStore.loadChannelStats(ctx)[PnrSources.PEER]?.likes)
        assertEquals(1, PnrStore.loadChannelStats(ctx)[PnrSources.PEER]?.dislikes)

        // 模拟进程重启后再撤回，应回滚 dislike 并恢复 like 与统计
        PnrStore.resetMemoryCacheForTests()
        val restored = PnrStore.undoFeedback(ctx, n.id)
        assertEquals("like", restored)
        assertEquals("like", PnrStore.getMark(ctx, n.id))
        assertEquals(1, PnrStore.loadChannelStats(ctx)[PnrSources.PEER]?.likes)
        assertEquals(0, PnrStore.loadChannelStats(ctx)[PnrSources.PEER]?.dislikes)

        // 未知来源作品通过 bookmark 收藏点赞，不污染 recommended_recent 统计
        val unknown = sampleNovel(3002L)
        PnrStore.enqueueFeedback(ctx, unknown, "like", source = "bookmark")
        assertEquals(0, PnrStore.loadChannelStats(ctx)[PnrSources.RECOMMENDED]?.likes ?: 0)
        assertEquals("bookmark", PnrStore.readPendingOps(ctx).last().optString("source"))
    }

    @Test
    fun `enqueueReadProgress ignores non-positive and NaN progress, novelToSyncJson includes x_restrict, and mergeCandidates skips muted`() {
        val n = sampleNovel(4001L, xRestrict = 1)
        PnrStore.enqueueReadProgress(ctx, n, 0f)
        PnrStore.enqueueReadProgress(ctx, n, -0.5f)
        PnrStore.enqueueReadProgress(ctx, n, Float.NaN)
        assertEquals(0, PnrStore.pendingCount(ctx))
        assertFalse(PnrStore.isOpenedOrRated(ctx, n.id))

        assertEquals(1, PnrStore.novelToSyncJson(n).optInt("x_restrict", -1))
        val fallbackR18 = sampleNovel(4002L, xRestrict = 0, isXRestricted = true)
        assertEquals(1, PnrStore.novelToSyncJson(fallbackR18).optInt("x_restrict", -1))

        val now = System.currentTimeMillis()
        val added = PnrStore.mergeCandidates(
            ctx,
            listOf(
                PnrCandidateEntry(sampleNovel(4003L, isMuted = true), PnrSources.NEW, now),
                PnrCandidateEntry(sampleNovel(4004L, isMuted = false), PnrSources.NEW, now),
            ),
            nowMs = now,
        )
        assertEquals(1, added)
        assertEquals(listOf(4004L), PnrStore.loadCandidatePool(ctx, now).map { it.novel.id })
    }

    @Test
    fun `PnrPrefs preserves existing password ciphertext on Keystore failure and tolerates uninitialized MMKV`() {
        PnrMemoryMMKV.values["password_enc"] = "v1:fakeIv:existingCipher"
        PnrPrefs.save(PnrConfig(enabled = true, serverUrls = "127.0.0.1:8765", password = "new-password", autoSync = false))
        assertEquals("v1:fakeIv:existingCipher", PnrMemoryMMKV.values["password_enc"])
        assertEquals(true, PnrPrefs.enabled)
        assertEquals(false, PnrPrefs.autoSync)

        // MMKV 未初始化时 storeOrNull 安全降级不崩溃
        PnrMemoryMMKV.mmkvRootDir = null
        assertFalse(PnrPrefs.enabled)
        assertTrue(PnrPrefs.autoSync)
        assertEquals("", PnrPrefs.weightsRevision)
        assertEquals(0L, PnrPrefs.weightsUpdatedAt)
        assertNull(PnrPrefs.lastSync())
        PnrPrefs.weightsRevision = "ignored"
        PnrPrefs.recordSync(PnrLastSync(123L, true, "ok"))
        PnrPrefs.save(PnrConfig(enabled = true, serverUrls = "http://x", password = "pw", autoSync = true))
    }

    @Test
    fun `PnrTitleEmbedder isReady validates model name and dim in meta json`() {
        val model = PnrTitleEmbedder.modelFile(ctx).apply {
            parentFile?.mkdirs()
            writeText("model-bytes")
        }
        val vocab = PnrTitleEmbedder.vocabFile(ctx).apply { writeText("vocab-bytes") }
        val mSha = PnrTitleEmbedder.sha256File(model)
        val vSha = PnrTitleEmbedder.sha256File(vocab)
        val spec = PnrTitleEncoderSpec(
            model = "bge-small-zh-v1.5",
            dim = 512,
            maxLen = 64,
            modelSha256 = mSha,
            vocabSha256 = vSha,
            modelSize = model.length(),
            vocabSize = vocab.length(),
        )

        PnrTitleEmbedder.writeMeta(ctx, mSha, vSha, model = "other-model", dim = 512)
        assertFalse(PnrTitleEmbedder.isReady(ctx, spec))

        PnrTitleEmbedder.writeMeta(ctx, mSha, vSha, model = "bge-small-zh-v1.5", dim = 384)
        assertFalse(PnrTitleEmbedder.isReady(ctx, spec))

        PnrTitleEmbedder.writeMeta(ctx, mSha, vSha, model = "bge-small-zh-v1.5", dim = 512)
        assertTrue(PnrTitleEmbedder.isReady(ctx, spec))
    }

    @Test
    fun `PnrSyncClient parses push errors and distinguishes omitted vs empty blocked_tags`() {
        val srv = MockWebServer()
        server = srv
        srv.enqueue(
            MockResponse().setBody(
                """
                {
                  "ok": true,
                  "received": 2,
                  "applied": 1,
                  "results": [
                    {"id": "op-1", "ok": true},
                    {"id": "op-2", "ok": false, "permanent": true, "error": "missing phpsessid"}
                  ]
                }
                """.trimIndent()
            )
        )
        srv.enqueue(MockResponse().setBody("""{"ok":true,"marks":{},"labeled_ids":[]}"""))
        srv.enqueue(MockResponse().setBody("""{"ok":true,"marks":{},"labeled_ids":[],"blocked_tags":[]}"""))
        srv.start()

        val base = srv.url("").toString().trimEnd('/')
        val pushRes = PnrSyncClient.pushOps(base, "pw", listOf(JSONObject().put("id", "op-1"), JSONObject().put("id", "op-2")))
        assertEquals(setOf("op-1", "op-2"), pushRes.doneIds)
        assertEquals(setOf("op-1"), pushRes.succeededIds)
        assertEquals(1, pushRes.errors.size)
        assertTrue(pushRes.errors[0].contains("missing phpsessid"))

        val legacyState = PnrSyncClient.fetchState(base, "pw")!!
        assertFalse(legacyState.hasBlockedTags)

        val emptyBlockedState = PnrSyncClient.fetchState(base, "pw")!!
        assertTrue(emptyBlockedState.hasBlockedTags)
        assertTrue(emptyBlockedState.blockedTags.isEmpty())
    }

    @Test
    fun `PnrSyncManager refreshes weights after tag_block push, consumes remoteState blockedTags, and keeps pending on failure`() = runBlocking {
        PnrStore.saveWeights(ctx, goldenWeightsJson(revision = "rev-1", blockedTags = emptyList()))
        PnrStore.enqueueTagBlock(ctx, add = listOf("NTR"))
        val pushed = AtomicInteger(0)
        val failWeights = AtomicInteger(0)
        val weightsRev = java.util.concurrent.atomic.AtomicReference("rev-1")
        val remoteBlocked = java.util.concurrent.atomic.AtomicReference(listOf<String>())

        val srv = MockWebServer()
        server = srv
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath ?: ""
                return when (path) {
                    "/api/sync/ping" -> MockResponse().setBody(
                        """{"ok":true,"revision":"s1","weights_revision":"${weightsRev.get()}"}"""
                    )
                    "/api/sync/push" -> {
                        pushed.incrementAndGet()
                        weightsRev.set("rev-2")
                        remoteBlocked.set(listOf("NTR"))
                        val body = JSONObject(request.body.readUtf8())
                        val ops = body.getJSONArray("ops")
                        val results = JSONArray()
                        for (i in 0 until ops.length()) {
                            val id = ops.getJSONObject(i).getString("id")
                            results.put(JSONObject().put("id", id).put("ok", true))
                        }
                        MockResponse().setBody(
                            JSONObject().put("ok", true).put("received", ops.length()).put("applied", ops.length())
                                .put("results", results).toString()
                        )
                    }
                    "/api/model/weights" -> {
                        if (failWeights.get() > 0) {
                            MockResponse().setResponseCode(500).setBody("""{"error":"boom"}""")
                        } else {
                            MockResponse().setBody(
                                goldenWeightsJson(revision = weightsRev.get(), blockedTags = remoteBlocked.get())
                            )
                        }
                    }
                    "/api/sync/state" -> MockResponse().setBody(
                        JSONObject()
                            .put("ok", true)
                            .put("marks", JSONObject())
                            .put("labeled_ids", JSONArray())
                            .put("blocked_tags", JSONArray(remoteBlocked.get()))
                            .toString()
                    )
                    "/api/sync/candidates" -> MockResponse().setBody("""{"ok":true,"items":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()

        val cfg = PnrConfig(
            enabled = true,
            serverUrls = srv.url("").toString().trimEnd('/'),
            password = "secret",
            autoSync = true,
        )

        // 先模拟 weights 接口 500：本地 pending tag_block 必须保留不能回滚
        failWeights.set(1)
        val failed = runCatching { PnrSyncManager.syncNow(ctx, cfg, forceWeights = false) }.isFailure
        assertTrue(failed)
        assertTrue("NTR" in PnrStore.extraBlockedTags(ctx))
        assertEquals(1, PnrStore.pendingCount(ctx))

        // 恢复正常后再同步：push 后重新 ping 拉新 weights，并在对账后清理 pending
        failWeights.set(0)
        val summary = PnrSyncManager.syncNow(ctx, cfg, forceWeights = false)
        assertTrue(summary.weightsUpdated)
        assertEquals("rev-2", summary.weightsRevision)
        assertEquals(0, summary.pendingRemaining)
        assertTrue("NTR" in PnrStore.effectiveBlockedTags(ctx))

        // 远端不重训（revision 不变），仅 /api/sync/state 变更 blocked_tags，也应即时生效
        remoteBlocked.set(listOf("NTR", "桌面新增"))
        val summary2 = PnrSyncManager.syncNow(ctx, cfg, forceWeights = false)
        assertFalse(summary2.weightsUpdated)
        assertEquals(listOf("NTR", "桌面新增"), PnrStore.effectiveBlockedTags(ctx))
        assertTrue("桌面新增" in PnrStore.extraBlockedTags(ctx))
    }

    @Test
    fun `PnrSyncManager single-flight mutex prevents duplicate push and keeps old encoder on partial failure`() = runBlocking {
        PnrStore.enqueueFeedback(ctx, sampleNovel(5001L), "like")
        val existingVocab = PnrTitleEmbedder.vocabFile(ctx).apply {
            parentFile?.mkdirs()
            writeText("old-vocab")
        }
        val existingModel = PnrTitleEmbedder.modelFile(ctx).apply { writeText("old-model") }
        val teSpec = JSONObject().apply {
            put("model", "bge-small-zh-v1.5")
            put("dim", 4)
            put("max_len", 64)
            put("model_sha256", "expected-new-model-sha")
            put(
                "vocab_sha256",
                PnrTitleEmbedder.sha256File(
                    File.createTempFile("vtmp", ".txt").apply {
                        writeText("new-vocab")
                        deleteOnExit()
                    }
                )
            )
        }
        val pushedIds = CopyOnWriteArrayList<String>()

        val srv = MockWebServer()
        server = srv
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath ?: ""
                return when (path) {
                    "/api/sync/ping" -> MockResponse().setBody("""{"ok":true,"revision":"s1","weights_revision":"rev-enc"}""")
                    "/api/sync/push" -> {
                        Thread.sleep(150)
                        val body = JSONObject(request.body.readUtf8())
                        val ops = body.getJSONArray("ops")
                        val results = JSONArray()
                        for (i in 0 until ops.length()) {
                            val id = ops.getJSONObject(i).getString("id")
                            pushedIds.add(id)
                            results.put(JSONObject().put("id", id).put("ok", true))
                        }
                        MockResponse().setBody(
                            JSONObject().put("ok", true).put("received", ops.length()).put("applied", ops.length())
                                .put("results", results).toString()
                        )
                    }
                    "/api/model/weights" -> MockResponse().setBody(
                        goldenWeightsJson(revision = "rev-enc", titleEncoder = teSpec)
                    )
                    "/api/model/title_encoder/vocab" -> MockResponse().setBody("new-vocab")
                    "/api/model/title_encoder/model" -> MockResponse().setResponseCode(500).setBody("err")
                    "/api/sync/state" -> MockResponse().setBody("""{"ok":true,"marks":{},"labeled_ids":[],"blocked_tags":[]}""")
                    "/api/sync/candidates" -> MockResponse().setBody("""{"ok":true,"items":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()

        val cfg = PnrConfig(
            enabled = true,
            serverUrls = srv.url("").toString().trimEnd('/'),
            password = "secret",
            autoSync = true,
        )

        val d1 = async { PnrSyncManager.syncNow(ctx, cfg, forceWeights = false) }
        val d2 = async { PnrSyncManager.syncNow(ctx, cfg, forceWeights = false) }
        d1.await()
        d2.await()

        assertEquals("concurrent syncNow must push each op only once", 1, pushedIds.size)
        assertEquals("old-vocab", existingVocab.readText())
        assertEquals("old-model", existingModel.readText())
    }

    @Test
    fun `enqueueImpressionBatch chunks at 30, omits caption, keeps x_restrict, and persists reported_impressions with TTL and cap`() {
        val baseTs = 1_765_000_000_000L
        val items = (1..35).map { idx ->
            PnrImpressionItem(
                novelId = 6000L + idx,
                source = if (idx % 2 == 0) PnrSources.PEER else PnrSources.SERIES,
                novel = sampleNovel(
                    id = 6000L + idx,
                    xRestrict = 0,
                    isXRestricted = idx == 1,
                ).copy(caption = "very long caption should be omitted"),
            )
        }
        PnrStore.enqueueImpressionBatch(ctx, items, ts = baseTs)

        val impOps = PnrStore.readPendingOps(ctx).filter { it.optString("kind") == "impression" }
        assertEquals(2, impOps.size)
        assertEquals(30, impOps[0].getJSONArray("novel_ids").length())
        assertEquals(30, impOps[0].getJSONArray("items").length())
        assertEquals(5, impOps[1].getJSONArray("novel_ids").length())
        assertEquals(5, impOps[1].getJSONArray("items").length())

        val firstItem = impOps[0].getJSONArray("items").getJSONObject(0)
        assertEquals(6001L, firstItem.getLong("novel_id"))
        assertEquals(PnrSources.SERIES, firstItem.getString("source"))
        val firstNovel = firstItem.getJSONObject("novel")
        assertFalse("impression novel metadata must omit caption", firstNovel.has("caption"))
        assertEquals(1, firstNovel.optInt("x_restrict", -1))

        // 模拟重启后验证 reported_impressions.json 持久化与 7 天 TTL
        PnrStore.resetMemoryCacheForTests()
        assertTrue(PnrStore.isImpressionReported(ctx, 6001L, nowMs = baseTs + 6L * 86_400_000L))
        assertTrue(PnrStore.isImpressionReported(ctx, 6035L, nowMs = baseTs + 6L * 86_400_000L))
        assertFalse(PnrStore.isImpressionReported(ctx, 6001L, nowMs = baseTs + 8L * 86_400_000L))

        // 验证上限 4000 条淘汰最老时间戳
        val reportedFile = File(File(ctx.filesDir, "pnr"), "reported_impressions.json")
        val bigObj = JSONObject()
        for (i in 1..4005) {
            bigObj.put((70_000L + i).toString(), baseTs + i)
        }
        reportedFile.writeText(bigObj.toString(), Charsets.UTF_8)
        PnrStore.resetMemoryCacheForTests()
        assertFalse(PnrStore.isImpressionReported(ctx, 70_001L, nowMs = baseTs + 5_000L))
        assertTrue(PnrStore.isImpressionReported(ctx, 74_005L, nowMs = baseTs + 5_000L))
    }

    @Test
    fun `PnrSyncManager keeps deferred tag_block when weights returned 404 and legacy state omits blocked_tags`() = runBlocking {
        PnrStore.enqueueTagBlock(ctx, add = listOf("留存规则"))

        val srv = MockWebServer()
        server = srv
        srv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath ?: ""
                return when (path) {
                    "/api/sync/ping" -> MockResponse().setBody("""{"ok":true,"revision":"s1","weights_revision":""}""")
                    "/api/sync/push" -> {
                        val body = JSONObject(request.body.readUtf8())
                        val ops = body.getJSONArray("ops")
                        val results = JSONArray()
                        for (i in 0 until ops.length()) {
                            results.put(JSONObject().put("id", ops.getJSONObject(i).getString("id")).put("ok", true))
                        }
                        MockResponse().setBody(
                            JSONObject().put("ok", true).put("received", ops.length()).put("applied", ops.length())
                                .put("results", results).toString()
                        )
                    }
                    "/api/model/weights" -> MockResponse().setResponseCode(404).setBody("""{"error":"no weights"}""")
                    "/api/sync/state" -> MockResponse().setBody("""{"ok":true,"marks":{},"labeled_ids":[]}""")
                    "/api/sync/candidates" -> MockResponse().setBody("""{"ok":true,"items":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        srv.start()

        val cfg = PnrConfig(
            enabled = true,
            serverUrls = srv.url("").toString().trimEnd('/'),
            password = "secret",
            autoSync = true,
        )
        val summary = PnrSyncManager.syncNow(ctx, cfg, forceWeights = false)
        assertFalse(summary.weightsUpdated)
        assertEquals("deferred tag_block must remain queued when neither weights nor blocked_tags returned", 1, summary.pendingRemaining)
        assertTrue("留存规则" in PnrStore.extraBlockedTags(ctx))
    }

    @Test
    fun `split PnrStore sub-stores stay consistent with PnrStore facade`() {
        val io = PnrStoreIo()
        val weights = PnrWeightsStore(io)
        val queue = PnrFeedbackQueue(io)
        val marks = PnrMarksStore(io, weights, queue)
        val consumption = PnrConsumptionStore(io, marks)
        val pool = PnrCandidatePoolStore(io, marks, consumption)

        PnrStore.saveWeights(ctx, goldenWeightsJson(revision = "split-r1", blockedTags = listOf("规则甲")))
        PnrStore.enqueueFeedback(ctx, sampleNovel(8001L), "like", source = PnrSources.PEER)
        PnrStore.enqueueImpressionBatch(
            ctx,
            listOf(PnrImpressionItem(8002L, PnrSources.SERIES, sampleNovel(8002L))),
        )
        PnrStore.recordNovelSources(ctx, mapOf(8002L to PnrSources.SERIES))

        // 独立构造的子 Store 读取同一目录应完全一致（模拟 Hilt 注入与门面协作）
        assertEquals("split-r1", weights.getWeights(ctx)?.revision)
        assertEquals("like", marks.getMark(ctx, 8001L))
        assertEquals(listOf("规则甲"), marks.effectiveBlockedTags(ctx))
        assertTrue(consumption.isOpenedOrRated(ctx, 8001L))
        assertTrue(consumption.isImpressionReported(ctx, 8002L))
        assertEquals(PnrSources.SERIES, pool.getNovelSource(ctx, 8002L))
        assertEquals(2, queue.pendingCount(ctx))
    }

    @Implements(MMKV::class, isInAndroidSdk = false)
    class PnrMemoryMMKV {
        @Implementation fun removeValueForKey(key: String) {
            values.remove(key)
        }

        @Implementation fun decodeBool(key: String, defaultValue: Boolean): Boolean = values[key] as? Boolean ?: defaultValue

        @Implementation fun decodeLong(key: String, defaultValue: Long): Long = values[key] as? Long ?: defaultValue

        @Implementation fun decodeString(key: String): String? = values[key] as? String

        @Implementation fun decodeString(key: String, defaultValue: String?): String? = values[key] as? String ?: defaultValue

        @Implementation fun encode(key: String, value: Boolean): Boolean {
            values[key] = value
            return true
        }

        @Implementation fun encode(key: String, value: Long): Boolean {
            values[key] = value
            return true
        }

        @Implementation fun encode(key: String, value: String): Boolean {
            values[key] = value
            return true
        }

        companion object {
            val values = mutableMapOf<String, Any>()
            var mmkvRootDir: String? = null

            fun reset(rootDir: String?) {
                values.clear()
                mmkvRootDir = rootDir
            }

            @JvmStatic @Implementation
            fun getRootDir(): String? = mmkvRootDir

            @JvmStatic @Implementation
            fun mmkvWithID(id: String): MMKV = ReflectionHelpers.callConstructor(
                MMKV::class.java,
                ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 0L),
            )
        }
    }
}
