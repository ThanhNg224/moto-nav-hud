package dev.motonavhud.install

import java.security.MessageDigest
import java.util.zip.CRC32

/** Checksum và tiện ích byte dùng cho giao thức RFCOMM của đồng hồ (spec 04, mục 3 và 6.1). */
object Checksums {
    /** CRC-16/ARC: đa thức phản xạ 0xA001, init 0, không xorout. "123456789" -> 0xBB3D. */
    fun crc16Arc(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = 0
        for (i in from until to) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) { crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        }
        return crc and 0xFFFF
    }

    /** CRC-32 IEEE 802.3 / zlib. */
    fun crc32(data: ByteArray, from: Int = 0, to: Int = data.size): Long = CRC32().apply { update(data, from, to - from) }.value

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)
}

internal fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF
internal fun ByteArray.le16(i: Int) = u8(i) or (u8(i + 1) shl 8)
internal fun ByteArray.le32(i: Int): Long = (le16(i).toLong()) or (le16(i + 2).toLong() shl 16)

internal fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
internal fun le32(v: Long) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())

internal fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0) { "odd hex length" }
    return ByteArray(hex.length / 2) { ((Character.digit(hex[it * 2], 16) shl 4) or Character.digit(hex[it * 2 + 1], 16)).toByte() }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
