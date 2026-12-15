package app.photofinder.core.ml

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class EmbeddingSpaceTest {
    @Test
    fun modelsHaveDistinctSpaces() {
        assertEquals(
            EmbeddingSpace("sface-2021dec", EmbeddingSpace.PREPROCESSING_VERSION, 128),
            EmbedderSpec.SFACE.space,
        )
        assertNotEquals(EmbedderSpec.SFACE.space, EmbedderSpec.AURAFACE.space)
        assertEquals(512, EmbedderSpec.AURAFACE.space.dimension)
    }

    @Test
    fun idIsSafeInFileNames() {
        assertEquals("sface-2021dec.p1.d128", EmbeddingSpace("sface-2021dec", 1, 128).id)
        assertFailsWith<IllegalArgumentException> { EmbeddingSpace("../escape", 1, 128) }
        assertFailsWith<IllegalArgumentException> { EmbeddingSpace("SFace", 1, 128) }
        assertFailsWith<IllegalArgumentException> { EmbeddingSpace("sface", 0, 128) }
    }
}
