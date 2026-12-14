// Kênh C: BLE central (watch scan/connect tới Android peripheral). Theo docs system.bluetooth.ble.
// Giao diện chung: create(cb[, api[, memory]]) -> { start(), stop() }
// cb = { onMessage(str) -> bool hợp lệ, onStatus(str), onLost(), onPhase?(phase, errCode) }  (phase: status.js PHASE)
// memory: object sống lâu hơn transport (index.ux giữ ở mức module) để nhớ điện thoại cuối và nối thẳng không quét.
// Link v2 (docs/protocol.md "BLE link v2"): DATA notify (khung + CRC32) + CTRL write (hello/ack/keepalive); phone cũ -> v1.
var cfg = require('./config.js')
var hud = require('./hud-logic.js')
var L = require('./log.js')
var P = require('./status.js')
var F = require('./frame.js')

// Phiên bản app (system.app getInfo); thiếu API (test/máy khác) -> không ghi dòng 'boot'
var bootLogged = false   // dòng boot chỉ ghi một lần mỗi tiến trình
function appInfo() { try { return require('@system.app').getInfo() } catch (e) { return null } }

var SERVICE = '6e4f0001-b5a3-f393-e0a9-e50e24dcca9e'
var SKIP_WAIT_MS = 1200
var VFAIL_TTL_MS = 60000   // biến thể quét đã fail được thử lại sau ngần này
var NAV_CHAR = '6e4f0002-b5a3-f393-e0a9-e50e24dcca9e'
var CTRL_CHAR = '6e4f0003-b5a3-f393-e0a9-e50e24dcca9e'
var DATA_CHAR = '6e4f0004-b5a3-f393-e0a9-e50e24dcca9e'

function norm(u) { return String(u || '').toLowerCase() }
function same(u, full) {
  var a = norm(u).replace(/^0x/, '')
  return a === full || (a.length >= 4 && a.length <= 8 && full.indexOf(a) === 0)
}
// 16 byte UUID little-endian (thứ tự trong gói quảng bá)
function uuidBytes(full) {
  var hex = full.replace(/-/g, '')
  var out = []
  for (var i = 30; i >= 0; i -= 2) out.push(parseInt(hex.substr(i, 2), 16))
  return out
}
var SVC_BYTES = uuidBytes(SERVICE)

// Biến thể gọi startBLEScan. Mọi biến thể đều tự khớp UUID trong dữ liệu quảng bá; id 0-2 còn có filter hệ thống
var VARIANTS = [
  { id: 0, filters: function () { return [{ serviceUuid: SERVICE }] } },
  { id: 2, filters: function () { return [{ serviceUuid: SERVICE.toUpperCase() }] } },
  { id: 3, filters: function () { return [{}] } },
  { id: 4, filters: function () { return [] } }
]
// V1 (dutyMode options) bị S5 từ chối 202 nên đã bỏ; mặc định V3
var DEFAULT_V = 2

// true nếu dữ liệu quảng bá (ArrayBuffer/Uint8Array; có thể gồm cả scan response nối sau) có cấu trúc AD loại
// 0x06/0x07 (danh sách service UUID 128-bit) chứa UUID của HUD. Duyệt từng trường độ dài-trước; bỏ qua manufacturer data...
function advHasService(data) {
  if (!data) return false
  var b = data instanceof Uint8Array ? data : new Uint8Array(data)
  var i = 0
  while (i < b.length) {
    var len = b[i]
    if (len === 0) { i++; continue }   // đệm 0 giữa advertising và scan response
    if (i + 1 + len > b.length) return false
    var type = b[i + 1]
    if ((type === 0x06 || type === 0x07) && (len - 1) % 16 === 0) {
      for (var p = i + 2; p + 16 <= i + 1 + len; p += 16) {
        var j = 0
        while (j < 16 && b[p + j] === SVC_BYTES[j]) j++
        if (j === 16) return true
      }
    }
    i += len + 1
  }
  return false
}

