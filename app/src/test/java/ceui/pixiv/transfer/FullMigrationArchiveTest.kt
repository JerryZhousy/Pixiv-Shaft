package ceui.pixiv.transfer

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullMigrationArchiveTest {

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `stages allowed entries, blocks excluded mmkv, and applies cleanly`() {
        val root = Files.createTempDirectory("full-mig-test").toFile()
        try {
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            val dbFile = File(root, "databases/roomDemo-database")
            val filesDir = File(root, "files").apply { mkdirs() }
            val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
            val resultLog = File(noBackupDir, "last_migration_result.txt")

            val fakeDb = "SQLite format 3\u0000payload".toByteArray(StandardCharsets.ISO_8859_1)
            val anchorJson = """{"FollowingNovelFeedFragment:restrict=all":29976010}""".toByteArray()
            val zipBytes = buildZip(
                mapOf(
                    "shaft-migration.json" to """{"format":"shaft-full-migration-v1"}""".toByteArray(),
                    "databases/roomDemo-database" to fakeDb,
                    "files/pnr/last_clicked_by_page.json" to anchorJson,
                    "files/mmkv/novel_reader_v3_progress" to byteArrayOf(1, 2, 3),
                    "files/mmkv/pixshaft-auth-v2" to byteArrayOf(9, 9, 9),
                    "files/mmkv/webdav_v1.crc" to byteArrayOf(8, 8, 8),
                    "shared_prefs/local_data.xml" to "<map/>".toByteArray(),
                ),
            )

            val staged = FullMigrationArchive.stageZip(noBackupDir, ByteArrayInputStream(zipBytes))
            assertNotNull(staged)
            assertTrue(staged!!.hasDatabase)
            assertEquals(1, staged.pnrFileCount)
            assertEquals(1, staged.mmkvFileCount)
            assertTrue(staged.hasPrefs)

            // Pre-existing WAL file must be removed when applying DB
            dbFile.parentFile?.mkdirs()
            File(dbFile.path + "-wal").writeText("stale-wal")
            val applied = FullMigrationArchive.applyStaged(
                stagedDir = File(noBackupDir, "pending_migration"),
                databaseFile = dbFile,
                filesDir = filesDir,
                sharedPrefsDir = prefsDir,
                resultLogFile = resultLog,
            )
            assertTrue(applied)
            assertFalse(File(dbFile.path + "-wal").exists())
            assertEquals(fakeDb.toList(), dbFile.readBytes().toList())
            assertEquals(anchorJson.toList(), File(filesDir, "pnr/last_clicked_by_page.json").readBytes().toList())
            assertTrue(File(filesDir, "mmkv/novel_reader_v3_progress").isFile)
            assertFalse(File(filesDir, "mmkv/pixshaft-auth-v2").exists())
            assertFalse(File(filesDir, "mmkv/webdav_v1.crc").exists())
            assertTrue(File(prefsDir, "local_data.xml").isFile)
            assertFalse(File(noBackupDir, "pending_migration").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `rejects zip without valid manifest or with traversal path`() {
        val root = Files.createTempDirectory("full-mig-reject").toFile()
        try {
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            val missingManifest = buildZip(mapOf("files/pnr/a.json" to "{}".toByteArray()))
            assertNull(FullMigrationArchive.stageZip(noBackupDir, ByteArrayInputStream(missingManifest)))

            val traversal = buildZip(
                mapOf(
                    "shaft-migration.json" to """{"format":"shaft-full-migration-v1"}""".toByteArray(),
                    "files/pnr/../evil.txt" to "boom".toByteArray(),
                ),
            )
            assertNull(FullMigrationArchive.stageZip(noBackupDir, ByteArrayInputStream(traversal)))
        } finally {
            root.deleteRecursively()
        }
    }
}
