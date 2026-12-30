package com.notice.android.data

/** 配置字段加解密抽象:真实实现走 AndroidKeyStore,单测注入 FakeConfigCipher(test 源集)。 */
interface ConfigCipher {
    fun encrypt(plain: String): String
    fun decrypt(blob: String): String
}
