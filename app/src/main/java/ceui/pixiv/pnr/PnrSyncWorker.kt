package ceui.pixiv.pnr

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 后台周期同步：仅在 Wi-Fi（UNMETERED）下运行，静默把打分/点击队列回传电脑并拉取最新权重。
 */
class PnrSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val cfg = PnrPrefs.load()
        if (!cfg.enabled || !cfg.autoSync || !cfg.isConfigured) {
            return Result.success()
        }
        return try {
            PnrSyncManager.syncNow(applicationContext, cfg, forceWeights = false)
            Result.success()
        } catch (e: PnrHttpException) {
            Timber.tag(TAG).w(e, "PNR sync http error")
            PnrPrefs.recordSync(PnrLastSync(System.currentTimeMillis(), false, e.message ?: "HTTP ${e.code}"))
            if (e.code == 403 || runAttemptCount >= MAX_ATTEMPTS) Result.failure() else Result.retry()
        } catch (e: IOException) {
            Timber.tag(TAG).d("PNR background sync unreachable: %s", e.message)
            if (runAttemptCount >= MAX_ATTEMPTS) Result.failure() else Result.retry()
        }
    }

    companion object {
        private const val TAG = "PNR"
        private const val WORK_NAME = "pnr_periodic_sync"
        private const val MAX_ATTEMPTS = 3

        @JvmStatic
        fun schedule(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            val cfg = PnrPrefs.load()
            if (!cfg.enabled || !cfg.autoSync || !cfg.isConfigured) {
                wm.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<PnrSyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
