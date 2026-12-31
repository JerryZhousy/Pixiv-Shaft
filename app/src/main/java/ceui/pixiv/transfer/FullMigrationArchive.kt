package ceui.pixiv.transfer

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream
import org.json.JSONObject

/**
 * Full local migration archive importer (for moving all app data, including Room DB,
 * `files/pnr/`, portable `files/mmkv/`, and `shared_prefs/local_data.xml`,
 * from a debug build to a non-debuggable release build via the official restore picker).
 *
 * Staging runs on a background thread; applying runs at the very beginning of
 * `Shaft.attachBaseContext` before Room, MMKV, or SharedPreferences open any file.
 */
object FullMigrationArchive {

    const val MANIFEST_NAME = "shaft-migration.json"
    const val FORMAT_ID = "shaft-full-migration-v1"
    private const val STAGING_DIR_NAME = "pending_migration"
    private const val STAGING_TMP_NAME = "pending_migration.tmp"
    private const val READY_FLAG_NAME = "ready.flag"
    private const val LAST_RESULT_NAME = "last_migration_result.txt"
    private const val ROOM_DB_NAME = "roomDemo-database"
    private const val PREFS_FILE_NAME = "local_data.xml"
    private const val MAX_ENTRY_BYTES = 256L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 64 * 1024

    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)

    /** MMKV stores bound to Android Keystore or local-only binary caches must not be overwritten. */
    private val EXCLUDED_MMKV_BASENAMES = setOf(
        "pixshaft-auth-v2",
        "pixshaft-debug-app-authorization",
        "pixshaft-history-auth-v2",
        "webdav_v1",
        "pnr_v1",
        "rife_state_v1",
        "snapshot_index_v1",
    )

    data class StageResult(
        val hasDatabase: Boolean,
        val pnrFileCount: Int,
        val mmkvFileCount: Int,
        val hasPrefs: Boolean,
    ) {
        val totalParts: Int
            get() = (if (hasDatabase) 1 else 0) + pnrFileCount + mmkvFileCount + (if (hasPrefs) 1 else 0)
    }

    @JvmStatic
    fun isZipArchive(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val magic = ByteArray(4)
            var read = 0
            while (read < 4) {
                val n = stream.read(magic, read, 4 - read)
                if (n <= 0) break
                read += n
            }
            read == 4 &&
                magic[0] == 0x50.toByte() &&
                magic[1] == 0x4B.toByte() &&
                magic[2] == 0x03.toByte() &&
                magic[3] == 0x04.toByte()
        } ?: false
    } catch (_: Throwable) {
        false
    }

    @JvmStatic
    fun stageZip(context: Context, uri: Uri): StageResult? =
        context.contentResolver.openInputStream(uri)?.use { stream ->
            stageZip(context.noBackupFilesDir, stream)
        }

    internal fun stageZip(noBackupDir: File, input: InputStream): StageResult? {
        val tmpDir = File(noBackupDir, STAGING_TMP_NAME)
        val finalDir = File(noBackupDir, STAGING_DIR_NAME)
        tmpDir.deleteRecursively()
        if (!tmpDir.mkdirs()) return null
        val tmpCanonical = tmpDir.canonicalPath

        var manifestValid = false
        var hasDatabase = false
        var hasPrefs = false
        var pnrFileCount = 0
        var mmkvFileCount = 0

        try {
            ZipInputStream(BufferedInputStream(input)).use { zip ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) {
                        zip.closeEntry()
                        continue
                    }
                    val rawName = entry.name.replace('\\', '/')
                    if (!isAllowedEntry(rawName)) {
                        zip.closeEntry()
                        continue
                    }
                    if (rawName == MANIFEST_NAME) {
                        val jsonText = readBoundedString(zip, MAX_MANIFEST_BYTES)
                        manifestValid = jsonText != null && isValidManifest(jsonText)
                        zip.closeEntry()
                        continue
                    }
                    val target = File(tmpDir, rawName)
                    if (!target.canonicalPath.startsWith(tmpCanonical + File.separator)) {
                        zip.closeEntry()
                        return null
                    }
                    target.parentFile?.mkdirs()
                    var written = 0L
                    FileOutputStream(target).use { out ->
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            written += n
                            if (written > MAX_ENTRY_BYTES) {
                                return null
                            }
                            out.write(buffer, 0, n)
                        }
                    }
                    when {
                        rawName == "databases/$ROOM_DB_NAME" -> {
                            if (!isValidSqliteHeader(target)) {
                                return null
                            }
                            hasDatabase = true
                        }
                        rawName == "shared_prefs/$PREFS_FILE_NAME" -> hasPrefs = true
                        rawName.startsWith("files/pnr/") -> pnrFileCount++
                        rawName.startsWith("files/mmkv/") -> mmkvFileCount++
                    }
                    zip.closeEntry()
                }
            }

            val result = StageResult(
                hasDatabase = hasDatabase,
                pnrFileCount = pnrFileCount,
                mmkvFileCount = mmkvFileCount,
                hasPrefs = hasPrefs,
            )
            if (!manifestValid || result.totalParts == 0) {
                tmpDir.deleteRecursively()
                return null
            }
            val manifestSummary = JSONObject()
                .put("format", FORMAT_ID)
                .put("hasDatabase", hasDatabase)
                .put("pnrFileCount", pnrFileCount)
                .put("mmkvFileCount", mmkvFileCount)
                .put("hasPrefs", hasPrefs)
                .toString()
            File(tmpDir, READY_FLAG_NAME).writeText(manifestSummary, StandardCharsets.UTF_8)

            finalDir.deleteRecursively()
            if (!tmpDir.renameTo(finalDir)) {
                tmpDir.copyRecursively(finalDir, overwrite = true)
                tmpDir.deleteRecursively()
            }
            return result
        } catch (_: Throwable) {
            tmpDir.deleteRecursively()
            return null
        }
    }

    /**
     * Must be invoked at the very start of `Shaft.attachBaseContext(base)` before
     * SharedPreferences, MMKV, or Room touch disk.
     */
    @JvmStatic
    fun applyStagedIfPresent(base: Context) {
        try {
            val noBackupDir = base.noBackupFilesDir ?: return
            val stagedDir = File(noBackupDir, STAGING_DIR_NAME)
            val readyFlag = File(stagedDir, READY_FLAG_NAME)
            if (!readyFlag.isFile) return
            val dataDir = File(base.applicationInfo.dataDir)
            applyStaged(
                stagedDir = stagedDir,
                databaseFile = base.getDatabasePath(ROOM_DB_NAME),
                filesDir = base.filesDir,
                sharedPrefsDir = File(dataDir, "shared_prefs"),
                resultLogFile = File(noBackupDir, LAST_RESULT_NAME),
            )
        } catch (_: Throwable) {
            // Never crash process startup.
        }
    }

    internal fun applyStaged(
        stagedDir: File,
        databaseFile: File,
        filesDir: File,
        sharedPrefsDir: File,
        resultLogFile: File,
    ): Boolean {
        val readyFlag = File(stagedDir, READY_FLAG_NAME)
        if (!readyFlag.isFile) return false
        val applied = mutableListOf<String>()
        return try {
            val stagedDb = File(stagedDir, "databases/$ROOM_DB_NAME")
            if (stagedDb.isFile && isValidSqliteHeader(stagedDb)) {
                databaseFile.parentFile?.mkdirs()
                stagedDb.copyTo(databaseFile, overwrite = true)
                for (suffix in arrayOf("-wal", "-shm", "-journal")) {
                    File(databaseFile.path + suffix).delete()
                }
                applied += "db:$ROOM_DB_NAME"
            }

            val stagedPnr = File(stagedDir, "files/pnr")
            if (stagedPnr.isDirectory) {
                val targetPnr = File(filesDir, "pnr")
                targetPnr.deleteRecursively()
                stagedPnr.copyRecursively(targetPnr, overwrite = true)
                applied += "pnr"
            }

            val stagedMmkv = File(stagedDir, "files/mmkv")
            if (stagedMmkv.isDirectory) {
                val targetMmkv = File(filesDir, "mmkv")
                targetMmkv.mkdirs()
                var count = 0
                stagedMmkv.listFiles().orEmpty().forEach { src ->
                    if (src.isFile && isAllowedMmkvFile(src.name)) {
                        src.copyTo(File(targetMmkv, src.name), overwrite = true)
                        count++
                    }
                }
                if (count > 0) applied += "mmkv:$count"
            }

            val stagedPrefs = File(stagedDir, "shared_prefs/$PREFS_FILE_NAME")
            if (stagedPrefs.isFile) {
                sharedPrefsDir.mkdirs()
                stagedPrefs.copyTo(File(sharedPrefsDir, PREFS_FILE_NAME), overwrite = true)
                applied += "prefs:$PREFS_FILE_NAME"
            }

            resultLogFile.writeText(
                "ok ts=${System.currentTimeMillis()} applied=${applied.joinToString(",")}",
                StandardCharsets.UTF_8,
            )
            true
        } catch (t: Throwable) {
            runCatching {
                resultLogFile.writeText(
                    "err ts=${System.currentTimeMillis()} ${t.javaClass.simpleName}: ${t.message}",
                    StandardCharsets.UTF_8,
                )
            }
            false
        } finally {
            stagedDir.deleteRecursively()
        }
    }

    internal fun isAllowedEntry(normalizedPath: String): Boolean {
        if (normalizedPath.isBlank() || normalizedPath.startsWith("/")) return false
        val segments = normalizedPath.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        return when {
            normalizedPath == MANIFEST_NAME -> true
            normalizedPath == "databases/$ROOM_DB_NAME" -> true
            normalizedPath == "shared_prefs/$PREFS_FILE_NAME" -> true
            normalizedPath.startsWith("files/pnr/") -> true
            normalizedPath.startsWith("files/mmkv/") && segments.size == 3 -> isAllowedMmkvFile(segments[2])
            else -> false
        }
    }

    internal fun isAllowedMmkvFile(fileName: String): Boolean {
        val baseName = fileName.removeSuffix(".crc")
        return baseName.isNotBlank() && baseName !in EXCLUDED_MMKV_BASENAMES
    }

    private fun isValidManifest(jsonText: String): Boolean = try {
        JSONObject(jsonText).optString("format") == FORMAT_ID
    } catch (_: Throwable) {
        false
    }

    private fun isValidSqliteHeader(file: File): Boolean = try {
        file.inputStream().use { stream ->
            val header = ByteArray(SQLITE_MAGIC.size)
            var read = 0
            while (read < header.size) {
                val n = stream.read(header, read, header.size - read)
                if (n <= 0) break
                read += n
            }
            read == SQLITE_MAGIC.size && header.contentEquals(SQLITE_MAGIC)
        }
    } catch (_: Throwable) {
        false
    }

    private fun readBoundedString(stream: InputStream, maxBytes: Int): String? {
        val out = ArrayList<Byte>()
        val buf = ByteArray(1024)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            if (out.size + n > maxBytes) return null
            for (i in 0 until n) out.add(buf[i])
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }
}
