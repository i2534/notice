package com.notice.android.data

/** 测试替身:可逆但不透明(Robolectric 无 AndroidKeyStore,真实实现只在真机/模拟器验证)。 */
class FakeConfigCipher : ConfigCipher {
    override fun encrypt(plain: String): String = "enc:" + plain.reversed()
    override fun decrypt(blob: String): String =
        if (blob.startsWith("enc:")) blob.removePrefix("enc:").reversed()
        else throw IllegalArgumentException("not a blob")
}
