package app.photofinder.core.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.sqlite.mc.SQLiteMCSqlCipherConfig
import java.nio.file.Path
import java.sql.SQLException

/**
 * Opens (and creates if missing) the encrypted face index at [file] with the 32-byte folder [key].
 * The file is SQLCipher 4 with a raw key: the same format sqlcipher-android reads and writes.
 * Throws [FaceIndexUnreadableException] if the file is not a face index readable with this key.
 */
fun openFaceIndexDriver(
    file: Path,
    key: ByteArray,
): SqlDriver {
    val properties =
        SQLiteMCSqlCipherConfig
            .getV4Defaults()
            .withKey(sqlCipherRawKey(key))
            .build()
            .toProperties()
    val driver = JdbcSqliteDriver("jdbc:sqlite:${file.toAbsolutePath()}", properties)
    try {
        driver.ensureSchema()
    } catch (e: SQLException) {
        driver.close()
        throw FaceIndexUnreadableException("Face index cannot be opened with this key", e)
    } catch (e: FaceIndexUnreadableException) {
        driver.close()
        throw e
    }
    return driver
}

/**
 * An empty face index in memory, for the desktop shell and tests: nothing is written to disk, and the index is gone
 * when the driver closes.
 */
fun openInMemoryFaceIndexDriver(): SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { it.ensureSchema() }

/** Same rules as Android's SQLiteOpenHelper: the schema version is kept in `PRAGMA user_version`. */
private fun SqlDriver.ensureSchema() {
    val schema = FaceIndexDatabase.Schema
    val version =
        executeQuery(
            identifier = null,
            sql = "PRAGMA user_version",
            mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
            parameters = 0,
        ).value
    if (version > schema.version) {
        throw FaceIndexUnreadableException("Face index format $version is newer than supported ${schema.version}")
    }
    if (version == schema.version) return
    if (version == 0L) schema.create(this) else schema.migrate(this, version, schema.version)
    execute(null, "PRAGMA user_version = ${schema.version}", 0)
}
