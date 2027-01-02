package ceui.pixiv.pnr

import android.content.Context
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

/**
 * 本地模型权重（`weights.json`）持久化与内存缓存。
 */
@Singleton
class PnrWeightsStore @Inject constructor(
    private val io: PnrStoreIo,
) {
    @Volatile
    private var cachedWeights: PnrWeights? = null

    @Volatile
    private var cachedWeightsLoaded = false

    fun getWeights(context: Context): PnrWeights? {
        if (cachedWeightsLoaded) return cachedWeights
        synchronized(io.lock) {
            return getWeightsLocked(context)
        }
    }

    internal fun getWeightsLocked(context: Context): PnrWeights? {
        if (cachedWeightsLoaded) return cachedWeights
        val f = File(io.dir(context), FILE_WEIGHTS)
        cachedWeights = if (f.isFile) {
            runCatching { PnrWeights.fromJson(f.readText(Charsets.UTF_8)) }
                .onFailure { Timber.w(it, "PNR load weights failed") }
                .getOrNull()
        } else {
            null
        }
        cachedWeightsLoaded = true
        return cachedWeights
    }

    fun saveWeights(
        context: Context,
        rawJson: String,
        onSavedLocked: ((Context) -> Unit)? = null,
    ): PnrWeights {
        val parsed = PnrWeights.fromJson(rawJson)
        synchronized(io.lock) {
            io.atomicWrite(File(io.dir(context), FILE_WEIGHTS), rawJson)
            cachedWeights = parsed
            cachedWeightsLoaded = true
            onSavedLocked?.invoke(context)
        }
        return parsed
    }

    internal fun resetMemoryCacheForTests() {
        cachedWeights = null
        cachedWeightsLoaded = false
    }

    companion object {
        private const val FILE_WEIGHTS = "weights.json"
    }
}
