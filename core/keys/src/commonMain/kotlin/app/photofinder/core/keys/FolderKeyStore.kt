package app.photofinder.core.keys

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.jvm.JvmInline

/** Identifier of a photo folder: ASCII letters, digits, '-' and '_', at most [MAX_LENGTH] characters. */
@JvmInline
value class FolderId(
    val value: String,
) {
    init {
        require(value.isNotEmpty() && value.length <= MAX_LENGTH && value.all { it in ALLOWED }) {
            "Invalid folder id"
        }
    }

    companion object {
        const val MAX_LENGTH = 64
        private val ALLOWED = ('a'..'z') + ('A'..'Z') + ('0'..'9') + '-' + '_'
    }
}

/**
 * Secret key of a photo folder: encrypts its face index (SQLCipher). Keep it in memory only for as long as the database
 * is open, then [wipe] it. Never log it or write it anywhere unwrapped.
 */
class FolderKey(
    bytes: ByteArray,
) {
    private val bytes = bytes.copyOf()

    init {
        require(bytes.size == SIZE_BYTES) { "Folder key must be $SIZE_BYTES bytes" }
    }

    /** A copy of the raw key, e.g. for the database driver. The caller wipes the copy when done. */
    fun copyBytes(): ByteArray = bytes.copyOf()

    /** Overwrites the key in memory; the instance is unusable afterwards. */
    fun wipe() = bytes.fill(0)

    override fun toString(): String = "FolderKey(***)"

    companion object {
        const val SIZE_BYTES = 32
    }
}

/** Thrown when a folder has a stored key that can no longer be unwrapped (e.g. the app was reinstalled). */
class FolderKeyLostException(
    folderId: FolderId,
    cause: Throwable? = null,
) : Exception("Key of folder ${folderId.value} cannot be unwrapped", cause)

/**
 * Keys of photo folders. Production: [WrappedFolderKeyStore] over Android Keystore / Keychain.
 * One key per photo folder. The app never deletes face data on its own (decision 2026-12-03); [destroy] serves
 * rebuilding an index from scratch: after it the old index can never be decrypted again.
 */
interface FolderKeyStore {
    /** Creates and stores a new random key; fails if [folderId] already has one. */
    suspend fun create(folderId: FolderId): FolderKey

    /** The stored key, or null if the folder has none. Throws [FolderKeyLostException] if it cannot be unwrapped. */
    suspend fun get(folderId: FolderId): FolderKey?

    /**
     * The stored key, or a new one if the folder has none. Atomic: simultaneous calls for a folder return the same key.
     * Throws [FolderKeyLostException] like [get]: a key that cannot be unwrapped is never replaced.
     */
    suspend fun getOrCreate(folderId: FolderId): FolderKey

    /** Destroys the key irreversibly. Does nothing if the folder has no key. */
    suspend fun destroy(folderId: FolderId)
}

/**
 * Platform master keys that never leave secure hardware (Android Keystore, Keychain / Secure Enclave). One master
 * key per alias; [wrap] creates it on first use, and [WrappedFolderKeyStore] never calls it concurrently. Wrapped
 * data must be authenticated: [unwrap] fails on tampering.
 */
interface KeyWrapper {
    suspend fun wrap(
        alias: String,
        plain: ByteArray,
    ): ByteArray

    /** Throws if the master key is missing or [wrapped] was not produced by it. */
    suspend fun unwrap(
        alias: String,
        wrapped: ByteArray,
    ): ByteArray

    /** Deletes the master key; data wrapped by it becomes unreadable. Does nothing if it does not exist. */
    suspend fun delete(alias: String)
}

/** Where wrapped folder keys are kept, e.g. next to the index on the card. Not secret on its own. */
interface KeyBlobStore {
    suspend fun read(folderId: FolderId): ByteArray?

    suspend fun write(
        folderId: FolderId,
        blob: ByteArray,
    )

    suspend fun delete(folderId: FolderId)
}

/** Cryptographically secure random bytes from the platform (SecureRandom, SecRandomCopyBytes). */
fun interface SecureRandomBytes {
    fun next(size: Int): ByteArray
}

/**
 * [FolderKeyStore] that keeps each folder key wrapped by its own platform master key. [destroy] deletes the master
 * key first, so the index is crypto-shredded even if the blob cannot be deleted (e.g. the storage was removed).
 *
 * Operations run one at a time in the whole process, not per instance: every opening of a folder makes its own store,
 * while the master keys are shared. Two first openings at once could otherwise replace each other's master key and
 * leave a folder key that nothing can unwrap.
 */
class WrappedFolderKeyStore(
    private val wrapper: KeyWrapper,
    private val blobs: KeyBlobStore,
    private val random: SecureRandomBytes,
) : FolderKeyStore {
    override suspend fun create(folderId: FolderId): FolderKey = lock.withLock { createKey(folderId) }

    override suspend fun get(folderId: FolderId): FolderKey? = lock.withLock { readKey(folderId) }

    override suspend fun getOrCreate(folderId: FolderId): FolderKey =
        lock.withLock { readKey(folderId) ?: createKey(folderId) }

    override suspend fun destroy(folderId: FolderId) {
        lock.withLock {
            wrapper.delete(alias(folderId))
            blobs.delete(folderId)
        }
    }

    private suspend fun createKey(folderId: FolderId): FolderKey {
        check(blobs.read(folderId) == null) { "Folder ${folderId.value} already has a key" }
        val raw = random.next(FolderKey.SIZE_BYTES)
        try {
            blobs.write(folderId, byteArrayOf(FORMAT_VERSION) + wrapper.wrap(alias(folderId), raw))
            return FolderKey(raw)
        } finally {
            raw.fill(0)
        }
    }

    private suspend fun readKey(folderId: FolderId): FolderKey? {
        val blob = blobs.read(folderId) ?: return null
        val raw = unwrapBlob(folderId, blob)
        try {
            if (raw.size != FolderKey.SIZE_BYTES) throw FolderKeyLostException(folderId)
            return FolderKey(raw)
        } finally {
            raw.fill(0)
        }
    }

    // Platform crypto APIs throw a variety of exception types; any of them means the key cannot be used.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun unwrapBlob(
        folderId: FolderId,
        blob: ByteArray,
    ): ByteArray =
        try {
            check(blob.isNotEmpty() && blob[0] == FORMAT_VERSION) { "Unknown key format" }
            wrapper.unwrap(alias(folderId), blob.copyOfRange(1, blob.size))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw FolderKeyLostException(folderId, e)
        }

    private fun alias(folderId: FolderId) = "$ALIAS_PREFIX${folderId.value}"

    private companion object {
        const val FORMAT_VERSION: Byte = 1
        const val ALIAS_PREFIX = "photofinder.folder."

        /** One for all folders: key operations are short and rare. */
        val lock = Mutex()
    }
}

/** [KeyBlobStore] in memory, for tests and the desktop target. */
class InMemoryKeyBlobStore : KeyBlobStore {
    private val blobs = HashMap<FolderId, ByteArray>()

    override suspend fun read(folderId: FolderId): ByteArray? = blobs[folderId]?.copyOf()

    override suspend fun write(
        folderId: FolderId,
        blob: ByteArray,
    ) {
        blobs[folderId] = blob.copyOf()
    }

    override suspend fun delete(folderId: FolderId) {
        blobs.remove(folderId)
    }
}
