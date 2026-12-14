package dev.motonavhud.install

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchCryptoTest {
    private val ccmKey = hexToBytes("c0c1c2c3c4c5c6c7c8c9cacbcccdcecf")

    @Test
    fun hkdfRfc5869Case1() {
        val okm = WatchCrypto.hkdf(ByteArray(22) { 0x0b }, hexToBytes("000102030405060708090a0b0c"), hexToBytes("f0f1f2f3f4f5f6f7f8f9"), 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.toHex())
    }

    /** Vector độc lập tính bằng hmac/hashlib của Python theo công thức spec 4.2. */
    @Test
    fun sessionKeyDerivationAndProofs() {
        val ak = hexToBytes("00112233445566778899aabbccddeeff")
        val pn = ByteArray(16) { it.toByte() }
        val wn = ByteArray(16) { (it + 16).toByte() }
        val k = SessionKeys.derive(ak, pn, wn)
        val okm = "a2cf6c33c13b444edf33b4d1a3b3a4c1644de586a875a5817a40ba4a92361a464f584e38f35dd40a077d0e5ce19184b929e3e1c203c66d760e920b4daad6f9d2"
        assertEquals(okm.substring(0, 32), k.decKey.toHex())
        assertEquals(okm.substring(32, 64), k.encKey.toHex())
        assertEquals(okm.substring(64, 72), k.decNonce.toHex())
        assertEquals(okm.substring(72, 80), k.encNonce.toHex())
        assertEquals("1e256c28d3cf6309487c499ff2b7381f3f67298718a8336dbddaa486e4f9333e", WatchCrypto.hmacSha256(k.decKey, wn, pn).toHex())
        assertEquals("a42538060b853135c3366dbc790a777cff061c5475f2c7cb08e42da2b6f95b4b", WatchCrypto.hmacSha256(k.encKey, pn, wn).toHex())
    }

    /** Vector tạo bằng `openssl enc -aes-128-ctr` với IV = khóa. */
    @Test
    fun ctrWithKeyAsIv() {
        val key = hexToBytes("000102030405060708090a0b0c0d0e0f")
        val ct = WatchCrypto.aesCtr(key, key, "hello watch 12345678901234567890".toByteArray())
        assertEquals("62f167d92e4e872485a0fc78f761d96e3755dbac5f2843a4a9eec8397c9c36ec", ct.toHex())
        assertArrayEquals("hello watch 12345678901234567890".toByteArray(), WatchCrypto.aesCtr(key, key, ct))
    }

    @Test
    fun ccmRfc3610PacketVector1() {
        val out = WatchCrypto.ccmEncrypt(ccmKey, hexToBytes("00000003020100a0a1a2a3a4a5"), hexToBytes("08090a0b0c0d0e0f101112131415161718191a1b1c1d1e"), 8, hexToBytes("0001020304050607"))
        assertEquals("588c979a61c663d2f066d0c2c0f989806d5f6b61dac38417e8d12cfdf926e0", out.toHex())
    }

    @Test
    fun ccmRfc3610PacketVector2() {
        val out = WatchCrypto.ccmEncrypt(ccmKey, hexToBytes("00000004030201a0a1a2a3a4a5"), hexToBytes("08090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"), 8, hexToBytes("0001020304050607"))
        assertEquals("72c91a36e135f8cf291ca894085c87e3cc15c439c9e43a3ba091d56e10400916", out.toHex())
    }

    /** Tham số dùng trong A3 (M = 4, nonce 12 byte, L = 3, không AAD). Vector tạo bằng BouncyCastle CCMBlockCipher. */
    @Test
    fun ccmDeviceInfoParameters() {
        val key = hexToBytes("000102030405060708090a0b0c0d0e0f")
        val nonce = hexToBytes("a1b2c3d4") + ByteArray(8)
        val plain = hexToBytes("0800150000204234120753616d73756e67")
        val sealed = WatchCrypto.ccmEncrypt(key, nonce, plain, 4)
        assertEquals("a2b28efb582a726214147b3fd3689ab9cf121e329c", sealed.toHex())
        assertArrayEquals(plain, WatchCrypto.ccmDecrypt(key, nonce, sealed, 4))
        sealed[3] = (sealed[3].toInt() xor 1).toByte()
        assertNull(WatchCrypto.ccmDecrypt(key, nonce, sealed, 4))
    }
}
