package dev.motonavhud.install

import android.annotation.SuppressLint
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Nguyên hàm mật mã cho bắt tay và mã hóa phiên (spec 04, mục 4.2, 4.3, 5). Không bao giờ log khóa/nonce. */
object WatchCrypto {
    const val HKDF_INFO = "miwear-auth"

    fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { mac.update(it) }
        return mac.doFinal()
    }

    /** HKDF-SHA256 (RFC 5869). */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var i = 1
        while (pos < length) {
            t = hmacSha256(prk, t, info, byteArrayOf(i.toByte()))
            val n = minOf(t.size, length - pos)
            t.copyInto(out, pos, 0, n)
            pos += n
            i++
        }
        return out
    }

    /** AES-128-CTR, khối đếm ban đầu = [iv]; mỗi message tạo cipher mới (bộ đếm bắt đầu lại, spec 5). */
    fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }

    /** Khối AES thô cho CCM tự hiện thực (CBC-MAC + bộ đếm), không dùng ECB để mã hóa dữ liệu. */
    @SuppressLint("GetInstance")
    private fun ecb(key: ByteArray): Cipher = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }

    /** AES-CCM (RFC 3610). [tagLen] = M, độ dài trường độ dài L = 15 - nonce.size. Trả về ciphertext || tag. */
    fun ccmEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, tagLen: Int, aad: ByteArray = ByteArray(0)): ByteArray {
        val aes = ecb(key)
        val tag = cbcMac(aes, nonce, plain, tagLen, aad)
        val out = ctrCcm(aes, nonce, plain)
        val s0 = aes.doFinal(counterBlock(nonce, 0))
        return out + ByteArray(tagLen) { (tag[it].toInt() xor s0[it].toInt()).toByte() }
    }

    /** Giải và kiểm tra tag; sai tag trả null. */
    fun ccmDecrypt(key: ByteArray, nonce: ByteArray, sealed: ByteArray, tagLen: Int, aad: ByteArray = ByteArray(0)): ByteArray? {
        if (sealed.size < tagLen) return null
        val aes = ecb(key)
        val ct = sealed.copyOfRange(0, sealed.size - tagLen)
        val plain = ctrCcm(aes, nonce, ct)
        val s0 = aes.doFinal(counterBlock(nonce, 0))
        val tag = cbcMac(aes, nonce, plain, tagLen, aad)
        val expect = ByteArray(tagLen) { (tag[it].toInt() xor s0[it].toInt()).toByte() }
        return if (MessageDigest.isEqual(expect, sealed.copyOfRange(ct.size, sealed.size))) plain else null
    }

    private fun counterBlock(nonce: ByteArray, i: Long): ByteArray {
        val l = 15 - nonce.size
        val a = ByteArray(16)
        a[0] = (l - 1).toByte()
        nonce.copyInto(a, 1)
        for (k in 0 until l) a[15 - k] = (i ushr (8 * k)).toByte()
        return a
    }

    private fun ctrCcm(aes: Cipher, nonce: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        var i = 0
        var ctr = 1L
        while (i < data.size) {
            val s = aes.doFinal(counterBlock(nonce, ctr++))
            for (k in 0 until minOf(16, data.size - i)) out[i + k] = (data[i + k].toInt() xor s[k].toInt()).toByte()
            i += 16
        }
        return out
    }

    private fun cbcMac(aes: Cipher, nonce: ByteArray, plain: ByteArray, tagLen: Int, aad: ByteArray): ByteArray {
        val l = 15 - nonce.size
        require(l in 2..8 && tagLen in 4..16 && tagLen % 2 == 0 && aad.size < 0xFF00)
        val b = java.io.ByteArrayOutputStream()
        val b0 = ByteArray(16)
        b0[0] = ((if (aad.isNotEmpty()) 0x40 else 0) or (((tagLen - 2) / 2) shl 3) or (l - 1)).toByte()
        nonce.copyInto(b0, 1)
        for (k in 0 until l) b0[15 - k] = (plain.size.toLong() ushr (8 * k)).toByte()
        b.write(b0)
        if (aad.isNotEmpty()) {
            b.write(byteArrayOf((aad.size ushr 8).toByte(), aad.size.toByte()))
            b.write(aad)
            while (b.size() % 16 != 0) b.write(0)
        }
        b.write(plain)
        while (b.size() % 16 != 0) b.write(0)
        val all = b.toByteArray()
        var x = ByteArray(16)
        for (off in all.indices step 16) {
            val blk = ByteArray(16) { (x[it].toInt() xor all[off + it].toInt()).toByte() }
            x = aes.doFinal(blk)
        }
        return x.copyOf(tagLen)
    }
}

/** Khóa phiên dẫn xuất theo spec 4.2. */
class SessionKeys(val decKey: ByteArray, val encKey: ByteArray, val decNonce: ByteArray, val encNonce: ByteArray) {
    companion object {
        fun derive(authKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): SessionKeys {
            val okm = WatchCrypto.hkdf(authKey, phoneNonce + watchNonce, WatchCrypto.HKDF_INFO.toByteArray(Charsets.US_ASCII), 64)
            return SessionKeys(okm.copyOfRange(0, 16), okm.copyOfRange(16, 32), okm.copyOfRange(32, 36), okm.copyOfRange(36, 40))
        }
    }

    /** Thân lệnh điện thoại -> đồng hồ (opcode 2). */
    fun encryptOutgoing(body: ByteArray) = WatchCrypto.aesCtr(encKey, encKey, body)

    /** Thân lệnh đồng hồ -> điện thoại (opcode 2). */
    fun decryptIncoming(body: ByteArray) = WatchCrypto.aesCtr(decKey, decKey, body)
}
