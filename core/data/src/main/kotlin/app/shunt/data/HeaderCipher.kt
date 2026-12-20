package app.shunt.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Seals request headers (Cookie, Authorization, …) with AES-256-GCM.
 *
 * The key lives in Android Keystore. When the Keystore key is unusable (lost after a restore onto another
 * device, invalidated, or a corrupted keystore entry) it is deleted and regenerated: rows sealed with the old
 * key simply come back without headers while every other column survives. Only when a freshly generated
 * Keystore key still cannot encrypt (a broken Keystore implementation) do we seal with a random key kept in
 * `noBackupFilesDir`, so secrets still persist and never leave the device through backups.
 *
 * Blob layout: `[version][12-byte IV][ciphertext + 16-byte tag]`.
 */
class HeaderCipher(context: Context) {
    private val fallbackKeyFile = File(context.applicationContext.noBackupFilesDir, "header-seal.key")
    private val lock = Any()
    private val random = SecureRandom()

    /**
     * Changes whenever the Keystore key is regenerated. Blobs sealed under an older generation can no longer be
     * opened, so callers holding the plaintext must seal it again.
     */
    @Volatile
    var keyGeneration: Int = 0
        private set

    fun seal(headers: Map<String, String>): ByteArray? = sealTracked(headers).first

    /** Seals [headers] and returns the blob with the [keyGeneration] it was sealed under. */
    fun sealTracked(headers: Map<String, String>): Pair<ByteArray?, Int> {
        if (headers.isEmpty()) return null to keyGeneration
        val plain = json.encodeToString(serializer, headers).toByteArray(Charsets.UTF_8)
        return synchronized(lock) {
            // The second attempt rides out transient Keystore failures (binder hiccups, ProviderException) without
            // throwing away a key that every other row still needs. A key that is itself unusable was already
            // reset by the first attempt, so the second one runs with a fresh key.
            val blob = sealWithKeystore(plain)
                ?: sealWithKeystore(plain)
                ?: run { resetKeystoreKey(); sealWithKeystore(plain) }
                ?: sealWithFallback(plain)
            blob to keyGeneration
        }
    }

    /** Returns the headers, or an empty map when [blob] is absent or can no longer be decrypted. */
    fun open(blob: ByteArray?): Map<String, String> {
        if (blob == null || blob.size <= HEADER_SIZE) return emptyMap()
        val plain = synchronized(lock) {
            when (blob[0]) {
                V_KEYSTORE -> openWithKeystore(blob)
                V_FALLBACK -> openWithFallback(blob)
                else -> null
            }
        } ?: return emptyMap()
        return runCatching { json.decodeFromString(serializer, String(plain, Charsets.UTF_8)) }.getOrDefault(emptyMap())
    }

    private fun sealWithKeystore(plain: ByteArray): ByteArray? = try {
        val key = keystoreKey() ?: generateKeystoreKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        pack(V_KEYSTORE, cipher.iv, cipher.doFinal(plain))
    } catch (e: InvalidKeyException) {
        Log.w(TAG, "Keystore key unusable, regenerating", e); resetKeystoreKey(); null
    } catch (e: UnrecoverableKeyException) {
        Log.w(TAG, "Keystore key unrecoverable, regenerating", e); resetKeystoreKey(); null
    } catch (e: GeneralSecurityException) {
        Log.w(TAG, "Keystore seal failed", e); null
    } catch (e: ProviderException) {
        Log.w(TAG, "Keystore seal failed", e); null
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Keystore seal failed", e); null
    }

    private fun openWithKeystore(blob: ByteArray): ByteArray? {
        return try {
            val key = keystoreKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, blob, 1, IV_SIZE))
            cipher.doFinal(blob, HEADER_SIZE, blob.size - HEADER_SIZE)
        } catch (e: AEADBadTagException) {
            // This blob is damaged or was sealed by an earlier key; the current key is fine for other rows.
            null
        } catch (e: InvalidKeyException) {
            Log.w(TAG, "Keystore key unusable, regenerating", e); resetKeystoreKey(); null
        } catch (e: UnrecoverableKeyException) {
            Log.w(TAG, "Keystore key unrecoverable, regenerating", e); resetKeystoreKey(); null
        } catch (e: KeyStoreException) {
            Log.w(TAG, "Keystore entry broken, regenerating", e); resetKeystoreKey(); null
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: ProviderException) {
            null
        }
    }

    private fun keystoreKey(): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        return store.getKey(ALIAS, null) as? SecretKey
    }

    private fun generateKeystoreKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun resetKeystoreKey() {
        keyGeneration++
        try {
            KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(ALIAS)
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete keystore entry", e)
        }
    }

    private fun sealWithFallback(plain: ByteArray): ByteArray? = try {
        val iv = ByteArray(IV_SIZE).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, fallbackKey(create = true), GCMParameterSpec(TAG_BITS, iv))
        pack(V_FALLBACK, iv, cipher.doFinal(plain))
    } catch (e: Exception) {
        Log.e(TAG, "Header sealing unavailable; headers not persisted", e); null
    }

    private fun openWithFallback(blob: ByteArray): ByteArray? = try {
        val key = fallbackKey(create = false)
        if (key == null) null else {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, blob, 1, IV_SIZE))
            cipher.doFinal(blob, HEADER_SIZE, blob.size - HEADER_SIZE)
        }
    } catch (e: Exception) {
        null
    }

    private fun fallbackKey(create: Boolean): SecretKey? {
        if (fallbackKeyFile.length() == 32L) return SecretKeySpec(fallbackKeyFile.readBytes(), "AES")
        if (!create) return null
        val bytes = ByteArray(32).also(random::nextBytes)
        fallbackKeyFile.parentFile?.mkdirs()
        val tmp = File(fallbackKeyFile.path + ".tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(fallbackKeyFile)) throw java.io.IOException("Cannot store fallback key")
        return SecretKeySpec(bytes, "AES")
    }

    private fun pack(version: Byte, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        require(iv.size == IV_SIZE) { "Unexpected IV size ${iv.size}" }
        val out = ByteArray(HEADER_SIZE + ciphertext.size)
        out[0] = version
        iv.copyInto(out, 1)
        ciphertext.copyInto(out, HEADER_SIZE)
        return out
    }

    private companion object {
        const val TAG = "ShuntHeaderCipher"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "shunt.request-headers.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
        const val TAG_BITS = 128
        const val HEADER_SIZE = 1 + IV_SIZE
        const val V_KEYSTORE: Byte = 1
        const val V_FALLBACK: Byte = 2
        val json = Json { ignoreUnknownKeys = true }
        val serializer = MapSerializer(String.serializer(), String.serializer())
    }
}
