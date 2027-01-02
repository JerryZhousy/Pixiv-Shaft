package ceui.pixiv.pnr

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.loxia.Novel
import ceui.pixiv.witstudio.dialog.WitBottomSheet
import ceui.pixiv.witstudio.theme.IconButton
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.card
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dp
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import ceui.pixiv.witstudio.theme.iconTile
import ceui.pixiv.witstudio.theme.label
import ceui.pixiv.witstudio.theme.lineHeightRatio
import ceui.pixiv.witstudio.theme.pillButton
import ceui.pixiv.witstudio.theme.pressScale
import ceui.pixiv.witstudio.theme.shape
import ceui.pixiv.witstudio.theme.v3Font
import com.hjq.toast.Toaster
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * V3「推荐评分构成」底部面板：异步计算单篇小说的口味塔/质量塔（或单模型）构成、
 * 标题语义向量命中状态、加权倍率与作者/系列亲和，并提供标签快捷屏蔽/取消屏蔽。
 *
 * 后端当前未提供 `tag_boost` op，因此仅暴露真实可回传的 `tag_block` 操作。
 */
class PnrExplainSheet private constructor(
    private val context: Context,
    private val fragment: Fragment,
    private val novel: Novel,
    private val initialSource: String,
) {

    private val sheet = WitBottomSheet(
        context = context,
        maxWidthDp = 640,
        cornerRadiusDp = 28,
        showDragHandle = true,
    )

    private val palette = V3Palette.from(context)
    private val positiveColor = context.color(ceui.pixiv.witstudio.R.color.wit_green)
    private val dangerColor = context.color(ceui.pixiv.witstudio.R.color.wit_danger)
    private val textPrimary = context.color(ceui.pixiv.witstudio.R.color.wit_text_1)
    private val textSecondary = context.color(ceui.pixiv.witstudio.R.color.wit_text_2)

    private val bodyContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(20), context.dp(4), context.dp(20), context.dp(16))
    }

    private var computeJob: Job? = null

    private data class ExplainSnapshot(
        val weights: PnrWeights?,
        val source: String,
        val result: PnrScoreResult?,
        val expandableTags: List<String>,
        val initialActiveBlocked: List<String>,
    )

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 顶部固定标题行：图标容器 + 标题/书名 + 48dp 关闭按钮
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(20), context.dp(2), context.dp(8), context.dp(12))

            addView(
                context.iconTile(R.drawable.ic_baseline_bubble_chart_24, size = 40),
                LinearLayout.LayoutParams(context.dp(40), context.dp(40)),
            )

            val titleCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    context.label(context.getString(R.string.pnr_explain_title), 20f, 700, textPrimary).apply {
                        ViewCompat.setAccessibilityHeading(this, true)
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
                val novelTitle = novel.title?.trim().orEmpty()
                if (novelTitle.isNotEmpty()) {
                    addView(
                        context.label(novelTitle, 12f, 400, textSecondary).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        },
                        LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(2) },
                    )
                }
            }
            addView(
                titleCol,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) },
            )

            addView(
                IconButton(
                    context = context,
                    drawable = R.drawable.ic_close_black_24dp,
                    description = context.getString(R.string.pnr_explain_close),
                    tint = textSecondary,
                ).apply {
                    setOnClickListener { sheet.dismiss() }
                },
                LinearLayout.LayoutParams(context.dp(48), context.dp(48)),
            )
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        // 可滚动主体（上限按屏高自适应，横屏与 2 倍字体下保持头尾可见、内容可滚）
        val maxBodyPx = (
            minOf(
                (context.resources.displayMetrics.heightPixels * 0.58f).toInt(),
                context.resources.displayMetrics.heightPixels - context.dp(200),
            )
            ).coerceAtLeast(context.dp(140))
        val scroll = MaxHeightNestedScrollView(context, maxBodyPx).apply {
            isFillViewport = false
            addView(bodyContainer, ViewGroup.LayoutParams(-1, -2))
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, -2))

        // 底部固定分隔线 +「关闭」次级胶囊
        root.addView(
            View(context).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, context.hairlinePx()),
        )
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(16))
            addView(
                context.pillButton(
                    text = context.getString(R.string.pnr_explain_close),
                    primary = false,
                ) { sheet.dismiss() },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        root.addView(footer, LinearLayout.LayoutParams(-1, -2))

        renderLoading()
        sheet.setSheetContent(root, padBottomInset = true)
        sheet.setOnDismissListener {
            computeJob?.cancel()
            computeJob = null
        }
    }

    private fun showSheet() {
        sheet.show()
        if (computeJob == null && !hasLoadedOnce) {
            hasLoadedOnce = true
            loadAndRender()
        }
    }

    private var hasLoadedOnce = false

    private fun renderLoading() {
        bodyContainer.removeAllViews()
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(4), context.dp(24), context.dp(4), context.dp(24))
            addView(
                ProgressBar(context).apply {
                    isIndeterminate = true
                    indeterminateTintList = ColorStateList.valueOf(palette.textAccent)
                },
                LinearLayout.LayoutParams(context.dp(22), context.dp(22)),
            )
            addView(
                context.label(context.getString(R.string.pnr_explain_loading), 14f, 400, textSecondary),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = context.dp(12) },
            )
        }
        bodyContainer.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun loadAndRender() {
        val owner = fragment.viewLifecycleOwnerLiveData.value ?: return
        val appCtx = context.applicationContext
        computeJob?.cancel()
        computeJob = owner.lifecycleScope.launch {
            try {
                val snap = withContext(Dispatchers.IO) {
                    val weights = PnrStore.getWeights(appCtx)
                    val resolvedSource = initialSource.ifBlank {
                        PnrStore.getNovelSource(appCtx, novel.id) ?: PnrSources.RECOMMENDED
                    }
                    if (weights == null) {
                        return@withContext ExplainSnapshot(
                            weights = null,
                            source = resolvedSource,
                            result = null,
                            expandableTags = emptyList(),
                            initialActiveBlocked = emptyList(),
                        )
                    }
                    val input = PnrStore.novelToPnrInput(novel)
                    val extraBlocked = PnrStore.extraBlockedTags(appCtx)
                    val removedBlocked = PnrStore.pendingRemovedBlockedTags(appCtx)
                    val activeBlocked = PnrStore.effectiveBlockedTags(appCtx, weights)
                    val titleVec = if (weights.usesTitleEmbedding) {
                        val te = weights.titleEncoder
                        val key = weights.titleTextForEmbedding(input)
                        PnrTitleEmbedder.embedBatchCancellable(
                            context = appCtx,
                            titles = listOf(key),
                            maxLen = te?.maxLen ?: BertWordPieceTokenizer.DEFAULT_MAX_LEN,
                            dim = te?.dim ?: 512,
                        )[key]
                    } else {
                        null
                    }
                    val result = weights.score(
                        novel = input,
                        extraBlockedTags = extraBlocked,
                        titleEmbedding = titleVec,
                        removedBlockedTags = removedBlocked,
                        includeBreakdown = true,
                    )
                    val tags = LinkedHashSet<String>()
                    tags.addAll(result.contentTags)
                    tags.addAll(result.expandedTags)
                    ExplainSnapshot(
                        weights = weights,
                        source = resolvedSource,
                        result = result,
                        expandableTags = tags.toList(),
                        initialActiveBlocked = activeBlocked,
                    )
                }
                if (!fragment.isAdded || fragment.view == null || !sheet.isShowing) return@launch
                renderSnapshot(snap)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!fragment.isAdded || fragment.view == null || !sheet.isShowing) return@launch
                renderMessage(t.message ?: t.javaClass.simpleName, isError = true)
            }
        }
    }

    private fun renderMessage(message: String, isError: Boolean) {
        bodyContainer.removeAllViews()
        val msgCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.card(22)
            setPadding(context.dp(18), context.dp(18), context.dp(18), context.dp(18))
            addView(
                context.label(
                    message,
                    14f,
                    500,
                    if (isError) dangerColor else textSecondary,
                ).apply { lineHeightRatio(1.5f) },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        bodyContainer.addView(
            msgCard,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) },
        )
    }

    private fun renderSnapshot(snap: ExplainSnapshot) {
        val weights = snap.weights
        val result = snap.result
        if (weights == null || result == null) {
            renderMessage(context.getString(R.string.pnr_explain_no_weights), isError = false)
            return
        }
        bodyContainer.removeAllViews()
        val breakdown = result.breakdown

        // 1. 摘要卡：最终分数 + 来源 + 原始分 + 模型版本 + 状态徽标
        bodyContainer.addView(buildSummaryCard(weights, snap.source, result, breakdown))

        // 2. 分塔明细（双塔：口味塔 / 质量塔；单模型：单模型贡献）
        if (breakdown != null) {
            if (breakdown.modelType == "two_tower") {
                breakdown.taste?.let {
                    addSection(context.getString(R.string.pnr_explain_section_taste))
                    bodyContainer.addView(
                        buildTowerCard(it, weight = breakdown.tasteWeight, includeTitle = breakdown.usedTitleEmb),
                    )
                }
                breakdown.quality?.let {
                    addSection(context.getString(R.string.pnr_explain_section_quality))
                    bodyContainer.addView(
                        buildTowerCard(it, weight = breakdown.qualityWeight, includeTitle = false),
                    )
                }
            } else {
                val singleTower = breakdown.taste ?: breakdown.quality
                if (singleTower != null) {
                    addSection(context.getString(R.string.pnr_explain_section_single))
                    bodyContainer.addView(
                        buildTowerCard(singleTower, weight = null, includeTitle = breakdown.usedTitleEmb),
                    )
                }
            }

            // 3. 作者与系列亲和
            if (breakdown.authorLikes > 0 || breakdown.seriesLikes > 0) {
                addSection(context.getString(R.string.pnr_explain_section_affinity))
                bodyContainer.addView(buildAffinityCard(breakdown))
            }

            // 4. 加权倍率（odds）
            if (breakdown.boostFactors.isNotEmpty()) {
                addSection(context.getString(R.string.pnr_explain_section_boost))
                bodyContainer.addView(buildBoostCard(breakdown.boostFactors))
            }
        }

        // 5. 标签快捷屏蔽/取消屏蔽（仅暴露真实可用的 tag_block op）
        if (snap.expandableTags.isNotEmpty()) {
            addSection(context.getString(R.string.pnr_explain_section_tags))
            bodyContainer.addView(
                context.label(
                    context.getString(R.string.pnr_explain_section_tags_hint),
                    12f,
                    400,
                    textSecondary,
                ).apply { lineHeightRatio(1.45f) },
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(8) },
            )
            bodyContainer.addView(buildTagBlockGrid(weights, snap.expandableTags, snap.initialActiveBlocked))
        }
    }

    private fun buildSummaryCard(
        weights: PnrWeights,
        source: String,
        result: PnrScoreResult,
        breakdown: PnrScoreBreakdown?,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.card(22)
        setPadding(context.dp(18), context.dp(16), context.dp(18), context.dp(16))

        // 顶部数字行 + 来源胶囊
        val scoreRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL

            val numRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                addView(
                    context.label(result.scorePct.toString(), 42f, 800, textPrimary).apply {
                        fontFeatureSettings = "tnum"
                    },
                )
                addView(
                    context.label("%", 16f, 600, textSecondary).apply {
                        setPadding(context.dp(2), 0, 0, context.dp(6))
                    },
                )
            }
            addView(numRow, LinearLayout.LayoutParams(0, -2, 1f))

            addView(
                buildStatusPill(
                    text = PnrSources.badgeLabel(source),
                    textColor = palette.textAccent,
                    bgColor = palette.alpha15,
                ),
            )
        }
        addView(scoreRow, LinearLayout.LayoutParams(-1, -2))

        // 原始分与模型版本
        val metaText = context.getString(
            R.string.pnr_explain_summary_meta,
            PnrSources.badgeLabel(source),
            String.format(Locale.US, "%.3f", result.rawScore),
            weights.trainedAt.ifEmpty { weights.revision },
        )
        addView(
            context.label(metaText, 12f, 400, textSecondary).apply {
                fontFeatureSettings = "tnum"
                lineHeightRatio(1.45f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )

        // 状态徽标：标题向量 / 对数截断
        val statusBadges = ArrayList<Triple<String, Int, Int>>()
        if (weights.usesTitleEmbedding || breakdown?.usedTitleEmb == true) {
            if (breakdown?.usedTitleEmb == true) {
                statusBadges += Triple(
                    context.getString(R.string.pnr_explain_title_emb_hit),
                    positiveColor,
                    ColorUtils.setAlphaComponent(positiveColor, 0x22),
                )
            } else {
                statusBadges += Triple(
                    context.getString(R.string.pnr_explain_title_emb_miss),
                    textSecondary,
                    context.color(ceui.pixiv.witstudio.R.color.wit_surface_2),
                )
            }
        }
        val cappedTriggered = breakdown != null && breakdown.logitCap > 0.0 && (
            isLogitCapped(breakdown.taste) || isLogitCapped(breakdown.quality)
            )
        if (cappedTriggered) {
            statusBadges += Triple(
                context.getString(R.string.pnr_explain_logit_capped),
                palette.textAccent,
                palette.alpha15,
            )
        }
        if (statusBadges.isNotEmpty()) {
            val wrap = WrapFlowLayout(context, hGapDp = 6, vGapDp = 6)
            for ((text, fg, bg) in statusBadges) {
                wrap.addView(buildStatusPill(text, fg, bg))
            }
            addView(
                wrap,
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
            )
        }

        // 若命中屏蔽规则，醒目提示
        if (result.blockedBy.isNotEmpty()) {
            addView(
                context.label(
                    context.getString(R.string.pnr_explain_blocked_by, result.blockedBy.joinToString("、")),
                    12f,
                    600,
                    dangerColor,
                ).apply {
                    background = shape(
                        context.dpF(10f),
                        ColorUtils.setAlphaComponent(dangerColor, 0x1A),
                        ColorUtils.setAlphaComponent(dangerColor, 0x44),
                        context.hairlinePx(),
                    )
                    setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                    lineHeightRatio(1.4f)
                },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) },
            )
        }
    }

    private fun buildTowerCard(
        tower: PnrTowerBreakdown,
        weight: Double?,
        includeTitle: Boolean,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.card(22)
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))

        // 塔级汇总头部
        val summaryLine = buildString {
            append(String.format(Locale.US, "塔概率 %.1f%%", tower.rawProb * 100.0))
            append(String.format(Locale.US, " · logit %s", formatSigned(tower.logitRaw)))
            if (abs(tower.logitRaw - tower.logitCapped) > 1e-6) {
                append(String.format(Locale.US, " → %s", formatSigned(tower.logitCapped)))
            }
            if (weight != null && abs(weight) > 1e-9) {
                append(String.format(Locale.US, " · 权重 %.2f", weight))
            }
        }
        addView(
            context.label(summaryLine, 12f, 600, palette.textAccent).apply {
                fontFeatureSettings = "tnum"
                lineHeightRatio(1.4f)
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(8) },
        )

        // 分项贡献汇总
        addContribRow(this, "截距", tower.intercept)
        if (abs(tower.tagSum) > 1e-6) addContribRow(this, "标签汇总", tower.tagSum)
        if (abs(tower.pairSum) > 1e-6) addContribRow(this, "标签对汇总", tower.pairSum)
        if (abs(tower.authorOnehot) > 1e-6) addContribRow(this, "作者特征", tower.authorOnehot)
        if (abs(tower.numericSum) > 1e-6) addContribRow(this, "数值与偏好率汇总", tower.numericSum)
        if (abs(tower.flagSum) > 1e-6) addContribRow(this, "标记项汇总", tower.flagSum)
        if (includeTitle || abs(tower.titleEmbDot) > 1e-6) {
            addContribRow(this, "标题语义向量", tower.titleEmbDot)
        }

        // 正负向标签明细
        if (tower.topTags.isNotEmpty()) {
            addSubDivider(this, "标签明细")
            for ((tag, contrib) in tower.topTags) {
                addContribRow(this, "#$tag", contrib)
            }
        }

        // 标签对明细
        if (tower.topPairs.isNotEmpty()) {
            addSubDivider(this, "标签对明细")
            for ((pairKey, contrib) in tower.topPairs) {
                val display = pairKey.replace("\u0000", " × ").replace("||", " × ")
                addContribRow(this, display, contrib)
            }
        }

        // 数值项明细
        val nonZeroNumeric = tower.numericItems
            .filter { abs(it.second) > 1e-4 }
            .sortedByDescending { abs(it.second) }
        if (nonZeroNumeric.isNotEmpty()) {
            addSubDivider(this, "数值与偏好率")
            for ((col, contrib) in nonZeroNumeric) {
                addContribRow(this, featureDisplayName(col), contrib)
            }
        }

        // 0/1 标记项明细
        val nonZeroFlags = tower.flagItems
            .filter { abs(it.second) > 1e-4 }
            .sortedByDescending { abs(it.second) }
        if (nonZeroFlags.isNotEmpty()) {
            addSubDivider(this, "标记项")
            for ((col, contrib) in nonZeroFlags) {
                addContribRow(this, featureDisplayName(col), contrib)
            }
        }
    }

    private fun buildAffinityCard(breakdown: PnrScoreBreakdown): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.card(22)
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
        if (breakdown.authorLikes > 0) {
            addTextValueRow(this, "该作者已收藏", "${breakdown.authorLikes} 部")
        }
        if (breakdown.seriesLikes > 0) {
            addTextValueRow(this, "同系列已收藏", "${breakdown.seriesLikes} 部")
        }
    }

    private fun buildBoostCard(boostFactors: List<Pair<String, Double>>): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = context.card(22)
        setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
        for ((tag, factor) in boostFactors.sortedByDescending { abs(it.second - 1.0) }) {
            val fg = when {
                factor > 1.001 -> positiveColor
                factor < 0.999 -> dangerColor
                else -> textSecondary
            }
            addTextValueRow(this, "#$tag", String.format(Locale.US, "×%.2f", factor), fg)
        }
    }

    private fun buildTagBlockGrid(
        weights: PnrWeights,
        tags: List<String>,
        initialActiveBlocked: List<String>,
    ): WrapFlowLayout {
        val appCtx = context.applicationContext
        var activeBlocked = initialActiveBlocked
        val wrap = WrapFlowLayout(context, hGapDp = 8, vGapDp = 4)
        val chipBinders = ArrayList<Pair<String, (List<String>) -> Unit>>(tags.size)

        for (tag in tags.take(20)) {
            val holder = FrameLayout(context).apply {
                minimumHeight = context.dp(48)
                isClickable = true
                isFocusable = true
            }
            val pill = TextView(context).apply {
                textSize = 13f
                typeface = context.v3Font(500)
                gravity = Gravity.CENTER
                setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
                maxLines = 2
            }
            holder.addView(
                pill,
                FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL),
            )
            holder.pressScale()

            fun bindState(currentBlocked: List<String>) {
                val isBlocked = PnrWeights.matchesAnyBlockedRule(tag, currentBlocked)
                val bg = if (isBlocked) {
                    shape(
                        context.dpF(18f),
                        ColorUtils.setAlphaComponent(dangerColor, 0x22),
                        ColorUtils.setAlphaComponent(dangerColor, 0x66),
                        context.hairlinePx(),
                    )
                } else {
                    shape(
                        context.dpF(18f),
                        palette.alpha08,
                        palette.cardHairline,
                        context.hairlinePx(),
                    )
                }
                pill.text = if (isBlocked) "✕ #$tag" else "#$tag"
                pill.setTextColor(if (isBlocked) dangerColor else textPrimary)
                pill.background = RippleDrawable(
                    ColorStateList.valueOf(palette.alpha20),
                    bg,
                    shape(context.dpF(18f), Color.WHITE),
                )
                holder.contentDescription = if (isBlocked) "取消屏蔽 #$tag" else "屏蔽 #$tag"
            }

            bindState(activeBlocked)
            chipBinders += tag to ::bindState

            holder.setOnClickListener {
                val isBlocked = PnrWeights.matchesAnyBlockedRule(tag, activeBlocked)
                if (isBlocked) {
                    val exactMatches = activeBlocked.filter { PnrWeights.matchesBlockedRule(tag, it) }
                    val toRemove = if (exactMatches.isNotEmpty()) exactMatches else listOf(tag)
                    PnrStore.enqueueTagBlock(appCtx, remove = toRemove)
                    Toaster.show(context.getString(R.string.pnr_unblock_tag_done, toRemove.joinToString(", ")))
                } else {
                    PnrStore.enqueueTagBlock(appCtx, add = listOf(tag))
                    Toaster.show(context.getString(R.string.pnr_block_tag_done, tag))
                }
                activeBlocked = PnrStore.effectiveBlockedTags(appCtx, weights)
                for ((_, binder) in chipBinders) {
                    binder(activeBlocked)
                }
            }

            wrap.addView(holder)
        }
        return wrap
    }

    private fun addSection(title: String) {
        bodyContainer.addView(
            context.label(title, 14f, 700, textPrimary).apply {
                ViewCompat.setAccessibilityHeading(this, true)
            },
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = context.dp(16)
                bottomMargin = context.dp(8)
            },
        )
    }

    private fun addSubDivider(parent: LinearLayout, title: String) {
        parent.addView(
            View(context).apply { setBackgroundColor(palette.cardHairline) },
            LinearLayout.LayoutParams(-1, context.hairlinePx()).apply {
                topMargin = context.dp(10)
                bottomMargin = context.dp(8)
            },
        )
        parent.addView(
            context.label(title, 12f, 600, textSecondary),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) },
        )
    }

    private fun addContribRow(parent: LinearLayout, name: String, value: Double) {
        val fg = when {
            value >= 0.0005 -> positiveColor
            value <= -0.0005 -> dangerColor
            else -> textSecondary
        }
        addTextValueRow(parent, name, formatSigned(value), fg)
    }

    private fun addTextValueRow(
        parent: LinearLayout,
        name: String,
        valueText: String,
        @ColorInt valueColor: Int = textPrimary,
    ) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(4), 0, context.dp(4))
            addView(
                context.label(name, 13f, 400, textPrimary).apply {
                    lineHeightRatio(1.35f)
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(12) },
            )
            addView(
                context.label(valueText, 13f, 600, valueColor).apply {
                    fontFeatureSettings = "tnum"
                },
                LinearLayout.LayoutParams(-2, -2),
            )
        }
        parent.addView(row, LinearLayout.LayoutParams(-1, -2))
    }

    private fun buildStatusPill(
        text: String,
        @ColorInt textColor: Int,
        @ColorInt bgColor: Int,
    ): TextView = context.label(text, 11f, 600, textColor).apply {
        background = shape(context.dpF(999f), bgColor)
        setPadding(context.dp(10), context.dp(4), context.dp(10), context.dp(4))
    }

    private fun isLogitCapped(tower: PnrTowerBreakdown?): Boolean =
        tower != null && abs(tower.logitRaw - tower.logitCapped) > 1e-6

    private fun formatSigned(value: Double): String =
        if (abs(value) < 0.0005) "0.000" else String.format(Locale.US, "%+.3f", value)

    private fun featureDisplayName(col: String): String = FEATURE_LABELS[col] ?: col

    private class MaxHeightNestedScrollView(
        context: Context,
        private val maxHeightPx: Int,
    ) : NestedScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val capped = when (mode) {
                MeasureSpec.UNSPECIFIED -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                else -> MeasureSpec.makeMeasureSpec(minOf(size, maxHeightPx), MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    /** 简单流式换行容器：兼容窄屏与 2 倍字体缩放，不裁切长标签或状态胶囊。 */
    private class WrapFlowLayout(
        context: Context,
        hGapDp: Int,
        vGapDp: Int,
    ) : ViewGroup(context) {
        private val hGapPx = context.dp(hGapDp)
        private val vGapPx = context.dp(vGapDp)

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                Int.MAX_VALUE
            } else {
                MeasureSpec.getSize(widthMeasureSpec)
            }
            val availW = (maxW - paddingLeft - paddingRight).coerceAtLeast(0)
            var x = 0
            var y = 0
            var rowH = 0
            var usedW = 0
            val childWSpec = MeasureSpec.makeMeasureSpec(availW, MeasureSpec.AT_MOST)
            val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                child.measure(childWSpec, childHSpec)
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > 0 && x + cw > availW) {
                    y += rowH + vGapPx
                    x = cw + hGapPx
                    rowH = ch
                } else {
                    x += cw + hGapPx
                    if (ch > rowH) rowH = ch
                }
                val lineW = (x - hGapPx).coerceAtLeast(0)
                if (lineW > usedW) usedW = lineW
            }
            val totalW = resolveSize(usedW + paddingLeft + paddingRight, widthMeasureSpec)
            val totalH = resolveSize(y + rowH + paddingTop + paddingBottom, heightMeasureSpec)
            setMeasuredDimension(totalW, totalH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val availW = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
            var x = 0
            var y = 0
            var rowH = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > 0 && x + cw > availW) {
                    y += rowH + vGapPx
                    x = 0
                    rowH = 0
                }
                val left = paddingLeft + x
                val top = paddingTop + y
                child.layout(left, top, left + cw, top + ch)
                x += cw + hGapPx
                if (ch > rowH) rowH = ch
            }
        }
    }

    companion object {
        private val FEATURE_LABELS = mapOf(
            "text_length" to "字数",
            "total_bookmarks" to "收藏数",
            "total_view" to "浏览数",
            "series_likes" to "同系列已收藏数",
            "users_badge" to "users入り徽章",
            "bookmark_density" to "收藏密度",
            "view_bookmark_rate" to "收藏转化率",
            "author_likes" to "作者收藏数",
            "is_series" to "是否系列",
            "r18" to "R-18",
            "wish_badge" to "続編希望",
            "tag_rate_mean" to "标签收藏率均值",
            "tag_rate_max" to "标签收藏率最高",
            "tag_rate_min" to "标签收藏率最低",
            "tag_hit_frac" to "已知标签占比",
            "author_rate" to "作者收藏率",
            "author_n" to "作者作品数",
            "series_rate" to "系列收藏率",
        )

        @JvmStatic
        fun show(
            fragment: Fragment,
            novel: Novel,
            source: String = PnrSources.RECOMMENDED,
        ) {
            if (!fragment.isAdded || fragment.view == null) return
            val ctx = fragment.context ?: return
            PnrExplainSheet(ctx, fragment, novel, source).showSheet()
        }
    }
}
