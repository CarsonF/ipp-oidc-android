package family.full.passprint.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Persistence abstraction for OIDC discovery metadata, pending PKCE state, and tokens. */
interface AuthStorage {
    fun load(): StoredAuthState?
    fun save(state: StoredAuthState)
    fun clear()
}

@Serializable
data class StoredAuthState(
    val serverUrl: String = "",
    val clientId: String = "",
    val discovery: OAuthDiscoveryResult? = null,
    val tokens: TokenSet? = null,
    val pendingAuth: PendingPkceState? = null,
)

@Serializable
data class PendingPkceState(
    val state: String,
    val codeVerifier: String,
    val redirectUri: String,
    val clientId: String,
    val discovery: OAuthDiscoveryResult,
)

/** In-memory storage for JVM unit tests. */
class InMemoryAuthStorage(initial: StoredAuthState? = null) : AuthStorage {
    @Volatile
    private var current: StoredAuthState? = initial

    override fun load(): StoredAuthState? = current

    override fun save(state: StoredAuthState) {
        current = state
    }

    override fun clear() {
        current = null
    }
}

/**
 * Android Keystore AES-256-GCM encrypted file storage for tokens and discovery state.
 * Uses platform Keystore directly rather than deprecated EncryptedSharedPreferences.
 */
class KeystoreAuthStorage(
    context: Context,
    fileName: String = "passprint_auth_state.enc",
) : AuthStorage {
    private val file = File(context.filesDir, fileName)
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    override fun load(): StoredAuthState? = synchronized(lock) {
        if (!file.exists()) return null
        val blob = runCatching { file.readBytes() }.getOrNull() ?: return null
        val plaintext = runCatching { decrypt(blob) }.getOrNull() ?: return null
        runCatching {
            json.decodeFromString<StoredAuthState>(String(plaintext, StandardCharsets.UTF_8))
        }.getOrNull()
    }

    override fun save(state: StoredAuthState) = synchronized(lock) {
        val plaintext = json.encodeToString(state).toByteArray(StandardCharsets.UTF_8)
        val encrypted = encrypt(plaintext)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(encrypted)
        if (!tmp.renameTo(file)) {
            file.writeBytes(encrypted)
            tmp.delete()
        }
    }

    override fun clear() = synchronized(lock) {
        if (file.exists()) {
            file.delete()
        }
    }

    //#region Keystore AES-GCM
    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        val out = ByteArray(1 + iv.size + ciphertext.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ciphertext, 0, out, 1 + iv.size, ciphertext.size)
        return out
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        if (blob.size < 2) error("Encrypted auth blob too short")
        val ivLen = blob[0].toInt() and 0xFF
        if (blob.size < 1 + ivLen + 16) error("Encrypted auth blob truncated")
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val ciphertext = blob.copyOfRange(1 + ivLen, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "family.full.passprint.auth_state_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
    //#endregion
}
