package ceui.pixiv.pnr

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException

data class PnrSyncSummary(
    val baseUrl: String,
    val pushedApplied: Int,
    val weightsUpdated: Boolean,
    val weightsRevision: String,
    val pendingRemaining: Int,
    val titleEncoderUpdated: Boolean = false,
    val candidatesFetched: Int = 0,
)

/**
 * 协调手机端与电脑端 `server.py` 的同步：
 * 1. 按候选地址顺序探测 `/api/sync/ping`
 * 2. 分批把 `pending_ops` 推回 `/api/sync/push`（含新作品元数据，供电脑端下次重训）
 * 3. 若远端 `weights_revision` 变更（或强制同步），拉取 `/api/model/weights` 更新本地推理权重
 */
object PnrSyncManager {

    private const val PUSH_BATCH_SIZE = 100
    private val syncMutex = Mutex()

    suspend fun testConnection(config: PnrConfig): PnrPingResult = withContext(Dispatchers.IO) {
        if (config.candidates.isEmpty()) {
            throw IOException("请先填写至少一个电脑端地址")
        }
        val ping = findReachable(config.candidates)
        // 顺带校验密码：如果远端有模型但密码错会直接抛 403；如果 404 说明连上了但电脑还没 train.py
        if (config.password.isNotEmpty() && ping.weightsRevision.isNotEmpty()) {
            PnrSyncClient.fetchWeights(ping.baseUrl, config.password)
        } else if (config.password.isNotEmpty()) {
            // 即便没训练模型也推空批测一次鉴权
            PnrSyncClient.pushOps(ping.baseUrl, config.password, emptyList())
        }
        ping
    }

