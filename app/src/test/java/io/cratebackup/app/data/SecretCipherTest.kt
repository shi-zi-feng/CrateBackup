package io.cratebackup.app.data

import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SecretCipher] AES-GCM 加密存储、随机 IV 与历史 Base64 向后兼容读取单元测试。
 *
 * 验证新写入凭据不再以明文 Base64 落盘、密文篡改或密钥不匹配时安全降级为空串而不崩溃，
 * 并确认桌面 JVM 单元测试环境下默认实例可无异常运行。
 */
class SecretCipherTest {

    /**
     * 验证相同明文两次加密均生成带 `enc:v1:` 前缀的不同随机 IV 密文，且均可准确解密回中文与符号原文。
     *
     * 回归风险：防止 IV 固定重用削弱 AES-GCM 安全性或 UTF-8 编码丢失。
     */
    @Test
    fun encryptAndDecrypt_roundTripsUtf8WithRandomIv() {
        val cipher = SecretCipher { generateAesKey() }
        val key = generateAesKey()
        val deterministicKeyCipher = SecretCipher { key }
        val secret = "纸箱工坊#2026!口令"

        val first = deterministicKeyCipher.encrypt(secret)
        val second = deterministicKeyCipher.encrypt(secret)

        assertTrue(SecretCipher.isEncrypted(first))
        assertTrue(first.startsWith(SecretCipher.ENCRYPTED_PREFIX))
        assertNotEquals("同一明文两次加密必须使用不同随机 IV", first, second)
        assertFalse("密文不得直接包含明文片段", first.contains(secret))
        assertEquals(secret, deterministicKeyCipher.decrypt(first))
        assertEquals(secret, deterministicKeyCipher.decrypt(second))
        // 使用不同密钥解密应安全返回空串。
        assertEquals("", cipher.decrypt(first))
    }

    /**
     * 验证历史无前缀 UTF-8 Base64 编码值仍可被透明读取，保障老版本升级不丢失已配置密码。
     *
     * 回归风险：升级加密格式后导致现有 FTP/云端/归档默认口令突然失效。
     */
    @Test
    fun decrypt_supportsLegacyPlainBase64() {
        val cipher = SecretCipher { generateAesKey() }
        val legacySecret = "旧版口令-legacy-123"
        val legacyBase64 = Base64.getEncoder().encodeToString(legacySecret.toByteArray(Charsets.UTF_8))

        assertFalse(SecretCipher.isEncrypted(legacyBase64))
        assertEquals(legacySecret, cipher.decrypt(legacyBase64))
    }

    /**
     * 验证空串与各类损坏/篡改密文或非法 Base64 输入均安全返回空串而不抛异常。
     *
     * 回归风险：损坏的 DataStore 键值导致配置流崩溃或应用启动闪退。
     */
    @Test
    fun decrypt_returnsEmptyForEmptyMalformedOrTamperedInputs() {
        val key = generateAesKey()
        val cipher = SecretCipher { key }

        assertEquals("", cipher.encrypt(""))
        assertEquals("", cipher.decrypt(""))
        assertFalse(SecretCipher.isEncrypted(""))

        val valid = cipher.encrypt("super-secret")
        val parts = valid.removePrefix(SecretCipher.ENCRYPTED_PREFIX).split(':')
        val ctBytes = Base64.getDecoder().decode(parts[1])
        ctBytes[0] = (ctBytes[0].toInt() xor 0xFF).toByte()
        val tampered = "${SecretCipher.ENCRYPTED_PREFIX}${parts[0]}:${Base64.getEncoder().encodeToString(ctBytes)}"

        assertEquals("", cipher.decrypt(tampered))
        assertEquals("", cipher.decrypt("${SecretCipher.ENCRYPTED_PREFIX}only-one-part"))
        assertEquals("", cipher.decrypt("${SecretCipher.ENCRYPTED_PREFIX}!!!:@@@"))
        assertEquals("", cipher.decrypt("${SecretCipher.ENCRYPTED_PREFIX}${Base64.getEncoder().encodeToString(ByteArray(12))}:${Base64.getEncoder().encodeToString(ByteArray(4))}"))
        assertEquals("", cipher.decrypt("not-valid-base64%%%"))
    }

    /**
     * 验证默认全局实例 [SecretCipher.default] 在无 AndroidKeyStore 的桌面 JVM 测试环境下可安全加解密。
     *
     * 回归风险：防止 `SettingsRepository` 或单测调用默认实例时因缺少 Keystore 提供者而崩溃。
     */
    @Test
    fun defaultInstance_worksOnJvmWithoutAndroidKeystore() {
        val secret = "jvm-fallback-口令"
        val encrypted = SecretCipher.encrypt(secret)

        assertTrue(SecretCipher.isEncrypted(encrypted))
        assertEquals(secret, SecretCipher.decrypt(encrypted))
    }

    /**
     * 生成测试用独立 AES-256 对称密钥。
     *
     * @return 新生成的 AES-256 [SecretKey]。
     */
    private fun generateAesKey(): SecretKey {
        return KeyGenerator.getInstance("AES").apply {
            init(256)
        }.generateKey()
    }
}
