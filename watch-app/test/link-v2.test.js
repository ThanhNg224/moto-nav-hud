// BLE link v2 (docs/protocol.md "BLE link v2"): khung/CRC/ráp chunk/keepalive + luồng transport với API giả.
const test = require('node:test')
const assert = require('node:assert')
const F = require('../src/common/frame.js')
const bleT = require('../src/common/transport-ble.js')
const hud = require('../src/common/hud-logic.js')
const cfg = require('../src/common/config.js')
cfg.DEBUG_LOG = false
cfg.WATCH_LOG = false // các test này khẳng định chuỗi ghi CTRL chính xác; WATCH_LOG có test riêng (watch-log.test.js)

const SVC = '6e4f0001-b5a3-f393-e0a9-e50e24dcca9e'
const NAV = '6e4f0002-b5a3-f393-e0a9-e50e24dcca9e'
const CTRL = '6e4f0003-b5a3-f393-e0a9-e50e24dcca9e'
const DATA = '6e4f0004-b5a3-f393-e0a9-e50e24dcca9e'
const te = (s) => new TextEncoder().encode(s)
const hex = (u) => Buffer.from(u).toString('hex')
// Vector dùng chung với phone JUnit (FrameCodecTest): đổi ở một bên phải đổi bên kia
const VECTOR_JSON = '{"v":1,"z":7,"q":1,"i":1,"a":0,"k":1,"m":3,"x":0,"d":180,"p":"MOTONAV1","s":"Nguyễn Văn Linh"}'

test('crc32: giá trị kiểm chuẩn CRC-32/ISO-HDLC', () => {
  assert.strictEqual(F.crc32(te('123456789')), 0xCBF43926)
  assert.strictEqual(F.crc32(new Uint8Array(0)), 0)
})

test('frame: vector chung với phone (gói 20 byte, 7 chunk, UTF-8 nhiều byte)', () => {
  const b = te(VECTOR_JSON)
  assert.strictEqual(b.length, 97)
  assert.strictEqual(F.crc32(b), 0x9ca216da)
  const p = F.encodeFrame(F.KIND.NAV, 5, b, 20)
  assert.strictEqual(p.length, 8)
  assert.strictEqual(hex(p[0]), '0101056100000007001000da16a29c')
  assert.strictEqual(hex(p[1]), '020500007b2276223a312c227a223a372c227122')
  assert.strictEqual(hex(p[7]), '020506007d')
  for (const x of p) assert.ok(x.length <= 20)
})

test('reassembler: ráp đúng với nhiều kích thước gói; ctrl reply được nhận dạng', () => {
  const b = te(VECTOR_JSON)
  for (const size of [5, 20, 64, 244]) {
    const rs = F.createReassembler()
    const pk = F.encodeFrame(F.KIND.NAV, 9, b, size)
    let r = null
    pk.forEach((x, i) => { r = rs.push(x.buffer); if (i < pk.length - 1) assert.strictEqual(r, null) })
    assert.strictEqual(r.frame.kind, F.KIND.NAV)
    assert.strictEqual(r.frame.frameId, 9)
    assert.strictEqual(hud.utf8Decode(r.frame.payload), VECTOR_JSON)
  }
  const rs = F.createReassembler()
  assert.deepStrictEqual(rs.push(new Uint8Array([0x11, 2, 247, 0])).ctrl, { type: 0x11, version: 2, mtu: 247 })
  assert.deepStrictEqual(rs.push(new Uint8Array([0x13, 42])).ctrl, { type: 0x13, seq: 42 })
})

