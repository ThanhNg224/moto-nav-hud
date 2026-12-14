// WATCH_LOG: ring buffer (log.js), đóng gói (frame.js) và xả qua CTRL của transport-ble (docs/protocol.md "Diagnostic channel")
const test = require('node:test')
const assert = require('node:assert')
const F = require('../src/common/frame.js')
const L = require('../src/common/log.js')
const bleT = require('../src/common/transport-ble.js')
const cfg = require('../src/common/config.js')
cfg.DEBUG_LOG = false

const SVC = '6e4f0001-b5a3-f393-e0a9-e50e24dcca9e'
const NAV = '6e4f0002-b5a3-f393-e0a9-e50e24dcca9e'
const CTRL = '6e4f0003-b5a3-f393-e0a9-e50e24dcca9e'
const DATA = '6e4f0004-b5a3-f393-e0a9-e50e24dcca9e'
const te = (s) => new TextEncoder().encode(s)
const td = (b) => Buffer.from(b).toString('latin1')

test('ring: tối đa 60 dòng (bỏ dòng cũ nhất), mỗi dòng <= 100 ký tự ASCII, che MAC, thứ tự cũ -> mới', () => {
  L.clear()
  for (let i = 0; i < 70; i++) L.log('ev n=' + i)
  assert.strictEqual(L.size(), 60)
  L.clear()
  L.log('connect AA:BB:CC:DD:EE:FF ' + 'x'.repeat(200), 'ngắt')
  const t = L.take(1000)
  assert.ok(t.length <= 100)
  assert.ok(t.includes('<mac>') && !t.includes('AA:BB'))
  L.clear()
  L.log('retry', 'nối quá lâu')
  assert.ok(/^\d+ retry noi qua lau$/.test(L.take(1000)))
  L.clear()
  for (let i = 0; i < 30; i++) L.log('e' + i, 'k=v')
  const seen = []
  let n = 0
  for (let p = L.take(120); p != null; p = L.take(120)) { assert.ok(p.length <= 120); n++; seen.push(...p.split('\n')) }
  assert.ok(n > 1)
  assert.deepStrictEqual(seen.map((l) => l.split(' ')[1]), Array.from({ length: 30 }, (_, i) => 'e' + i))
  assert.strictEqual(L.size(), 0)
  assert.strictEqual(L.take(120), null)
})

test('frame.watchLog: [0x16, seq, ascii], cắt ở WATCH_LOG_MAX', () => {
  assert.deepStrictEqual([...F.watchLog(3, '1 a')], [0x16, 3, 0x31, 0x20, 0x61])
  assert.strictEqual(F.watchLog(256 + 7, 'x'.repeat(500)).length, 2 + F.WATCH_LOG_MAX)
  assert.strictEqual(F.watchLog(256 + 7, 'x')[1], 7)
})

// ---- transport với API giả ----
const advWith = () => {
  const u = SVC.replace(/-/g, '').match(/../g).reverse().map((x) => parseInt(x, 16))
  return new Uint8Array([2, 1, 6, 17, 7, ...u]).buffer
}
function mock() {
  const m = { log: [], writes: [] }
  m.api = {
    createScanner() {
      return {
        subscribeBLEDeviceFind(o) { m.onFound = o.callback; return 1 },
        startBLEScan(o) { m.log.push(['scan']); m.scanOpts = o },
        stopBLEScan() {}, unsubscribeBLEDeviceFind() {}, close() {}
      }
    },
    createGattClientDevice(id, type) {
      m.dev = {
        connect(o) { m.log.push(['connect', id, type]); m.connectOpts = o },
        setBLEMtuSize(o) { m.log.push(['mtu', o.mtu]); m.mtuOpts = o },
        getServices(o) { m.log.push(['services']); m.svcOpts = o },
        setNotifyCharacteristicChanged(o) { m.log.push(['notify', o.characteristic.characteristicUuid]); m.notifyOpts = o },
        writeCharacteristicValue(o) { m.writes.push({ uuid: o.characteristic.characteristicUuid, svc: o.characteristic.serviceUuid, b: [...new Uint8Array(o.characteristic.characteristicValue)] }); m.writeOpts = o },
        disconnect() {}, close() { m.log.push(['dev.close']) }
      }
      return m.dev
    }
  }
  return m
}
const V2_SERVICES = [{ serviceUuid: SVC, characteristics: [{ characteristicUuid: NAV }, { characteristicUuid: CTRL }, { characteristicUuid: DATA }] }]
const rx = (m, uuid, bytes) => m.dev.onBLECharacteristicChange({ characteristicUuid: uuid, characteristicValue: bytes.buffer || bytes })
const frame = (q, size) => F.encodeFrame(F.KIND.NAV, q & 0xFF, te(JSON.stringify({ q })), size || 20)

