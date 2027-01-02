package ceui.pixiv.pnr

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.text.format.DateUtils
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.databinding.FragmentPnrSettingsBinding
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.detail.showV3Menu
import ceui.pixiv.ui.v3.setupV3Toolbar
import ceui.pixiv.widgets.ProgressTextButton
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette
import com.hjq.toast.Toaster
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 电脑端口味推荐器同步设置页：配置局域网 `server.py` 地址、密码、拉取 `weights.json` 与回传队列。
 */
class PnrSettingsFragment : Fragment(R.layout.fragment_pnr_settings) {

    private val binding by viewBinding(FragmentPnrSettingsBinding::bind)

    private var passwordVisible = false
    private var saved: PnrConfig = PnrConfig(false, "", "", true)

    private var syncBusy = false
        set(value) {
            field = value
            refreshActionButtons()
        }

    private var retraining = false
        set(value) {
            field = value
            refreshActionButtons()
        }

    private var statusJob: Job? = null
    private var retrainPollJob: Job? = null
    private var retrainProgressVisible = false

    private fun showRetrainProgress() {
        if (view == null || retrainProgressVisible) return
        retrainProgressVisible = true
        binding.pnrRetrainBtn.showProgress()
    }

    private fun hideRetrainProgress() {
        if (!retrainProgressVisible) return
        retrainProgressVisible = false
        if (view != null) {
            binding.pnrRetrainBtn.hideProgress()
        }
    }

    private fun refreshActionButtons() {
        if (view == null) return
        binding.pnrTestBtn.isEnabled = !syncBusy
        binding.pnrSyncBtn.isEnabled = !syncBusy
        binding.pnrRetrainBtn.isEnabled = !syncBusy && !retraining
    }

    private data class StatusSnapshot(
        val weights: PnrWeights?,
        val pending: Int,
        val titleEncoderReady: Boolean,
        val feedCacheCount: Int,
        val consumedCount: Int,
        val lastSync: PnrLastSync?,
        val blockedCount: Int,
    )

    private data class SavedRetrainState(
        val baseUrl: String,
        val startedAtMs: Long,
    )

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = handleBackPressed()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupV3Toolbar(binding.root, getString(R.string.pnr_settings_title), content = binding.scrollView)
        tintButtons()
        loadSettings()
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        listOf(binding.pnrServerUrls, binding.pnrPassword).forEach {
            it.doAfterTextChanged { refreshBackCallback() }
        }
        binding.pnrEnableSwitch.setOnCheckedChangeListener { _, _ -> refreshBackCallback() }
        binding.pnrAutoSyncSwitch.setOnCheckedChangeListener { _, _ -> refreshBackCallback() }

