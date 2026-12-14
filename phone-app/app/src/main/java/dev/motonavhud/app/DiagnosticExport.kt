package dev.motonavhud.app

import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.FileProvider
import dev.motonavhud.core.LogRedactor
import dev.motonavhud.install.Rpk
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Xuất log chẩn đoán đã lọc ([LogRedactor]) ra một file văn bản trong cache và mở bảng chia sẻ của Android (FileProvider).
 * Nội dung: phiên bản app/máy/OS, trạng thái link + bộ đếm LinkStats, rồi events.log (+ .1). Không có khóa ghép
 * (PairingKeyStore không bao giờ được đọc ở đây), không có nội dung thông báo.
 */
object DiagnosticExport {
    private const val DIR = "diag"
    private const val FILE_NAME = "motonav-diagnostic.txt"

    fun build(ctx: Context): String {
        val now = SystemClock.elapsedRealtime()
        val age = frameAgeMs(NavBus.lastFrameAtMs, now)
        val bundled = runCatching { Rpk.parse(ctx.assets.open(dev.motonavhud.install.InstallActivity.RPK_ASSET).use { it.readBytes() }).versionCode }.getOrNull()
        val btOn = ctx.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled
        val sb = StringBuilder()
        sb.append("MotoNav diagnostic log\n")
        sb.append("generated: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())).append('\n')
        sb.append("app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${if (BuildConfig.DEBUG) "debug" else "release"}\n")
        sb.append("phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("watch_app_versionCode(installed by MotoNav): ${Prefs.watchAppVersion(ctx).takeIf { it > 0 } ?: "unknown"}\n")
        sb.append("watch_app_versionCode(bundled): ${bundled ?: "missing"}\n")
        sb.append("bluetooth_on=$btOn service_running=${NavBus.serviceRunning} demo=${NavBus.demo} listener_connected=${NavBus.listenerConnected}\n")
        sb.append("link: ble_state=${NavBus.bleState} subscribers=${NavBus.subscribers} proto=${NavBus.linkProto.ifEmpty { "-" }} mtu=${NavBus.linkMtu} ")
        sb.append("last_frame_age_ms=$age connects=${NavBus.linkConnects} last_disconnect=${NavBus.lastDisconnect.ifEmpty { "-" }}\n")
        sb.append(NavBus.linkStatsProvider?.invoke() ?: "link_stats unavailable (service never started)").append('\n')
        for (name in listOf("events.log.1", "events.log")) {
            val f = File(ctx.filesDir, name)
            sb.append("\n===== ").append(name).append(" =====\n")
            if (f.exists()) sb.append(runCatching { f.readText() }.getOrDefault("(unreadable)\n")) else sb.append("(none)\n")
        }
        return LogRedactor.redact(sb.toString())
    }

    /** Dựng file ở luồng nền rồi mở bảng chia sẻ. */
    fun share(activity: Activity) {
        val app = activity.applicationContext
        Thread {
            val uri = runCatching {
                val dir = File(app.cacheDir, DIR).apply { mkdirs() }
                val f = File(dir, FILE_NAME)
                f.writeText(build(app))
                FileProvider.getUriForFile(app, "${app.packageName}.diag", f)
            }.getOrNull()
            Handler(Looper.getMainLooper()).post {
                if (uri == null) {
                    Toast.makeText(activity, R.string.diag_export_failed, Toast.LENGTH_SHORT).show()
                    return@post
                }
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "MotoNav diagnostic log")
                    clipData = ClipData.newRawUri(null, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(send, activity.getString(R.string.diag_export_chooser)).apply {
                    clipData = send.clipData
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching { activity.startActivity(chooser) }
            }
        }.start()
    }
}
