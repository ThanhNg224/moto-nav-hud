package dev.motonavhud.install

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.motonavhud.app.NavBus
import dev.motonavhud.app.Palette
import dev.motonavhud.app.Prefs
import dev.motonavhud.app.R
import dev.motonavhud.app.Ui
import dev.motonavhud.app.UiIcon
import dev.motonavhud.app.UiPill

/** Cài app đồng hồ qua RFCOMM: nhập khóa từ log Mi Fitness, buộc dừng Mi Fitness, cài / gỡ, xem tiến độ và lỗi. */
class InstallActivity : Activity() {
    companion object {
        private const val TAG = "MotoNavInstall"
        private const val REQ_PICK = 41
        private const val REQ_BT = 42
        const val RPK_ASSET = "motonav-watch.rpk"
        private val MI_FITNESS = listOf("com.xiaomi.wearable", "com.mi.health")
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var ui: Ui
    private lateinit var c: Palette.Tokens
    private lateinit var store: PairingKeyStore

    private lateinit var step2Sub: TextView
    private lateinit var step4Sub: TextView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var progress: ProgressBar
    private lateinit var primary: UiPill
    private lateinit var importBtn: UiPill
    private lateinit var mifitBtn: UiPill
    private lateinit var forgetBtn: UiPill
    private lateinit var uninstallBtn: UiPill

    private var rpk: Rpk? = null
    private var rpkError: WatchException? = null
    @Volatile private var flow: InstallFlow? = null
    private var busy = false
    private var afterPermission: (() -> Unit)? = null
    /** Lỗi gần nhất gợi ý tạm tắt Mi Fitness: nhấn mạnh nút đó. */
    private var mifitHint = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        c = Palette.of(dark)
        ui = Ui(this, c)
        store = PairingKeyStore(this)
        setContentView(build())
        loadRpk()
        render()
    }

    override fun onDestroy() {
        flow?.cancel()
        super.onDestroy()
    }