test('reassembler: CRC sai, META mới bỏ khung dở, chunk lạc/trùng/sai độ dài, META vượt giới hạn', () => {
  const b = te(VECTOR_JSON)
  const rs = F.createReassembler()
  // CRC sai
  const bad = F.encodeFrame(1, 1, b, 20)
  bad[3][6] ^= 0xFF
  let r = null
  for (const x of bad) r = rs.push(x)
  assert.deepStrictEqual(r, { error: 'crc', frameId: 1 })
  // META mới khi khung cũ chưa xong: khung cũ bị bỏ, khung mới ráp được
  const a = F.encodeFrame(1, 2, b, 20)
  const c = F.encodeFrame(1, 3, b, 20)
  rs.push(a[0]); rs.push(a[1])
  for (const x of c) r = rs.push(x)
  assert.strictEqual(r.frame.frameId, 3)
  assert.strictEqual(rs.stats.abandoned, 1)
  // chunk của khung khác, trùng idx, sai độ dài: bỏ, không hỏng khung đang ráp
  const d = F.encodeFrame(1, 4, b, 20)
  rs.push(d[0])
  assert.strictEqual(rs.push(a[2]), null) // frameId 2
  rs.push(d[1])
  assert.strictEqual(rs.push(d[1]), null) // trùng
  assert.strictEqual(rs.push(d[2].subarray(0, 10)), null) // ngắn
  for (let i = 2; i < d.length; i++) r = rs.push(d[i])
  assert.strictEqual(hud.utf8Decode(r.frame.payload), VECTOR_JSON)
  // META quá lớn / không nhất quán
  const big = F.encodeFrame(1, 6, new Uint8Array(F.MAX_FRAME + 1), 244)
  assert.strictEqual(rs.push(big[0]).error, 'meta')
  const inc = F.encodeFrame(1, 7, b, 20)[0]
  inc[7] = 3 // chunkCount sai
  assert.strictEqual(rs.push(inc).error, 'meta')
  assert.strictEqual(rs.push(new Uint8Array([1, 1, 1])).error, 'meta')
})

test('keepalive: chết sau đúng N phản hồi lỡ liên tiếp; ack đúng seq thì reset, ack sai seq bỏ qua', () => {
  const ka = F.createKeepalive(3)
  let r = ka.tick(); assert.strictEqual(r.send, 1)
  assert.ok(ka.ack(1)); assert.strictEqual(ka.misses(), 0)
  r = ka.tick(); assert.strictEqual(r.send, 2)
  r = ka.tick(); assert.strictEqual(r.misses, 1)
  assert.ok(!ka.ack(2)) // ack muộn của seq cũ
  r = ka.tick(); assert.strictEqual(r.misses, 2)
  r = ka.tick(); assert.ok(r.dead)
  const k3 = F.createKeepalive(3)
  for (let i = 0; i < 10; i++) { k3.tick(); k3.alive() } // NAV frame tới đều: không bao giờ dead
  assert.ok(!k3.tick().dead); assert.strictEqual(k3.misses(), 0)
  const k2 = F.createKeepalive(3)
  k2.tick(); k2.tick(); assert.ok(k2.ack(2)); assert.strictEqual(k2.misses(), 0)
  assert.deepStrictEqual([...F.hello()], [0x10, 2])
  assert.deepStrictEqual([...F.keepalive(258)], [0x12, 2])
  assert.deepStrictEqual([...F.ack(300, 1)], [0x14, 44, 1])
})

test('backoff theo nguyên nhân: mất link ngắn, lỗi vừa, Bluetooth tắt dài', () => {
  assert.strictEqual(bleT.backoffFor('retry', null, 0), cfg.BLE_BACKOFF_MS[0])
  assert.strictEqual(bleT.backoffFor('search', null, 99), cfg.BLE_BACKOFF_MS[cfg.BLE_BACKOFF_MS.length - 1])
  assert.strictEqual(bleT.backoffFor('error', 'timeout', 1), cfg.BLE_BACKOFF_ERROR_MS[1])
  assert.strictEqual(bleT.backoffFor('error', '10001', 0), cfg.BLE_BACKOFF_BT_OFF_MS[0])
  assert.ok(cfg.BLE_BACKOFF_BT_OFF_MS[0] > cfg.BLE_BACKOFF_MS[0])
})