function toV2(t, m, opts) {
  m.onFound([{ deviceId: 'AA:BB', addressType: 'RANDOM', data: advWith() }])
  m.dev.onBLEConnectionStateChange(2)
  m.mtuOpts.success()
  m.svcOpts.success(opts && opts.services || V2_SERVICES)
  m.notifyOpts.success()
}


const logWrites = (m) => m.writes.filter((w) => w.b[0] === 0x16)

test('transport: HELLO_ACK xả toàn bộ buffer (thứ tự), ACK/keepalive không bị chặn, rồi mỗi chu kỳ khi còn dòng mới', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  cfg.WATCH_LOG = true
  cfg.WATCH_LOG_MS = 2000 // < BLE_KEEPALIVE_MS: chu kỳ xả tới trước keepalive/watchdog
  L.clear()
  const m = mock()
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  m.onFound([{ deviceId: 'AA:BB:CC:DD:EE:FF', addressType: 'RANDOM', data: advWith() }])
  t.mock.timers.tick(cfg.BLE_SCAN_CONNECT_SETTLE_MS)
  m.dev.onBLEConnectionStateChange(2)
  m.mtuOpts.success()
  m.svcOpts.success(V2_SERVICES)
  m.notifyOpts.success()
  assert.deepStrictEqual(m.writes[0].b, [0x10, 2]) // HELLO đi trước log
  m.writeOpts.success()
  assert.strictEqual(logWrites(m).length, 0)
  m.dev.onBLECharacteristicChange({ characteristicUuid: DATA, characteristicValue: new Uint8Array([0x11, 2, 247, 0]).buffer })
  // sau HELLO_ACK: gói log đầu tiên đi ngay; mỗi gói <= 2 + 120 byte
  let guard = 0
  while (logWrites(m).length === 0 || m.writeOpts) {
    const before = m.writes.length
    m.writeOpts.success()
    if (m.writes.length === before || ++guard > 50) break
  }
  const pk = logWrites(m)
  assert.ok(pk.length >= 1)
  const text = pk.map((w) => { assert.ok(w.b.length <= 2 + 120); assert.strictEqual(w.uuid, CTRL); return td(w.b.slice(2)) }).join('\n')
  const names = text.split('\n').map((l) => l.split(' ').slice(1).join(' '))
  const iConnect = names.findIndex((x) => x.startsWith('connect'))
  const iAck = names.findIndex((x) => x.startsWith('ev hello_ack'))
  assert.ok(iConnect >= 0 && iAck > iConnect, names.join('|'))
  assert.ok(!text.includes('AA:BB'))
  assert.deepStrictEqual(pk.map((w) => w.b[1]), pk.map((_, i) => i + 1)) // seq tăng dần
  assert.strictEqual(L.size() <= 1, true)
  // ACK khung (hàng đợi chính) vượt mặt log đang chờ
  const nWrites = m.writes.length
  L.log('x1'); L.log('x2')
  m.dev.onBLECharacteristicChange({ characteristicUuid: DATA, characteristicValue: F.encodeFrame(F.KIND.NAV, 1, te('{"q":1}'), 64)[0].buffer })
  for (const p of F.encodeFrame(F.KIND.NAV, 1, te('{"q":1}'), 64).slice(1)) m.dev.onBLECharacteristicChange({ characteristicUuid: DATA, characteristicValue: p.buffer })
  assert.strictEqual(L.size() >= 2, true) // chưa tới 10 s: dòng mới chưa xả
  t.mock.timers.tick(cfg.WATCH_LOG_MS)
  m.writeOpts.success() // ACK (hàng đợi chính) xong thì log mới đi
  const later = m.writes.slice(nWrites)
  assert.ok(later.some((w) => w.b[0] === 0x14), 'ACK vẫn được ghi')
  assert.ok(later.some((w) => w.b[0] === 0x16), 'log được xả sau chu kỳ')
  assert.ok(later.findIndex((w) => w.b[0] === 0x14) < later.findIndex((w) => w.b[0] === 0x16))
  tr.stop()
})