// Chẩn đoán cửa sổ quét không khớp: phân loại gói KHÔNG khớp (chỉ loại AD, không đọc nội dung/địa chỉ/tên)
var STRONG_RSSI = -75
function adTypes(data) {
  var t = []
  if (!data) return t
  var b = data instanceof Uint8Array ? data : new Uint8Array(data)
  var i = 0
  while (i < b.length) {
    var len = b[i]
    if (len === 0) { i++; continue }
    if (i + 1 + len > b.length) break
    t.push(b[i + 1])
    i += len + 1
  }
  return t
}
function dataLen(data) { return data ? (data.byteLength != null ? data.byteLength : (data.length || 0)) : 0 }
// 'noadv' | 'nameonly' (có tên, không có danh sách UUID) | 'uuid16' | 'other'
function classifyAdv(data) {
  if (!dataLen(data)) return 'noadv'
  var t = adTypes(data), name = false, u16 = false, u128 = false
  for (var i = 0; i < t.length; i++) {
    if (t[i] === 0x08 || t[i] === 0x09) name = true
    else if (t[i] === 0x02 || t[i] === 0x03) u16 = true
    else if (t[i] === 0x06 || t[i] === 0x07) u128 = true
  }
  if (!t.length) return 'noadv'
  if (u128) return 'other'
  if (u16) return 'uuid16'
  return name ? 'nameonly' : 'other'
}
function newTally() { return { noadv: 0, nameonly: 0, uuid16: 0, other: 0, strong: 0, top: [] } }
// r: kết quả quét KHÔNG khớp; giữ tối đa 2 gói mạnh nhất (rssi) để ghi loại AD
function tally(h, r) {
  var c = classifyAdv(r && r.data)
  h[c]++
  var rssi = r && typeof r.rssi === 'number' ? r.rssi : -999
  if (rssi >= STRONG_RSSI) h.strong++
  var e = { rssi: rssi, types: adTypes(r && r.data).slice(0, 12), len: dataLen(r && r.data), id: r && r.deviceId }
  var top = h.top
  // cùng deviceId chỉ giữ gói mạnh nhất (id chỉ dùng để khử trùng, không bao giờ ghi ra log)
  if (e.id != null) {
    for (var d = 0; d < top.length; d++) {
      if (top[d].id === e.id) { if (rssi <= top[d].rssi) return; top.splice(d, 1); break }
    }
  }
  top.push(e)
  top.sort(function (a, b) { return b.rssi - a.rssi })
  if (top.length > 2) top.length = 2
}
function hex2(n) { return (n < 16 ? '0' : '') + n.toString(16) }
function tallyLines(win, seen, h, withTop) {
  var out = ['scan w=' + win + ' seen=' + seen + ' na=' + h.noadv + ' nm=' + h.nameonly + ' u16=' + h.uuid16 + ' ot=' + h.other + ' st=' + h.strong]
  for (var i = 0; withTop && i < h.top.length; i++) {
    out.push('scan top w=' + win + ' n=' + (i + 1) + ' len=' + h.top[i].len + ' types=' + (h.top[i].types.map(hex2).join(',') || '-'))
  }
  return out
}

// Kết quả có được nhận không: bắt buộc có UUID trong cấu trúc AD (S5 không lọc hệ thống; kết quả không dữ liệu bị loại)
function acceptResult(r) {
  return !!(r && r.data && advHasService(r.data))
}

function code(data, c) { return String(c != null ? c : (data && data.code != null ? data.code : '?')) }

// Backoff theo nguyên nhân: Bluetooth tắt chờ lâu hơn, lỗi API chờ vừa, mất link/không thấy máy nối lại nhanh
function backoffFor(kind, errCode, n) {
  var list = String(errCode) === P.BT_OFF_CODE ? cfg.BLE_BACKOFF_BT_OFF_MS
    : (kind === 'error' ? cfg.BLE_BACKOFF_ERROR_MS : cfg.BLE_BACKOFF_MS)
  return list[Math.min(n, list.length - 1)]
}

var PEER_KEY = 'peer'
var pstore = null
try { pstore = require('@system.storage') } catch (e) {}

