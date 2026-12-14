package dev.motonavhud.install

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.IOException
import java.util.UUID

/** Mở RFCOMM SPP an toàn tới đồng hồ đã ghép (spec 04, mục 1). Chặn tới khi nối xong hoặc hết 20 s. */
class BtLinkOpener(private val ctx: Context, private val mac: String) : LinkOpener {
    companion object {
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val CONNECT_TIMEOUT_MS = 20_000L

        fun hasConnectPermission(ctx: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        /** MAC (in hoa) các thiết bị đã ghép, kèm tên; rỗng nếu thiếu quyền hoặc Bluetooth tắt. */
        @SuppressLint("MissingPermission")
        fun bonded(ctx: Context): Map<String, String> {
            if (!hasConnectPermission(ctx)) return emptyMap()
            val a = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyMap()
            if (!a.isEnabled) return emptyMap()
            return a.bondedDevices.orEmpty().associate { it.address.uppercase() to (it.name ?: it.address) }
        }
    }

    @Volatile private var socket: BluetoothSocket? = null

    @Volatile private var cancelled = false

    @SuppressLint("MissingPermission")
    override fun open(): RfcommLink {
        if (!hasConnectPermission(ctx)) throw WatchException(FailKind.PERMISSION, "BLUETOOTH_CONNECT not granted")
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: throw WatchException(FailKind.BT_OFF, "no Bluetooth adapter")
        if (!adapter.isEnabled) throw WatchException(FailKind.BT_OFF, "Bluetooth is off")
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) throw WatchException(FailKind.NOT_PAIRED, "invalid MAC")
        val device = adapter.getRemoteDevice(mac)
        if (device.bondState != BluetoothDevice.BOND_BONDED) throw WatchException(FailKind.NOT_PAIRED, "watch is not paired with this phone")
        // Spec: hủy dò tìm trước khi nối. Từ API 31 việc này cần BLUETOOTH_SCAN; MotoNav không tự dò tìm nên bỏ qua ở đó.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) adapter.cancelDiscovery()

        val sock = try {
            device.createRfcommSocketToServiceRecord(SPP)
        } catch (e: IOException) {
            throw WatchException(FailKind.CONNECT_FAILED, "cannot create RFCOMM socket", e)
        }
        socket = sock
        if (cancelled) { closeQuietly(sock); throw WatchException(FailKind.CANCELLED, "cancelled") }
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread {
            try {
                Thread.sleep(CONNECT_TIMEOUT_MS)
                timedOut.set(true)
                closeQuietly(sock)
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        try {
            sock.connect()
        } catch (e: IOException) {
            closeQuietly(sock)
            if (cancelled) throw WatchException(FailKind.CANCELLED, "cancelled", e)
            throw WatchException(FailKind.CONNECT_FAILED, if (timedOut.get()) "connect timed out" else "connect refused or failed", e)
        } finally {
            watchdog.interrupt()
        }
        return SocketLink(sock)
    }

    override fun cancel() {
        cancelled = true
        socket?.let { closeQuietly(it) }
    }

    private fun closeQuietly(s: BluetoothSocket) {
        try { s.close() } catch (_: IOException) {}
    }

    private class SocketLink(private val s: BluetoothSocket) : RfcommLink {
        private val input = s.inputStream
        private val output = s.outputStream

        override fun read(buf: ByteArray): Int = input.read(buf)

        override fun write(data: ByteArray) {
            output.write(data)
            output.flush()
        }

        override fun close() {
            try { s.close() } catch (_: IOException) {}
        }
    }
}
