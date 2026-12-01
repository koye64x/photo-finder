package app.photofinder.core.keys

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WrappedEventKeyStoreTest {
    /** Fake master keys: XOR with a per-alias byte plus a checksum, enough to test the store's logic. */
    private class FakeWrapper : KeyWrapper {
        val masters = HashMap<String, Byte>()
        private var next: Byte = 1

        override suspend fun wrap(
            alias: String,
            plain: ByteArray,
        ): ByteArray {
            val master = masters.getOrPut(alias) { next++ }
            return plain.map { (it.toInt() xor master.toInt()).toByte() }.toByteArray() + checksum(plain)
        }

        override suspend fun unwrap(
            alias: String,
            wrapped: ByteArray,
        ): ByteArray {
            val master = masters[alias] ?: error("no master key")
            val plain = wrapped.dropLast(1).map { (it.toInt() xor master.toInt()).toByte() }.toByteArray()
            check(checksum(plain) == wrapped.last()) { "tampered" }
            return plain
        }

        override suspend fun delete(alias: String) {
            masters.remove(alias)
        }

        private fun checksum(bytes: ByteArray) = bytes.fold(0) { acc, b -> acc * 31 + b }.toByte()
    }

    private val wrapper = FakeWrapper()
    private val blobs = InMemoryKeyBlobStore()
    private var counter = 0
    private val store = WrappedEventKeyStore(wrapper, blobs) { size -> ByteArray(size) { (++counter).toByte() } }
    private val event = EventId("wedding-2026")

    @Test
    fun createdKeyCanBeReadBack() =
        runTest {
            val created = store.create(event)
            val read = assertNotNull(store.get(event))
            assertContentEquals(created.copyBytes(), read.copyBytes())
            assertEquals(EventKey.SIZE_BYTES, read.copyBytes().size)
        }

    @Test
    fun blobDoesNotContainTheRawKey() =
        runTest {
            val raw = store.create(event).copyBytes()
            val blob = assertNotNull(blobs.read(event))
            assertFalse(blob.asList().windowed(raw.size).any { it == raw.asList() })
        }

    @Test
    fun eventWithoutKeyReturnsNull() = runTest { assertNull(store.get(event)) }

    @Test
    fun secondCreateFails() =
        runTest {
            store.create(event)
            assertFailsWith<IllegalStateException> { store.create(event) }
        }

    @Test
    fun destroyRemovesMasterKeyAndBlob() =
        runTest {
            store.create(event)
            store.destroy(event)
            assertTrue(wrapper.masters.isEmpty())
            assertNull(blobs.read(event))
            assertNull(store.get(event))
        }

    @Test
    fun destroyWithoutKeyDoesNothing() = runTest { store.destroy(event) }

    @Test
    fun lostMasterKeyIsReported() =
        runTest {
            store.create(event)
            wrapper.masters.clear()
            assertFailsWith<EventKeyLostException> { store.get(event) }
        }

    @Test
    fun tamperedBlobIsReported() =
        runTest {
            store.create(event)
            val blob = assertNotNull(blobs.read(event))
            blob[blob.size / 2] = (blob[blob.size / 2] + 1).toByte()
            blobs.write(event, blob)
            assertFailsWith<EventKeyLostException> { store.get(event) }
        }

    @Test
    fun unknownFormatIsReported() =
        runTest {
            store.create(event)
            blobs.write(event, byteArrayOf(99) + assertNotNull(blobs.read(event)).copyOfRange(1, 34))
            assertFailsWith<EventKeyLostException> { store.get(event) }
        }

    @Test
    fun eventsHaveSeparateKeys() =
        runTest {
            val other = EventId("conference")
            val a = store.create(event).copyBytes()
            val b = store.create(other).copyBytes()
            assertFalse(a.contentEquals(b))
            store.destroy(event)
            assertContentEquals(b, assertNotNull(store.get(other)).copyBytes())
        }

    @Test
    fun wipeClearsKeyAndToStringHidesIt() {
        val key = EventKey(ByteArray(EventKey.SIZE_BYTES) { 7 })
        assertEquals("EventKey(***)", key.toString())
        key.wipe()
        assertTrue(key.copyBytes().all { it == 0.toByte() })
    }

    @Test
    fun eventIdRejectsPathCharacters() {
        assertFailsWith<IllegalArgumentException> { EventId("../x") }
        assertFailsWith<IllegalArgumentException> { EventId("") }
    }
}
