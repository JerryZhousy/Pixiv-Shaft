package ceui.pixiv.pnr

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.tencent.mmkv.MMKV
import timber.log.Timber
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PnrConfig(
    val enabled: Boolean,
    val serverUrls: String,
    val password: String,
    val autoSync: Boolean,
) {
    val candidates: List<String> get() = parseServerCandidates(serverUrls)
    val isConfigured: Boolean get() = candidates.isNotEmpty() && password.isNotEmpty()

    companion object {
        const val DEFAULT_PORT = 8765

        /** 支持按行或空格填写多个局域网地址（IP、IP:端口 或完整 http://URL）。 */
        fun parseServerCandidates(raw: String): List<String> {
            val out = ArrayList<String>()
            val seen = HashSet<String>()
            for (token in raw.split('\n', '\r', ' ', '\t', ',')) {
                val t = token.trim().trimEnd('/')
                if (t.isEmpty()) continue
                val withScheme = if (t.startsWith("http://") || t.startsWith("https://")) {
                    t
                } else {
                    "http://$t"
                }
                val afterScheme = withScheme.substringAfter("://")
                val hasPort = ':' in afterScheme.substringBefore('/')
                val normalized = if (hasPort) withScheme else "$withScheme:$DEFAULT_PORT"
                if (seen.add(normalized)) {
                    out.add(normalized)
                }
            }
            return out
        }
    }
}

data class PnrLastSync(
    val timeMs: Long,
    val success: Boolean,
    val message: String,
)

/**
 * 电脑端口味推荐器同步配置的本地存储（独立 MMKV namespace `pnr_v1`）。
 *
 * 密码用 Android Keystore AES-GCM 加密后写入，并已在 backup_rules / data_extraction_rules
 * 中整表排除，避免随系统备份或 WebDAV 导出泄露到别的设备。
 */
object PnrPrefs {

    private const val MMKV_ID = "pnr_v1"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SERVER_URLS = "server_urls"
    private const val KEY_PASSWORD = "password_enc"
    private const val KEY_AUTO_SYNC = "auto_sync"
    private const val KEY_WEIGHTS_REVISION = "weights_revision"
    private const val KEY_MODEL_TRAINED_AT = "model_trained_at"
    private const val KEY_WEIGHTS_UPDATED_AT = "weights_updated_at"
    private const val KEY_LAST_SYNC_TIME = "last_sync_time"
    private const val KEY_LAST_SYNC_SUCCESS = "last_sync_success"
    private const val KEY_LAST_SYNC_MSG = "last_sync_msg"

    private const val KEY_ALIAS = "shaft.pnr.aes"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ENVELOPE_VERSION = "v1"

    private val storeOrNull: MMKV?
        get() = if (MMKV.getRootDir().isNullOrEmpty()) null else MMKV.mmkvWithID(MMKV_ID)

    fun load(): PnrConfig = PnrConfig(
        enabled = storeOrNull?.decodeBool(KEY_ENABLED, false) ?: false,
        serverUrls = storeOrNull?.decodeString(KEY_SERVER_URLS).orEmpty(),
        password = decryptPassword(),
        autoSync = storeOrNull?.decodeBool(KEY_AUTO_SYNC, true) ?: true,
    )

    fun save(config: PnrConfig) {
        val s = storeOrNull ?: run {
            Timber.w("PNR MMKV not initialized; skipping save")
            return
        }
        s.encode(KEY_ENABLED, config.enabled)
        s.encode(KEY_SERVER_URLS, config.serverUrls.trim())
        s.encode(KEY_AUTO_SYNC, config.autoSync)
        if (config.password.isEmpty()) {
            s.removeValueForKey(KEY_PASSWORD)
        } else {
            val encrypted = encrypt(config.password)
            if (encrypted != null) {
                s.encode(KEY_PASSWORD, encrypted)
            } else {
                Timber.w("PNR password encryption failed; keeping previous stored password")
            }
        }
    }

    var enabled: Boolean
        get() = storeOrNull?.decodeBool(KEY_ENABLED, false) ?: false
        set(value) {
            storeOrNull?.encode(KEY_ENABLED, value)
        }

    var autoSync: Boolean
        get() = storeOrNull?.decodeBool(KEY_AUTO_SYNC, true) ?: true
        set(value) {
            storeOrNull?.encode(KEY_AUTO_SYNC, value)
        }

    var weightsRevision: String
        get() = storeOrNull?.decodeString(KEY_WEIGHTS_REVISION).orEmpty()
        set(value) {
            storeOrNull?.encode(KEY_WEIGHTS_REVISION, value)
        }

    var modelTrainedAt: String
        get() = storeOrNull?.decodeString(KEY_MODEL_TRAINED_AT).orEmpty()
        set(value) {
            storeOrNull?.encode(KEY_MODEL_TRAINED_AT, value)
        }

    var weightsUpdatedAt: Long
        get() = storeOrNull?.decodeLong(KEY_WEIGHTS_UPDATED_AT, 0L) ?: 0L
        set(value) {
            storeOrNull?.encode(KEY_WEIGHTS_UPDATED_AT, value)
        }

    fun recordSync(sync: PnrLastSync) {
        val s = storeOrNull ?: return
        s.encode(KEY_LAST_SYNC_TIME, sync.timeMs)
        s.encode(KEY_LAST_SYNC_SUCCESS, sync.success)
        s.encode(KEY_LAST_SYNC_MSG, sync.message)
    }

    fun lastSync(): PnrLastSync? {
        val s = storeOrNull ?: return null
        val t = s.decodeLong(KEY_LAST_SYNC_TIME, 0L)
        if (t <= 0L) return null
        return PnrLastSync(
            timeMs = t,
            success = s.decodeBool(KEY_LAST_SYNC_SUCCESS, false),
            message = s.decodeString(KEY_LAST_SYNC_MSG).orEmpty(),
        )
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    private fun encrypt(plain: String): String? {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ct = Base64.encodeToString(cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
            "$ENVELOPE_VERSION:$iv:$ct"
        } catch (t: Throwable) {
            Timber.w(t, "PNR password encrypt failed")
            null
        }
    }

    private fun decryptPassword(): String {
        val raw = storeOrNull?.decodeString(KEY_PASSWORD).orEmpty()
        if (raw.isEmpty()) return ""
        val parts = raw.split(':')
        if (parts.size != 3 || parts[0] != ENVELOPE_VERSION) return ""
        return try {
            val iv = Base64.decode(parts[1], Base64.NO_WRAP)
            val ct = Base64.decode(parts[2], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (t: Throwable) {
            Timber.w(t, "PNR password decrypt failed")
            ""
        }
    }
}