    suspend fun syncNow(
        context: Context,
        config: PnrConfig = PnrPrefs.load(),
        forceWeights: Boolean = false,
    ): PnrSyncSummary = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            syncNowLocked(context, config, forceWeights)
        }
    }

    private suspend fun syncNowLocked(
        context: Context,
        config: PnrConfig,
        forceWeights: Boolean,
    ): PnrSyncSummary {
        if (!config.isConfigured) {
            throw IOException("请先配置电脑端地址与登录密码")
        }
        val appCtx = context.applicationContext
        val ping = findReachable(config.candidates)

        var totalApplied = 0
        var shouldRefreshWeights = false
        val deferredTagBlockDoneIds = LinkedHashSet<String>()
        val pushErrors = ArrayList<String>()
        val pending = PnrStore.readPendingOps(appCtx)
        if (pending.isNotEmpty()) {
            for (chunk in pending.chunked(PUSH_BATCH_SIZE)) {
                val res = PnrSyncClient.pushOps(ping.baseUrl, config.password, chunk)
                totalApplied += res.applied
                if (res.errors.isNotEmpty()) {
                    pushErrors.addAll(res.errors)
                }
                val chunkDeferred = HashSet<String>()
                for (op in chunk) {
                    val id = op.optString("id")
                    if (id.isEmpty() || id !in res.doneIds) continue
                    val kind = op.optString("kind")
                    if (kind == "tag_block" && id in res.succeededIds) {
                        deferredTagBlockDoneIds.add(id)
                        chunkDeferred.add(id)
                        shouldRefreshWeights = true
                    } else if (res.applied > 0 && (kind == "feedback" || kind == "undo_feedback")) {
                        shouldRefreshWeights = true
                    }
                }
                val immediateDone = res.doneIds.filterTo(HashSet(res.doneIds.size)) { it !in chunkDeferred }
                if (immediateDone.isNotEmpty()) {
                    PnrStore.removeOpsByIds(appCtx, immediateDone)
                }
            }
        }

        // pushOps 成功后重新探测 revision，避免沿用推送前的旧 ping 导致 tag_block/feedback 规则回滚
        val activePing = if (totalApplied > 0 || deferredTagBlockDoneIds.isNotEmpty()) {
            runCatching { PnrSyncClient.ping(ping.baseUrl) }.getOrDefault(ping)
        } else {
            ping
        }

        var weightsUpdated = false
        val localWeights = PnrStore.getWeights(appCtx)
        val needDownload = forceWeights ||
            localWeights == null ||
            deferredTagBlockDoneIds.isNotEmpty() ||
            (totalApplied > 0 && shouldRefreshWeights) ||
            (activePing.weightsRevision.isNotEmpty() && activePing.weightsRevision != localWeights.revision)

        var activeRevision = localWeights?.revision.orEmpty()
        var activeWeights = localWeights
        if (needDownload) {
            try {
                val raw = PnrSyncClient.fetchWeights(ping.baseUrl, config.password)
                val parsed = PnrStore.saveWeights(appCtx, raw)
                PnrPrefs.weightsRevision = parsed.revision
                PnrPrefs.modelTrainedAt = parsed.trainedAt
                PnrPrefs.weightsUpdatedAt = System.currentTimeMillis()
                activeRevision = parsed.revision
                activeWeights = parsed
                weightsUpdated = true
            } catch (e: PnrHttpException) {
                if (e.code == 404 && !forceWeights) {
                    Timber.tag("PNR").w("Remote has no weights yet: %s", e.message)
                } else {
                    throw e
                }
            }
        }

        var titleEncoderUpdated = false
        val teSpec = activeWeights?.titleEncoder
        if (teSpec != null && !PnrTitleEmbedder.isReady(appCtx, teSpec)) {
            runCatching {
                val encDir = PnrTitleEmbedder.encoderDir(appCtx)
                val vocabDest = PnrTitleEmbedder.vocabFile(appCtx)
                val modelDest = PnrTitleEmbedder.modelFile(appCtx)
                val vocabStage = File(encDir, "${vocabDest.name}.stage")
                val modelStage = File(encDir, "${modelDest.name}.stage")
                val vocabBak = File(encDir, "${vocabDest.name}.bak")
                val modelBak = File(encDir, "${modelDest.name}.bak")
                try {
                    val vSha = PnrSyncClient.downloadTitleEncoderFile(
                        ping.baseUrl,
                        config.password,
                        "/api/model/title_encoder/vocab",
                        vocabStage,
                        teSpec.vocabSha256,
                    )
                    val mSha = PnrSyncClient.downloadTitleEncoderFile(
                        ping.baseUrl,
                        config.password,
                        "/api/model/title_encoder/model",
                        modelStage,
                        teSpec.modelSha256,
                    )
                    replaceFilesAtomically(
                        listOf(
                            Triple(vocabStage, vocabDest, vocabBak),
                            Triple(modelStage, modelDest, modelBak),
                        )
                    )
                    PnrTitleEmbedder.writeMeta(appCtx, mSha, vSha, teSpec.model, teSpec.dim)
                    PnrTitleEmbedder.resetSession(appCtx)
                    titleEncoderUpdated = true
                } finally {
                    vocabStage.delete()
                    modelStage.delete()
                }
            }.onFailure { e ->
                Timber.tag("PNR").w(e, "Title encoder sync skipped")
            }
        }

        // 双向状态对账：拉回电脑端显式评价、近期已标注 ID 与权威屏蔽规则
        var remoteStateAppliedWithBlocks = false
        runCatching {
            val remoteState = PnrSyncClient.fetchState(ping.baseUrl, config.password)
            if (remoteState != null) {
                PnrStore.reconcileRemoteState(
                    appCtx,
                    remoteMarks = remoteState.marks,
                    remoteLabeledIds = remoteState.labeledIds,
                    remoteBlockedTags = if (remoteState.hasBlockedTags) remoteState.blockedTags else null,
                )
                remoteStateAppliedWithBlocks = remoteState.hasBlockedTags
            }
        }.onFailure { e ->
            Timber.tag("PNR").d("Remote state reconcile skipped: %s", e.message)
        }

        // 仅在权威 weights.json 或含 blocked_tags 的远端 state 已成功刷新后，才清理已推送的 tag_block 本地暂存
        if (deferredTagBlockDoneIds.isNotEmpty() && (weightsUpdated || remoteStateAppliedWithBlocks)) {
            PnrStore.removeOpsByIds(appCtx, deferredTagBlockDoneIds)
        }

        var candidatesFetched = 0
        runCatching {
            val excludeIds = PnrStore.readCandidateExcludeIds(appCtx)
            val remoteCands = PnrSyncClient.fetchCandidates(
                ping.baseUrl,
                config.password,
                excludeIds = excludeIds,
            )
            if (remoteCands.isNotEmpty()) {
                val now = System.currentTimeMillis()
                val entries = remoteCands.mapNotNull { rc ->
                    if (PnrStore.isHiddenByFeedback(appCtx, rc.novel.id) ||
                        PnrStore.isOpenedOrRated(appCtx, rc.novel.id, now)
                    ) {
                        null
                    } else {
                        PnrCandidateEntry(
                            novel = rc.novel,
                            source = rc.source,
                            fetchedAtMs = now,
                            isFollowing = rc.source == PnrSources.FOLLOW,
                        )
                    }
                }
                if (entries.isNotEmpty()) {
                    candidatesFetched = PnrStore.mergeCandidates(appCtx, entries, nowMs = now)
                }
            }
        }.onFailure { e ->
            Timber.tag("PNR").d("Remote candidates sync skipped: %s", e.message)
        }

        val remaining = PnrStore.pendingCount(appCtx)
        val msg = buildString {
            append(if (weightsUpdated) "已更新权重" else "权重已是最新")
            if (titleEncoderUpdated) append(" · 已更新标题模型")
            if (candidatesFetched > 0) append(" · 新增候选 $candidatesFetched 部")
            if (totalApplied > 0) append(" · 回传 $totalApplied 条")
            if (pushErrors.isNotEmpty()) append(" · ${pushErrors.size} 条失败")
            if (remaining > 0) append(" · 待回传 $remaining 条")
        }
        PnrPrefs.recordSync(PnrLastSync(System.currentTimeMillis(), true, msg))

        return PnrSyncSummary(
            baseUrl = ping.baseUrl,
            pushedApplied = totalApplied,
            weightsUpdated = weightsUpdated,
            weightsRevision = activeRevision,
            pendingRemaining = remaining,
            titleEncoderUpdated = titleEncoderUpdated,
            candidatesFetched = candidatesFetched,
        )
    }

    suspend fun triggerRemoteRetrain(
        config: PnrConfig = PnrPrefs.load(),
        collect: Boolean = true,
        tune: Boolean = true,
        train: Boolean = true,
    ): Pair<String, PnrRetrainStatus> = withContext(Dispatchers.IO) {
        if (!config.isConfigured) throw IOException("请先配置电脑端地址与登录密码")
        val ping = findReachable(config.candidates)
        ping.baseUrl to PnrSyncClient.triggerRetrain(
            ping.baseUrl, config.password, collect = collect, tune = tune, train = train
        )
    }

    suspend fun pollRemoteRetrainStatus(
        baseUrl: String,
        password: String,
    ): PnrRetrainStatus = withContext(Dispatchers.IO) {
        PnrSyncClient.fetchRetrainStatus(baseUrl, password)
    }

    /** 静默尽最大努力同步（不在家/电脑关机或已有同步在跑时快速跳过，不打扰浏览）。 */
    suspend fun syncIfReachable(context: Context): Boolean = withContext(Dispatchers.IO) {
        val config = PnrPrefs.load()
        if (!config.enabled || !config.autoSync || !config.isConfigured) return@withContext false
        if (!syncMutex.tryLock()) return@withContext false
        try {
            runCatching {
                syncNowLocked(context, config, forceWeights = false)
                true
            }.onFailure { e ->
                Timber.tag("PNR").d("Background/quiet sync skipped: %s", e.message)
            }.getOrDefault(false)
        } finally {
            syncMutex.unlock()
        }
    }

    private fun replaceFilesAtomically(items: List<Triple<File, File, File>>) {
        data class SwapState(val dest: File, val bak: File, var backedUp: Boolean = false, var swapped: Boolean = false)
        val states = items.map { (_, dest, bak) -> SwapState(dest, bak) }
        try {
            for (i in items.indices) {
                val (stage, dest, bak) = items[i]
                if (!stage.isFile || stage.length() <= 0L) {
                    throw IOException("Staging file missing: ${stage.name}")
                }
                if (bak.exists()) bak.delete()
                if (dest.exists()) {
                    moveFile(dest, bak)
                    states[i].backedUp = true
                }
                moveFile(stage, dest)
                states[i].swapped = true
            }
            for (st in states) {
                if (st.bak.exists()) st.bak.delete()
            }
        } catch (t: Throwable) {
            for (st in states.asReversed()) {
                if (st.swapped && st.dest.exists()) {
                    st.dest.delete()
                }
                if (st.backedUp && st.bak.exists()) {
                    runCatching { moveFile(st.bak, st.dest) }
                }
            }
            throw t
        }
    }

    private fun moveFile(src: File, dst: File) {
        if (src.renameTo(dst)) return
        src.copyTo(dst, overwrite = true)
        if (!src.delete()) {
            Timber.tag("PNR").d("Failed to delete temp file %s", src.name)
        }
    }

    private fun findReachable(candidates: List<String>): PnrPingResult {
        var lastErr: Throwable? = null
        for (url in candidates) {
            try {
                return PnrSyncClient.ping(url)
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw IOException("无法连接电脑端（${lastErr?.message ?: "超时"}）", lastErr)
    }
}
