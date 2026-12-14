package dev.motonavhud.install

import java.io.ByteArrayOutputStream

/** Protobuf wire format tối thiểu (varint, length-delimited, fixed32) đủ cho các message trong spec 04. */
class PbWriter {
    private val out = ByteArrayOutputStream()

    private fun raw(v: Long) {
        var x = v
        while (true) {
            if ((x and 0x7FL.inv()) == 0L) { out.write(x.toInt()); return }
            out.write(((x and 0x7F) or 0x80).toInt())
            x = x ushr 7
        }
    }

    fun varint(field: Int, v: Long) = apply { raw((field.toLong() shl 3) or 0); raw(v) }
    fun bytes(field: Int, v: ByteArray) = apply { raw((field.toLong() shl 3) or 2); raw(v.size.toLong()); out.write(v) }
    fun string(field: Int, v: String) = bytes(field, v.toByteArray(Charsets.UTF_8))
    fun msg(field: Int, m: PbWriter) = bytes(field, m.build())
    fun fixed32(field: Int, bits: Int) = apply {
        raw((field.toLong() shl 3) or 5)
        out.write(le32(bits.toLong() and 0xFFFFFFFFL))
    }

    fun build(): ByteArray = out.toByteArray()
}

/** Message đã giải: trường -> danh sách giá trị (Long cho varint/fixed, ByteArray cho length-delimited). */
class PbMsg(private val fields: Map<Int, List<Any>>) {
    fun varint(f: Int): Long? = fields[f]?.lastOrNull { it is Long } as Long?
    fun bytes(f: Int): ByteArray? = fields[f]?.lastOrNull { it is ByteArray } as ByteArray?
    fun string(f: Int): String? = bytes(f)?.toString(Charsets.UTF_8)
    fun msg(f: Int): PbMsg? = bytes(f)?.let { parse(it) }
    fun repeatedMsg(f: Int): List<PbMsg> = fields[f].orEmpty().filterIsInstance<ByteArray>().map { parse(it) }
    fun has(f: Int) = fields.containsKey(f)

    companion object {
        /** Ném [IllegalArgumentException] nếu dữ liệu hỏng. */
        fun parse(b: ByteArray): PbMsg {
            val m = HashMap<Int, MutableList<Any>>()
            var i = 0
            fun rawVarint(): Long {
                var shift = 0
                var r = 0L
                while (true) {
                    require(i < b.size && shift < 64) { "bad varint" }
                    val x = b[i++].toInt() and 0xFF
                    r = r or ((x and 0x7F).toLong() shl shift)
                    if ((x and 0x80) == 0) return r
                    shift += 7
                }
            }
            while (i < b.size) {
                val tag = rawVarint()
                val field = (tag ushr 3).toInt()
                val v: Any = when ((tag and 7).toInt()) {
                    0 -> rawVarint()
                    1 -> { require(i + 8 <= b.size) { "bad fixed64" }; (b.le32(i) or (b.le32(i + 4) shl 32)).also { i += 8 } }
                    2 -> {
                        val n = rawVarint()
                        require(n >= 0 && i + n <= b.size) { "bad length" }
                        b.copyOfRange(i, i + n.toInt()).also { i += n.toInt() }
                    }
                    5 -> { require(i + 4 <= b.size) { "bad fixed32" }; b.le32(i).also { i += 4 } }
                    else -> throw IllegalArgumentException("wire type ${tag and 7}")
                }
                m.getOrPut(field) { ArrayList() }.add(v)
            }
            return PbMsg(m)
        }
    }
}