test('keepBleOnHide: nav chỉ giữ khi đang dẫn đường thật; always/never', () => {
  assert.strictEqual(hud.keepBleOnHide('nav', true), true)
  assert.strictEqual(hud.keepBleOnHide('nav', false), false)
  assert.strictEqual(hud.keepBleOnHide('nav', false, true), true, 'đang chờ kết nối: giữ BLE')
  assert.strictEqual(hud.keepBleOnHide('never', false, true), false)
  assert.strictEqual(hud.keepBleOnHide('always', false), true)
  assert.strictEqual(hud.keepBleOnHide('never', true), false)
  assert.strictEqual(hud.keepBleOnHide(undefined, true), false)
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
        disconnect() { m.log.push(['dev.disconnect']) }, close() { m.log.push(['dev.close']) }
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
  t.mock.timers.tick(cfg.BLE_SCAN_CONNECT_SETTLE_MS)
  m.dev.onBLEConnectionStateChange(2)
  m.mtuOpts.success()
  m.svcOpts.success(opts && opts.services || V2_SERVICES)
  m.notifyOpts.success()
}

test('v2: MTU 247, notify DATA rồi ghi HELLO; HELLO_ACK -> nhận khung NAV, ghi ACK, keepalive định kỳ', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const m = mock(); const got = []
  const tr = bleT.create({ onMessage: (s) => { got.push(JSON.parse(s).q); return true }, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  toV2(t, m)
  assert.deepStrictEqual(m.log.find((l) => l[0] === 'mtu'), ['mtu', 247])
  assert.deepStrictEqual(m.log.filter((l) => l[0] === 'notify'), [['notify', DATA]])
  assert.deepStrictEqual(m.writes[0], { uuid: CTRL, svc: SVC, b: [0x10, 2] })
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 247, 0]))
  for (const p of frame(1)) rx(m, DATA, p)
  assert.deepStrictEqual(got, [1])
  assert.deepStrictEqual(m.writes[1].b, [0x14, 1, 0])
  m.writeOpts.success()
  // gói NAV v1 trên link v2 bị bỏ qua
  rx(m, NAV, te(JSON.stringify({ q: 99 })))
  assert.deepStrictEqual(got, [1])
  // keepalive sau BLE_KEEPALIVE_MS, có ack thì không bao giờ chết
  for (let i = 1; i <= 5; i++) {
    for (const p of frame(i + 1)) rx(m, DATA, p) // giữ watchdog im lặng
    m.writeOpts.success()
    t.mock.timers.tick(cfg.BLE_KEEPALIVE_MS)
    const w = m.writes[m.writes.length - 1]
    assert.deepStrictEqual(w.b, [0x12, i])
    m.writeOpts.success()
    rx(m, DATA, new Uint8Array([0x13, i]))
  }
  assert.strictEqual(m.log.filter((l) => l[0] === 'connect').length, 1)
  tr.stop()
})

test('v2: lỡ BLE_KEEPALIVE_MISS phản hồi liên tiếp => đóng và nối lại (nối thẳng khi bật BLE_DIRECT_CONNECT)', (t) => {
  cfg.BLE_DIRECT_CONNECT = true
  t.after(() => { cfg.BLE_DIRECT_CONNECT = false })
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const m = mock(); let lost = 0
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost: () => lost++ }, m.api, {})
  tr.start()
  toV2(t, m)
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 23, 0]))
  const feed = () => { for (const p of frame(Date.now() % 200 + 1)) rx(m, DATA, p) }
  feed()
  const scans = m.log.filter((l) => l[0] === 'scan').length
  for (let i = 0; i < cfg.BLE_KEEPALIVE_MISS + 1 && lost === 0; i++) {
    t.mock.timers.tick(cfg.BLE_KEEPALIVE_MS) // im lặng hoàn toàn: keepalive không được trả lời
    if (m.writeOpts) m.writeOpts.success()
  }
  assert.strictEqual(lost, 1)
  t.mock.timers.tick(cfg.BLE_BACKOFF_MS[0])
  const c = m.log.filter((l) => l[0] === 'connect')
  assert.deepStrictEqual(c[c.length - 1], ['connect', 'AA:BB', 'RANDOM'])
  assert.strictEqual(m.log.filter((l) => l[0] === 'scan').length, scans) // không quét
  // nối thẳng thất bại => xóa peer và quét ngay (0 ms)
  m.connectOpts.fail({}, 10012)
  assert.strictEqual(m.log.filter((l) => l[0] === 'scan').length, scans + 1)
  tr.stop()
})

