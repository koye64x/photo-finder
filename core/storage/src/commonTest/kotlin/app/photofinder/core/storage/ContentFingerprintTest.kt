package app.photofinder.core.storage

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContentFingerprintTest {
    /** Published FNV-1a vectors: the value is stored in the index, so it must never change. */
    @Test
    fun matchesPublishedVectors() {
        val vectors = mapOf("" to "cbf29ce484222325", "a" to "af63dc4c8601ec8c", "foobar" to "85944171f73967e8")
        for ((text, hex) in vectors) {
            assertEquals(hex.toULong(16).toLong(), ContentFingerprint.of(text.encodeToByteArray()).value, text)
        }
    }

    @Test
    fun readsOnlyUnchangedPhotos() =
        runTest {
            val bytes = byteArrayOf(1, -2, 3)
            val folder =
                object : PhotoFolder {
                    override val availability = flowOf(true)

                    override suspend fun isAvailable() = true

                    override suspend fun listPhotos() = emptyList<PhotoRef>()

                    override suspend fun readPhoto(id: PhotoId) = bytes
                }
            val id = PhotoId("a.jpg")

            assertContentEquals(bytes, folder.readUnchangedPhoto(id, ContentFingerprint.of(bytes)))
            val other = ContentFingerprint.of(byteArrayOf(1, -2))
            assertFailsWith<PhotoChangedException> { folder.readUnchangedPhoto(id, other) }
            assertFailsWith<PhotoChangedException> { folder.readUnchangedPhoto(id, null) }
        }
}
