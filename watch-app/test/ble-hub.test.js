const test = require('node:test')
const assert = require('node:assert')
const { createHub } = require('../src/common/ble-hub.js')
const cfg = require('../src/common/config.js')

test('ble-hub: chuyển trang (detach/attach) giữ kết nối BLE sống, không khởi động lại', () => {
  const oldIc = cfg.ENABLE_INTERCONNECT
  cfg.ENABLE_INTERCONNECT = false
  let starts = 0, stops = 0
  let cbRef = null
  const mockBle = {
    create(cb) {
      cbRef = cb
      return {
        start() { starts++ },
        stop() { stops++ },
        sendCommand(cmd, arg) { return cmd === 1 && arg === 1 }
      }
    }
  }
  const hub = createHub({ ble: mockBle, memory: {} })
  const gotA = [], gotB = []
  const l1 = { onMessage: (s) => { gotA.push(s); return true }, onPhase() {} }
  const l2 = { onMessage: (s) => { gotB.push(s); return true }, onPhase() {} }

  hub.attach(l1)
  assert.strictEqual(starts, 1)
  assert.strictEqual(hub.isRunning(), true)
  cbRef.onPhase('CONNECTED_IDLE')
  cbRef.onMessage('{"q":1}')
  assert.deepStrictEqual(gotA, ['{"q":1}'])

  hub.detach(l1)
  assert.strictEqual(stops, 0)
  assert.strictEqual(hub.isRunning(), true)

  hub.attach(l2)
  assert.strictEqual(starts, 1)
  assert.strictEqual(hub.getState().connPhase, 'CONNECTED_IDLE')
  cbRef.onMessage('{"q":2}')
  assert.deepStrictEqual(gotA, ['{"q":1}'])
  assert.deepStrictEqual(gotB, ['{"q":2}'])
  assert.strictEqual(hub.sendCommand(1, 1), true)

  hub.stop()
  assert.strictEqual(stops, 1)
  assert.strictEqual(hub.isRunning(), false)
  cfg.ENABLE_INTERCONNECT = oldIc
})
