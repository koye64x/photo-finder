package app.photofinder.core.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenFilesTest {
    private val files = OpenFiles()

    @Test
    fun readsAndCloses() {
        val file = FakeFile()

        assertEquals("content", files.read({ file }, FakeFile::content))

        assertTrue(file.closed)
        assertNull(files.read({ null }, FakeFile::content))
    }

    @Test
    fun ejectClosesFileBeingRead() {
        val file = FakeFile()

        assertFailsWith<StorageUnavailableException> {
            files.read({ file }) {
                files.closeAll()
                assertTrue(file.closed, "closed by the eject, not at the end of the read")
                it.content()
            }
        }
    }

    @Test
    fun fileThatOpensAfterTheEjectIsNotRead() {
        val file = FakeFile()
        var read = false

        assertFailsWith<StorageUnavailableException> {
            files.read({ file.also { files.closeAll() } }) { read = true }
        }

        assertTrue(file.closed)
        assertFalse(read)
    }

    @Test
    fun missingFileDuringEjectIsNotReportedAsMissing() {
        assertFailsWith<StorageUnavailableException> {
            files.read<FakeFile, String>({
                files.closeAll()
                null
            }, FakeFile::content)
        }
    }

    @Test
    fun readsAgainAfterTheCardIsBack() {
        files.closeAll()

        assertEquals("content", files.read({ FakeFile() }, FakeFile::content))
    }

    @Test
    fun keepsOrdinaryReadErrors() {
        assertFailsWith<IllegalStateException> { files.read({ FakeFile() }) { error("Bad sector") } }
    }

    private class FakeFile : AutoCloseable {
        var closed = false

        fun content(): String {
            check(!closed) { "Closed" }
            return "content"
        }

        override fun close() {
            closed = true
        }
    }
}
