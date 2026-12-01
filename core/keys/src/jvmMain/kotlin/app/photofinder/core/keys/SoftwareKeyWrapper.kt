package app.photofinder.core.keys

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [KeyWrapper] with AES-256-GCM master keys held in process memory: for tests and the desktop target, where there
 * is no secure hardware. Master keys are lost on exit, so events created here do not survive a restart.
 */
class SoftwareKeyWrapper : KeyWrapper {
    private val masters = HashMap<String, SecretKey>()
    private val random = SecureRandom()

    override suspend fun wrap(
        alias: String,
        plain: ByteArray,
    ): ByteArray {
        val master =
            synchronized(masters) {
                masters.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(KEY_BITS) }.generateKey() }
            }
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher =
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, master, GCMParameterSpec(TAG_BITS, iv))
            }
        return iv + cipher.doFinal(plain)
    }

    override suspend fun unwrap(
        alias: String,
        wrapped: ByteArray,
    ): ByteArray {
        val master = synchronized(masters) { masters[alias] } ?: error("No master key for this alias")
        require(wrapped.size > IV_BYTES) { "Wrapped key is too short" }
        val spec = GCMParameterSpec(TAG_BITS, wrapped, 0, IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, master, spec) }
        return cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
    }

    override suspend fun delete(alias: String) {
        synchronized(masters) { masters.remove(alias) }
    }

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** [SecureRandomBytes] on java.security.SecureRandom. */
class JavaSecureRandomBytes : SecureRandomBytes {
    private val random = SecureRandom()

    override fun next(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)
}