test('transport: ghi WATCH_LOG thất bại (phone cũ) -> ngừng gửi log trong attempt đó', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  cfg.WATCH_LOG = true
  L.clear()
  const m = mock()
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  m.onFound([{ deviceId: 'AA:BB:CC:DD:EE:FF', addressType: 'RANDOM', data: advWith() }])
  t.mock.timers.tick(cfg.BLE_SCAN_CONNECT_SETTLE_MS)
  m.dev.onBLEConnectionStateChange(2)
  m.mtuOpts.success(); m.svcOpts.success(V2_SERVICES); m.notifyOpts.success()
  m.writeOpts.success()
  m.dev.onBLECharacteristicChange({ characteristicUuid: DATA, characteristicValue: new Uint8Array([0x11, 2, 247, 0]).buffer })
  assert.strictEqual(logWrites(m).length, 1)
  m.writeOpts.fail({ code: 13 })
  L.log('later'); t.mock.timers.tick(cfg.WATCH_LOG_MS * 2)
  assert.strictEqual(logWrites(m).length, 1)
  tr.stop()
})

test('persist: ghi ring vào storage (throttle 2 s, ép ghi khi force), settle xóa bản lưu', () => {
  const writes = []
  let deleted = 0
  L._setStore({ set: (o) => writes.push(o), delete: () => { deleted++ } })
  L.clear()
  L.log('ev a')
  L.log('ev b')
  assert.strictEqual(writes.length, 1, 'throttle: chỉ lần đầu')
  L.persist(true)
  assert.strictEqual(writes.length, 2)
  assert.strictEqual(writes[1].key, 'wlog')
  assert.ok(writes[1].value.split('\n').length === 2)
  L.settle()
  assert.strictEqual(deleted, 1)
  L.persist(false)
  assert.strictEqual(writes.length, 2, 'sau settle không ghi lại')
  L.persist(true)
  assert.strictEqual(writes.length, 3, 'sự kiện ép ghi bật lại')
  L._setStore(null)
  L.clear()
})

test('count(): bộ đếm không chiếm slot ring; flush() xả ngay khi link đã lên, no-op khi chưa', (t) => {
  t.mock.timers.enable({ apis: ['Date'] })
  cfg.DEBUG_LOG = true
  const realLog = console.log
  console.log = () => {}
  try {
    L.clear()
    t.mock.timers.tick(20000)
    L.count('rx.ok'); L.count('rx.ok')
    t.mock.timers.tick(20000)
    L.count('rx.ok')
    assert.strictEqual(L.size(), 0)
  } finally { console.log = realLog; cfg.DEBUG_LOG = false }
  let n = 0
  L.setFlusher(() => n++)
  L.flush(); L.setFlusher(null); L.flush()
  assert.strictEqual(n, 1)
})

test('transport: L.flush() sau hello_ack ghi log ngay, không chờ WATCH_LOG_MS', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  cfg.WATCH_LOG = true
  cfg.WATCH_LOG_MS = 10000
  L.clear()
  const m = mock()
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  m.onFound([{ deviceId: 'AA:BB', addressType: 'RANDOM', data: advWith() }])
  t.mock.timers.tick(cfg.BLE_SCAN_CONNECT_SETTLE_MS)
  m.dev.onBLEConnectionStateChange(2)
  m.mtuOpts.success()
  m.svcOpts.success(V2_SERVICES)
  m.notifyOpts.success()
  m.writeOpts.success()
  m.dev.onBLECharacteristicChange({ characteristicUuid: DATA, characteristicValue: new Uint8Array([0x11, 2, 247, 0]).buffer })
  for (let i = 0; i < 50; i++) { const n = m.writes.length; m.writeOpts.success(); if (m.writes.length === n) break }
  const before = logWrites(m).length
  L.log('ev hide', 'keep_ble=1')
  L.flush()
  assert.strictEqual(logWrites(m).length, before + 1)
  assert.ok(td(logWrites(m)[before].b.slice(2)).includes('ev hide'))
  tr.stop()
})
