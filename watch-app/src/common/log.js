// Logger gọn: console.log với tiền tố ổn định. Bật/tắt bằng cfg.DEBUG_LOG. Chỉ ghi địa chỉ BLE, không dữ liệu nhạy cảm.
// Mọi dòng log() còn được chép vào ring buffer (tối đa RING_MAX dòng, mỗi dòng <= LINE_MAX ký tự ASCII) để transport-ble
// gửi lên phone qua CTRL WATCH_LOG (docs/protocol.md): không thấy được console của đồng hồ nên phone ghi hộ.
var cfg = require('./config.js')
var hud = require('./hud-logic.js')
var PREFIX = '[MotoNav] '
var RING_MAX = 60
var LINE_MAX = 100
var T0 = Date.now()
var ring = []
var counts = {}
var lastFlush = 0
var flusher = null   // transport-ble đăng ký: xả ring lên phone ngay (hide/show) thay vì chờ WATCH_LOG_MS

// ASCII thuần (bỏ dấu tiếng Việt), che địa chỉ MAC; đủ để một dòng = số byte = số ký tự
function clean(s) {
  s = hud.foldDiacritics(String(s)).replace(/([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}/g, '<mac>')
  return s.replace(/[^\x20-\x7e]/g, '?')
}

// Lưu ring vào system.storage để chẩn đoán sống sót khi kết nối không bao giờ tới hello_ack (WATCH_LOG chưa kịp gửi).
// Ghi tối đa 1 lần / 2 s (ép ghi ngay khi retry/ngắt/ẩn); phiên sau nạp lại thành các dòng 'prev ...' đặt đầu ring,
// xả lên phone ở hello_ack rồi xóa bản lưu (settle). Storage vắng (test) -> no-op.
var KEY = 'wlog'
var PERSIST_MS = 2000
var store = null
try { store = require('@system.storage') } catch (e) {}
var loaded = !store   // chưa nạp xong bản lưu cũ thì chưa được ghi đè
var active = true     // false sau hello_ack tới khi có sự kiện ép ghi kế tiếp
var lastPersist = 0

function persist(force) {
  if (!store || !loaded) return
  if (force) active = true
  if (!active) return
  var now = Date.now()
  if (!force && now - lastPersist < PERSIST_MS) return
  lastPersist = now
  try { store.set({ key: KEY, value: ring.join('\n') }) } catch (e) {}
}

function loadPrev() {
  if (!store) return
  try {
    store.get({
      key: KEY,
      default: '',
      success: function (v) {
        var old = typeof v === 'string' && v ? v.split('\n') : []
        ring = old.map(function (l) { return ('prev ' + l.replace(/^(prev )+/, '')).slice(0, LINE_MAX) }).concat(ring)
        if (ring.length > RING_MAX) ring.splice(0, ring.length - RING_MAX)
      },
      complete: function () { loaded = true }
    })
  } catch (e) { loaded = true }
}

// hello_ack: phiên này kết nối được, log sẽ gửi qua WATCH_LOG; bản lưu không còn cần
function settle() {
  active = false
  if (!store) return
  try { store.delete({ key: KEY }) } catch (e) {}
}

function tee(text) {
  ring.push(clean((Date.now() - T0) + ' ' + text).slice(0, LINE_MAX))
  if (ring.length > RING_MAX) ring.shift()
  persist(false)
}

// Lấy dòng cũ nhất trước, gộp bằng '\n' tới tối đa maxBytes; null nếu buffer rỗng. Dòng đã lấy bị xóa khỏi buffer.
function take(maxBytes) {
  if (!ring.length) return null
  var out = ring[0]
  var n = 1
  while (n < ring.length && out.length + 1 + ring[n].length <= maxBytes) { out += '\n' + ring[n]; n++ }
  ring.splice(0, n)
  return out
}

function log() {
  var text = Array.prototype.join.call(arguments, ' ')
  if (cfg.WATCH_LOG) tee(text)
  if (!cfg.DEBUG_LOG) return
  try { console.log(PREFIX + text) } catch (e) {}
}

// Đếm sự kiện lặp (frame...), gộp thành tối đa 1 dòng console mỗi 10 giây; KHÔNG vào ring (không chiếm 1 trong 60 dòng WATCH_LOG,
// transport-ble đã tóm tắt bộ đếm trong các dòng 'ev ...')
function count(name, n) {
  if (!cfg.DEBUG_LOG) return
  counts[name] = (counts[name] || 0) + (n == null ? 1 : n)
  var now = Date.now()
  if (now - lastFlush < 10000) return
  lastFlush = now
  var o = []
  for (var k in counts) o.push(k + '=' + counts[k])
  counts = {}
  try { console.log(PREFIX + 'counts ' + o.join(' ')) } catch (e) {}
}

loadPrev()

module.exports = { setFlusher: function (f) { flusher = f }, flush: function () { if (flusher) flusher() }, persist: persist, settle: settle, _setStore: function (st) { store = st; loaded = true; active = true; lastPersist = 0 }, log: log, count: count, take: take, size: function () { return ring.length }, clear: function () { ring = [] } }
