package app.photofinder.core.db

import android.content.Context
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.photofinder.core.storage.StorageUnavailableException
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File

/**
 * Opens (and creates if missing) the encrypted face index at [file] with the 32-byte folder [key].
 * [file] is in the folder data dir on the memory card (`SafPhotoFolder.dataDir`); SQLite keeps its rollback
 * journal next to it, temp tables stay in memory, so nothing reaches internal storage.
 *
 * SQLCipher 4 with a raw key: the same file format as `openFaceIndexDriver` on JVM.
 * Throws [FaceIndexUnreadableException] if the file is not a face index readable with this key,
 * [StorageUnavailableException] if it cannot be opened at all (card ejected, no access).
 */
fun openFaceIndexDriver(
    context: Context,
    file: File,
    key: ByteArray,
): SqlDriver {
    System.loadLibrary("sqlcipher")
    // SQLCipher reads `x'<hex>'` passed as the key as a raw key, without the passphrase KDF.
    val factory = SupportOpenHelperFactory(sqlCipherRawKey(key).encodeToByteArray())
    val driver =
        AndroidSqliteDriver(
            schema = FaceIndexDatabase.Schema,
            context = context.applicationContext,
            name = file.absolutePath,
            factory = factory,
            callback = MemoryTempStoreCallback(),
        )
    try {
        // The open helper connects lazily: force it so that a wrong key fails here, not on first use.
        driver.executeQuery(null, "SELECT count(*) FROM sqlite_master", { QueryResult.Value(it.next().value) }, 0)
    } catch (e: SQLiteException) {
        driver.close()
        throw openFailure(e)
    } catch (e: IllegalStateException) {
        driver.close()
        throw openFailure(e)
    }
    return driver
}

private fun openFailure(e: Exception): Exception =
    when (e) {
        is SQLiteCantOpenDatabaseException -> StorageUnavailableException("Cannot open face index file", e)

        // SQLiteOpenHelper reports a downgrade (file from a newer app version) as IllegalStateException.
        is IllegalStateException -> FaceIndexUnreadableException("Face index format is newer than supported", e)

        else -> FaceIndexUnreadableException("Face index cannot be opened with this key", e)
    }

/** Runs before the schema is created or migrated: sorting and temp tables must not spill to internal storage. */
private class MemoryTempStoreCallback : AndroidSqliteDriver.Callback(FaceIndexDatabase.Schema) {
    override fun onConfigure(db: SupportSQLiteDatabase) {
        db.query("PRAGMA temp_store = MEMORY").use { it.moveToFirst() }
    }
}
