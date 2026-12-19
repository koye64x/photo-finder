package app.photofinder.core.storage

/**
 * Names starting with a dot are service files, never photos: macOS AppleDouble files (`._IMG_0001.JPG`, written next
 * to every file copied from a Mac to FAT/exFAT), MediaStore's `.trashed-…` and `.pending-…`, other hidden files.
 * Their extension still says JPEG, so platform adapters skip them by name.
 */
fun isServiceFileName(name: String): Boolean = name.isEmpty() || name.startsWith('.')

/**
 * Name of the app data folder of the photo folder at [folderPath] (path inside its volume): lowercase hex SHA-256
 * of the UTF-8 path, 64 characters. Fixed length keeps it within the 255-character name limit of FAT/exFAT for any
 * path, and the same path gives the same name on every platform, so the index is found again on reopen.
 */
fun folderDataDirName(folderPath: String): String = Sha256.digest(folderPath.encodeToByteArray()).toHex()

/**
 * Name of the key of the photo folder at [folderPath] on the volume [volumeId]: lowercase hex SHA-256, 64 characters.
 * Unlike [folderDataDirName] it includes the volume: keys live on the device, not on the card, and cards with the
 * same folder path (`DCIM/100CANON`) must not share a key.
 */
fun folderKeyName(
    volumeId: String,
    folderPath: String,
): String = Sha256.digest("$volumeId:$folderPath".encodeToByteArray()).toHex()

private fun ByteArray.toHex(): String =
    joinToString(separator = "") { byte -> (byte.toInt() and BYTE_MASK).toString(HEX_RADIX).padStart(2, '0') }

private const val BYTE_MASK = 0xFF
private const val HEX_RADIX = 16

/** SHA-256 (FIPS 180-4). The Kotlin common standard library has no message digests. */
internal object Sha256 {
    private const val BLOCK_BYTES = 64
    private const val LENGTH_BYTES = 8
    private const val ROUNDS = 64
    private const val PADDING_START = 0x80

    // Round constants and initial hash value as published in FIPS 180-4 (sections 4.2.2 and 5.3.3).
    private val K =
        words(
            0x428a2f98,
            0x71374491,
            0xb5c0fbcf,
            0xe9b5dba5,
            0x3956c25b,
            0x59f111f1,
            0x923f82a4,
            0xab1c5ed5,
            0xd807aa98,
            0x12835b01,
            0x243185be,
            0x550c7dc3,
            0x72be5d74,
            0x80deb1fe,
            0x9bdc06a7,
            0xc19bf174,
            0xe49b69c1,
            0xefbe4786,
            0x0fc19dc6,
            0x240ca1cc,
            0x2de92c6f,
            0x4a7484aa,
            0x5cb0a9dc,
            0x76f988da,
            0x983e5152,
            0xa831c66d,
            0xb00327c8,
            0xbf597fc7,
            0xc6e00bf3,
            0xd5a79147,
            0x06ca6351,
            0x14292967,
            0x27b70a85,
            0x2e1b2138,
            0x4d2c6dfc,
            0x53380d13,
            0x650a7354,
            0x766a0abb,
            0x81c2c92e,
            0x92722c85,
            0xa2bfe8a1,
            0xa81a664b,
            0xc24b8b70,
            0xc76c51a3,
            0xd192e819,
            0xd6990624,
            0xf40e3585,
            0x106aa070,
            0x19a4c116,
            0x1e376c08,
            0x2748774c,
            0x34b0bcb5,
            0x391c0cb3,
            0x4ed8aa4a,
            0x5b9cca4f,
            0x682e6ff3,
            0x748f82ee,
            0x78a5636f,
            0x84c87814,
            0x8cc70208,
            0x90befffa,
            0xa4506ceb,
            0xbef9a3f7,
            0xc67178f2,
        )

    private val INITIAL =
        words(0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19)

    private fun words(vararg values: Long): IntArray = IntArray(values.size) { values[it].toInt() }

    @Suppress("MagicNumber") // Rotation amounts and word positions are part of the algorithm.
    fun digest(message: ByteArray): ByteArray {
        val paddedSize = (message.size + 1 + LENGTH_BYTES + BLOCK_BYTES - 1) / BLOCK_BYTES * BLOCK_BYTES
        val padded = message.copyOf(paddedSize)
        padded[message.size] = PADDING_START.toByte()
        val bitLength = message.size.toLong() * Byte.SIZE_BITS
        for (i in 0 until LENGTH_BYTES) {
            padded[paddedSize - 1 - i] = (bitLength ushr (Byte.SIZE_BITS * i)).toByte()
        }

        val h = INITIAL.copyOf()
        val w = IntArray(ROUNDS)
        for (block in 0 until paddedSize / BLOCK_BYTES) {
            for (t in 0 until 16) {
                val o = block * BLOCK_BYTES + t * 4
                w[t] = (padded[o].toInt() and BYTE_MASK shl 24) or (padded[o + 1].toInt() and BYTE_MASK shl 16) or
                    (padded[o + 2].toInt() and BYTE_MASK shl 8) or (padded[o + 3].toInt() and BYTE_MASK)
            }
            for (t in 16 until ROUNDS) {
                val s0 = w[t - 15].rotateRight(7) xor w[t - 15].rotateRight(18) xor (w[t - 15] ushr 3)
                val s1 = w[t - 2].rotateRight(17) xor w[t - 2].rotateRight(19) xor (w[t - 2] ushr 10)
                w[t] = w[t - 16] + s0 + w[t - 7] + s1
            }
            var a = h[0]
            var b = h[1]
            var c = h[2]
            var d = h[3]
            var e = h[4]
            var f = h[5]
            var g = h[6]
            var hh = h[7]
            for (t in 0 until ROUNDS) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = hh + s1 + ch + K[t] + w[t]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj
                hh = g
                g = f
                f = e
                e = d + temp1
                d = c
                c = b
                b = a
                a = temp1 + temp2
            }
            h[0] += a
            h[1] += b
            h[2] += c
            h[3] += d
            h[4] += e
            h[5] += f
            h[6] += g
            h[7] += hh
        }
        return ByteArray(h.size * 4) { i -> (h[i / 4] ushr (24 - 8 * (i % 4))).toByte() }
    }
}
