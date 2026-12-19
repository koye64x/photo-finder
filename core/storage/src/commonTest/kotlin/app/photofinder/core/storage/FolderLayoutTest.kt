package app.photofinder.core.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FolderLayoutTest {
    private fun sha256(text: String) = folderDataDirName(text)

    @Test
    fun sha256MatchesFipsTestVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sha256(""))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256("abc"))
        // 56 bytes: the length no longer fits in the first block, padding spills into a second one.
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            sha256("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        )
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            sha256("a".repeat(1_000_000)),
        )
    }

    @Test
    fun dataDirNameHasFixedLengthForLongCyrillicPaths() {
        val path = "Мероприятия/2026/Корпоратив ООО Ромашка новогодний".repeat(5)
        val name = folderDataDirName(path)

        assertEquals(64, name.length)
        assertTrue(name.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(name, folderDataDirName(path))
        assertNotEquals(name, folderDataDirName("$path/"))
    }

    @Test
    fun keyNameDependsOnTheVolume() {
        val name = folderKeyName("1234-ABCD", "DCIM/100CANON")

        assertEquals(64, name.length)
        assertEquals(name, folderKeyName("1234-ABCD", "DCIM/100CANON"))
        assertNotEquals(name, folderKeyName("5678-EF01", "DCIM/100CANON"))
        assertNotEquals(name, folderDataDirName("DCIM/100CANON"))
    }

    @Test
    fun serviceFilesAreNotPhotos() {
        listOf("._IMG_0001.JPG", ".trashed-1700000000-IMG_1.jpg", ".pending-1700000000-IMG_2.jpg", ".hidden.jpg", "")
            .forEach { assertTrue(isServiceFileName(it), it) }
        listOf("IMG_0001.JPG", "photo.with.dots.jpg", "Фото 1.jpg").forEach { assertFalse(isServiceFileName(it), it) }
    }
}
