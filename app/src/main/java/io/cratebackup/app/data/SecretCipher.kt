package io.cratebackup.app.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.Security
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 基于 Android Keystore（`AES/GCM/NoPadding`）的敏感凭据加解密助手。
 *
 * 用于保护 DataStore 中保存的加密归档默认口令、FTP 密码与云端/NAS 密码：
 * - 新写入密文统一携带 `enc:v1:<ivBase64>:<cipherBase64>` 前缀；
 * - 读取时兼容无前缀的历史 Base64 明文编码值，确保老版本配置无缝升级；
 * - 非 Android 桌面 JVM 单元测试环境中若缺少 `AndroidKeyStore`，安全回退至进程内临时 AES-256 密钥，
 *   仍完整执行 `enc:v1:` AES-GCM 加解密；而在真实 Android 运行时缺少 Keystore 时快速失败，绝不降级明文落盘。
 *
 * 本类不输出任何明文凭据或密文载荷到日志，且通过 [keyLock] 保障密钥惰性创建线程安全。
 *
 * @property keyProvider 获取对称加密密钥的回调（仅单元测试可注入自定义密钥）。
 */
class SecretCipher internal constructor(
    private val keyProvider: () -> SecretKey
) {

    /**
     * 使用 AES-GCM 随机 IV 加密 UTF-8 明文凭据。
     *
     * 加密失败时直接抛出 [IllegalStateException]（不含明文载荷），严禁静默降级为明文 Base64。
     *
     * @param plaintext 待加密的敏感明文；为空串时直接返回空串。
     * @return 携带 [ENCRYPTED_PREFIX] 前缀的密文字符串，或空串。
     */
    fun encrypt(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // 由 Keystore/JCE 在 ENCRYPT_MODE 自动生成随机 IV，满足 AndroidKeyStore 随机加密强制要求。
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
            val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            if (iv == null || iv.isEmpty()) {
                throw IllegalStateException("加密引擎未生成有效 IV")
            }
            val encoder = Base64.getEncoder()
            "$ENCRYPTED_PREFIX${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
        } catch (error: GeneralSecurityException) {
            throw IllegalStateException("敏感凭据加密失败", error)
        }
    }

    /**
     * 解密持久化存储的敏感凭据字符串，透明兼容历史无前缀 Base64 编码值。
     *
     * 当密文格式损坏、GCM 认证标签校验失败或旧密钥失效时，仅记录不含敏感载荷的告警并返回空串，
     * 避免导致 DataStore 读取流崩溃。
     *
     * @param stored DataStore 中持久化的密文或历史 Base64 字符串。
     * @return 解密后的 UTF-8 明文字符串；输入为空或解密/解码失败时返回空串。
     */
    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!isEncrypted(stored)) {
            return decodeLegacyBase64(stored)
        }
        val payload = stored.removePrefix(ENCRYPTED_PREFIX)
        val parts = payload.split(':')
        if (parts.size != 2) {
            logWarning("敏感凭据密文格式无效")
            return ""
        }
        return try {
            val decoder = Base64.getDecoder()
            val iv = decoder.decode(parts[0])
            val ciphertext = decoder.decode(parts[1])
            if (iv.isEmpty() || ciphertext.size < GCM_TAG_LENGTH_BYTES) {
                logWarning("敏感凭据密文长度无效")
                return ""
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            logWarning("敏感凭据 AES-GCM 解密失败")
            ""
        } catch (_: IllegalArgumentException) {
            logWarning("敏感凭据 Base64 解码失败")
            ""
        } catch (_: IllegalStateException) {
            logWarning("敏感凭据密钥不可用")
            ""
        }
    }

    /**
     * 解码旧版本无前缀的 UTF-8 Base64 编码值。
     *
     * @param encoded 历史 Base64 字符串。
     * @return 解码后的 UTF-8 字符串；格式非法时返回空串。
     */
    private fun decodeLegacyBase64(encoded: String): String {
        return try {
            String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            logWarning("历史凭据 Base64 解码失败")
            ""
        }
    }

    companion object {
        /**
         * 当前 AES-GCM 密文格式版本前缀。
         */
        const val ENCRYPTED_PREFIX: String = "enc:v1:"

        private const val LOG_TAG = "CrateBackup.SecretCipher"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "cratebackup_settings_secret_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8
        private const val AES_KEY_SIZE_BITS = 256

        private val keyLock = Any()

        @Volatile
        private var cachedJvmFallbackKey: SecretKey? = null

        /**
         * 默认全局实例，优先使用 `AndroidKeyStore`，桌面 JVM 单测环境安全回退至进程内临时 AES-256 密钥。
         */
        val default: SecretCipher = SecretCipher(::resolveDefaultKey)

        /**
         * 判断存储值是否已采用 [ENCRYPTED_PREFIX] 格式加密。
         *
         * @param stored DataStore 中的原始字符串值。
         * @return 已加密返回 `true`，空串或历史 Base64 返回 `false`。
         */
        fun isEncrypted(stored: String): Boolean = stored.startsWith(ENCRYPTED_PREFIX)

        /**
         * 使用默认 [SecretCipher] 实例加密明文凭据。
         *
         * @param plaintext 待加密明文。
         * @return 带 [ENCRYPTED_PREFIX] 的 AES-GCM 密文或空串。
         */
        fun encrypt(plaintext: String): String = default.encrypt(plaintext)

        /**
         * 使用默认 [SecretCipher] 实例解密密文或历史 Base64 凭据。
         *
         * @param stored 持久化字符串。
         * @return 解密后的明文或空串。
         */
        fun decrypt(stored: String): String = default.decrypt(stored)

        /**
         * 解析默认 AES-256 密钥：Android 设备始终走 `AndroidKeyStore`，桌面 JVM 单元测试使用临时内存密钥。
         *
         * @return 可用的 AES [SecretKey]。
         */
        private fun resolveDefaultKey(): SecretKey {
            if (Security.getProvider(KEYSTORE_PROVIDER) != null) {
                return getOrCreateAndroidKeystoreKey()
            }
            if (isAndroidRuntime()) {
                throw IllegalStateException("AndroidKeyStore 不可用，拒绝明文落盘敏感凭据")
            }
            return getOrCreateJvmFallbackKey()
        }

        /**
         * 从 `AndroidKeyStore` 获取或线程安全地创建持久化 AES-256 GCM 密钥。
         *
         * 将 `KeyGenParameterSpec` 等 Android 专属类型收口于此方法，避免纯桌面 JVM 加载类时触发 `NoClassDefFoundError`。
         *
         * @return 由 `AndroidKeyStore` 托管的 [SecretKey]。
         */
        private fun getOrCreateAndroidKeystoreKey(): SecretKey {
            synchronized(keyLock) {
                val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
                if (existing != null) return existing
                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    KEYSTORE_PROVIDER
                )
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(AES_KEY_SIZE_BITS)
                    .setRandomizedEncryptionRequired(true)
                    .build()
                keyGenerator.init(spec)
                return keyGenerator.generateKey()
            }
        }

        /**
         * 为非 Android 桌面 JVM 单元测试惰性生成进程级临时 AES-256 密钥。
         *
         * @return 内存临时 AES-256 [SecretKey]。
         */
        private fun getOrCreateJvmFallbackKey(): SecretKey {
            cachedJvmFallbackKey?.let { return it }
            synchronized(keyLock) {
                cachedJvmFallbackKey?.let { return it }
                val generator = KeyGenerator.getInstance("AES").apply {
                    init(AES_KEY_SIZE_BITS)
                }
                return generator.generateKey().also { cachedJvmFallbackKey = it }
            }
        }

        /**
         * 判断当前进程是否运行在 Android ART/Dalvik 运行时上。
         *
         * @return 处于 Android 运行时返回 `true`，桌面 JVM 返回 `false`。
         */
        private fun isAndroidRuntime(): Boolean {
            val vmName = System.getProperty("java.vm.name").orEmpty().lowercase(Locale.ROOT)
            val runtimeName = System.getProperty("java.runtime.name").orEmpty().lowercase(Locale.ROOT)
            return vmName.contains("dalvik") || vmName.contains("art") || runtimeName.contains("android")
        }

        /**
         * 记录非敏感安全告警；桌面 JVM 无 Android `Log` 实现时安全忽略。
         *
         * @param message 不含任何凭据明文或密文的诊断文案。
         */
        private fun logWarning(message: String) {
            runCatching { Log.w(LOG_TAG, message) }
        }
    }
}
