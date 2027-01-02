package ceui.pixiv.pnr

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import ceui.lisa.R
import ceui.loxia.Novel
import ceui.pixiv.ui.detail.showV3Menu
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.color
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.shape
import com.hjq.toast.Toaster

/**
 * 统一的四档口味打分与标签屏蔽组件（供推荐流卡片、详情页头卡、阅读器底栏与菜单复用）。
 */
object PnrFeedbackHelper {

    fun isActive(context: Context): Boolean =
        PnrPrefs.enabled || PnrStore.getWeights(context.applicationContext) != null

    /**
     * 绑定 4 档快速评价横条（👍 喜欢 / 😐 一般 / 👎 不喜欢 / 🚫 不看）。
     * [darkSurface]=true 用于阅读器深色半透明底栏，false 用于常规 V3 卡片/详情页。
     */
    fun bindRatingRow(
        rowView: View,
        novel: Novel,
        source: String = "recommended_recent",
        darkSurface: Boolean = false,
        onRated: ((verdict: String) -> Unit)? = null,
    ) {
        val ctx = rowView.context
        val appCtx = ctx.applicationContext
        val btnLike = rowView.findViewById<TextView>(R.id.pnr_btn_like) ?: return
        val btnMid = rowView.findViewById<TextView>(R.id.pnr_btn_mid) ?: return
        val btnDislike = rowView.findViewById<TextView>(R.id.pnr_btn_dislike) ?: return
        val btnSkip = rowView.findViewById<TextView>(R.id.pnr_btn_skip) ?: return

        val buttons = listOf(
            "like" to btnLike,
            "mid" to btnMid,
            "dislike" to btnDislike,
            "not_interested" to btnSkip,
        )

        fun renderSelection(selected: String?) {
            val palette = V3Palette.from(ctx)
            val radius = ctx.dpF(8f)
            for ((verdict, btn) in buttons) {
                val active = selected == verdict
                if (darkSurface) {
                    btn.background = if (active) {
                        shape(radius, palette.primary)
                    } else {
                        shape(radius, Color.argb(46, 255, 255, 255))
                    }
                    btn.setTextColor(if (active) palette.onPrimary else Color.WHITE)
                } else {
                    if (active) {
                        btn.background = palette.pillPrimary(radius)
                        btn.setTextColor(palette.onPrimary)
                    } else {
                        btn.setBackgroundResource(R.drawable.bg_v3_chip)
                        btn.setTextColor(ctx.color(R.color.v3_text_2))
                    }
                }
            }
        }

        renderSelection(PnrStore.getMark(appCtx, novel.id))

        for ((verdict, btn) in buttons) {
            btn.setOnClickListener {
                PnrStore.enqueueFeedback(appCtx, novel, verdict, source = source)
                renderSelection(verdict)
                Toaster.show(ctx.getString(R.string.pnr_feedback_queued, verdictText(ctx, verdict)))
                onRated?.invoke(verdict)
            }
        }
    }

    fun showExplain(
        fragment: Fragment,
        novel: Novel,
        source: String = PnrSources.RECOMMENDED,
    ) {
        PnrExplainSheet.show(fragment, novel, source)
    }

    fun showRatingMenu(
        fragment: Fragment,
        novel: Novel,
        source: String = "recommended_recent",
        onRated: ((verdict: String) -> Unit)? = null,
    ) {
        val ctx = fragment.requireContext()
        val appCtx = ctx.applicationContext
        val current = PnrStore.getMark(appCtx, novel.id)
        fragment.showV3Menu("PnrRatingMenu") {
            fun addVerdict(verdict: String, labelRes: Int, iconRes: Int) {
                val baseLabel = ctx.getString(labelRes)
                val label = if (current == verdict) "$baseLabel ✓" else baseLabel
                item(label, iconRes) {
                    PnrStore.enqueueFeedback(appCtx, novel, verdict, source = source)
                    Toaster.show(ctx.getString(R.string.pnr_feedback_queued, baseLabel))
                    onRated?.invoke(verdict)
                }
            }
            addVerdict("like", R.string.pnr_verdict_like, R.drawable.ic_favorite_black_24dp)
            addVerdict("mid", R.string.pnr_verdict_mid, R.drawable.ic_baseline_remove_red_eye_24)
            addVerdict("dislike", R.string.pnr_verdict_dislike, R.drawable.ic_not_interested_black_24dp)
            addVerdict("not_interested", R.string.pnr_verdict_not_interested, R.drawable.ic_visibility_off_black_24dp)

            val tagList = PnrWeights.expandTags(novel.tags.orEmpty().mapNotNull { it.name })
            if (tagList.isNotEmpty()) {
                item(ctx.getString(R.string.pnr_block_tag_entry), R.drawable.ic_not_interested_black_24dp) {
                    showBlockTagMenu(fragment, tagList)
                }
            }
        }
    }

    private fun showBlockTagMenu(fragment: Fragment, tags: List<String>) {
        val ctx = fragment.requireContext()
        val appCtx = ctx.applicationContext
        val activeBlocked = PnrStore.effectiveBlockedTags(appCtx)
        fragment.showV3Menu("PnrBlockTagMenu") {
            for (tag in tags.take(15)) {
                val blocked = PnrWeights.matchesAnyBlockedRule(tag, activeBlocked)
                val label = if (blocked) "$tag（已屏蔽 · 点击取消）" else ctx.getString(R.string.pnr_block_tag_item, tag)
                item(label, R.drawable.ic_not_interested_black_24dp) {
                    if (blocked) {
                        val exactMatches = activeBlocked.filter { PnrWeights.matchesBlockedRule(tag, it) }
                        val toRemove = if (exactMatches.isNotEmpty()) exactMatches else listOf(tag)
                        PnrStore.enqueueTagBlock(appCtx, remove = toRemove)
                        Toaster.show(ctx.getString(R.string.pnr_unblock_tag_done, toRemove.joinToString(", ")))
                    } else {
                        PnrStore.enqueueTagBlock(appCtx, add = listOf(tag))
                        Toaster.show(ctx.getString(R.string.pnr_block_tag_done, tag))
                    }
                }
            }
        }
    }

    private fun verdictText(ctx: Context, verdict: String): String = when (verdict) {
        "like" -> ctx.getString(R.string.pnr_short_like)
        "mid" -> ctx.getString(R.string.pnr_short_mid)
        "dislike" -> ctx.getString(R.string.pnr_short_dislike)
        "not_interested" -> ctx.getString(R.string.pnr_short_skip)
        else -> verdict
    }
}