        binding.pnrPasswordToggle.setOnClickListener { togglePasswordVisibility() }
        binding.pnrSaveBtn.setOnClickListener {
            if (save()) Toaster.show(getString(R.string.aria2_saved))
        }
        binding.pnrTestBtn.setOnClickListener { testConnection() }
        binding.pnrSyncBtn.setOnClickListener { syncNow() }
        binding.pnrRetrainBtn.setOnClickListener { triggerRemoteRetrain() }
        binding.pnrClearCacheBtn.setOnClickListener {
            PnrStore.clearFeedAndConsumedCache(requireContext().applicationContext)
            Toaster.show(getString(R.string.pnr_clear_cache_done))
            renderStatus()
        }
        binding.pnrManageBlockedBtn.setOnClickListener { showManageBlockedDialog() }
        binding.pnrAddBlockedBtn.setOnClickListener { showAddBlockedRuleDialog() }
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
        resumeRetrainPollingIfActive()
    }

    override fun onDestroyView() {
        statusJob?.cancel()
        statusJob = null
        retrainPollJob?.cancel()
        retrainPollJob = null
        retrainProgressVisible = false
        syncBusy = false
        retraining = false
        super.onDestroyView()
    }

    private fun tintButtons() {
        val palette = V3Palette.from(requireContext())
        listOf<TextView>(binding.pnrSaveBtn, binding.pnrSyncBtn).forEach {
            it.background = palette.pillPrimary()
            it.setTextColor(palette.onPrimary)
        }
        listOf<TextView>(
            binding.pnrTestBtn,
            binding.pnrRetrainBtn,
            binding.pnrClearCacheBtn,
            binding.pnrManageBlockedBtn,
            binding.pnrAddBlockedBtn,
        ).forEach {
            it.background = palette.pillSecondary()
            it.setTextColor(palette.textAccent)
        }
    }

    private fun loadSettings() {
        val config = PnrPrefs.load()
        saved = config
        binding.pnrEnableSwitch.isChecked = config.enabled
        binding.pnrServerUrls.setText(config.serverUrls)
        binding.pnrPassword.setText(config.password)
        binding.pnrAutoSyncSwitch.isChecked = config.autoSync
        renderStatus()
    }

    private fun formConfig(): PnrConfig = PnrConfig(
        enabled = binding.pnrEnableSwitch.isChecked,
        serverUrls = binding.pnrServerUrls.text.toString().trim(),
        password = binding.pnrPassword.text.toString(),
        autoSync = binding.pnrAutoSyncSwitch.isChecked,
    )

    private fun validForm(): PnrConfig? {
        val cfg = formConfig()
        if (cfg.candidates.isEmpty() || cfg.password.isEmpty()) {
            Toaster.show(getString(R.string.pnr_config_required))
            return null
        }
        return cfg
    }

    private fun save(requireComplete: Boolean = false): Boolean {
        val cfg = if (requireComplete) (validForm() ?: return false) else formConfig()
        if (cfg != saved) {
            PnrPrefs.save(cfg)
            saved = cfg
        }
        PnrSyncWorker.schedule(requireContext())
        refreshBackCallback()
        return true
    }

    private fun isDirty(): Boolean = formConfig() != saved

    private fun refreshBackCallback() {
        if (view == null) return
        backCallback.isEnabled = isDirty()
    }

    private fun handleBackPressed() {
        if (!isDirty()) {
            exitPage()
            return
        }
        WitDialog.MessageDialogBuilder(requireContext())
            .setTitle(getString(R.string.ai_translate_unsaved_title))
            .setMessage(getString(R.string.pnr_unsaved_message))
            .addAction(android.R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(getString(R.string.ai_translate_unsaved_discard)) { d, _ ->
                d.dismiss()
                exitPage()
            }
            .addAction(0, getString(R.string.ai_translate_unsaved_save), WitDialogAction.ACTION_PROP_NEGATIVE) { d, _ ->
                d.dismiss()
                if (save()) exitPage()
            }
            .show()
    }

    private fun exitPage() {
        backCallback.isEnabled = false
        requireActivity().onBackPressedDispatcher.onBackPressed()
    }

    private fun togglePasswordVisibility() {
        passwordVisible = !passwordVisible
        val et = binding.pnrPassword
        val sel = et.selectionEnd
        et.transformationMethod = if (passwordVisible) {
            HideReturnsTransformationMethod.getInstance()
        } else {
            PasswordTransformationMethod.getInstance()
        }
        et.setSelection(sel.coerceAtMost(et.text?.length ?: 0))
        binding.updatePasswordToggleIcon(passwordVisible)
    }

    private fun FragmentPnrSettingsBinding.updatePasswordToggleIcon(visible: Boolean) {
        pnrPasswordToggle.setImageResource(
            if (visible) {
                R.drawable.ic_baseline_remove_red_eye_24
            } else {
                R.drawable.ic_visibility_off_black_24dp
            }
        )
    }

    private fun renderStatus() {
        if (view == null) return
        val appCtx = context?.applicationContext ?: return
        statusJob?.cancel()
        statusJob = viewLifecycleOwner.lifecycleScope.launch {
            val snap = withContext(Dispatchers.IO) {
                val weights = PnrStore.getWeights(appCtx)
                val te = weights?.titleEncoder
                val titleEncoderReady = te?.let { PnrTitleEmbedder.isReady(appCtx, it) } ?: false
                StatusSnapshot(
                    weights = weights,
                    pending = PnrStore.pendingCount(appCtx),
                    titleEncoderReady = titleEncoderReady,
                    feedCacheCount = PnrStore.feedCacheCount(appCtx),
                    consumedCount = PnrStore.consumedCount(appCtx),
                    lastSync = PnrPrefs.lastSync(),
                    blockedCount = PnrStore.effectiveBlockedTags(appCtx, weights).size,
                )
            }
            val currentCtx = context ?: return@launch
            if (!isAdded || view == null) return@launch
            applyStatusSnapshot(currentCtx, snap)
        }
    }

    private fun applyStatusSnapshot(ctx: Context, snap: StatusSnapshot) {
        val weights = snap.weights
        val last = snap.lastSync
        binding.pnrStatusText.text = buildString {
            if (weights == null) {
                append(getString(R.string.pnr_status_no_weights))
            } else {
                append(getString(R.string.pnr_status_weights_ready, weights.trainedAt.ifEmpty { "-" }, weights.revision))
                weights.temporalAuc?.let { auc ->
                    append("\n")
                    append(getString(R.string.pnr_status_auc, String.format(Locale.US, "%.3f", auc)))
                }
                weights.titleEncoder?.let { te ->
                    append("\n")
                    append(
                        if (snap.titleEncoderReady) {
                            getString(R.string.pnr_status_title_encoder_ready, te.model)
                        } else {
                            getString(R.string.pnr_status_title_encoder_missing, te.model)
                        }
                    )
                }
            }
            append("\n")
            append(getString(R.string.pnr_status_pending, snap.pending))
            append("\n")
            append(
                getString(
                    R.string.pnr_status_feed_cache,
                    snap.feedCacheCount,
                    snap.consumedCount,
                )
            )
            if (last != null) {
                val whenStr = DateUtils.formatDateTime(
                    ctx,
                    last.timeMs,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME
                )
                append("\n")
                append(
                    if (last.success) {
                        getString(R.string.pnr_status_last_ok, whenStr, last.message)
                    } else {
                        getString(R.string.pnr_status_last_fail, whenStr, last.message)
                    }
                )
            }
        }
        renderProfileAndBlocked(weights, snap.blockedCount)
    }

    private fun renderProfileAndBlocked(weights: PnrWeights?, blockedCount: Int) {
        binding.pnrManageBlockedBtn.text = getString(R.string.pnr_btn_manage_blocked, blockedCount)
        binding.pnrProfileText.text = if (weights == null) {
            getString(R.string.pnr_profile_empty)
        } else {
            val summary = weights.tasteProfileSummary(topTags = 10, topBoost = 8)
            buildString {
                if (summary.positiveTags.isNotEmpty()) {
                    append("正向偏好：")
                    append(summary.positiveTags.joinToString("、") { it.first })
                }
                if (summary.negativeTags.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("负向回避：")
                    append(summary.negativeTags.joinToString("、") { it.first })
                }
                if (summary.boostTags.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append("调权标签：")
                    append(
                        summary.boostTags.joinToString("、") { (tag, factor) ->
                            "$tag(×${String.format(Locale.US, "%.1f", factor)})"
                        }
                    )
                }
                if (summary.topAuthorCount > 0) {
                    if (isNotEmpty()) append("\n")
                    append("高亲和作者数：${summary.topAuthorCount} 位")
                }
                if (isEmpty()) {
                    append(getString(R.string.pnr_profile_empty))
                }
            }
        }
    }

    private fun showManageBlockedDialog() {
        if (view == null) return
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val blocked = withContext(Dispatchers.IO) {
                PnrStore.effectiveBlockedTags(appCtx)
            }
            if (!isAdded || view == null) return@launch
            if (blocked.isEmpty()) {
                Toaster.show(getString(R.string.pnr_blocked_empty))
                return@launch
            }
            showV3Menu("PnrManageBlockedMenu") {
                for (rule in blocked) {
                    item("✕ $rule（点击取消屏蔽）", R.drawable.ic_not_interested_black_24dp) {
                        PnrStore.enqueueTagBlock(appCtx, remove = listOf(rule))
                        Toaster.show(getString(R.string.pnr_unblock_tag_done, rule))
                        renderStatus()
                    }
                }
            }
        }
    }

    private fun showAddBlockedRuleDialog() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val builder = WitDialog.EditTextDialogBuilder(ctx)
        builder.setTitle(getString(R.string.pnr_btn_add_blocked))
            .setPlaceholder(getString(R.string.pnr_add_blocked_hint))
            .setInputType(InputType.TYPE_CLASS_TEXT)
            .addAction(android.R.string.cancel) { d, _ -> d.dismiss() }
            .addAction(android.R.string.ok) { d, _ ->
                val raw = builder.editText.text?.toString().orEmpty()
                val rules = raw.split(',', '，', '\r', '\n')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.all { ch -> ch == '*' } }
                    .distinct()
                d.dismiss()
                if (rules.isNotEmpty()) {
                    PnrStore.enqueueTagBlock(appCtx, add = rules)
                    Toaster.show(getString(R.string.pnr_block_tag_done, rules.joinToString(", ")))
                    renderStatus()
                }
            }
            .show()
    }

    private fun triggerRemoteRetrain() {
        if (syncBusy || retraining || view == null) return
        binding.pnrEnableSwitch.isChecked = true
        if (!save(requireComplete = true)) return
        val cfg = saved
        val appCtx = requireContext().applicationContext
        syncBusy = true
        retraining = true
        showRetrainProgress()
        viewLifecycleOwner.lifecycleScope.launch {
            var handoffToPolling = false
            try {
                val (baseUrl, start) = PnrSyncManager.triggerRemoteRetrain(cfg, collect = true, tune = true, train = true)
                syncBusy = false
                Toaster.show(
                    if (start.alreadyRunning) {
                        getString(R.string.pnr_retrain_running, start.message.ifEmpty { start.step })
                    } else {
                        getString(R.string.pnr_retrain_started)
                    }
                )
                if (start.status == "done" || start.status == "error") {
                    finishRetrainStatus(appCtx, cfg, start)
                } else {
                    val startedAtMs = System.currentTimeMillis()
                    saveRetrainState(baseUrl, startedAtMs)
                    handoffToPolling = true
                    startRetrainPolling(baseUrl, cfg, startedAtMs, pollImmediately = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ensureActive()
                Toaster.show(t.message ?: t.javaClass.simpleName)
                renderStatus()
            } finally {
                syncBusy = false
                if (!handoffToPolling) {
                    retraining = false
                    hideRetrainProgress()
                }
            }
        }
    }

    private fun resumeRetrainPollingIfActive() {
        if (view == null || retrainPollJob?.isActive == true) return
        val savedState = loadRetrainState() ?: return
        val cfg = PnrPrefs.load()
        val normalizedSaved = PnrConfig.parseServerCandidates(savedState.baseUrl).firstOrNull()
            ?: savedState.baseUrl.trimEnd('/')
        if (
            !cfg.isConfigured ||
            normalizedSaved !in cfg.candidates ||
            System.currentTimeMillis() - savedState.startedAtMs >= RETRAIN_POLL_MAX_MS
        ) {
            clearRetrainState()
            return
        }
        startRetrainPolling(normalizedSaved, cfg, savedState.startedAtMs, pollImmediately = true)
    }

    private fun startRetrainPolling(
        baseUrl: String,
        cfg: PnrConfig,
        startedAtMs: Long,
        pollImmediately: Boolean,
    ) {
        if (view == null) return
        val appCtx = requireContext().applicationContext
        retrainPollJob?.cancel()
        retraining = true
        if (binding.pnrRetrainBtn.width > 0) {
            showRetrainProgress()
        } else {
            binding.pnrRetrainBtn.post {
                if (view != null && retraining) showRetrainProgress()
            }
        }
        retrainPollJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                var finalStatus: PnrRetrainStatus? = null
                var waitFirst = !pollImmediately
                while (System.currentTimeMillis() - startedAtMs < RETRAIN_POLL_MAX_MS) {
                    if (waitFirst) {
                        delay(RETRAIN_POLL_INTERVAL_MS)
                    }
                    waitFirst = true
                    val status = PnrSyncManager.pollRemoteRetrainStatus(baseUrl, cfg.password)
                    finalStatus = status
                    if (status.status == "done" || status.status == "error") break
                }
                finishRetrainStatus(appCtx, cfg, finalStatus)
            } catch (ce: CancellationException) {
                // Keep saved retrain timestamp so polling resumes cleanly if the user returns.
                throw ce
            } catch (t: Throwable) {
                ensureActive()
                clearRetrainState()
                Toaster.show(t.message ?: t.javaClass.simpleName)
                renderStatus()
            } finally {
                retrainPollJob = null
                retraining = false
                hideRetrainProgress()
            }
        }
    }

    private suspend fun finishRetrainStatus(
        appCtx: Context,
        cfg: PnrConfig,
        finalStatus: PnrRetrainStatus?,
    ) {
        clearRetrainState()
        if (finalStatus?.status == "done") {
            PnrSyncManager.syncNow(appCtx, cfg, forceWeights = true)
            Toaster.show(getString(R.string.pnr_retrain_done))
        } else if (finalStatus?.status == "error") {
            Toaster.show(finalStatus.message.ifEmpty { "重训失败" })
        } else if (finalStatus != null) {
            Toaster.show(getString(R.string.pnr_retrain_running, finalStatus.message.ifEmpty { finalStatus.step }))
        }
        renderStatus()
    }

    private fun retrainPrefs() =
        context?.applicationContext?.getSharedPreferences(PREFS_RETRAIN_UI, Context.MODE_PRIVATE)

    private fun saveRetrainState(baseUrl: String, startedAtMs: Long) {
        retrainPrefs()?.edit()
            ?.putString(KEY_RETRAIN_BASE_URL, baseUrl)
            ?.putLong(KEY_RETRAIN_STARTED_AT_MS, startedAtMs)
            ?.apply()
    }

    private fun loadRetrainState(): SavedRetrainState? {
        val prefs = retrainPrefs() ?: return null
        val url = prefs.getString(KEY_RETRAIN_BASE_URL, null).orEmpty()
        val startedAt = prefs.getLong(KEY_RETRAIN_STARTED_AT_MS, 0L)
        if (url.isEmpty() || startedAt <= 0L) return null
        return SavedRetrainState(url, startedAt)
    }

    private fun clearRetrainState() {
        retrainPrefs()?.edit()
            ?.remove(KEY_RETRAIN_BASE_URL)
            ?.remove(KEY_RETRAIN_STARTED_AT_MS)
            ?.apply()
    }

    private fun testConnection() {
        val cfg = validForm() ?: return
        runWithProgress(binding.pnrTestBtn) {
            val ping = PnrSyncManager.testConnection(cfg)
            val msg = if (ping.weightsRevision.isNotEmpty()) {
                getString(R.string.pnr_test_success_with_model, ping.baseUrl, ping.modelTrainedAt.ifEmpty { ping.weightsRevision })
            } else {
                getString(R.string.pnr_test_success_no_model, ping.baseUrl)
            }
            Toaster.show(msg)
        }
    }

    private fun syncNow() {
        // 同步前自动启用推荐集成并保存表单
        binding.pnrEnableSwitch.isChecked = true
        if (!save(requireComplete = true)) return
        val cfg = saved
        val appCtx = requireContext().applicationContext
        runWithProgress(binding.pnrSyncBtn) {
            val res = PnrSyncManager.syncNow(appCtx, cfg, forceWeights = true)
            Toaster.show(
                getString(
                    R.string.pnr_sync_done,
                    if (res.weightsUpdated) getString(R.string.pnr_weights_updated) else getString(R.string.pnr_weights_kept),
                    res.pushedApplied,
                )
            )
            renderStatus()
        }
    }

    private inline fun runWithProgress(
        button: ProgressTextButton,
        crossinline block: suspend () -> Unit,
    ) {
        if (syncBusy || view == null) return
        syncBusy = true
        button.showProgress()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ensureActive()
                Toaster.show(t.message ?: t.javaClass.simpleName)
                renderStatus()
            } finally {
                syncBusy = false
                if (view != null) {
                    button.hideProgress()
                }
            }
        }
    }

    companion object {
        private const val PREFS_RETRAIN_UI = "pnr_settings_ui"
        private const val KEY_RETRAIN_BASE_URL = "retrain_base_url"
        private const val KEY_RETRAIN_STARTED_AT_MS = "retrain_started_at_ms"
        private const val RETRAIN_POLL_INTERVAL_MS = 2500L
        private const val RETRAIN_POLL_MAX_MS = 240L * RETRAIN_POLL_INTERVAL_MS
    }
}