test('v2: NAV vẫn tới dù keepalive không được trả lời => không tự ngắt (bằng chứng còn sống)', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const m = mock(); let lost = 0
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost: () => lost++ }, m.api, {})
  tr.start()
  toV2(t, m)
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 23, 0]))
  for (let i = 0; i < cfg.BLE_KEEPALIVE_MISS * 3; i++) {
    for (const p of frame(i % 200 + 1)) rx(m, DATA, p)
    t.mock.timers.tick(cfg.BLE_KEEPALIVE_MS)
    if (m.writeOpts) m.writeOpts.success()
  }
  assert.strictEqual(lost, 0)
  tr.stop()
})

test('v2: không có HELLO_ACK => lùi về v1 trên cùng kết nối (notify NAV); ghi HELLO lỗi cũng lùi ngay', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  let m = mock(); const got = []
  let tr = bleT.create({ onMessage: (s) => { got.push(JSON.parse(s).q); return true }, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  toV2(t, m)
  t.mock.timers.tick(cfg.BLE_HELLO_TIMEOUT_MS)
  assert.deepStrictEqual(m.log.filter((l) => l[0] === 'notify').map((l) => l[1]), [DATA, NAV])
  m.notifyOpts.success()
  rx(m, NAV, te(JSON.stringify({ q: 3 })))
  for (const p of frame(4)) rx(m, DATA, p) // DATA bị bỏ sau khi lùi
  assert.deepStrictEqual(got, [3])
  rx(m, DATA, new Uint8Array([0x11, 2, 23, 0])) // ack muộn không đổi gì
  t.mock.timers.tick(cfg.BLE_KEEPALIVE_MS)
  assert.ok(!m.writes.some((w) => w.b[0] === 0x12))
  tr.stop()

  m = mock()
  tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  toV2(t, m)
  m.writeOpts.fail({}, 10008)
  assert.deepStrictEqual(m.log.filter((l) => l[0] === 'notify').map((l) => l[1]), [DATA, NAV])
  tr.stop()
})

test('v1 compat: phone cũ chỉ có NAV => notify NAV, không ghi gì; cfg.BLE_V2=false cũng dùng v1', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  for (const [services, v2] of [[[{ serviceUuid: SVC, characteristics: [{ characteristicUuid: NAV }] }], true], [V2_SERVICES, false]]) {
    cfg.BLE_V2 = v2
    const m = mock(); const got = []
    const tr = bleT.create({ onMessage: (s) => { got.push(s); return true }, onStatus() {}, onLost() {} }, m.api)
    tr.start()
    toV2(t, m, { services })
    assert.deepStrictEqual(m.log.filter((l) => l[0] === 'notify').map((l) => l[1]), [NAV])
    rx(m, NAV, te('{"q":1}'))
    assert.strictEqual(got.length, 1)
    t.mock.timers.tick(cfg.BLE_KEEPALIVE_MS)
    assert.strictEqual(m.writes.length, 0)
    tr.stop()
  }
  cfg.BLE_V2 = true
})

test('MTU: callback không về thì sau BLE_MTU_WAIT_MS vẫn khám phá service (một lần)', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const m = mock()
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  m.onFound([{ deviceId: 'AA:BB', data: advWith() }])
  t.mock.timers.tick(cfg.BLE_SCAN_CONNECT_SETTLE_MS)
  m.dev.onBLEConnectionStateChange(2)
  t.mock.timers.tick(cfg.BLE_MTU_WAIT_MS - 1)
  assert.ok(!m.log.some((l) => l[0] === 'services'))
  t.mock.timers.tick(1)
  assert.strictEqual(m.log.filter((l) => l[0] === 'services').length, 1)
  m.mtuOpts.success()
  assert.strictEqual(m.log.filter((l) => l[0] === 'services').length, 1)
  tr.stop()
})