function create(cb, api, memory, store) {
  var ps = store === undefined ? pstore : store   // test hook: 4th tham số thay system.storage
  var ble = api || require('@system.bluetooth.ble')
  var mem = memory || {}
  var running = false
  var gen = 0 // đổi mỗi attempt; callback của attempt cũ bị bỏ
  var scanner = null
  var subId = null
  var device = null
  var retry = 0
  var retryTimer = null
  var watchdog = null
  var skipTimer = null
  var settleTimer = null
  var gotFrame = false
  var skip = []       // địa chỉ đã thất bại ở lần thử trước: ưu tiên máy khác
  var curAddr = ''
  var scanAt = 0
  var curV = DEFAULT_V       // biến thể scan đang dùng; giữ qua các lần thử (biến thể chạy được thành mặc định)
  var vFails = {}    // mã lỗi của biến thể đã fail (hết hạn sau VFAIL_TTL_MS)
  var vFailAt = {}
  var triedV = {}    // biến thể đã chạy hết hạn quét mà không khớp máy nào
  var scanTok = 0
  var seen = 0
  var zeroSeen = 0   // số cửa sổ quét liên tiếp seen === 0 (đổi biến thể khi >= 2)
  var beginAt = 0
  var attempts = 0
  var win = 0        // số cửa sổ quét từ lần link-up gần nhất (quyết định log gọn)
  var phase = ''     // 'scan' khi đang quét (ticker chỉ cập nhật dòng quét)
  var connType = null
  var connId = ''
  var lastWhy = ''
  var matchInfo = ''   // địa chỉ/rssi/addressType của thiết bị ĐÃ KHỚP
  var stHist = []      // các giá trị onBLEConnectionStateChange theo thứ tự (tối đa 6)
  var stAt = 0         // ms từ connect() tới sự kiện cuối
  var ticker = null
  var matched = 0
  var tl = newTally()
  // v2
  var proto = ''         // 'v1' | 'v2' của link hiện tại
  var direct = false     // attempt hiện tại nối thẳng tới điện thoại đã nhớ (không quét)
  var directTried = false
  var attemptDeadline = 0   // hạn tuyệt đối (ms) của attempt nối thẳng, 0 = không áp dụng
  var loadTok = 0
  var ctrlCh = null
  var wq = []
  var writing = false
  var helloTimer = null
  var kaTimer = null
  var logTimer = null
  var logOn = false      // đã HELLO_ACK: được gửi WATCH_LOG (tắt khi một lần ghi log thất bại, vd phone cũ)
  var logSeq = 0
  var kaFail = 0
  var lostAt = 0
  var ev = { up: 0, down: 0, kaMiss: 0, kaDead: 0, crc: 0, helloFallback: 0, direct: 0, directOk: 0 }

  function status(s) { try { cb.onStatus('C ' + s) } catch (e) {} }
  var pubPhase = ''
  var pubCode = ''
  function setPhase(p, errCode) {
    var c = errCode == null ? '' : String(errCode)
    if (p === pubPhase && c === pubCode) return
    pubPhase = p
    pubCode = c
    L.log('phase', p, c)
    try { if (cb.onPhase) cb.onPhase(p, c) } catch (e) {}
  }
  // Phát lại sau thất bại: giữ nguyên pha lỗi/nối lại tới khi có tiến triển (thấy máy / có kết quả quét)
  function sticky() { return pubPhase === P.PHASE.RETRYING || pubPhase === P.PHASE.ERROR || pubPhase === P.PHASE.BT_OFF }
  function scanText() {
    return 'quét V' + VARIANTS[curV].id + ' ' + seen + '/' + matched + ' t' + Math.floor((Date.now() - beginAt) / 1000) + ' r' + attempts
  }
  function failsText() {
    var o = []
    for (var k = 0; k < VARIANTS.length; k++) if (vFails[VARIANTS[k].id] != null) o.push('V' + VARIANTS[k].id + ':' + vFails[VARIANTS[k].id])
    return o.join(' ')
  }
  // biến thể kế tiếp chưa fail/chưa thử vô ích (vòng); -1 nếu tất cả đã bị loại
  function nextV(cur) {
    for (var i = 1; i <= VARIANTS.length; i++) {
      var v = (cur + i) % VARIANTS.length
      var id = VARIANTS[v].id
      if (vFails[id] == null && !triedV[id]) return v
    }
    return -1
  }
  function resetVariants() { vFails = {}; vFailAt = {}; triedV = {}; curV = DEFAULT_V }
  function expireFails() {
    var now = Date.now()
    for (var k in vFailAt) if (now - vFailAt[k] > VFAIL_TTL_MS) { delete vFails[k]; delete vFailAt[k] }
  }
  function diag() {
    var parts = []
    if (stHist.length) parts.push('st:' + stHist.join(',') + '@' + stAt)
    if (matchInfo) parts.push(matchInfo)
    var f = failsText()
    if (f) parts.push(f)
    if (lastWhy) parts.push('last:' + lastWhy)
    try { if (cb.onDiag) cb.onDiag(parts.join(' ')) } catch (e) {}
  }
  function lostCb() { try { cb.onLost() } catch (e) {} }
  function guard(my, fn) {
    return function () {
      if (!running || my !== gen) return
      try { return fn.apply(null, arguments) } catch (e) { status('ex ' + e) }
    }
  }

  function stopTicker() {
    if (ticker) { clearInterval(ticker); ticker = null }
  }

  function startTicker() {
    stopTicker()
    if (!cfg.DEBUG_STATUS) return
    ticker = setInterval(function () {
      if (running && phase === 'scan') { try { status(scanText()) } catch (e) {} }
    }, 1000)
  }

  function releaseScanner() {
    var sc = scanner, id = subId
    scanner = null
    subId = null
    scanTok++   // vô hiệu hóa mọi callback quét còn treo
    stopTicker()
    if (skipTimer) { clearTimeout(skipTimer); skipTimer = null }
    if (settleTimer) { clearTimeout(settleTimer); settleTimer = null }
    if (sc) {
      try { if (id != null) sc.unsubscribeBLEDeviceFind(id) } catch (e) {}
      try { sc.stopBLEScan() } catch (e) {}
      try { sc.close() } catch (e) {}
    }
  }

  function releaseDevice(why) {
    var dev = device
    device = null
    if (dev) {
      L.log('dev close', 'why=' + (why || '-'))
      try { dev.onBLECharacteristicChange = null; dev.onBLEConnectionStateChange = null } catch (e) {}
      try { dev.disconnect({}) } catch (e) {}
      try { dev.close() } catch (e) {}
    }
  }

  function clearWatchdog() { if (watchdog) { clearTimeout(watchdog); watchdog = null } }

  // Đóng attempt hiện tại: vô hiệu hóa generation TRƯỚC khi giải phóng tài nguyên
  function closeAttempt(why) {
    gen++
    clearWatchdog()
    if (helloTimer) { clearTimeout(helloTimer); helloTimer = null }
    if (kaTimer) { clearTimeout(kaTimer); kaTimer = null }
    if (logTimer) { clearTimeout(logTimer); logTimer = null }
    logOn = false
    ctrlCh = null
    wq = []
    writing = false
    releaseScanner()
    releaseDevice(why)
  }

  function counters() {
    return 'up=' + ev.up + ' down=' + ev.down + ' ka_miss=' + ev.kaMiss + ' ka_dead=' + ev.kaDead + ' crc=' + ev.crc +
      ' hello_fb=' + ev.helloFallback + ' direct=' + ev.directOk + '/' + ev.direct
  }

  // Ghi CTRL tuần tự (một lệnh ghi mỗi lần); hàng đợi giới hạn, bỏ gói cũ nhất khi đầy
  function write(bytes, onFail) {
    if (!ctrlCh || !device) { if (onFail) onFail('nochar'); return }
    if (wq.length >= 4) wq.shift()
    wq.push({ b: bytes, f: onFail })
    pumpWrite()
  }
  // WATCH_LOG ưu tiên thấp: chỉ lấy khi hàng đợi chính (ACK/keepalive/hello) trống; ring buffer là hàng đợi của nó
  function nextLogItem() {
    if (!logOn) return null
    var text = L.take(F.WATCH_LOG_MAX)
    if (text == null) return null
    logSeq = (logSeq + 1) & 0xFF
    return { b: F.watchLog(logSeq, text), f: function () { logOn = false }, log: true }
  }
  function pumpWrite() {
    if (writing || !device || !ctrlCh) return
    var my = gen
    var item = wq.length ? wq.shift() : nextLogItem()
    if (!item) return
    var ch = {}
    for (var k in ctrlCh) ch[k] = ctrlCh[k]
    if (ch.serviceUuid == null) ch.serviceUuid = SERVICE
    ch.characteristicValue = item.b.buffer
    writing = true
    var next = guard(my, function () { writing = false; pumpWrite() })
    try {
      device.writeCharacteristicValue({
        characteristic: ch,
        success: next,
        fail: guard(my, function (data, c) {
          L.count('tx.fail')
          writing = false
          if (item.f) item.f(code(data, c))
          pumpWrite()
        })
      })
    } catch (e) {
      writing = false
      if (item.f) item.f('ex')
    }
  }
  function logLoop(my) {
    logTimer = setTimeout(guard(my, function () { pumpWrite(); logLoop(my) }), cfg.WATCH_LOG_MS)
  }

  // kind: 'retry' (mặc định) | 'search' (chưa thấy máy) | 'error'; errCode 10001 luôn là BT_OFF
  function ascii(x) { return hud.foldDiacritics(String(x)).replace(/\s+/g, '_').replace(/[^\x21-\x7e]/g, '?') }
  function scheduleRetry(why, kind, errCode) {
    var aw = ascii(why)
    // cửa sổ scan_sleep không khớp từ w>3: bỏ close/retry (đã có dòng 'scan w=' mỗi 5 cửa sổ), tránh tràn ring
    var quiet = kind === 'scan_sleep' && win > 3
    if (!quiet) L.log('close', 'why=' + aw, 'kind=' + (kind || 'retry'), 'code=' + (errCode == null ? '-' : errCode), 'gotFrame=' + (gotFrame ? 1 : 0), 'proto=' + (proto || '-'), 'run=' + (running ? 1 : 0))
    closeAttempt(aw)
    // Mọi thất bại trước frame đầu tiên: đẩy địa chỉ xuống CUỐI skip (LRU: đầu mảng = thử lâu nhất)
    if (!gotFrame && curAddr) {
      var si = skip.indexOf(curAddr)
      if (si >= 0) skip.splice(si, 1)
      skip.push(curAddr)
      if (skip.length > 4) skip.shift()
    }
    if (gotFrame) {
      gotFrame = false
      ev.down++
      lostAt = Date.now()
      L.log('ev link_down', 'reason=' + aw, 'proto=' + proto, counters())
      lostCb()
    }
    if (direct && String(errCode) !== P.BT_OFF_CODE) {
      fallbackFromDirect(why)
      return
    }
    direct = false
    proto = ''
    if (!running) return
    var wait = kind === 'scan_sleep' ? (cfg.BLE_SCAN_SLEEP_MS || 300) : backoffFor(kind, errCode, retry)
    retry++
    lastWhy = why
    phase = ''
    setPhase(String(errCode) === P.BT_OFF_CODE ? P.PHASE.BT_OFF
      : (kind === 'search' || kind === 'scan_sleep' ? P.PHASE.SEARCHING : (kind === 'error' ? P.PHASE.ERROR : P.PHASE.RETRYING)), errCode)
    if (!quiet) L.log('retry', aw, 'backoff=' + wait + 'ms n=' + retry)
    if (!quiet) L.persist(true)
    diag()
    status(why + ' thử lại ' + Math.round(wait / 1000) + 's')
    if (retryTimer) clearTimeout(retryTimer)
    retryTimer = setTimeout(begin, wait)
  }

  // Nối thẳng thất bại: xóa peer đã nhớ và chuyển ngay sang quét (0 ms delay, không backoff).
  function fallbackFromDirect(why) {
    L.log('direct failed', ascii(why))
    closeAttempt('direct_fail')
    direct = false
    directTried = true
    proto = ''
    mem.peer = null
    if (ps) { try { ps.set({ key: PEER_KEY, value: '' }) } catch (e) {} }
    if (!running) return
    lastWhy = why
    phase = ''
    setPhase(P.PHASE.SEARCHING)
    status('đang tìm điện thoại')
    begin()
  }

  function arm(my, ms, why, kind, errCode) {
    clearWatchdog()
    watchdog = setTimeout(guard(my, function () {
      L.log('arm timeout', 'ms=' + ms, ascii(why))
      scheduleRetry(why, kind, errCode)
    }), ms)
  }

  function begin() {
    retryTimer = null
    curAddr = ''
    if (!running) return
    closeAttempt('begin')
    expireFails()
    var my = gen
    if (cfg.BLE_DIRECT_CONNECT && mem.peer && !directTried && !cfg.BLE_PINNED_ADDRESS) {
      // Nối thẳng tới điện thoại đã nhớ; curAddr để trống để thất bại không đẩy máy này vào skip của lần quét sau
      direct = true
      ev.direct++
      L.log('direct connect', mem.peer.id)
      connect(my, mem.peer.id, mem.peer.addressType, cfg.BLE_DIRECT_CONNECT_MS)
      return
    }
    try {
      var sc = ble.createScanner()
      scanner = sc
      // callback quét chỉ hợp lệ khi scanner này còn là scanner đang hoạt động (trước khi nhả cho GATT connect)
      var sguard = function (fn) {
        return guard(my, function () {
          if (scanner !== sc) return
          return fn.apply(null, arguments)
        })
      }
      var found = false
      var held = null   // máy đã skip thấy trong scan này: ưu tiên máy thử lâu nhất (chỉ số nhỏ nhất trong skip)
      var heldRank = Infinity
      var choose = function (r) {
        found = true
        curAddr = norm(r.deviceId)
        releaseScanner()
        var settleMs = cfg.BLE_SCAN_CONNECT_SETTLE_MS || 0
        if (settleMs > 0) {
          settleTimer = setTimeout(guard(my, function () {
            settleTimer = null
            connect(my, r.deviceId, r.addressType)
          }), settleMs)
        } else {
          connect(my, r.deviceId, r.addressType)
        }
      }
      subId = sc.subscribeBLEDeviceFind({
        callback: sguard(function (results) {
          if (found || !results || !results.length) return
          if (pubPhase === P.PHASE.BT_OFF) setPhase(P.PHASE.SEARCHING)
          L.count('scan.results', results.length)
          var fresh = null, again = null, againRank = Infinity
          for (var n = 0; n < results.length; n++) {
            seen++
            if (!acceptResult(results[n])) { tally(tl, results[n]); continue }
            var id = norm(results[n].deviceId)
            if (cfg.BLE_PINNED_ADDRESS && id !== norm(cfg.BLE_PINNED_ADDRESS)) continue   // bị pin loại: không tính là khớp
            matched++
            if (!matchInfo) {
              matchInfo = String(results[n].deviceId).slice(-5) + '/' + results[n].rssi + '/' + String(results[n].addressType == null ? '?' : results[n].addressType).charAt(0)
              L.log('match', results[n].deviceId, 'rssi=' + results[n].rssi)
              diag()
            }
            if (cfg.BLE_PINNED_ADDRESS) {
              if (!fresh) fresh = results[n]
            } else {
              var rank = skip.indexOf(id)
              if (rank < 0) {
                if (!fresh) fresh = results[n]
              } else if (rank < againRank) {
                again = results[n]
                againRank = rank
              }
            }
          }
          if (cfg.DEBUG_STATUS) status(scanText())
          // ưu tiên máy chưa thử; trong các máy đã skip, xoay theo máy thử lâu nhất (rank nhỏ nhất)
          if (again && againRank < heldRank) { held = again; heldRank = againRank }
          var r = fresh || (held && Date.now() - scanAt >= SKIP_WAIT_MS ? held : null)
          if (r) choose(r)
        }),
        fail: sguard(function (data, c) { scheduleRetry('sub ' + code(data, c), 'error', code(data, c)) })
      })
      // Mọi chiến lược đều bắt buộc khớp service UUID trong dữ liệu quảng bá
      matchInfo = ''
      attempts++
      win++
      beginAt = Date.now()
      // startBLEScan fail/throw: thử NGAY biến thể kế tiếp (không backoff)
      var launch = function (v) {
        curV = v
        seen = 0
        matched = 0
        tl = newTally()
        held = null
        heldRank = Infinity
        scanAt = Date.now()
        // mỗi biến thể có hạn quét riêng: không khớp máy nào thì đổi biến thể; chỉ thấy máy đã skip thì thử lại chúng
        if (skipTimer) clearTimeout(skipTimer)
        skipTimer = setTimeout(sguard(function () { if (!found && held) choose(held) }), SKIP_WAIT_MS)
        clearWatchdog()
        watchdog = setTimeout(sguard(function () {
          // histogram đầy đủ cho w<=3 (kèm 'scan top' khi w<=2), sau đó chỉ 1 dòng mỗi 5 cửa sổ
          if (matched === 0 && (win <= 3 || win % 5 === 0)) {
            var tls = tallyLines(win, seen, tl, win <= 2)
            if (win > 3) tls[0] += ' v=' + VARIANTS[curV].id
            for (var q = 0; q < tls.length; q++) L.log(tls[q])
          }
          if (held) { choose(held); return }
          if (matched === 0) {
            // Chỉ đổi biến thể sau 2 cửa sổ liên tiếp scanner KHÔNG trả về thiết bị nào (seen === 0);
            // nếu seen > 0 nghĩa là scanner hiện tại (V3) vẫn hoạt động tốt, chỉ là điện thoại chưa phát BLE.
            if (seen > 0) zeroSeen = 0
            else if (++zeroSeen >= 2) {
              zeroSeen = 0
              triedV[VARIANTS[curV].id] = true
              var nv = nextV(curV)
              if (nv >= 0) curV = nv
              else resetVariants()
            }
            scheduleRetry('không thấy máy (' + seen + ' kq)', 'scan_sleep')
          } else scheduleRetry('chỉ thấy máy đã thử', 'search')
        }), cfg.BLE_SCAN_BURST_MS || cfg.BLE_FIRST_FRAME_MS)
        var id = VARIANTS[v].id
        var tok = ++scanTok
        if (win <= 3) L.log('scan start', 'V' + id, 'attempt=' + attempts)
        var o = { filters: VARIANTS[v].filters() }
        var failed = function (why) {
          if (tok !== scanTok) return
          vFails[id] = why
          vFailAt[id] = Date.now()
          L.log('scan fail', 'V' + id, why)
          diag()
          // Bluetooth tắt không phụ thuộc biến thể quét: dừng thử biến thể khác, giữ nguyên nguyên nhân
          if (why === P.BT_OFF_CODE) { resetVariants(); scheduleRetry('Bluetooth tắt', 'error', why); return }
          var nv = nextV(v)
          if (nv < 0) { resetVariants(); scheduleRetry('scan hết biến thể', 'error', why); return }
          launch(nv)
          if (my === gen) status(scanText())
        }
        // quét khởi động được => Bluetooth đang bật: bỏ trạng thái BT_OFF cũ
        o.success = sguard(function () { if (pubPhase === P.PHASE.BT_OFF) setPhase(P.PHASE.SEARCHING) })
        o.fail = sguard(function (data, c) { failed(code(data, c)) })
        try { sc.startBLEScan(o) } catch (e) { failed('ex') }
      }
      launch(curV)
      if (my !== gen) return   // mọi startBLEScan đều lỗi: scanner đã đóng, không báo quét/watchdog
      phase = 'scan'
      if (!sticky()) setPhase(P.PHASE.SEARCHING)
      startTicker()
      status(scanText())
    } catch (e) {
      scheduleRetry('scan ex ' + e, 'error')
    }
  }

  function connect(my, deviceId, addressType, timeoutMs) {
    try {
      phase = ''
      // Nối thẳng (chưa có tiến triển mới) giữ pha lỗi/nối lại đang hiển thị, không nhấp nháy
      if (!direct || !sticky()) setPhase(P.PHASE.CONNECTING)
      status('thấy ' + String(deviceId).slice(-5) + '/' + String(addressType == null ? '?' : addressType).charAt(0))
      var dev = ble.createGattClientDevice(deviceId, addressType || 'UNKNOWN')
      device = dev
      connId = String(deviceId)
      // Thiết lập chỉ bắt đầu khi sự kiện CONNECTED; callback của connect chỉ xác nhận đã gửi lệnh
      var connectAt = Date.now()
      attemptDeadline = direct ? connectAt + (timeoutMs || cfg.BLE_CONNECT_TIMEOUT_MS) : 0
      var sawUp = false   // đã thấy state 1 hoặc 2 trong attempt này
      var setupDone = false
      stHist = []
      stAt = 0
      dev.onBLEConnectionStateChange = guard(my, function (state) {
        stHist.push(state)
        if (stHist.length > 6) stHist.shift()
        stAt = Date.now() - connectAt
        L.log('conn state', state, '@' + stAt + 'ms')
        diag()
        if (state === 1) sawUp = true
        else if (state === 2) {
          sawUp = true
          if (!setupDone) { setupDone = true; status('đã nối'); setup(my, dev) }
        } else if (state === 0) {
          // state 0 ban đầu/trung gian (chưa thấy 1/2, <3 s sau connect) bỏ qua khi scan-connect; riêng direct-connect thì fallback ngay
          if (!sawUp && !direct && stAt < 3000) { L.log('conn state 0 ignored', '@' + stAt + 'ms'); return }
          L.log('peer_disconnect', 'state=0', 'hist=' + stHist.join(','), '@' + stAt + 'ms', 'setup=' + (setupDone ? 1 : 0))
          scheduleRetry('ngắt', 'retry')
        }
      })
      arm(my, timeoutMs || cfg.BLE_CONNECT_TIMEOUT_MS, 'nối quá lâu', 'error', 'timeout')
      L.log('connect', deviceId)
      connType = addressType
      dev.connect({
        success: guard(my, function () { L.log('connect ok'); status('đang nối') }),
        fail: guard(my, function (data, c) {
          var err = code(data, c)
          if (direct && err !== P.BT_OFF_CODE) { fallbackFromDirect('conn ' + err); return }
          scheduleRetry('conn ' + err, 'error', err)
        })
      })
    } catch (e) {
      scheduleRetry('conn ex ' + e, 'error')
    }
  }

  // Tin hợp lệ (v1 NAV hoặc khung NAV v2): đưa lên trên, cập nhật pha/watchdog, ghi sự kiện link_up ở frame đầu
  function deliver(my, bytes) {
    var str = hud.utf8Decode(bytes)
    if (str == null) { L.count('rx.utf8bad'); return }
    var ok = false
    try { ok = !!cb.onMessage(str) } catch (e) { status('rx ' + e) }
    L.count(ok ? 'rx.ok' : 'rx.drop')
    if (!ok) return
    if (!gotFrame) {
      gotFrame = true; win = 0; zeroSeen = 0; retry = 0; skip = []; triedV = {}; directTried = false
      ev.up++
      if (direct) ev.directOk++
      mem.peer = { id: connId, addressType: connType }
      if (ps) { try { ps.set({ key: PEER_KEY, value: JSON.stringify(mem.peer) }) } catch (e) {} }
      L.log('first frame', curAddr)
      L.log('ev link_up', 'proto=' + proto, 'reconnect_ms=' + (lostAt ? Date.now() - lostAt : -1), 'direct=' + (direct ? 1 : 0), counters())
      lostAt = 0
      direct = false   // nối thẳng đã thành công: link rớt sau này vẫn được nối thẳng lại
      status('nối')
    }
    setPhase(P.PHASE.CONNECTED_IDLE)
    arm(my, cfg.BLE_SILENCE_MS || cfg.BLE_FIRST_FRAME_MS, 'BLE im lặng', 'retry')
  }

  function setup(my, dev) {
    // Nối thẳng: hạn của attempt phải bao trùm cả thiết lập (getServices có thể mất ~5 s)
    arm(my, Math.max(cfg.BLE_CONNECT_TIMEOUT_MS, attemptDeadline - Date.now()), 'thiết lập quá lâu', 'error', 'timeout')
    var discovered = false
    var rs = F.createReassembler()
    var ka = F.createKeepalive(cfg.BLE_KEEPALIVE_MISS)
    function discover() {
      if (discovered) return
      discovered = true
      L.log('setup', 'getServices start')
      try {
        dev.getServices({
          success: guard(my, subscribe),
          fail: guard(my, function (data, c) { scheduleRetry('svc ' + code(data, c), 'error', code(data, c)) })
        })
      } catch (e) { scheduleRetry('svc ex ' + e, 'error') }
    }
    function onData(value) {
      var r = rs.push(value)
      if (!r) return
      if (r.ctrl) {
        if (r.ctrl.type === F.T.HELLO_ACK) onHelloAck(r.ctrl)
        else if (r.ctrl.type === F.T.KEEPALIVE_ACK) ka.ack(r.ctrl.seq)
        return
      }
      if (r.error) {
        if (r.error === 'crc') { ev.crc++; write(F.ack(r.frameId, 1)) }
        L.log('ev frame_err', 'err=' + r.error, 'id=' + r.frameId, counters())
        return
      }
      ka.alive()
      write(F.ack(r.frame.frameId, 0))
      if (r.frame.kind !== F.KIND.NAV) {
        L.count('rx.kind' + r.frame.kind)
        if (cb.onFrame) { try { cb.onFrame(r.frame.kind, r.frame.payload) } catch (e) {} }
        return
      }
      deliver(my, r.frame.payload)
    }
    function enable(ch, onOk) {
      dev.setNotifyCharacteristicChanged({
        characteristic: ch,
        enable: true,
        success: guard(my, function () {
          L.log('setup', 'cccd ok')
          if (onOk) onOk()
          if (gotFrame) return
          setPhase(P.PHASE.AWAIT_FRAME)
          status('chờ tin')
          arm(my, cfg.BLE_FIRST_FRAME_MS, 'Không có dữ liệu BLE (MTU?)', 'retry')
        }),
        fail: guard(my, function (data, c) { scheduleRetry('notify ' + code(data, c), 'error', code(data, c)) })
      })
    }
    var navCh = null
    var helloDone = false
    function fallbackV1(why) {
      if (proto !== 'v2' || helloDone) return
      helloDone = true
      if (helloTimer) { clearTimeout(helloTimer); helloTimer = null }
      ev.helloFallback++
      L.log('ev hello_fallback', 'why=' + why, counters())
      if (!navCh) { scheduleRetry('hello ' + why, 'error'); return }
      proto = 'v1'
      ctrlCh = null
      enable(navCh)
    }
    function onHelloAck(c) {
      if (proto !== 'v2' || helloDone) return
      helloDone = true   // đã thương lượng xong: hết đường lùi v1
      if (helloTimer) { clearTimeout(helloTimer); helloTimer = null }
      L.log('ev hello_ack', 'ver=' + c.version, 'mtu=' + c.mtu)
      L.settle()
      kaLoop()
      if (cfg.WATCH_LOG) {
        var ai = appInfo()
        if (ai && !bootLogged) { bootLogged = true; L.log('boot', 'app=' + ai.versionName, 'code=' + ai.versionCode, 'ble_keep=' + cfg.BLE_KEEP_ON_HIDE) }
        logOn = true; L.setFlusher(pumpWrite); pumpWrite(); logLoop(my)
      }
    }
    function kaLoop() {
      kaTimer = setTimeout(guard(my, function () {
        var r = ka.tick()
        if (r.dead) {
          ev.kaDead++
          console.log('[ka] dead misses=' + r.misses)
          scheduleRetry('keepalive', 'retry')
          return
        }
        if (r.misses) { ev.kaMiss++; console.log('[ka] miss n=' + r.misses); L.log('ev ka_miss', 'n=' + r.misses, counters()) }
        if (r.send % 4 === 1) console.log('[ka] tx seq=' + r.send)
        write(F.keepalive(r.send), function (why) { kaFail++; console.log('[ka] fail seq=' + r.send + ' n=' + kaFail + ' why=' + why) })
        kaLoop()
      }), cfg.BLE_KEEPALIVE_MS)
    }
    function subscribe(services) {
      L.log('setup', 'services ok', 'n=' + (services ? services.length : 0))
      var data = null, ctrl = null
      navCh = null
      for (var i = 0; services && i < services.length; i++) {
        if (!same(services[i].serviceUuid, SERVICE)) continue
        var cs = services[i].characteristics || []
        for (var j = 0; j < cs.length; j++) {
          var u = cs[j].characteristicUuid
          if (same(u, NAV_CHAR)) navCh = cs[j]
          else if (same(u, DATA_CHAR)) data = cs[j]
          else if (same(u, CTRL_CHAR)) ctrl = cs[j]
        }
      }
      dev.onBLECharacteristicChange = guard(my, function (c) {
        if (!c) return
        if (same(c.characteristicUuid, DATA_CHAR)) { if (proto === 'v2') onData(c.characteristicValue); return }
        if (same(c.characteristicUuid, NAV_CHAR) && proto === 'v1') deliver(my, c.characteristicValue)
      })
      if (data && ctrl && cfg.BLE_V2) {
        proto = 'v2'
        ctrlCh = ctrl
        L.log('setup', 'notify enable v2')
        enable(data, function () {
          if (proto !== 'v2' || helloDone) return
          helloTimer = setTimeout(guard(my, function () { fallbackV1('timeout') }), cfg.BLE_HELLO_TIMEOUT_MS)
          write(F.hello(), function (c) { fallbackV1('write_' + c) })
        })
        return
      }
      if (!navCh) { scheduleRetry('thiếu char', 'error'); return }
      proto = 'v1'
      L.log('setup', 'notify enable')
      enable(navCh)
    }
    // MTU: callback chỉ là xác nhận, không mang giá trị đàm phán (phone báo MTU thật trong HELLO_ACK).
    // Chờ callback tối đa BLE_MTU_WAIT_MS rồi vẫn khám phá service; phone chỉ gửi gói lớn sau onMtuChanged.
    setTimeout(guard(my, function () { if (!discovered) { L.log('setup', 'mtu wait timeout'); discover() } }), cfg.BLE_MTU_WAIT_MS)
    try {
      dev.setBLEMtuSize({
        mtu: cfg.BLE_MTU,
        success: guard(my, function () { L.log('setup', 'mtu ok'); status('MTU đã yêu cầu'); discover() }),
        fail: guard(my, function (data, c) { L.log('setup', 'mtu fail', code(data, c)); status('MTU lỗi ' + code(data, c)); discover() })
      })
    } catch (e) { status('MTU ex ' + e); discover() }
  }

  return {
    start: function () {
      if (running) return
      running = true
      retry = 0
      L.log('ble start')
      gotFrame = false
      if (mem.peer || !ps) { begin(); return }
      // Cold start: nạp điện thoại đã lưu để nối thẳng trước, rồi mới begin (lỗi/không có bản lưu => quét như cũ)
      var tok = ++loadTok
      var begun = false
      var go = function () {
        if (begun || tok !== loadTok || !running) return
        begun = true
        begin()
      }
      try {
        ps.get({
          key: PEER_KEY,
          default: '',
          success: function (v) {
            try {
              var o = typeof v === 'string' && v ? JSON.parse(v) : null
              if (o && o.id && !mem.peer) { mem.peer = { id: String(o.id), addressType: o.addressType }; L.log('peer loaded', o.id) }
            } catch (e) {}
          },
          complete: go
        })
      } catch (e) { go() }
    },
    stop: function () {
      loadTok++
      L.log('ble stop', 'running=' + (running ? 1 : 0), 'gotFrame=' + (gotFrame ? 1 : 0))
      L.persist(true)
      L.setFlusher(null)
      running = false
      phase = ''
      stopTicker()
      if (retryTimer) { clearTimeout(retryTimer); retryTimer = null }
      closeAttempt('stop')
    },
    sendCommand: function (cmd, arg) {
      if (!running || proto !== 'v2' || !ctrlCh || !device) return false
      write(F.command(cmd, arg))
      return true
    }
  }
}

module.exports = { create: create, advHasService: advHasService, classifyAdv: classifyAdv, newTally: newTally, tally: tally, tallyLines: tallyLines, acceptResult: acceptResult, backoffFor: backoffFor, CTRL_CHAR: CTRL_CHAR, DATA_CHAR: DATA_CHAR }
