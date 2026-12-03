package app.photofinder.core.db

import app.photofinder.core.ml.FaceEmbedding
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EmbeddingCodecTest {
    @Test
    fun roundTripKeepsValues() {
        val embedding = FaceEmbedding.of(FloatArray(128) { (it - 64) / 10f })

        val decoded = EmbeddingCodec.decode(EmbeddingCodec.encode(embedding))

        assertEquals(128, decoded.dimension)
        val expected = embedding.toFloatArray()
        val actual = decoded.toFloatArray()
        for (i in expected.indices) assertEquals(expected[i], actual[i], absoluteTolerance = 1e-7f)
    }

    @Test
    fun encodesLittleEndianFloat32() {
        val bytes = EmbeddingCodec.encode(FaceEmbedding.of(floatArrayOf(1f, 0f)))

        // 1.0f = 0x3F800000, written low byte first.
        assertContentEquals(byteArrayOf(0, 0, 0x80.toByte(), 0x3F, 0, 0, 0, 0), bytes)
    }

    @Test
    fun rejectsTruncatedBlob() {
        assertFailsWith<IllegalArgumentException> { EmbeddingCodec.decode(ByteArray(5)) }
        assertFailsWith<IllegalArgumentException> { EmbeddingCodec.decode(ByteArray(0)) }
    }

    @Test
    fun rawKeyLiteral() {
        val key = ByteArray(32) { it.toByte() }

        val literal = sqlCipherRawKey(key)

        assertEquals("x'000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f'", literal)
        assertFailsWith<IllegalArgumentException> { sqlCipherRawKey(ByteArray(16)) }
    }
}
