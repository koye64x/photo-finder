package app.photofinder.core.keys

import kotlin.coroutines.cancellation.CancellationException
import kotlin.jvm.JvmInline

/** Identifier of an event: ASCII letters, digits, '-' and '_', at most [MAX_LENGTH] characters. */
@JvmInline
value class EventId(
    val value: String,
) {
    init {
        require(value.isNotEmpty() && value.length <= MAX_LENGTH && value.all { it in ALLOWED }) {
            "Invalid event id"
        }
    }

    companion object {
        const val MAX_LENGTH = 64
        private val ALLOWED = ('a'..'z') + ('A'..'Z') + ('0'..'9') + '-' + '_'
    }
}

/**
 * Secret key of an event: encrypts its face index (SQLCipher). Keep it in memory only for as long as the database
 * is open, then [wipe] it. Never log it or write it anywhere unwrapped.
 */
class EventKey(
    bytes: ByteArray,
) {
    private val bytes = bytes.copyOf()

    init {
        require(bytes.size == SIZE_BYTES) { "Event key must be $SIZE_BYTES bytes" }
    }

    /** A copy of the raw key, e.g. for the database driver. The caller wipes the copy when done. */
    fun copyBytes(): ByteArray = bytes.copyOf()

    /** Overwrites the key in memory; the instance is unusable afterwards. */
    fun wipe() = bytes.fill(0)

    override fun toString(): String = "EventKey(***)"

    companion object {
        const val SIZE_BYTES = 32
    }
}

/** Thrown when an event has a stored key that can no longer be unwrapped (e.g. the app was reinstalled). */
class EventKeyLostException(
    eventId: EventId,
    cause: Throwable? = null,
) : Exception("Key of event ${eventId.value} cannot be unwrapped", cause)

/**
 * Keys of events. Production: [WrappedEventKeyStore] over Android Keystore / Keychain.
 * [destroy] is part of "Finish event": after it the event's index can never be decrypted again.
 */
interface EventKeyStore {
    /** Creates and stores a new random key; fails if [eventId] already has one. */
    suspend fun create(eventId: EventId): EventKey

    /** The stored key, or null if the event has none. Throws [EventKeyLostException] if it cannot be unwrapped. */
    suspend fun get(eventId: EventId): EventKey?

    /** Destroys the key irreversibly. Does nothing if the event has no key. */
    suspend fun destroy(eventId: EventId)
}

/**
 * Platform master keys that never leave secure hardware (Android Keystore, Keychain / Secure Enclave). One master
 * key per alias; [wrap] creates it on first use. Wrapped data must be authenticated: [unwrap] fails on tampering.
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

/** Where wrapped event keys are kept, e.g. next to the index in the event folder. Not secret on its own. */
interface KeyBlobStore {
    suspend fun read(eventId: EventId): ByteArray?

    suspend fun write(
        eventId: EventId,
        blob: ByteArray,
    )

    suspend fun delete(eventId: EventId)
}

/** Cryptographically secure random bytes from the platform (SecureRandom, SecRandomCopyBytes). */
fun interface SecureRandomBytes {
    fun next(size: Int): ByteArray
}

/**
 * [EventKeyStore] that keeps each event key wrapped by its own platform master key. [destroy] deletes the master
 * key first, so the event is crypto-shredded even if the blob cannot be deleted (e.g. the storage was removed).
 */
class WrappedEventKeyStore(
    private val wrapper: KeyWrapper,
    private val blobs: KeyBlobStore,
    private val random: SecureRandomBytes,
) : EventKeyStore {
    override suspend fun create(eventId: EventId): EventKey {
        check(blobs.read(eventId) == null) { "Event ${eventId.value} already has a key" }
        val raw = random.next(EventKey.SIZE_BYTES)
        try {
            blobs.write(eventId, byteArrayOf(FORMAT_VERSION) + wrapper.wrap(alias(eventId), raw))
            return EventKey(raw)
        } finally {
            raw.fill(0)
        }
    }

    override suspend fun get(eventId: EventId): EventKey? {
        val blob = blobs.read(eventId) ?: return null
        val raw = unwrapBlob(eventId, blob)
        try {
            if (raw.size != EventKey.SIZE_BYTES) throw EventKeyLostException(eventId)
            return EventKey(raw)
        } finally {
            raw.fill(0)
        }
    }

    // Platform crypto APIs throw a variety of exception types; any of them means the key cannot be used.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun unwrapBlob(
        eventId: EventId,
        blob: ByteArray,
    ): ByteArray =
        try {
            check(blob.isNotEmpty() && blob[0] == FORMAT_VERSION) { "Unknown key format" }
            wrapper.unwrap(alias(eventId), blob.copyOfRange(1, blob.size))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            throw EventKeyLostException(eventId, e)
        }

    override suspend fun destroy(eventId: EventId) {
        wrapper.delete(alias(eventId))
        blobs.delete(eventId)
    }

    private fun alias(eventId: EventId) = "$ALIAS_PREFIX${eventId.value}"

    private companion object {
        const val FORMAT_VERSION: Byte = 1
        const val ALIAS_PREFIX = "photofinder.event."
    }
}

/** [KeyBlobStore] in memory, for tests and the desktop target. */
class InMemoryKeyBlobStore : KeyBlobStore {
    private val blobs = HashMap<EventId, ByteArray>()

    override suspend fun read(eventId: EventId): ByteArray? = blobs[eventId]?.copyOf()

    override suspend fun write(
        eventId: EventId,
        blob: ByteArray,
    ) {
        blobs[eventId] = blob.copyOf()
    }

    override suspend fun delete(eventId: EventId) {
        blobs.remove(eventId)
    }
}
