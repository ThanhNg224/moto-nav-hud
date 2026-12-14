const test = require('node:test')
const assert = require('node:assert')
const bleT = require('../src/common/transport-ble.js')
const cfg = require('../src/common/config.js')
const L = require('../src/common/log.js')
cfg.DEBUG_LOG = false

const SVC = '6e4f0001-b5a3-f393-e0a9-e50e24dcca9e'
const u = SVC.replace(/-/g, '').match(/../g).reverse().map((h) => parseInt(h, 16))
const ad = (...b) => new Uint8Array(b).buffer
const NAME = ad(5, 9, 0x41, 0x42, 0x43, 0x44)               // name only
const U16 = ad(2, 1, 6, 3, 3, 0x0f, 0x18)                   // flags + 16-bit list
const MFR = ad(4, 0xff, 1, 2, 3)                            // manufacturer only
const MATCH = new Uint8Array([2, 1, 6, 17, 7, ...u]).buffer

test('classifyAdv: noadv / nameonly / uuid16 / other', () => {
  assert.strictEqual(bleT.classifyAdv(undefined), 'noadv')
  assert.strictEqual(bleT.classifyAdv(ad()), 'noadv')
  assert.strictEqual(bleT.classifyAdv(NAME), 'nameonly')
  assert.strictEqual(bleT.classifyAdv(U16), 'uuid16')
  assert.strictEqual(bleT.classifyAdv(MFR), 'other')
  assert.strictEqual(bleT.classifyAdv(ad(2, 1, 6, 17, 7, ...new Array(16).fill(1))), 'other') // other 128-bit UUID
})

test('tally: histogram, strong, top-2 types only, lines <= 100 ASCII', () => {
  const h = bleT.newTally()
  bleT.tally(h, { rssi: -90, data: NAME })
  bleT.tally(h, { rssi: -60, data: U16 })
  bleT.tally(h, { rssi: -70, data: MFR })
  bleT.tally(h, { rssi: -50 })
  const lines = bleT.tallyLines(2, 64, h, true)
  assert.strictEqual(lines[0], 'scan w=2 seen=64 na=1 nm=1 u16=1 ot=1 st=3')
  assert.strictEqual(lines.length, 3)
  assert.strictEqual(lines[1], 'scan top w=2 n=1 len=0 types=-')
  assert.strictEqual(lines[2], 'scan top w=2 n=2 len=7 types=01,03')
  assert.strictEqual(bleT.tallyLines(3, 64, h, false).length, 1)
  assert.ok(bleT.tallyLines(9999, 9999, { noadv: 9999, nameonly: 9999, uuid16: 9999, other: 9999, strong: 9999, top: [] }, true)[0].length + 12 <= 100)
  for (const l of lines) assert.ok(l.length <= 100 && /^[\x20-\x7e]+$/.test(l))
})

function mockBle() {
  const m = { scans: 0, closed: 0 }
  m.api = {
    createScanner() {
      return {
        subscribeBLEDeviceFind(o) { m.onFound = o.callback; return 1 },
        startBLEScan() { m.scans++ },
        stopBLEScan() {}, unsubscribeBLEDeviceFind() {}, close() { m.closed++ }
      }
    },
    createGattClientDevice() { return { connect() {}, disconnect() {}, close() {} } }
  }
  return m
}

test('scan window: deadline logs one histogram, restarts after BLE_SCAN_SLEEP_MS (300)', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'] })
  assert.strictEqual(cfg.BLE_SCAN_SLEEP_MS, 300)
  const wl = cfg.WATCH_LOG; cfg.WATCH_LOG = true
  try {
  while (L.take(100000) != null) {}
  const m = mockBle()
  const tr = bleT.create({ onMessage: () => false, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  m.onFound([{ deviceId: 'A', rssi: -60, data: NAME }, { deviceId: 'B', rssi: -80, data: MFR }])
  t.mock.timers.tick(cfg.BLE_SCAN_BURST_MS)
  const out = (L.take(100000) || '').split('\n').map((l) => l.replace(/^-?\d+ /, ''))
  assert.strictEqual(out.filter((l) => l.startsWith('scan w=')).length, 1)
  assert.ok(out.includes('scan w=1 seen=2 na=0 nm=1 u16=0 ot=1 st=1'))
  assert.strictEqual(out.filter((l) => l.startsWith('scan top')).length, 2)
  assert.strictEqual(m.scans, 1)
  t.mock.timers.tick(cfg.BLE_SCAN_SLEEP_MS - 1)
  assert.strictEqual(m.scans, 1)
  t.mock.timers.tick(1)
  assert.strictEqual(m.scans, 2) // new scanner, fresh window
  // a matching window logs no histogram
  m.onFound([{ deviceId: 'C', rssi: -50, data: MATCH }])
  t.mock.timers.tick(cfg.BLE_SCAN_CONNECT_SETTLE_MS)
  assert.ok(!(L.take(100000) || '').includes('scan w='))
  tr.stop()
  } finally { cfg.WATCH_LOG = wl }
})

test('scan log volume: 60 s unmatched search adds <= 20 lines; top deduped by deviceId', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'] })
  const wl = cfg.WATCH_LOG; cfg.WATCH_LOG = true
  try {
    while (L.take(100000) != null) {}
    const m = mockBle()
    const tr = bleT.create({ onMessage: () => false, onStatus() {}, onLost() {} }, m.api)
    tr.start()
    for (let ms = 0; ms < 60000; ms += 100) {
      if (ms === 0) m.onFound([{ deviceId: 'A', rssi: -60, data: MFR }, { deviceId: 'A', rssi: -50, data: MFR }, { deviceId: 'B', rssi: -80, data: NAME }])
      t.mock.timers.tick(100)
    }
    const out = (L.take(100000) || '').split('\n')
    assert.ok(out.length <= 20, 'lines=' + out.length)
    assert.strictEqual(out.filter((l) => / scan top w=1 /.test(l)).length, 2) // A (deduped) + B
    tr.stop()
  } finally { cfg.WATCH_LOG = wl }
})
