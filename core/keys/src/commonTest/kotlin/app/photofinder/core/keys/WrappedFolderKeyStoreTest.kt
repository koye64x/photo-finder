package app.photofinder.core.keys

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WrappedFolderKeyStoreTest {
    /** Fake master keys: XOR with a per-alias byte plus a checksum, enough to test the store's logic. */
    private class FakeWrapper : KeyWrapper {
        val masters = HashMap<String, Byte>()
        private var next: Byte = 1

        override suspend fun wrap(
            alias: String,
            plain: ByteArray,
        ): ByteArray {
            // Like Android Keystore: generating a key takes time and replaces one generated under the alias meanwhile.
            val master =
                masters[alias] ?: next++.also {
                    yield()
                    masters[alias] = it
                }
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
    private val store = WrappedFolderKeyStore(wrapper, blobs) { size -> ByteArray(size) { (++counter).toByte() } }
    private val folder = FolderId("wedding-2026")

    @Test
    fun createdKeyCanBeReadBack() =
        runTest {
            val created = store.create(folder)
            val read = assertNotNull(store.get(folder))
            assertContentEquals(created.copyBytes(), read.copyBytes())
            assertEquals(FolderKey.SIZE_BYTES, read.copyBytes().size)
        }

    @Test
    fun blobDoesNotContainTheRawKey() =
        runTest {
            val raw = store.create(folder).copyBytes()
            val blob = assertNotNull(blobs.read(folder))
            assertFalse(blob.asList().windowed(raw.size).any { it == raw.asList() })
        }

    @Test
    fun folderWithoutKeyReturnsNull() = runTest { assertNull(store.get(folder)) }

    @Test
    fun secondCreateFails() =
        runTest {
            store.create(folder)
            assertFailsWith<IllegalStateException> { store.create(folder) }
        }

    @Test
    fun simultaneousOpeningsShareOneKey() =
        runTest {
            // Every opening of a folder has its own store over the same master keys and blobs.
            val keys =
                List(3) { n ->
                    async {
                        WrappedFolderKeyStore(wrapper, blobs) { size -> ByteArray(size) { n.toByte() } }
                            .getOrCreate(folder)
                            .copyBytes()
                    }
                }.awaitAll()

            keys.forEach { assertContentEquals(keys.first(), it) }
            assertContentEquals(keys.first(), assertNotNull(store.get(folder)).copyBytes())
        }

    @Test
    fun lostKeyIsNotReplaced() =
        runTest {
            store.create(folder)
            val blob = assertNotNull(blobs.read(folder))
            wrapper.masters.clear()

            assertFailsWith<FolderKeyLostException> { store.getOrCreate(folder) }

            assertContentEquals(blob, blobs.read(folder))
            assertTrue(wrapper.masters.isEmpty())
        }

    @Test
    fun destroyRemovesMasterKeyAndBlob() =
        runTest {
            store.create(folder)
            store.destroy(folder)
            assertTrue(wrapper.masters.isEmpty())
            assertNull(blobs.read(folder))
            assertNull(store.get(folder))
        }

    @Test
    fun destroyWithoutKeyDoesNothing() = runTest { store.destroy(folder) }

    @Test
    fun lostMasterKeyIsReported() =
        runTest {
            store.create(folder)
            wrapper.masters.clear()
            assertFailsWith<FolderKeyLostException> { store.get(folder) }
        }

    @Test
    fun tamperedBlobIsReported() =
        runTest {
            store.create(folder)
            val blob = assertNotNull(blobs.read(folder))
            blob[blob.size / 2] = (blob[blob.size / 2] + 1).toByte()
            blobs.write(folder, blob)
            assertFailsWith<FolderKeyLostException> { store.get(folder) }
        }

    @Test
    fun unknownFormatIsReported() =
        runTest {
            store.create(folder)
            blobs.write(folder, byteArrayOf(99) + assertNotNull(blobs.read(folder)).copyOfRange(1, 34))
            assertFailsWith<FolderKeyLostException> { store.get(folder) }
        }

    @Test
    fun foldersHaveSeparateKeys() =
        runTest {
            val other = FolderId("conference")
            val a = store.create(folder).copyBytes()
            val b = store.create(other).copyBytes()
            assertFalse(a.contentEquals(b))
            store.destroy(folder)
            assertContentEquals(b, assertNotNull(store.get(other)).copyBytes())
        }

    @Test
    fun wipeClearsKeyAndToStringHidesIt() {
        val key = FolderKey(ByteArray(FolderKey.SIZE_BYTES) { 7 })
        assertEquals("FolderKey(***)", key.toString())
        key.wipe()
        assertTrue(key.copyBytes().all { it == 0.toByte() })
    }

    @Test
    fun folderIdRejectsPathCharacters() {
        assertFailsWith<IllegalArgumentException> { FolderId("../x") }
        assertFailsWith<IllegalArgumentException> { FolderId("") }
    }
}
