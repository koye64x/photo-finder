package app.photofinder.core.storage

import kotlin.jvm.JvmInline

/**
 * Fingerprint of a photo file's bytes: 64-bit FNV-1a. Tells whether a file is still the one that was indexed when its
 * name says nothing about it. Protects against replaced files, not against deliberate forgery. It is stored in the
 * face index: changing the algorithm makes every indexed photo look replaced.
 */
@JvmInline
value class ContentFingerprint(
    val value: Long,
) {
    companion object {
        private const val OFFSET_BASIS = -0x340d631b7bdddcdbL
        private const val PRIME = 0x100000001b3L
        private const val BYTE_MASK = 0xFFL

        fun of(bytes: ByteArray): ContentFingerprint {
            var hash = OFFSET_BASIS
            for (byte in bytes) hash = (hash xor (byte.toLong() and BYTE_MASK)) * PRIME
            return ContentFingerprint(hash)
        }
    }
}

/**
 * Reads the photo only if it still has the [indexed] content. Use it for everything a guest gets (screen, print, QR):
 * the file may have been replaced by another picture under the same name since the search. The bytes returned are the
 * checked ones, so nothing can change in between. Throws like [PhotoFolder.readPhoto], and [PhotoChangedException] if
 * the content is another one or was never recorded.
 */
suspend fun PhotoFolder.readUnchangedPhoto(
    id: PhotoId,
    indexed: ContentFingerprint?,
): ByteArray {
    val bytes = readPhoto(id)
    if (indexed == null || ContentFingerprint.of(bytes) != indexed) throw PhotoChangedException(id)
    return bytes
}

/** The file has other content than when it was indexed: the faces found in the index may not be in it. */
class PhotoChangedException(
    val id: PhotoId,
) : Exception("Photo changed since it was indexed: ${id.value}")