test('v2: khung CRC sai không lên HUD và được ACK status=1', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const m = mock(); const got = []
  const tr = bleT.create({ onMessage: (s) => { got.push(s); return true }, onStatus() {}, onLost() {} }, m.api)
  tr.start()
  toV2(t, m)
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 185, 0]))
  const p = frame(7)
  p[1][5] ^= 1
  for (const x of p) rx(m, DATA, x)
  assert.strictEqual(got.length, 0)
  assert.deepStrictEqual(m.writes[m.writes.length - 1].b, [0x14, 7, 1])
  tr.stop()
})

test('nối thẳng thành công rồi rớt lần nữa => vẫn nối thẳng (khi bật BLE_DIRECT_CONNECT)', (t) => {
  cfg.BLE_DIRECT_CONNECT = true
  t.after(() => { cfg.BLE_DIRECT_CONNECT = false })
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const m = mock(); const mem = {}
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api, mem)
  tr.start()
  toV2(t, m)
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 23, 0]))
  for (const p of frame(1)) rx(m, DATA, p)
  assert.deepStrictEqual(mem.peer, { id: 'AA:BB', addressType: 'RANDOM' })
  const scans = m.log.filter((l) => l[0] === 'scan').length
  for (let round = 0; round < 2; round++) {
    m.dev.onBLEConnectionStateChange(0)
    t.mock.timers.tick(cfg.BLE_BACKOFF_MS[0])
    assert.deepStrictEqual(m.log[m.log.length - 1], ['connect', 'AA:BB', 'RANDOM'])
    m.dev.onBLEConnectionStateChange(2)
    m.mtuOpts.success()
    m.svcOpts.success(V2_SERVICES)
    m.notifyOpts.success()
    m.writeOpts.success()
    rx(m, DATA, new Uint8Array([0x11, 2, 23, 0]))
    for (const p of frame(round + 2)) rx(m, DATA, p)
  }
  assert.strictEqual(m.log.filter((l) => l[0] === 'scan').length, scans)
  tr.stop()
})

test('cold start: peer đã lưu được nạp => nối thẳng trước (khi bật BLE_DIRECT_CONNECT); thất bại => xóa peer và quét ngay (0 ms)', (t) => {
  cfg.BLE_DIRECT_CONNECT = true
  t.after(() => { cfg.BLE_DIRECT_CONNECT = false })
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const kv = { peer: JSON.stringify({ id: 'AA:BB', addressType: 'RANDOM' }) }
  const sets = []
  const store = {
    get(o) { o.success(kv[o.key] || o.default); o.complete() },
    set(o) { kv[o.key] = o.value; sets.push(o.key) }
  }
  const m = mock(); const mem = {}
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api, mem, store)
  tr.start()
  assert.deepStrictEqual(mem.peer, { id: 'AA:BB', addressType: 'RANDOM' })
  assert.deepStrictEqual(m.log[m.log.length - 1], ['connect', 'AA:BB', 'RANDOM'])
  assert.strictEqual(m.log.filter((l) => l[0] === 'scan').length, 0)
  t.mock.timers.tick(cfg.BLE_DIRECT_CONNECT_MS)
  assert.strictEqual(mem.peer, null)
  assert.strictEqual(kv.peer, '')
  assert.strictEqual(m.log.filter((l) => l[0] === 'scan').length, 1)
  toV2(t, m)
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 23, 0]))
  for (const p of frame(1)) rx(m, DATA, p)
  assert.deepStrictEqual(sets, ['peer', 'peer'])
  assert.deepStrictEqual(JSON.parse(kv.peer), { id: 'AA:BB', addressType: 'RANDOM' })
  tr.stop()
})