    // ---------- Giao diện ----------

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(c.bg)
            fitsSystemWindows = true
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(64)
            setPadding(ui.dp(8), 0, ui.dp(16), 0)
            addView(UiPill(ui, 24f, 48, 14f, 24).apply {
                bind(null, UiIcon.BACK, Color.TRANSPARENT, c.on)
                contentDescription = getString(R.string.ui_back)
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(ui.dp(48), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = ui.dp(8) })
            addView(ui.text(22f, c.on, ui.bold).apply {
                text = getString(R.string.inst_title)
                isAccessibilityHeading = true
            })
        })

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(16))
        }
        body.addView(ui.text(14f, c.dim).apply { text = getString(R.string.inst_intro) }, gap(16))
        val steps = card()
        steps.addView(step(R.string.inst_step1_title, ui.text(14f, c.dim).apply { text = getString(R.string.inst_step1_sub) }))
        step2Sub = ui.text(14f, c.dim)
        steps.addView(step(R.string.inst_step2_title, step2Sub))
        steps.addView(step(R.string.inst_step3_title, ui.text(14f, c.dim).apply { text = getString(R.string.inst_step3_sub) }))
        step4Sub = ui.text(14f, c.dim)
        steps.addView(step(R.string.inst_step4_title, step4Sub))
        body.addView(steps)
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Hành động ở nửa dưới màn hình: trạng thái, phụ, rồi chính ở dưới cùng (luôn hiển thị, không nằm trong ScrollView).
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(16))
        }
        val st = card()
        status = ui.text(16f, c.on, ui.medium).apply {
            id = R.id.install_status
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            visibility = View.GONE
        }
        detail = ui.text(12f, c.dim).apply {
            visibility = View.GONE
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        st.addView(status)
        st.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(8) })
        st.addView(detail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(8) })
        actions.addView(st, gap(8))
        val tertiary = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        forgetBtn = pill(14f).apply { id = R.id.install_forget; setOnClickListener { confirmForget() } }
        uninstallBtn = pill(14f).apply { id = R.id.install_uninstall; setOnClickListener { confirmUninstall() } }
        tertiary.addView(forgetBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = ui.dp(8) })
        tertiary.addView(uninstallBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(tertiary, gap(8))
        val secondary = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        importBtn = pill(15f).apply { id = R.id.install_import; setOnClickListener { withBtPermission { pickLog() } } }
        mifitBtn = pill(15f).apply { id = R.id.install_mifit; setOnClickListener { openMiFitness() } }
        secondary.addView(importBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = ui.dp(8) })
        secondary.addView(mifitBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(secondary, gap(8))
        primary = UiPill(ui, 28f, 56, 16f).apply { id = R.id.install_primary; setOnClickListener { onPrimary() } }
        actions.addView(primary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(actions)
        return root
    }

    private fun gap(bottomDp: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ui.dp(bottomDp) }

    private fun pill(sp: Float) = UiPill(ui, 24f, 48, sp)

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16))
        background = ui.fill(c.s1, 24f)
    }

    private fun step(titleRes: Int, sub: TextView) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, ui.dp(16))
        addView(ui.text(16f, c.on, ui.medium).apply { text = getString(titleRes) })
        addView(sub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(4) })
    }

    private fun render() {
        val saved = store.load()
        step2Sub.text = if (saved == null) getString(R.string.inst_step2_none)
        else getString(R.string.inst_step2_saved, maskMac(saved.mac)) + "\n" + getString(R.string.inst_step2_cleanup)
        val r = rpk
        step4Sub.text = if (r != null) getString(R.string.inst_step4_sub, r.versionName ?: "?", r.versionCode.toInt()) else getString(R.string.inst_step4_missing)
        if (status.text.isNullOrEmpty()) status.text = getString(R.string.inst_status_idle)

        val ready = saved != null && r != null
        if (busy) primary.bind(getString(R.string.inst_btn_cancel), UiIcon.STOP, c.s2, c.on)
        else primary.bind(getString(R.string.inst_btn_install), null, if (ready) c.accent else c.s2, if (ready) c.onAccent else c.dim)
        importBtn.bind(getString(R.string.inst_btn_import), UiIcon.KEY, c.s2, c.on)
        mifitBtn.bind(getString(R.string.inst_btn_mifit), null, if (mifitHint) c.accent else c.s2, if (mifitHint) c.onAccent else c.on)
        forgetBtn.bind(getString(R.string.inst_btn_forget), null, Color.TRANSPARENT, c.accent)
        uninstallBtn.bind(getString(R.string.inst_btn_uninstall), null, Color.TRANSPARENT, c.accent)
        importBtn.isEnabled = !busy
        forgetBtn.isEnabled = !busy && saved != null
        uninstallBtn.isEnabled = !busy && saved != null
        forgetBtn.alpha = if (forgetBtn.isEnabled) 1f else 0.4f
        uninstallBtn.alpha = if (uninstallBtn.isEnabled) 1f else 0.4f
        importBtn.alpha = if (importBtn.isEnabled) 1f else 0.4f
    }

    private fun maskMac(mac: String) = "••:••:••:••:" + mac.takeLast(5)

    private fun setStatus(text: String, detailText: String? = null) {
        status.text = text
        detail.text = detailText.orEmpty()
        detail.visibility = if (detailText.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // ---------- Gói rpk ----------

    private fun loadRpk() {
        try {
            val bytes = assets.open(RPK_ASSET).use { it.readBytes() }
            rpk = Rpk.parse(bytes)
        } catch (e: java.io.IOException) {
            rpkError = WatchException(FailKind.BAD_RPK, "bundled rpk missing", e)
        } catch (e: WatchException) {
            rpkError = e
        }
    }

    // ---------- Khóa ----------

    private fun withBtPermission(then: () -> Unit) {
        if (BtLinkOpener.hasConnectPermission(this)) { Log.i(TAG, "bt permission already granted"); then(); return }
        Log.w(TAG, "bt permission missing: requesting BLUETOOTH_CONNECT")
        afterPermission = then
        requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_BT) { Log.w(TAG, "permission result for unknown request $requestCode"); return }
        val next = afterPermission
        afterPermission = null
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            Log.i(TAG, "bt permission granted by user")
            next?.invoke()
        } else {
            Log.w(TAG, "bt permission denied by user")
            setStatus(getString(R.string.inst_err_permission))
        }
    }

    private fun pickLog() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download/wearablelog"))
        }
        startActivityForResult(intent, REQ_PICK)
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || uri == null) return
        setBusy(true)
        setStatus(getString(R.string.inst_status_reading))
        Thread {
            val cands = try {
                contentResolver.openInputStream(uri)?.use { MiLogParser.parse(it) }
            } catch (e: Exception) {
                Log.w(TAG, "log read failed: ${e.javaClass.simpleName}")
                null
            }
            main.post { onParsed(cands) }
        }.start()
    }

    private fun onParsed(cands: List<KeyCandidate>?) {
        setBusy(false)
        if (cands == null) { setStatus(getString(R.string.inst_key_read_failed)); return }
        Log.i(TAG, "log parsed: ${cands.size} key candidate(s)")
        val bonded = BtLinkOpener.bonded(this)
        when (val r = KeySelector.choose(cands, bonded.keys)) {
            is KeySelector.Result.Chosen -> saveKey(r)
            KeySelector.Result.NoKey -> setStatus(getString(R.string.inst_key_none))
            KeySelector.Result.NeedDevice -> {
                if (bonded.isEmpty()) { setStatus(getString(R.string.inst_err_bt_off)); return }
                val macs = bonded.keys.toList()
                AlertDialog.Builder(this)
                    .setTitle(R.string.inst_pick_device)
                    .setItems(macs.map { "${bonded[it]}  (${maskMac(it)})" }.toTypedArray()) { _, i ->
                        when (val x = KeySelector.forDevice(cands, macs[i])) {
                            is KeySelector.Result.Chosen -> saveKey(x)
                            else -> setStatus(getString(R.string.inst_key_none))
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun saveKey(r: KeySelector.Result.Chosen) {
        store.save(r.key, r.mac, r.did)
        setStatus(getString(R.string.inst_key_saved))
        render()
    }

    private fun confirmForget() {
        AlertDialog.Builder(this)
            .setMessage(R.string.inst_confirm_forget)
            .setPositiveButton(R.string.inst_btn_forget) { _, _ ->
                store.forget()
                setStatus(getString(R.string.inst_key_forgotten))
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------- Mi Fitness ----------

    private fun openMiFitness() {
        val pkg = MI_FITNESS.firstOrNull { installed(it) }
        if (pkg == null) { Toast.makeText(this, R.string.inst_no_mifit, Toast.LENGTH_SHORT).show(); return }
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null)))
    }

    private fun installed(pkg: String) = try {
        packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    // ---------- Cài / gỡ ----------

    private fun onPrimary() {
        Log.i(TAG, "primary tap busy=$busy")
        if (busy) { Log.w(TAG, "primary tap while busy: cancelling flow"); flow?.cancel(); return }
        val r = rpk
        if (r == null) {
            Log.w(TAG, "primary: bundled rpk unavailable")
            return showError(rpkError ?: WatchException(FailKind.BAD_RPK, "no rpk"))
        }
        withBtPermission { launch { f, l -> f.install(r, l) } }
    }

    private fun confirmUninstall() {
        AlertDialog.Builder(this)
            .setMessage(R.string.inst_confirm_uninstall)
            .setPositiveButton(R.string.inst_btn_uninstall) { _, _ ->
                withBtPermission { launch { f, l -> f.uninstall(rpk?.pkg ?: "dev.motonavhud.app", l) } }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun launch(op: (InstallFlow, FlowListener) -> Outcome) {
        mifitHint = false
        val saved = store.load()
        if (saved == null) {
            Log.w(TAG, "launch: no saved pairing key")
            return showError(WatchException(FailKind.NO_KEY, "no key"))
        }
        val f = InstallFlow(
            BtLinkOpener(this, saved.mac),
            saved.key,
            DeviceInfo(Build.VERSION.SDK_INT, Build.MODEL.orEmpty()),
            log = { Log.i(TAG, it) },
        )
        flow = f
        setBusy(true)
        val listener = object : FlowListener {
            override fun stage(s: Stage) {
                Log.i(TAG, "stage $s")
                main.post { onStage(s) }
            }

            override fun progress(done: Long, total: Long) {
                main.post { onProgress(done, total) }
            }
        }
        Thread({
            val t0 = SystemClock.elapsedRealtime()
            try {
                val out = op(f, listener)
                Log.i(TAG, "result: $out")
                NavBus.logEvent("install result=${out.javaClass.simpleName} from=${Prefs.watchAppVersion(this)} to=${(out as? Outcome.Installed)?.versionCode ?: (out as? Outcome.UpToDate)?.versionCode ?: 0} ms=${SystemClock.elapsedRealtime() - t0}")
                main.post { onDone(out) }
            } catch (e: WatchException) {
                val c = e.cause
                Log.w(TAG, "failed: ${e.kind} ${e.message}" + if (c is java.io.IOException) " cause=${c.javaClass.simpleName}: ${c.message}" else "")
                NavBus.logEvent("install result=fail kind=${e.kind} ms=${SystemClock.elapsedRealtime() - t0}")
                main.post { showError(e) }
            } catch (e: Throwable) {
                Log.w(TAG, "failed: ${e.javaClass.simpleName}", e)
                NavBus.logEvent("install result=fail kind=${e.javaClass.simpleName} ms=${SystemClock.elapsedRealtime() - t0}")
                main.post { showError(WatchException(FailKind.PROTOCOL, e.javaClass.simpleName, e)) }
            } finally {
                flow = null
                main.post { setBusy(false) }
            }
        }, "watch-install").start()
    }

    private fun setBusy(b: Boolean) {
        busy = b
        if (b) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!b) progress.visibility = View.GONE
        render()
    }

    private fun onStage(s: Stage) {
        val res = when (s) {
            Stage.CONNECTING -> R.string.inst_status_connecting
            Stage.HANDSHAKE -> R.string.inst_status_handshake
            Stage.CHECKING -> R.string.inst_status_checking
            Stage.SENDING -> { progress.progress = 0; progress.visibility = View.VISIBLE; null }
            Stage.VERIFYING -> R.string.inst_status_verifying
            Stage.UNINSTALLING -> R.string.inst_status_uninstalling
        }
        if (res != null) setStatus(getString(res)) else setStatus(getString(R.string.inst_status_sending, 0))
    }

    private fun onProgress(done: Long, total: Long) {
        if (total <= 0) return
        progress.progress = (done * 1000 / total).toInt()
        status.text = getString(R.string.inst_status_sending, (done * 100 / total).toInt())
    }

    private fun onDone(o: Outcome) {
        Log.i(TAG, "done: $o")
        when (o) {
            is Outcome.Installed -> Prefs.setWatchAppVersion(this, o.versionCode)
            is Outcome.UpToDate -> Prefs.setWatchAppVersion(this, o.versionCode)
            Outcome.Uninstalled, Outcome.NotInstalled -> Prefs.setWatchAppVersion(this, 0L)
        }
        val versions = when (o) {
            is Outcome.Installed -> o.versionCode
            is Outcome.UpToDate -> o.versionCode
            else -> null
        }
        setStatus(
            when (o) {
                is Outcome.Installed -> getString(R.string.inst_ok_installed, o.versionCode.toInt())
                is Outcome.UpToDate -> getString(R.string.inst_ok_uptodate, o.versionCode.toInt())
                Outcome.Uninstalled -> getString(R.string.inst_ok_uninstalled)
                Outcome.NotInstalled -> getString(R.string.inst_ok_not_installed)
            },
            versions?.let { getString(R.string.inst_ok_versions, it.toInt(), rpk?.versionCode?.toInt() ?: -1) },
        )
    }

    private fun showError(e: WatchException) {
        val res = when (e.kind) {
            FailKind.BT_OFF -> R.string.inst_err_bt_off
            FailKind.PERMISSION -> R.string.inst_err_permission
            FailKind.NO_KEY -> R.string.inst_err_no_key
            FailKind.NOT_PAIRED -> R.string.inst_err_not_paired
            FailKind.CONNECT_FAILED -> R.string.inst_err_connect
            FailKind.TIMEOUT -> R.string.inst_err_timeout
            FailKind.PROTOCOL -> R.string.inst_err_protocol
            FailKind.AUTH_REJECTED, FailKind.AUTH_FAILED -> R.string.inst_err_auth
            FailKind.INSTALL_BUSY -> R.string.inst_err_busy
            FailKind.INSTALL_INCOMPATIBLE -> R.string.inst_err_incompatible
            FailKind.INSTALL_REJECTED -> R.string.inst_err_rejected
            FailKind.TRANSFER_FAILED, FailKind.LINK_LOST -> R.string.inst_err_transfer
            FailKind.VERIFY_FAILED -> R.string.inst_err_verify
            FailKind.UNINSTALL_FAILED -> R.string.inst_err_uninstall
            FailKind.BAD_RPK -> R.string.inst_err_bad_rpk
            FailKind.CANCELLED -> R.string.inst_err_cancelled
        }
        // Dòng kỹ thuật ngắn (không chứa khóa) giúp chẩn đoán khi chạy thử trên máy thật.
        setStatus(getString(res), if (e.kind == FailKind.CANCELLED) null else "${e.kind}: ${e.message}")
        mifitHint = e.kind == FailKind.CONNECT_FAILED || e.kind == FailKind.TIMEOUT || e.kind == FailKind.AUTH_FAILED || e.kind == FailKind.AUTH_REJECTED
        render()
    }
}
