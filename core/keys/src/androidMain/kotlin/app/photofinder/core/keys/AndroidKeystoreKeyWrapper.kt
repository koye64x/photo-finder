package app.photofinder.core.keys

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [KeyWrapper] on Android Keystore: one non-exportable AES-256-GCM master key per alias, kept in secure hardware
 * where available. Keystore keys are not included in backups and are removed when the app is uninstalled.
 */
class AndroidKeystoreKeyWrapper : KeyWrapper {
    private val keyStore: KeyStore by lazy { KeyStore.getInstance(PROVIDER).apply { load(null) } }

    override suspend fun wrap(
        alias: String,
        plain: ByteArray,
    ): ByteArray {
        // Keystore generates the IV for encryption with randomized encryption required (the default).
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, masterKey(alias)) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override suspend fun unwrap(
        alias: String,
        wrapped: ByteArray,
    ): ByteArray {
        val master = keyStore.getKey(alias, null) as? SecretKey ?: error("No master key for this alias")
        require(wrapped.size > IV_BYTES) { "Wrapped key is too short" }
        val spec = GCMParameterSpec(TAG_BITS, wrapped, 0, IV_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, master, spec) }
        return cipher.doFinal(wrapped, IV_BYTES, wrapped.size - IV_BYTES)
    }

    override suspend fun delete(alias: String) {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun masterKey(alias: String): SecretKey =
        keyStore.getKey(alias, null) as? SecretKey
            ?: KeyGenerator
                .getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
                .apply {
                    init(
                        KeyGenParameterSpec
                            .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(KEY_BITS)
                            .build(),
                    )
                }.generateKey()

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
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