test('nối thẳng: getServices chậm ~4.5 s vẫn thành công, không quét', (t) => {
  cfg.BLE_DIRECT_CONNECT = true
  t.after(() => { cfg.BLE_DIRECT_CONNECT = false })
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const kv = { peer: JSON.stringify({ id: 'AA:BB', addressType: 'RANDOM' }) }
  const store = { get(o) { o.success(kv[o.key] || o.default); o.complete() }, set() {} }
  const m = mock(); const mem = {}
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api, mem, store)
  tr.start()
  t.mock.timers.tick(200)
  m.dev.onBLEConnectionStateChange(2)
  m.mtuOpts.success()
  t.mock.timers.tick(3000) // getServices chậm; trong hạn BLE_CONNECT_TIMEOUT_MS tính từ lúc nối
  m.svcOpts.success(V2_SERVICES)
  t.mock.timers.tick(1000)
  m.notifyOpts.success()
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 23, 0]))
  for (const p of frame(1)) rx(m, DATA, p)
  assert.strictEqual(m.log.filter((l) => l[0] === 'scan').length, 0)
  assert.strictEqual(m.log.filter((l) => l[0] === 'dev.close').length, 0)
  tr.stop()
})

test('nối thẳng quá hạn: disconnect + close thiết bị TRƯỚC khi quét ngay (0 ms)', (t) => {
  cfg.BLE_DIRECT_CONNECT = true
  t.after(() => { cfg.BLE_DIRECT_CONNECT = false })
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const kv = { peer: JSON.stringify({ id: 'AA:BB', addressType: 'RANDOM' }) }
  const store = { get(o) { o.success(kv[o.key] || o.default); o.complete() }, set() {} }
  const m = mock()
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api, {}, store)
  tr.start()
  t.mock.timers.tick(cfg.BLE_DIRECT_CONNECT_MS)
  const names = m.log.map((l) => l[0])
  assert.ok(names.indexOf('dev.disconnect') > names.indexOf('connect'))
  assert.ok(names.indexOf('dev.close') > names.indexOf('dev.disconnect'))
  assert.ok(names.indexOf('scan') > names.indexOf('dev.close'))
  tr.stop()
})

test('v2.1: nhận khung 16 KB (KIND.VECTOR/IMAGE) qua onFrame và gửi COMMAND qua sendCommand', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const m = mock(); const frames = []
  const tr = bleT.create({
    onMessage: () => true,
    onFrame: (kind, payload) => frames.push({ kind, len: payload.length }),
    onStatus() {}, onLost() {}
  }, m.api)
  tr.start()
  toV2(t, m)
  m.writeOpts.success()
  rx(m, DATA, new Uint8Array([0x11, 2, 247, 0]))
  const big = new Uint8Array(12000)
  for (let i = 0; i < big.length; i++) big[i] = i & 0xFF
  for (const p of F.encodeFrame(F.KIND.VECTOR, 15, big, 244)) rx(m, DATA, p)
  assert.deepStrictEqual(frames, [{ kind: F.KIND.VECTOR, len: 12000 }])
  assert.strictEqual(tr.sendCommand(1, 1), true)
  m.writeOpts.success() // flush ACK
  assert.deepStrictEqual(m.writes[m.writes.length - 1].b, [0x15, 1, 1])
  tr.stop()
})

test('mặc định BLE_DIRECT_CONNECT=false: cold start có peer vẫn quét ngay, không nối thẳng', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const kv = { peer: JSON.stringify({ id: 'AA:BB', addressType: 'RANDOM' }) }
  const store = { get(o) { o.success(kv[o.key] || o.default); o.complete() }, set() {} }
  const m = mock()
  const tr = bleT.create({ onMessage: () => true, onStatus() {}, onLost() {} }, m.api, {}, store)
  tr.start()
  assert.strictEqual(m.log.filter((l) => l[0] === 'scan').length, 1)
  assert.strictEqual(m.log.filter((l) => l[0] === 'connect').length, 0)
  tr.stop()
})
