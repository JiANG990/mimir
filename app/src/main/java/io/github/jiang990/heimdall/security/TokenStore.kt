package io.github.jiang990.heimdall.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 令牌存储（design.md §4.2）。
 *
 * - 256-bit 随机，Base64URL 无填充；
 * - Android Keystore 里的 AES-256-GCM 密钥加密后落 DataStore，明文只在内存里；
 * - 首次调用 [initialize] 自动生成；[rotate] 即重置（服务会清空所有会话）；
 * - 比较必须走 [constantTimeEquals]（常量时间）。
 *
 * 存储格式：Base64( ivLength(1B) || iv || ciphertext )。
 */
class TokenStore(
    private val dataStore: DataStore<Preferences>,
) {

    private val mutex = Mutex()

    private val _token = MutableStateFlow<String?>(null)

    /** 供 UI / 中间件观察；可能为 null（尚未初始化）。 */
    val token: StateFlow<String?> = _token

    /** 已初始化的明文令牌；中间件在请求路径上同步读取。 */
    fun current(): String? = _token.value

    suspend fun initialize(): String {
        _token.value?.let { return it }
        return mutex.withLock {
            _token.value?.let { return@withLock it }
            val stored = dataStore.data.first()[KEY_CIPHER]
            val decrypted = stored?.let { encoded ->
                runCatching { decrypt(encoded) }.getOrNull()
            }
            if (decrypted != null) {
                _token.value = decrypted
                decrypted
            } else {
                // 首次启动，或密钥失效（例如卸载重装后残留数据）：重新生成
                rotateLocked()
            }
        }
    }

    /** 重置令牌。调用方（Service）应同时清空 [io.github.jiang990.heimdall.mcp.SessionStore]。 */
    suspend fun rotate(): String = mutex.withLock { rotateLocked() }

    private suspend fun rotateLocked(): String {
        val plain = generateToken()
        val cipherText = encrypt(plain)
        dataStore.edit { prefs -> prefs[KEY_CIPHER] = cipherText }
        _token.value = plain
        return plain
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        require(iv.size <= 255) { "GCM IV 长度异常" }
        val payload = ByteArray(1 + iv.size + cipherBytes.size)
        payload[0] = iv.size.toByte()
        System.arraycopy(iv, 0, payload, 1, iv.size)
        System.arraycopy(cipherBytes, 0, payload, 1 + iv.size, cipherBytes.size)
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val payload = Base64.decode(encoded, Base64.NO_WRAP)
        require(payload.isNotEmpty()) { "令牌密文为空" }
        val ivLength = payload[0].toInt() and 0xFF
        require(ivLength in 12..16 && payload.size > 1 + ivLength) { "令牌密文格式异常" }
        val iv = payload.copyOfRange(1, 1 + ivLength)
        val cipherBytes = payload.copyOfRange(1 + ivLength, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private val KEY_CIPHER = stringPreferencesKey("token_cipher")
        private const val KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "heimdall_token_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128

        /**
         * 常量时间比较（长度不同时 MessageDigest.isEqual 也会先泄漏长度，但 token 长度固定，
         * 且这里同时处理 null，属于可接受边界）。
         */
        fun constantTimeEquals(expected: String?, provided: String?): Boolean {
            if (expected == null || provided == null) return false
            val a = expected.toByteArray(Charsets.UTF_8)
            val b = provided.toByteArray(Charsets.UTF_8)
            return MessageDigest.isEqual(a, b)
        }
    }
}
