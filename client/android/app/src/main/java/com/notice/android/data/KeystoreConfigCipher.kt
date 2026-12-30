package com.notice.android.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AndroidKeyStore AES-256-GCM 实现(minSdk 29 起可用)。
 * 密文格式:Base64(iv[12] || ciphertext||tag[16]),每次加密新 IV。
 * 密钥别名 [alias] 常驻 Keystore,首次使用时生成,密钥不可导出。
 */
class KeystoreConfigCipher(
    private val alias: String = "notice_cfg_v1",
) : ConfigCipher {

    override fun encrypt(plain: String): String {
        // ⚠️ AndroidKeyStore 的 KeyGenParameterSpec 默认 randomizedEncryptionRequired=true,
        // 传自生成 IV 会在 cipher.init 抛 InvalidAlgorithmParameterException("Caller-provided IV not permitted")。
        // 因此这里**让 Keystore 生成 IV**(GCM 下恒 12 字节),再拼到密文头部;不要改成传 GCMParameterSpec。
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        return Base64.encodeToString(iv + cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    override fun decrypt(blob: String): String {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        require(raw.size > IV_LEN) { "blob too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_LEN)))
        return String(cipher.doFinal(raw, IV_LEN, raw.size - IV_LEN))
    }

    @Synchronized   // 并发首次调用可能各自 generateKey 覆盖同一 alias,导致先前密文解不开
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LEN = 12
        const val TAG_BITS = 128
    }
}
