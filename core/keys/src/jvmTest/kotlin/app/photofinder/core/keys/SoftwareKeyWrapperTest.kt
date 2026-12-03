package app.photofinder.core.keys

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SoftwareKeyWrapperTest {
    private val wrapper = SoftwareKeyWrapper()
    private val plain = ByteArray(FolderKey.SIZE_BYTES) { it.toByte() }

    @Test
    fun roundTripWithFreshIv() =
        runTest {
            val first = wrapper.wrap("a", plain)
            val second = wrapper.wrap("a", plain)
            assertFalse(first.contentEquals(second), "each wrap must use a new IV")
            assertContentEquals(plain, wrapper.unwrap("a", first))
            assertContentEquals(plain, wrapper.unwrap("a", second))
        }

    @Test
    fun tamperingIsDetected() =
        runTest {
            val wrapped = wrapper.wrap("a", plain)
            wrapped[wrapped.size - 1] = (wrapped.last() + 1).toByte()
            assertFailsWith<Exception> { wrapper.unwrap("a", wrapped) }
        }

    @Test
    fun otherAliasCannotUnwrap() =
        runTest {
            val wrapped = wrapper.wrap("a", plain)
            wrapper.wrap("b", plain)
            assertFailsWith<Exception> { wrapper.unwrap("b", wrapped) }
        }

    @Test
    fun deletedMasterKeyCannotUnwrap() =
        runTest {
            val wrapped = wrapper.wrap("a", plain)
            wrapper.delete("a")
            assertFailsWith<Exception> { wrapper.unwrap("a", wrapped) }
        }

    @Test
    fun fullCycleWithStore() =
        runTest {
            val store = WrappedFolderKeyStore(wrapper, InMemoryKeyBlobStore(), JavaSecureRandomBytes())
            val folder = FolderId("e1")
            val key = store.create(folder).copyBytes()
            assertContentEquals(key, assertNotNull(store.get(folder)).copyBytes())
            store.destroy(folder)
            assertNull(store.get(folder))
        }
}
