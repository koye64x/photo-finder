package app.photofinder.core.keys

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.runner.RunWith
import java.security.KeyStore
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(AndroidJUnit4::class)
class AndroidKeystoreKeyWrapperTest {
    private val wrapper = AndroidKeystoreKeyWrapper()
    private val plain = ByteArray(FolderKey.SIZE_BYTES) { it.toByte() }
    private val alias = "photofinder.test.wrapper"

    @After
    fun cleanUp() =
        runTest {
            wrapper.delete(alias)
            wrapper.delete("photofinder.folder.device-test")
        }

    @Test
    fun roundTripWithFreshIv() =
        runTest {
            val first = wrapper.wrap(alias, plain)
            val second = wrapper.wrap(alias, plain)
            assertFalse(first.contentEquals(second))
            assertContentEquals(plain, wrapper.unwrap(alias, first))
            assertContentEquals(plain, wrapper.unwrap(alias, second))
        }

    @Test
    fun tamperingIsDetected() =
        runTest {
            val wrapped = wrapper.wrap(alias, plain)
            wrapped[wrapped.size - 1] = (wrapped.last() + 1).toByte()
            assertFailsWith<Exception> { wrapper.unwrap(alias, wrapped) }
        }

    @Test
    fun deleteRemovesKeystoreEntry() =
        runTest {
            val wrapped = wrapper.wrap(alias, plain)
            wrapper.delete(alias)
            assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
            assertFailsWith<Exception> { wrapper.unwrap(alias, wrapped) }
        }

    @Test
    fun simultaneousOpeningsShareOneKey() =
        runTest {
            val folder = FolderId("device-test")
            repeat(5) {
                val blobs = InMemoryKeyBlobStore()
                val keys =
                    List(4) {
                        async(Dispatchers.Default) {
                            WrappedFolderKeyStore(AndroidKeystoreKeyWrapper(), blobs, JavaSecureRandomBytes())
                                .getOrCreate(folder)
                                .copyBytes()
                        }
                    }.awaitAll()

                val store = WrappedFolderKeyStore(AndroidKeystoreKeyWrapper(), blobs, JavaSecureRandomBytes())
                val stored = assertNotNull(store.get(folder)).copyBytes()
                keys.forEach { assertContentEquals(stored, it) }
                store.destroy(folder)
            }
        }

    @Test
    fun fullCycleWithStore() =
        runTest {
            val store = WrappedFolderKeyStore(wrapper, InMemoryKeyBlobStore(), JavaSecureRandomBytes())
            val folder = FolderId("device-test")
            val key = store.create(folder).copyBytes()
            assertContentEquals(key, assertNotNull(store.get(folder)).copyBytes())
            store.destroy(folder)
            assertNull(store.get(folder))
        }
}
