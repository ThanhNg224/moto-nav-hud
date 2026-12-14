// BLE link v2 (docs/protocol.md "BLE link v2"): khung META + CHUNK có CRC32, gói điều khiển CTRL. Hàm thuần, không phụ thuộc Vela.
var T = { META: 0x01, CHUNK: 0x02, HELLO: 0x10, HELLO_ACK: 0x11, KEEPALIVE: 0x12, KEEPALIVE_ACK: 0x13, ACK: 0x14, COMMAND: 0x15, WATCH_LOG: 0x16 }
var KIND = { NAV: 0x01, VECTOR: 0x02, IMAGE: 0x03 }
var VERSION = 2
var MAX_FRAME = 16384
var META_LEN = 15
var CHUNK_HDR = 4

var TABLE = (function () {
  var t = []
  for (var n = 0; n < 256; n++) {
    var c = n
    for (var k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1)
    t.push(c >>> 0)
  }
  return t
})()

// CRC-32/ISO-HDLC (zlib). bytes: Uint8Array | Array
function crc32(bytes) {
  var c = 0xFFFFFFFF
  for (var i = 0; i < bytes.length; i++) c = TABLE[(c ^ bytes[i]) & 0xFF] ^ (c >>> 8)
  return (c ^ 0xFFFFFFFF) >>> 0
}

function u8(data) { return data instanceof Uint8Array ? data : new Uint8Array(data) }
function rd16(b, i) { return b[i] | (b[i + 1] << 8) }
function rd32(b, i) { return (b[i] | (b[i + 1] << 8) | (b[i + 2] << 16) | (b[i + 3] << 24)) >>> 0 }
function wr16(a, v) { a.push(v & 0xFF, (v >>> 8) & 0xFF) }
function wr32(a, v) { a.push(v & 0xFF, (v >>> 8) & 0xFF, (v >>> 16) & 0xFF, (v >>> 24) & 0xFF) }

// Mã hóa một khung thành danh sách gói (Uint8Array) với kích thước gói tối đa packetSize. Phía đồng hồ chỉ dùng cho test/tham chiếu.
function encodeFrame(kind, frameId, payload, packetSize) {
  var p = u8(payload)
  var size = packetSize - CHUNK_HDR
  var count = Math.ceil(p.length / size)
  var meta = [T.META, kind, frameId & 0xFF]
  wr32(meta, p.length); wr16(meta, count); wr16(meta, size); wr32(meta, crc32(p))
  var out = [new Uint8Array(meta)]
  for (var i = 0; i < count; i++) {
    var hdr = [T.CHUNK, frameId & 0xFF]
    wr16(hdr, i)
    var part = p.subarray(i * size, Math.min(p.length, (i + 1) * size))
    var pkt = new Uint8Array(CHUNK_HDR + part.length)
    pkt.set(hdr, 0); pkt.set(part, CHUNK_HDR)
    out.push(pkt)
  }
  return out
}

// Ráp khung. push(data) trả:
//  null (chưa đủ / gói không thuộc khung) | { frame: {kind, frameId, payload} } | { error: 'crc'|'meta', frameId }
//  | { ctrl: {type, version?, mtu?, seq?} } cho HELLO_ACK / KEEPALIVE_ACK
function createReassembler(maxFrame) {
  var max = maxFrame || MAX_FRAME
  var cur = null
  var stats = { frames: 0, crc: 0, badMeta: 0, orphan: 0, abandoned: 0 }
  function push(data) {
    var b = u8(data)
    if (!b.length) return null
    var t = b[0]
    if (t === T.HELLO_ACK && b.length >= 4) return { ctrl: { type: t, version: b[1], mtu: rd16(b, 2) } }
    if (t === T.KEEPALIVE_ACK && b.length >= 2) return { ctrl: { type: t, seq: b[1] } }
    if (t === T.META) {
      if (cur) stats.abandoned++
      cur = null
      if (b.length < META_LEN) { stats.badMeta++; return { error: 'meta', frameId: -1 } }
      var len = rd32(b, 3), count = rd16(b, 7), size = rd16(b, 9)
      if (len < 1 || len > max || size < 1 || count !== Math.ceil(len / size)) { stats.badMeta++; return { error: 'meta', frameId: b[2] } }
      cur = { kind: b[1], frameId: b[2], len: len, count: count, size: size, crc: rd32(b, 11), buf: new Uint8Array(len), got: [], n: 0 }
      return null
    }
    if (t === T.CHUNK) {
      if (b.length < CHUNK_HDR || !cur || b[1] !== cur.frameId) { stats.orphan++; return null }
      var idx = rd16(b, 2)
      var want = idx === cur.count - 1 ? cur.len - (cur.count - 1) * cur.size : cur.size
      if (idx >= cur.count || cur.got[idx] || b.length - CHUNK_HDR !== want) { stats.orphan++; return null }
      cur.buf.set(b.subarray(CHUNK_HDR), idx * cur.size)
      cur.got[idx] = true
      if (++cur.n < cur.count) return null
      var f = cur
      cur = null
      if (crc32(f.buf) !== f.crc) { stats.crc++; return { error: 'crc', frameId: f.frameId } }
      stats.frames++
      return { frame: { kind: f.kind, frameId: f.frameId, payload: f.buf } }
    }
    return null
  }
  return { push: push, stats: stats, reset: function () { cur = null } }
}

function hello() { return new Uint8Array([T.HELLO, VERSION]) }
function keepalive(seq) { return new Uint8Array([T.KEEPALIVE, seq & 0xFF]) }
// WATCH_LOG [0x16, seq, ascii text...]; text chỉ gồm ASCII (log.js đã lọc), tối đa WATCH_LOG_MAX byte
var WATCH_LOG_MAX = 120
function watchLog(seq, text) {
  var n = Math.min(text.length, WATCH_LOG_MAX)
  var b = new Uint8Array(2 + n)
  b[0] = T.WATCH_LOG; b[1] = seq & 0xFF
  for (var i = 0; i < n; i++) b[2 + i] = text.charCodeAt(i) & 0x7F
  return b
}
function ack(frameId, status) { return new Uint8Array([T.ACK, frameId & 0xFF, status & 0xFF]) }
function command(cmd, arg) { return new Uint8Array([T.COMMAND, cmd & 0xFF, arg & 0xFF]) }

// Keepalive phía đồng hồ: tick() mỗi chu kỳ trả {send: seq} hoặc {dead: true} khi đã lỡ `limit` phản hồi liên tiếp.
function createKeepalive(limit) {
  var seq = 0
  var outstanding = -1
  var misses = 0
  return {
    tick: function () {
      if (outstanding >= 0) misses++
      if (misses >= limit) return { dead: true, misses: misses }
      seq = (seq + 1) & 0xFF
      outstanding = seq
      return { send: seq, misses: misses }
    },
    ack: function (s) {
      if (s !== outstanding) return false
      outstanding = -1
      misses = 0
      return true
    },
    // Bằng chứng còn sống (ví dụ NAV frame vừa tới): xóa lượt chờ và số lỡ
    alive: function () { outstanding = -1; misses = 0 },
    misses: function () { return misses }
  }
}

module.exports = {
  T: T, KIND: KIND, VERSION: VERSION, MAX_FRAME: MAX_FRAME, crc32: crc32, encodeFrame: encodeFrame,
  createReassembler: createReassembler, hello: hello, watchLog: watchLog, WATCH_LOG_MAX: WATCH_LOG_MAX, keepalive: keepalive, ack: ack, command: command, createKeepalive: createKeepalive
}
