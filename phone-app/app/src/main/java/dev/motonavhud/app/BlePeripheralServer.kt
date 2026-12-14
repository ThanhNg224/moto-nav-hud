package dev.motonavhud.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import dev.motonavhud.core.Cooldown
import dev.motonavhud.core.FrameCodec
import dev.motonavhud.core.LinkScheduler
import dev.motonavhud.core.LinkStats
import dev.motonavhud.core.Transport
import java.util.UUID

/**
 * Phone = BLE peripheral (docs/protocol.md, kênh C, link v1 + v2). NAV (v1) và DATA (v2) chỉ Notify, CTRL chỉ Write.
 * Lịch gửi (một notify đang bay, latest wins, kẹt, keepalive) nằm trong [LinkScheduler]; lớp này chỉ nối GATT/quảng bá.
 * Kẹt hoặc peer v2 im lặng chỉ ngắt riêng peer đó (cancelConnection) và quảng bá lại; không bao giờ dựng lại cả server.
 * Mọi trạng thái nằm dưới [lock]; callback của phiên server đã đóng (generation cũ) bị bỏ qua.
 */
@SuppressLint("MissingPermission")
class BlePeripheralServer(
    private val ctx: Context,
    private val onChange: () -> Unit,
    /** Lỗi cuối cùng của một phiên (đăng ký service/quảng bá): phiên đã được đóng, bên gọi quyết định thử lại.
     *  Int là [currentGeneration] sau khi đóng: bên gọi bỏ qua lỗi cũ nếu từ đó đã start/stop lại. */
    private val onFailure: (Int, String) -> Unit,
) : Transport {

    private val lock = Any()
    private var bleThread: HandlerThread? = null
    private var bleHandler: Handler? = null
    private val sched = LinkScheduler()
    private val stats = LinkStats()
    private val devices = HashMap<String, BluetoothDevice>()
    private val connectedAt = HashMap<String, Long>()
    private val upAt = HashMap<String, Long>()
    private val ctrlLogAt = HashMap<String, Long>()
    private var watchLogWindowAt = 0L
    private var watchLogInWindow = 0
    private val firstNotified = HashSet<String>()
    private var lastDownAt = 0L
    private var lastStatsAt = 0L
    private var generation = 0
    private var running = false
    private var gatt: BluetoothGattServer? = null
    private var navChar: BluetoothGattCharacteristic? = null
    private var dataChar: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advCallback: AdvertiseCallback? = null
    private var advSet: AdvertisingSet? = null
    private var advSetCallback: AdvertisingSetCallback? = null
    private var advSetStarting = false
    private var advHardwareEnabled = false
    private var advDisabledByController = false
    private var advertising = false
    private var advPending: Runnable? = null
    private var advResumePending: Runnable? = null
    private var advVerifyPending: Runnable? = null
    private var advEnableReason: String? = null   // chỉ set khi app gọi enableAdvertising; xóa sau callback
    private var advFreshPending: Runnable? = null
    private val advCooldown = Cooldown(ADV_COOLDOWN_MS)
    private var lastAdvReenableAt = 0L
    private var lastAdvFreshRestartAt = 0L
    private var lastAdvHealthCheckAt = 0L
    private var includeName = true
    private var lastWarn: Map<String, Int> = emptyMap()

    private fun ensureBleHandler(): Handler {
        bleHandler?.let { return it }
        val t = HandlerThread("MotoNavBle").apply { start() }
        bleThread = t
        return Handler(t.looper).also { bleHandler = it }
    }

    init {
        NavBus.linkStatsProvider = { synchronized(lock) { stats.summary() } }
    }

    val subscriberCount: Int get() = synchronized(lock) { sched.subscriberCount }
    val currentGeneration: Int get() = synchronized(lock) { generation }
    val isRunning: Boolean get() = synchronized(lock) { running }
    val isAdvertising: Boolean get() = synchronized(lock) { advertising }

    private fun setStatus(gen: Int, text: String) {
        if (gen != generation) return
        NavBus.bleStatus = text
    }

    /** Bỏ mọi khung đang xếp hàng và snapshot subscribe đã lưu (đổi nguồn demo/live). Gói đang bay không thu hồi được. */
    fun invalidatePending() {
        synchronized(lock) { sched.invalidate() }
    }

    private fun markNotifyError(detail: String) {
        NavBus.deliveryError = true
        NavBus.setBle(BleState.NOTIFY_ERROR, "notify lỗi: $detail", detail)
    }

    private fun setState(gen: Int, state: BleState, text: String, detail: String = "") {
        if (gen != generation) return
        if (NavBus.deliveryError && (state == BleState.CONNECTED || state == BleState.ADVERTISING)) {
            NavBus.bleStatus = text // giữ NOTIFY_ERROR tới khi một lần gửi thành công hoặc phiên/peer kết thúc
            return
        }
        NavBus.setBle(state, text, detail)
    }

    /** Lỗi cuối cùng của phiên [gen]: đóng phiên (callback muộn bị bỏ qua) và báo lên bên gọi. Gọi dưới [lock]. */
    private fun fail(gen: Int, reason: String) {
        if (gen != generation) return
        NavBus.logEvent("ble_fail reason=${NavBus.tok(reason)}")
        stopLocked()
        NavBus.bleStatus = reason
        NavBus.subscribers = 0
        onFailure(generation, reason)
    }

    private fun updateWarning() {
        val w = sched.warnings
        if (w == lastWarn) return
        lastWarn = HashMap(w)
        NavBus.warning = if (w.isEmpty()) "" else
            "Payload không vừa MTU của đồng hồ (cho phép ${w.values.min()} byte): không gửi. Tăng MTU phía đồng hồ."
        NavBus.warnCode = if (w.isEmpty()) WarnCode.NONE else WarnCode.MTU_TOO_SMALL
    }

    private fun updateCount() {
        NavBus.subscribers = sched.subscriberCount
        if (NavBus.subscribers == 0) NavBus.deliveryError = false // peer bị ảnh hưởng đã hết
    }

    sealed class StartResult {
        object Ok : StartResult()
        data class Error(val message: String, val recoverable: Boolean, val btOff: Boolean = false) : StartResult()
    }

    /** Trả [StartResult.Ok] nếu chạy được, ngược lại là [StartResult.Error]. Gọi lại sau stop() để dựng lại server. */
    fun start(): StartResult = synchronized(lock) {
        if (running) stopLocked()
        if (Build.VERSION.SDK_INT >= 31) {
            for (p in listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)) {
                if (ContextCompat.checkSelfPermission(ctx, p) != PackageManager.PERMISSION_GRANTED) {
                    return StartResult.Error("thiếu quyền $p", recoverable = false)
                }
            }
        }
        try {
            ensureBleHandler()
            val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter ?: return StartResult.Error("máy không có Bluetooth", recoverable = false)
            if (!adapter.isEnabled) return StartResult.Error("Bluetooth đang tắt", recoverable = true, btOff = true)
            val adv = adapter.bluetoothLeAdvertiser ?: return StartResult.Error("máy không hỗ trợ BLE advertising", recoverable = false)
            val gen = ++generation
            val server = manager.openGattServer(ctx, GattCb(gen)) ?: return StartResult.Error("không mở được GATT server", recoverable = true)

            // Không characteristic nào đọc được: người lạ không đọc được snapshot.
            fun notifyChar(uuid: UUID) = BluetoothGattCharacteristic(uuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
                addDescriptor(BluetoothGattDescriptor(CCCD_UUID, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
            }
            val nav = notifyChar(NAV_UUID)
            val data = notifyChar(DATA_UUID)
            val ctrl = BluetoothGattCharacteristic(
                CTRL_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(nav)
            service.addCharacteristic(ctrl)
            service.addCharacteristic(data)
            gatt = server
            navChar = nav
            dataChar = data
            advertiser = adv
            // Scan response: UUID (18 B) + tên (2 + len) <= 31 => tên <= 11 byte UTF-8; dài hơn thì bỏ tên ngay từ đầu
            includeName = runCatching { (adapter.name?.toByteArray(Charsets.UTF_8)?.size ?: 0) <= 11 }.getOrDefault(true)
            running = true
            NavBus.logEvent("gatt_open gen=$gen")
            if (!server.addService(service)) {
                NavBus.logEvent("gatt_add_rejected gen=$gen")
                stopLocked()
                return StartResult.Error("addService thất bại", recoverable = true)
            }
            StartResult.Ok
        } catch (e: Exception) {
            stopLocked()
            StartResult.Error("lỗi BLE: ${e.javaClass.simpleName}", recoverable = true)
        }
    }

    fun stop(reason: String = "svc_stop", releaseThread: Boolean = false) {
        synchronized(lock) {
            val hadLink = upAt.isNotEmpty()
            upAt.keys.toList().forEach { linkDown(it, reason) }   // log giải thích việc rớt link khi dừng (kèm link_stats)
            if (!hadLink) NavBus.logEvent(stats.summary())
            stopLocked()
            if (releaseThread) {
                bleThread?.quitSafely()
                bleThread = null
                bleHandler = null
            }
        }
        NavBus.subscribers = 0
        onChange()
    }

    private fun cancelAdvRunnablesLocked() {
        val h = bleHandler ?: return
        advPending?.let { h.removeCallbacks(it) }; advPending = null
        advResumePending?.let { h.removeCallbacks(it) }; advResumePending = null
        advVerifyPending?.let { h.removeCallbacks(it) }; advVerifyPending = null
        advFreshPending?.let { h.removeCallbacks(it) }; advFreshPending = null
    }

    private fun stopAdvertisingLocked(reason: String = "stop") {
        if (advertising || advCallback != null || advSet != null || advSetCallback != null) {
            NavBus.logEvent("adv_stop reason=$reason")
        }
        cancelAdvRunnablesLocked()
        runCatching { advCallback?.let { advertiser?.stopAdvertising(it) } }
        runCatching { advSetCallback?.let { advertiser?.stopAdvertisingSet(it) } }
        advCallback = null
        advSet = null
        advSetCallback = null
        advSetStarting = false
        advHardwareEnabled = false
        advDisabledByController = false
        advEnableReason = null
        advertising = false
    }

    private fun stopLocked() {
        running = false
        generation++ // vô hiệu hóa callback muộn của phiên cũ
        stopAdvertisingLocked("session_stop")
        NavBus.deliveryError = false
        runCatching { gatt?.close() }
        advertiser = null
        gatt = null
        navChar = null
        dataChar = null
        sched.reset()
        NavBus.linkProto = ""
        NavBus.linkMtu = 0
        devices.clear()
        connectedAt.clear()
        upAt.clear()
        firstNotified.clear()
        updateWarning()
    }

    override fun send(payload: ByteArray) = send { limit -> if (payload.size <= limit) payload else null }

    override fun send(build: (mtuLimit: Int) -> ByteArray?) {
        synchronized(lock) {
            if (!running) return
            sched.offer(build)
            pump()
        }
    }

    /** Đưa khung bản đồ (KIND_VECTOR / KIND_IMAGE) vào hàng đợi ưu tiên thấp hơn NAV; latest-wins. */
    fun offerMap(kind: Int, payload: ByteArray) {
        synchronized(lock) {
            if (!running) return
            sched.offerMap(kind, payload)
            pump()
        }
    }

    /** Gọi định kỳ (nhịp service): phát hiện notify kẹt và peer v2 im lặng; ghi `link_stats` mỗi phút. */
    fun poll() {
        var changed = false
        synchronized(lock) {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            for (a in sched.poll(now)) {
                changed = true
                when (a) {
                    is LinkScheduler.Action.Released ->
                        NavBus.logEvent("notify_inflight_expired addr=${NavLog.addr(a.peer)} ms=${a.ms} peer_gone=true")
                    is LinkScheduler.Action.Stall -> {
                        stats.stalls++
                        NavBus.logEvent("notify_inflight_timeout addr=${NavLog.addr(a.peer)} ms=${a.ms} stalls=${a.stalls}")
                    }
                    is LinkScheduler.Action.Drop -> dropPeer(a.peer, a.reason, a.ms)
                }
            }
            if (now - lastStatsAt >= STATS_INTERVAL_MS) {
                lastStatsAt = now
                val (gap, silent) = sched.takeCtrlGaps(now)
                NavBus.logEvent("${stats.summary()} ctrl_gap_max_ms=$gap ctrl_silent_ms=$silent")
            }
            if (now - lastAdvHealthCheckAt >= IDLE_ADV_HEALTH_CHECK_MS) {
                lastAdvHealthCheckAt = now
                if (!advHardwareEnabled && !advSetStarting && advPending == null) {
                    ensureAdvertisingEnabled(generation, reason = "health")
                }
            }
            if (changed) {
                updateCount()
                pump()
            }
        }
        if (changed) onChange()
    }

    /** Ngắt riêng một peer (kẹt/im lặng): cancelConnection + quảng bá lại. Gọi dưới [lock]; peer đã gỡ khỏi lịch. */
    private fun dropPeer(id: String, reason: String, ms: Long) {
        if (reason == "keepalive") {
            stats.keepaliveDrops++
            NavBus.logEvent("keepalive_miss addr=${NavLog.addr(id)} silent_ms=$ms")
        } else if (reason == "no_subscribe") {
            NavBus.logEvent("peer_drop addr=${NavLog.addr(id)} reason=no_subscribe ms=$ms")
        } else {
            stats.stallDrops++
        }
        linkDown(id, reason)
        NavBus.lastDisconnect = "drop:$reason"
        val dev = devices.remove(id)
        connectedAt.remove(id)
        firstNotified.remove(id)
        runCatching { dev?.let { gatt?.cancelConnection(it) } }
        if (sched.subscriberCount == 0) {
            syncAdvertisingStateLocked(generation)
        }
        restartAdvertising(generation, "peer_$reason")
    }

    private fun linkUp(id: String, proto: String) {
        if (upAt.containsKey(id)) return
        val now = SystemClock.elapsedRealtime()
        upAt[id] = now
        stats.linkUps++
        NavBus.linkProto = "v2"
        val reconnect = if (lastDownAt > 0L) now - lastDownAt else -1L
        if (reconnect >= 0) stats.reconnect(reconnect)
        lastDownAt = 0L
        NavBus.logEvent("link_up addr=${NavLog.addr(id)} proto=$proto reconnect_ms=$reconnect")
    }

    private fun linkDown(id: String, reason: String) {
        NavBus.linkProto = ""
        ctrlLogAt.remove(id)
        val up = upAt.remove(id) ?: return
        val now = SystemClock.elapsedRealtime()
        lastDownAt = now
        NavBus.logEvent("link_down addr=${NavLog.addr(id)} reason=$reason up_ms=${now - up}")
        NavBus.logEvent(stats.summary())
    }

    /** Gửi gói kế tiếp nếu slot toàn server đang rảnh. Gọi dưới [lock]. */
    private fun pump() {
        while (true) {
            val out = sched.next(SystemClock.elapsedRealtime()) ?: break
            val dev = devices[out.peer]
            val ch = if (out.channel == LinkScheduler.Channel.DATA) dataChar else navChar
            if (dev != null && ch != null && notify(dev, ch, out.bytes)) {
                if (firstNotified.add(out.peer)) {
                    val since = connectedAt[out.peer]?.let { SystemClock.elapsedRealtime() - it } ?: -1L
                    NavBus.logEvent("first_notify_sent addr=${NavLog.addr(out.peer)} since_connect_ms=$since")
                }
                break
            }
            stats.rejected++
            sched.rejected(out.peer)
        }
        updateWarning()
    }

    private fun notify(device: BluetoothDevice, ch: BluetoothGattCharacteristic, payload: ByteArray): Boolean {
        val g = gatt ?: return false
        return try {
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.notifyCharacteristicChanged(device, ch, false, payload) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.value = payload
                @Suppress("DEPRECATION")
                g.notifyCharacteristicChanged(device, ch, false)
            }
            if (!ok) {
                NavBus.logEvent("notify_rejected addr=${NavLog.addr(device.address)}")
                markNotifyError("rejected")
            }
            ok
        } catch (e: Exception) {
            NavBus.logEvent("notify_rejected addr=${NavLog.addr(device.address)} err=${e.javaClass.simpleName}")
            markNotifyError(e.javaClass.simpleName)
            false
        }
    }

    // Luôn quảng bá nhanh (LOW_LATENCY/HIGH) khi chưa có đồng hồ subscribe: đồng hồ mở muộn vẫn thấy ngay.
    // Hai lần bắt đầu cách nhau tối thiểu ADV_COOLDOWN_MS (lần sau được hẹn lại, không bị bỏ).
    private fun fastAdvParams(): AdvertisingSetParameters = AdvertisingSetParameters.Builder()
        .setLegacyMode(true)
        .setConnectable(true)
        .setScannable(true)
        .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
        .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
        .build()

    private fun syncAdvertisingStateLocked(gen: Int) {
        if (gen == generation && running && sched.subscriberCount == 0 && (advHardwareEnabled || advertising)) {
            setState(gen, BleState.ADVERTISING, "đang tìm đồng hồ" + if (includeName) "" else " (không kèm tên)")
        }
    }

    private fun startAdvertising(gen: Int) {
        val adv = advertiser ?: return
        if (advSetStarting || advSet != null || advCallback != null || advPending != null || gen != generation) return
        val now = SystemClock.elapsedRealtime()
        val wait = advCooldown.waitMs(now)
        if (wait > 0) {
            val r = Runnable {
                synchronized(lock) {
                    advPending = null
                    if (running && gen == generation) startAdvertising(gen)
                }
                onChange()
            }
            advPending = r
            ensureBleHandler().postDelayed(r, wait)
            return
        }
        advCooldown.mark(now)
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val scan = scanResponseData()
        val params = fastAdvParams()
        val cb = AdvSetCb(gen)
        advSetCallback = cb
        advSetStarting = true
        NavBus.logEvent("adv_set_start mode=fast tx=high name=$includeName")
        try {
            adv.startAdvertisingSet(params, data, scan, null, null, cb, ensureBleHandler())
        } catch (e: Exception) {
            advSetStarting = false
            advSetCallback = null
            if (e is IllegalArgumentException && includeName) {
                // Tham số legacy + scan response quá lớn: stack ném IllegalArgumentException thay vì callback DATA_TOO_LARGE
                NavBus.logEvent("adv_set_retry_no_name")
                includeName = false
                advCooldown.reset()
                startAdvertising(gen) // includeName=false nên lần sau không còn nhánh này: không lặp
                return
            }
            NavBus.logEvent("adv_set_fallback err=${e.javaClass.simpleName}")
            startLegacyAdvertising(gen)
        }
    }

    /**
     * Scan response: UUID 128-bit (2 + 16 = 18 byte) + tên (2 + len) <= 31 => tên tối đa 11 ký tự. Đồng hồ có thể chỉ thấy
     * gói scan response của một thiết bị, nên UUID có ở cả hai gói. includeName được tính trước từ tên adapter; nếu vẫn quá
     * lớn thì với tham số legacy [startAdvertisingSet] ném IllegalArgumentException (các stack khác trả DATA_TOO_LARGE qua
     * callback) -> includeName=false rồi thử lại AdvertisingSet; scan response chỉ còn UUID (18 byte), luôn hợp lệ.
     */
    private fun scanResponseData(): AdvertiseData =
        AdvertiseData.Builder().setIncludeDeviceName(includeName).addServiceUuid(ParcelUuid(SERVICE_UUID)).build()

    private fun startLegacyAdvertising(gen: Int) {
        val adv = advertiser ?: return
        if (advertising || advCallback != null || gen != generation) return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Gói chính: cờ (3) + UUID 128-bit (18) <= 31. Tên Bluetooth hệ thống (không đặt được tùy ý) chỉ ở scan response.
        val data = AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val scan = scanResponseData()
        val cb = AdvCb(gen)
        advCallback = cb
        NavBus.logEvent("adv_start mode=fast tx=high name=$includeName")
        try {
            adv.startAdvertising(settings, data, scan, cb)
        } catch (e: Exception) {
            advCallback = null
            fail(gen, "quảng bá lỗi: ${e.javaClass.simpleName}")
        }
    }

    /** Đảm bảo AdvertisingSet đang bật trên phần cứng; gọi dưới [lock]. */
    private fun ensureAdvertisingEnabled(gen: Int, force: Boolean = false, reason: String = "restart") {
        if (!running || gen != generation) return
        val set = advSet
        if (set == null) {
            if (advCallback == null && !advSetStarting && advPending == null && advFreshPending == null) {
                startAdvertising(gen)
            }
            return
        }
        if (!force && advHardwareEnabled && !advDisabledByController) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastAdvReenableAt > 0L && now - lastAdvReenableAt < MIN_ADV_REENABLE_COOLDOWN_MS) return
        lastAdvReenableAt = now
        advEnableReason = reason
        NavBus.logEvent("adv_enable reason=$reason")
        val h = ensureBleHandler()
        advVerifyPending?.let { h.removeCallbacks(it) }; advVerifyPending = null
        try {
            set.enableAdvertising(true, 0, 0)
            val verify = Runnable {
                synchronized(lock) {
                    advVerifyPending = null
                    if (running && gen == generation && advSet === set && !advHardwareEnabled) {
                        restartAdvertisingSetFreshLocked(gen, "verify_timeout")
                    }
                }
            }
            advVerifyPending = verify
            h.postDelayed(verify, ADV_ENABLE_VERIFY_MS)
        } catch (e: Exception) {
            advEnableReason = null
            NavBus.logEvent("adv_reenable_err err=${e.javaClass.simpleName}")
            restartAdvertisingSetFreshLocked(gen, "reenable_err")
        }
    }

    /** Dựng lại AdvertisingSet từ đầu (có cooldown + settle 150 ms). Gọi dưới [lock]. */
    private fun restartAdvertisingSetFreshLocked(gen: Int, reason: String) {
        if (!running || gen != generation) return
        if (advFreshPending != null || advSetStarting) return
        val now = SystemClock.elapsedRealtime()
        if (lastAdvFreshRestartAt > 0L && now - lastAdvFreshRestartAt < MIN_ADV_FRESH_RESTART_COOLDOWN_MS) return
        lastAdvFreshRestartAt = now
        NavBus.logEvent("adv_fresh_restart reason=$reason")
        stopAdvertisingLocked("fresh_$reason")
        val r = Runnable {
            synchronized(lock) {
                advFreshPending = null
                if (running && gen == generation) startAdvertising(gen)
            }
            onChange()
        }
        advFreshPending = r
        ensureBleHandler().postDelayed(r, ADV_FRESH_RESTART_SETTLE_MS)
    }

    private fun schedulePostSubscribeAdvResumeLocked(gen: Int) {
        val h = ensureBleHandler()
        advResumePending?.let { h.removeCallbacks(it) }
        val r = Runnable {
            synchronized(lock) {
                advResumePending = null
                if (running && gen == generation && advSet != null) {
                    ensureAdvertisingEnabled(gen, force = true, reason = "resume")
                }
            }
            onChange()
        }
        advResumePending = r
        h.postDelayed(r, POST_SUBSCRIBE_ADV_RESUME_DELAY_MS)
    }

    private fun restartAdvertising(gen: Int, reason: String = "restart") {
        if (!running || gen != generation) return
        if (advSet != null) {
            ensureAdvertisingEnabled(gen, force = true, reason = "restart")
            return
        }
        if (advSetStarting || advFreshPending != null) return
        if (sched.subscriberCount > 0 && advCallback != null) return
        stopAdvertisingLocked(reason)
        startAdvertising(gen)
    }

    private inner class AdvSetCb(private val gen: Int) : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(advertisingSet: AdvertisingSet?, txPower: Int, status: Int) {
            synchronized(lock) {
                if (gen != generation || this !== advSetCallback) return
                advSetStarting = false
                if (status == ADVERTISE_SUCCESS && advertisingSet != null) {
                    advSet = advertisingSet
                    advHardwareEnabled = true
                    advDisabledByController = false
                    advertising = true
                    lastAdvHealthCheckAt = SystemClock.elapsedRealtime()
                    NavBus.logEvent("adv_set_started tx=$txPower")
                    if (sched.subscriberCount == 0) {
                        setState(gen, BleState.ADVERTISING, "đang tìm đồng hồ" + if (includeName) "" else " (không kèm tên)")
                    }
                } else if (status == ADVERTISE_FAILED_DATA_TOO_LARGE && includeName) {
                    NavBus.logEvent("adv_set_failed code=$status retry_no_name=true")
                    includeName = false
                    advSetCallback = null
                    advCooldown.reset()
                    startAdvertising(gen)
                    return
                } else if (status == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
                    NavBus.logEvent("adv_set_unsupported fallback=legacy")
                    advSetCallback = null
                    startLegacyAdvertising(gen)
                    return
                } else {
                    NavBus.logEvent("adv_set_failed code=$status")
                    advSetCallback = null
                    // Đang có đồng hồ nối: không đóng GATT server, để health check thử lại
                    if (sched.subscriberCount == 0) fail(gen, "quảng bá lỗi (mã $status)")
                }
            }
            onChange()
        }

        override fun onAdvertisingEnabled(advertisingSet: AdvertisingSet?, enabled: Boolean, status: Int) {
            synchronized(lock) {
                if (gen != generation || advertisingSet !== advSet) return
                val on = enabled && status == ADVERTISE_SUCCESS
                val enableReason = advEnableReason ?: "stack"
                if (enabled) advEnableReason = null
                advHardwareEnabled = on
                advertising = on
                if (!on) {
                    advDisabledByController = true
                    NavBus.logEvent("adv_set_disabled status=$status")
                } else {
                    advDisabledByController = false
                    advVerifyPending?.let { bleHandler?.removeCallbacks(it) }; advVerifyPending = null
                    NavBus.logEvent("adv_set_enabled status=$status reason=$enableReason")
                    syncAdvertisingStateLocked(gen)
                }
            }
            onChange()
        }

        override fun onAdvertisingSetStopped(advertisingSet: AdvertisingSet?) {
            synchronized(lock) {
                if (gen != generation || advertisingSet !== advSet) return
                NavBus.logEvent("adv_set_stopped")
                advSet = null
                advSetCallback = null
                advHardwareEnabled = false
                advertising = false
            }
            onChange()
        }
    }

    private inner class AdvCb(private val gen: Int) : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            synchronized(lock) {
                if (gen != generation || this !== advCallback) return
                advertising = true
                NavBus.logEvent("adv_started mode=fast")
                setState(gen, BleState.ADVERTISING, "đang tìm đồng hồ" + if (includeName) "" else " (không kèm tên)")
            }
            onChange()
        }

        override fun onStartFailure(errorCode: Int) {
            synchronized(lock) {
                if (gen != generation || this !== advCallback) return
                NavBus.logEvent("adv_failed code=$errorCode")
                if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                    advertising = true
                    return
                }
                advertising = false
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && includeName) {
                    includeName = false // tên Bluetooth quá dài: thử lại không kèm tên
                    advCallback = null
                    advCooldown.reset() // thử lại ngay, không tính cooldown
                    startLegacyAdvertising(gen)
                    return
                }
                // Đang có đồng hồ nối: không đóng GATT server
                if (sched.subscriberCount == 0) fail(gen, "quảng bá lỗi (mã $errorCode)")
                else NavBus.logEvent("adv_start_failed code=$errorCode kept_link=true")
            }
            onChange()
        }
    }

    private inner class GattCb(private val gen: Int) : BluetoothGattServerCallback() {
        /** true nếu stack nhận phản hồi; false khi phiên đã đóng, sendResponse trả false hoặc ném lỗi. */
        private fun respond(device: BluetoothDevice, requestId: Int, code: Int, offset: Int, value: ByteArray?): Boolean {
            // Kiểm tra generation, sendResponse và cập nhật status cùng dưới lock, không đua với stopLocked().
            synchronized(lock) {
                if (gen != generation) return false
                val g = gatt ?: return false
                return try {
                    g.sendResponse(device, requestId, code, offset, value)
                } catch (e: Exception) {
                    setStatus(gen, "sendResponse lỗi: ${e.javaClass.simpleName}")
                    false
                }
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            synchronized(lock) {
                if (gen != generation || !running) return
                NavBus.logEvent("gatt_service_added status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising(gen) else fail(gen, "addService lỗi ($status)")
            }
            onChange()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            synchronized(lock) {
                if (gen != generation || !running) return
                val id = device.address
                val addr = NavLog.addr(id)
                val cause = LinkStats.gattStatusName(status)
                val now = SystemClock.elapsedRealtime()
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    stats.connects++
                    NavBus.linkConnects = stats.connects
                    NavBus.logEvent("peer_connect addr=$addr status=$status cause=$cause newState=$newState")
                    devices[id] = device
                    connectedAt[id] = now
                    sched.connect(id, now)
                    if (sched.subscriberCount == 0) startAdvertising(gen)
                } else {
                    stats.disconnect(status)
                    val detail = "status=$status $cause"
                    NavBus.lastDisconnect = if (devices.containsKey(id)) detail else "${NavBus.lastDisconnect} $detail".trim()
                    val connectedMs = connectedAt.remove(id)?.let { now - it } ?: -1L
                    NavBus.logEvent("peer_disconnect addr=$addr status=$status cause=$cause newState=$newState connected_ms=$connectedMs")
                    linkDown(id, "disconnect_$status")
                    val known = devices.remove(id) != null
                    firstNotified.remove(id)
                    sched.disconnect(id)
                    if (devices.isEmpty()) NavBus.linkMtu = 0
                    // Peer đã bị loại (kẹt/im lặng) thì quảng bá đã được bật lại lúc loại: không khởi động lại lần nữa.
                    if (sched.subscriberCount == 0) {
                        syncAdvertisingStateLocked(gen)
                    }
                    if (known) restartAdvertising(gen, "peer_disconnect") else if (sched.subscriberCount == 0) startAdvertising(gen)
                    pump()
                }
                updateCount()
            }
            onChange()
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            synchronized(lock) {
                if (gen == generation) {
                    sched.mtu(device.address, mtu)
                    NavBus.linkMtu = mtu
                }
                NavBus.logEvent("mtu_changed addr=${NavLog.addr(device.address)} mtu=$mtu")
            }
        }

        private fun channelOf(descriptor: BluetoothGattDescriptor): LinkScheduler.Channel? = when (descriptor.characteristic?.uuid) {
            NAV_UUID -> LinkScheduler.Channel.NAV_V1
            DATA_UUID -> LinkScheduler.Channel.DATA
            else -> null
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val channel = channelOf(descriptor)
            if (descriptor.uuid != CCCD_UUID || channel == null) { respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, null); return }
            if (offset != 0) { respond(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null); return }
            val on = synchronized(lock) {
                val p = sched.peers[device.address]
                if (channel == LinkScheduler.Channel.NAV_V1) p?.v1Subscribed == true else p?.dataSubscribed == true
            }
            respond(
                device, requestId, BluetoothGatt.GATT_SUCCESS, 0,
                if (on) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE,
            )
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val channel = channelOf(descriptor)
            // Chỉ nhận 0x0001 (bật) / 0x0000 (tắt) ở offset 0, từ chối prepared write rõ ràng.
            val code = when {
                descriptor.uuid != CCCD_UUID || channel == null -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                preparedWrite -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
                value == null || value.size != 2 -> BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
                value[1].toInt() != 0 || (value[0].toInt() != 0 && value[0].toInt() != 1) -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                else -> BluetoothGatt.GATT_SUCCESS
            }
            if (code != BluetoothGatt.GATT_SUCCESS || channel == null) {
                NavBus.logEvent("cccd_reject addr=${NavLog.addr(device.address)} code=$code")
                if (responseNeeded) respond(device, requestId, code, offset, null)
                return
            }
            val enable = value!![0].toInt() == 1
            // Trả lời trước (nhanh), chỉ commit khi stack nhận phản hồi; generation được kiểm tra trong respond().
            synchronized(lock) {
                if (gen != generation || !running) return
                if (responseNeeded && !respond(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)) {
                    NavBus.logEvent("cccd_rollback addr=${NavLog.addr(device.address)}")
                    return
                }
                devices.getOrPut(device.address) { device }
                val p = sched.subscribe(device.address, channel, enable, SystemClock.elapsedRealtime())
                val ch = if (channel == LinkScheduler.Channel.NAV_V1) "nav" else "data"
                NavBus.logEvent("cccd_write addr=${NavLog.addr(device.address)} char=$ch action=${if (enable) "enable" else "disable"} responseNeeded=$responseNeeded")
                if (enable && channel == LinkScheduler.Channel.NAV_V1 && !p.v2) linkUp(device.address, "v1")
                if (!p.subscribed) linkDown(device.address, "unsubscribe")
                // Với AdvertisingSet: giữ set sống qua các lần kết nối; nếu controller tắt lúc nối thì bật lại sau 2 s.
                // Với legacy fallback: dừng quảng bá để tiết kiệm pin, bật lại khi ngắt kết nối.
                if (enable) {
                    if (advSet != null) {
                        if (!advHardwareEnabled || advDisabledByController) schedulePostSubscribeAdvResumeLocked(gen)
                    } else {
                        stopAdvertisingLocked("subscribed")
                    }
                    setState(gen, BleState.CONNECTED, "đã kết nối Watch S5")
                } else {
                    if (sched.subscriberCount == 0) {
                        syncAdvertisingStateLocked(gen)
                    }
                    restartAdvertising(gen, "unsubscribe")
                }
                updateCount()
                pump()
            }
            onChange()
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val c = if (characteristic.uuid == CTRL_UUID && !preparedWrite && offset == 0) FrameCodec.parseControl(value) else null
            if (c == null) {
                NavBus.logEvent("ctrl_reject addr=${NavLog.addr(device.address)} len=${value?.size ?: -1}")
                if (responseNeeded) {
                    val code = if (characteristic.uuid != CTRL_UUID || preparedWrite) BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    else if (offset != 0) BluetoothGatt.GATT_INVALID_OFFSET else BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
                    respond(device, requestId, code, offset, null)
                }
                return
            }
            synchronized(lock) {
                if (gen != generation || !running) return
                if (responseNeeded && !respond(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)) return
                val id = device.address
                if (!sched.peers.containsKey(id)) return // peer đã bị loại (kẹt/im lặng) hoặc chưa nối: bỏ qua
                val rxAt = SystemClock.elapsedRealtime()
                val rtt = sched.control(id, c, rxAt)
                if (c is FrameCodec.Control.Hello) ctrlLogAt.remove(id)
                if (rxAt - (ctrlLogAt[id] ?: Long.MIN_VALUE / 2) >= CTRL_LOG_INTERVAL_MS) {
                    ctrlLogAt[id] = rxAt
                    val type = when (c) {
                        is FrameCodec.Control.Hello -> "hello"
                        is FrameCodec.Control.Keepalive -> "keepalive"
                        is FrameCodec.Control.Ack -> "ack"
                        is FrameCodec.Control.Command -> "cmd"
                        is FrameCodec.Control.WatchLog -> "watch_log"
                    }
                    NavBus.logEvent("ctrl_rx type=$type write_type=${if (responseNeeded) "default" else "no_response"} n=${sched.peers[id]?.ctrlRx}")
                }
                when (c) {
                    is FrameCodec.Control.Hello -> {
                        NavBus.logEvent("hello addr=${NavLog.addr(id)} version=${c.version}")
                        if (c.version >= FrameCodec.VERSION) linkUp(id, "v2")
                    }
                    is FrameCodec.Control.Ack -> {
                        if (rtt != null) stats.frameRtt(rtt)
                        if (c.status != 0) {
                            stats.crcErrors++
                            NavBus.logEvent("frame_nack addr=${NavLog.addr(id)} id=${c.frameId} status=${c.status}")
                        }
                    }
                    is FrameCodec.Control.Command -> {
                        NavBus.logEvent("ctrl_command addr=${NavLog.addr(id)} cmd=${c.cmd} arg=${c.arg}")
                        if (c.cmd == 1) NavBus.watchMode = c.arg
                    }
                    is FrameCodec.Control.Keepalive -> Unit
                    is FrameCodec.Control.WatchLog -> for (line in c.lines) {
                        if (rxAt - watchLogWindowAt >= 1000L) { watchLogWindowAt = rxAt; watchLogInWindow = 0 }
                        if (++watchLogInWindow > WATCH_LOG_MAX_PER_SEC) { stats.watchLogDropped++; continue }
                        NavBus.logEvent("watch_log seq=${c.seq} $line")
                    }
                }
                pump()
            }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(lock) {
                if (gen != generation || !running) return
                val ok = status == BluetoothGatt.GATT_SUCCESS
                // Callback chỉ hợp lệ khi slot đang thuộc đúng địa chỉ này; ngược lại bỏ qua hoàn toàn (kể cả deliveryError).
                if (sched.inFlight != device.address) return
                val ms = sched.sent(device.address, ok, SystemClock.elapsedRealtime())
                if (ms != null) {
                    if (ok) {
                        stats.notifyLatency(ms)
                        NavBus.lastFrameAtMs = SystemClock.elapsedRealtime()
                    }
                    if (!ok) {
                        NavBus.logEvent("notify_sent addr=${NavLog.addr(device.address)} status=$status")
                        markNotifyError("status=$status")
                    } else if (NavBus.deliveryError) {
                        // Chỉ một lần gửi hoàn tất thành công mới xóa lỗi gửi.
                        NavBus.deliveryError = false
                        if (NavBus.bleState == BleState.NOTIFY_ERROR) NavBus.setBle(BleState.CONNECTED, "đã kết nối Watch S5")
                    }
                }
                pump()
            }
        }
    }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6e4f0001-b5a3-f393-e0a9-e50e24dcca9e")
        val NAV_UUID: UUID = UUID.fromString("6e4f0002-b5a3-f393-e0a9-e50e24dcca9e")
        val CTRL_UUID: UUID = UUID.fromString("6e4f0003-b5a3-f393-e0a9-e50e24dcca9e")
        val DATA_UUID: UUID = UUID.fromString("6e4f0004-b5a3-f393-e0a9-e50e24dcca9e")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        /** Giá trị trả về của build lambda cho khung đã lỗi thời (nguồn đổi): bỏ, không gửi. */
        val STALE_FRAME = ByteArray(0)
        private const val ADV_COOLDOWN_MS = 1000L
        private const val POST_SUBSCRIBE_ADV_RESUME_DELAY_MS = 2000L
        private const val ADV_ENABLE_VERIFY_MS = 1500L
        private const val ADV_FRESH_RESTART_SETTLE_MS = 150L
        private const val MIN_ADV_REENABLE_COOLDOWN_MS = 8000L
        private const val MIN_ADV_FRESH_RESTART_COOLDOWN_MS = 10_000L
        private const val IDLE_ADV_HEALTH_CHECK_MS = 30_000L
        private const val STATS_INTERVAL_MS = 60_000L
        private const val CTRL_LOG_INTERVAL_MS = 10_000L
        private const val WATCH_LOG_MAX_PER_SEC = 20
    }
}
