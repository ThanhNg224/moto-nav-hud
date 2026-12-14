// Hub BLE dùng chung cấp App: giữ kết nối BLE sống xuyên suốt khi chuyển trang (HUD / Map / Settings).
var cfg = require('./config.js')
var ble = require('./transport-ble.js')
var ic = require('./transport-interconnect.js')

function createHub(deps) {
  var bleMod = (deps && deps.ble) || ble
  var icMod = (deps && deps.ic) || ic
  var mem = (deps && deps.memory) || {}
  var transports = []
  var bleTr = null
  var running = false
  var listener = null
  var state = { statusA: '', statusC: '', diagC: '', connPhase: 'SEARCHING' }

  function emit(fnName, arg1, arg2) {
    if (!listener || typeof listener[fnName] !== 'function') return undefined
    return listener[fnName](arg1, arg2)
  }

  function mk(mod, tag) {
    return mod.create({
      onMessage: function (str) { return !!emit('onMessage', str, tag) },
      onFrame: function (kind, payload) { emit('onFrame', kind, payload) },
      onStatus: function (s) {
        if (tag === 'A') state.statusA = s
        else state.statusC = s
        emit('onStatus', s, tag)
      },
      onDiag: function (d) {
        if (tag === 'C') state.diagC = d
        emit('onDiag', d, tag)
      },
      onPhase: function (p, code) {
        if (tag === 'C') state.connPhase = p
        emit('onPhase', p, code)
      },
      onLost: function () { emit('onLost', tag) }
    }, undefined, mem)
  }

  function ensureStarted() {
    if (running) return
    running = true
    state.statusA = ''
    state.statusC = ''
    state.diagC = ''
    state.connPhase = 'SEARCHING'
    bleTr = mk(bleMod, 'C')
    transports = cfg.ENABLE_INTERCONNECT ? [mk(icMod, 'A'), bleTr] : [bleTr]
    for (var i = 0; i < transports.length; i++) {
      try { transports[i].start() } catch (e) { emit('onStartError', e) }
    }
  }

  function stop() {
    if (!running && !transports.length) return
    running = false
    for (var i = 0; i < transports.length; i++) {
      try { transports[i].stop() } catch (e) {}
    }
    transports = []
    bleTr = null
  }

  function restart() {
    stop()
    ensureStarted()
  }

  function attach(l) {
    listener = l || null
    ensureStarted()
  }

  function detach(l) {
    if (!l || listener === l) listener = null
  }

  function sendCommand(cmd, arg) {
    return !!(bleTr && typeof bleTr.sendCommand === 'function' && bleTr.sendCommand(cmd, arg))
  }

  function isRunning() { return running }
  function getState() { return { statusA: state.statusA, statusC: state.statusC, diagC: state.diagC, connPhase: state.connPhase, running: running } }

  return {
    ensureStarted: ensureStarted,
    stop: stop,
    restart: restart,
    attach: attach,
    detach: detach,
    sendCommand: sendCommand,
    isRunning: isRunning,
    getState: getState
  }
}

var shared = createHub()

module.exports = {
  createHub: createHub,
  ensureStarted: shared.ensureStarted,
  stop: shared.stop,
  restart: shared.restart,
  attach: shared.attach,
  detach: shared.detach,
  sendCommand: shared.sendCommand,
  isRunning: shared.isRunning,
  getState: shared.getState
}
