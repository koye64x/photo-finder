package app.photofinder.core.ml

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EmbeddingMatrixTest {
    private fun random(
        seed: Int,
        dimension: Int = 16,
    ): FaceEmbedding {
        val random = Random(seed)
        return FaceEmbedding.of(FloatArray(dimension) { random.nextFloat() - 0.5f })
    }

    @Test
    fun similaritiesEqualCosinePerRowExactly() {
        val rows = List(5) { random(it) }
        val query = random(100)
        val matrix = EmbeddingMatrix.of(rows)

        assertEquals(5, matrix.size)
        assertContentEquals(rows.map { query cosine it }.toFloatArray(), matrix.similarities(query))
        assertContentEquals(rows[3].toFloatArray(), matrix.row(3).toFloatArray())
    }

    @Test
    fun emptyMatrixMatchesNothing() {
        assertEquals(0, EmbeddingMatrix.EMPTY.size)
        assertEquals(0, EmbeddingMatrix.of(emptyList()).similarities(random(1)).size)
        assertEquals(0, EmbeddingMatrix.ofNormalizedRows(128, FloatArray(0)).size)
    }

    @Test
    fun rejectsMismatchedDimensions() {
        assertFailsWith<IllegalArgumentException> { EmbeddingMatrix.of(listOf(random(1, 16), random(2, 8))) }
        assertFailsWith<IllegalArgumentException> {
            EmbeddingMatrix
                .of(
                    listOf(random(1, 16)),
                ).similarities(random(2, 8))
        }
        assertFailsWith<IllegalArgumentException> { EmbeddingMatrix.ofNormalizedRows(16, FloatArray(20)) }
    }
}
