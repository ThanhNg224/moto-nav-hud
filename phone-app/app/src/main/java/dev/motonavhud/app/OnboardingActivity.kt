package dev.motonavhud.app

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.motonavhud.install.InstallActivity

/**
 * Trình hướng dẫn thiết lập một luồng: Thiết bị lân cận -> đọc thông báo -> pin -> cài app đồng hồ -> kiểm tra link bằng Demo.
 * Bước hiện tại = bước đầu tiên chưa xong và chưa bỏ qua ([wizardCurrent]); nút hành động nằm ở nửa dưới màn hình.
 * Trạng thái đọc lại ở onResume (người dùng vừa quay về từ cài đặt hệ thống / màn cài app).
 */
class OnboardingActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var ui: Ui
    private lateinit var c: Palette.Tokens
    private val perms = PermissionFlow(this) { render() }

    private class Step(val marker: FrameLayout, val num: TextView, val check: UiIconView, val title: TextView, val sub: TextView, val state: TextView)

    private val steps = ArrayList<Step>()
    private lateinit var progress: TextView
    private lateinit var allDone: TextView
    private lateinit var primary: UiPill
    private lateinit var skip: UiPill
    private val skipped = HashSet<Int>()
    private var startedDemo = false
    private var linkOk = false
    private var resumed = false

    private val refresh: () -> Unit = { main.post { if (resumed) render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        c = Palette.of(dark)
        ui = Ui(this, c)
        Prefs.setOnboardingSeen(this)
        setContentView(build())
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        NavBus.addListener(refresh)
        render()
    }

    override fun onPause() {
        resumed = false
        NavBus.removeListener(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        // Demo do hướng dẫn bật thì hướng dẫn tắt, để service không phát demo mãi sau khi người dùng rời màn.
        if (startedDemo && NavBus.demo) {
            NavBus.demo = false
            NavBus.onServiceWake?.invoke()
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        perms.handleResult(requestCode, permissions, grantResults)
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
                text = getString(R.string.onb_title)
                isAccessibilityHeading = true
            })
        })

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(16))
        }
        progress = ui.label().apply { setPadding(ui.dp(8), 0, 0, ui.dp(8)) }
        body.addView(progress)
        body.addView(ui.text(14f, c.dim).apply { text = getString(R.string.onb_intro); setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(16)) })
        allDone = ui.text(15f, c.on, ui.medium).apply {
            text = getString(R.string.onb_all_done)
            setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(16))
            visibility = View.GONE
        }
        body.addView(allDone)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8))
            background = ui.fill(c.s1, 28f)
        }
        listOf(R.string.onb_s1_title, R.string.onb_s2_title, R.string.onb_s3_title, R.string.onb_s4_title, R.string.onb_s5_title)
            .forEachIndexed { i, t -> card.addView(buildStep(i, t)) }
        body.addView(card)
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Hành động ở nửa dưới: phụ ở trên, chính ở dưới cùng.
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(16))
        }
        skip = UiPill(ui, 24f, 48, 15f).apply { setOnClickListener { onSkip() } }
        actions.addView(skip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ui.dp(8) })
        primary = UiPill(ui, 28f, 56, 16f).apply { setOnClickListener { onPrimary() } }
        actions.addView(primary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(actions)
        return root
    }

    private fun buildStep(index: Int, titleRes: Int): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ui.dp(8), ui.dp(12), ui.dp(8), ui.dp(12))
        }
        val num = ui.text(14f, c.dim, ui.bold).apply { gravity = Gravity.CENTER; text = (index + 1).toString() }
        val check = UiIconView(this, UiIcon.CHECK, 16, c.onAccent, 3.5f)
        val marker = FrameLayout(this).apply {
            addView(num, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(check, FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER))
        }
        row.addView(marker, LinearLayout.LayoutParams(ui.dp(32), ui.dp(32)).apply { marginEnd = ui.dp(16) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = ui.text(16f, c.on, ui.medium).apply { text = getString(titleRes) }
        val sub = ui.text(14f, c.dim)
        val state = ui.text(13f, c.dim)
        col.addView(title)
        col.addView(sub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(4) })
        col.addView(state, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = ui.dp(4) })
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        steps.add(Step(marker, num, check, title, sub, state))
        return row
    }

    // ---------- Trạng thái ----------

    private fun watchState() = watchAppState(Prefs.watchAppVersion(this), Prefs.bundledWatchVersion(this))

    private fun done(): List<Boolean> {
        if (NavBus.subscribers > 0) linkOk = true
        return listOf(
            perms.missingBluetoothPermissions().isEmpty(),
            perms.listenerGranted(),
            perms.batteryIgnored(),
            watchState() == WatchAppState.UP_TO_DATE,
            linkOk,
        )
    }

    private fun render() {
        val done = done()
        val cur = wizardCurrent(done, skipped)
        progress.text = ui.upper(getString(R.string.onb_progress, minOf(cur + 1, WIZARD_STEPS), WIZARD_STEPS))
        allDone.visibility = if (cur >= WIZARD_STEPS) View.VISIBLE else View.GONE
        val subs = listOf(
            R.string.onb_s1_sub, R.string.onb_s2_sub, R.string.onb_s3_sub, R.string.onb_s4_sub, R.string.onb_s5_sub,
        )
        steps.forEachIndexed { i, s ->
            val isDone = done[i]
            val isCur = i == cur
            val isSkipped = !isDone && i in skipped
            s.marker.background = ui.oval(
                when {
                    isDone -> c.accent
                    isCur -> c.accentTint
                    else -> c.s2
                },
            )
            s.check.visibility = if (isDone) View.VISIBLE else View.GONE
            s.num.visibility = if (isDone) View.GONE else View.VISIBLE
            s.num.setTextColor(if (isCur) c.onAccentTint else c.dim)
            s.num.text = if (isSkipped) "–" else (i + 1).toString()
            val sub = when {
                i == 4 && (isCur || isDone) -> linkText()
                i == 3 && isCur && watchState() == WatchAppState.UPDATE ->
                    getString(R.string.onb_s4_update, Prefs.watchAppVersion(this).toInt(), Prefs.bundledWatchVersion(this).toInt())
                isCur -> getString(subs[i])
                i == 3 && isDone -> getString(R.string.onb_s4_done, Prefs.watchAppVersion(this).toInt())
                else -> ""
            }
            setIfChanged(s.sub, sub)
            s.sub.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
            val state = when {
                isDone && !(i == 3) -> getString(R.string.onb_state_done)
                isSkipped -> getString(R.string.onb_state_skipped)
                else -> ""
            }
            setIfChanged(s.state, state)
            s.state.visibility = if (state.isEmpty()) View.GONE else View.VISIBLE
        }
        renderActions(cur)
    }

    private fun linkText(): String = when {
        linkOk -> getString(if (NavBus.linkProto == "v2") R.string.onb_s5_ok_v2 else R.string.onb_s5_ok_v1)
        NavBus.demo -> getString(R.string.onb_s5_waiting)
        else -> getString(R.string.onb_s5_sub)
    }

    private fun renderActions(cur: Int) {
        val label = when (cur) {
            0 -> getString(R.string.onb_s1_btn)
            1 -> getString(R.string.onb_s2_btn)
            2 -> getString(R.string.onb_s3_btn)
            3 -> getString(if (watchState() == WatchAppState.UPDATE) R.string.onb_s4_btn_update else R.string.inst_entry)
            4 -> getString(if (NavBus.demo) R.string.onb_s5_btn_stop else R.string.onb_s5_btn_start)
            else -> getString(R.string.onb_finish)
        }
        val icon = when (cur) {
            0 -> UiIcon.BLUETOOTH
            1 -> UiIcon.BELL
            2 -> UiIcon.BATTERY
            3 -> UiIcon.KEY
            4 -> if (NavBus.demo) UiIcon.STOP else UiIcon.PLAY
            else -> UiIcon.CHECK
        }
        primary.bind(label, icon, c.accent, c.onAccent)
        skip.visibility = if (cur < WIZARD_STEPS) View.VISIBLE else View.GONE
        skip.bind(getString(R.string.onb_skip), null, c.s2, c.on)
    }

    private fun setIfChanged(v: TextView, t: CharSequence) {
        if (v.text.toString() != t.toString()) v.text = t
    }

    // ---------- Hành động ----------

    private fun onSkip() {
        val cur = wizardCurrent(done(), skipped)
        if (cur < WIZARD_STEPS) skipped.add(cur)
        render()
    }

    private fun onPrimary() {
        when (wizardCurrent(done(), skipped)) {
            0 -> perms.ensureBluetooth { render() }
            1 -> perms.openListenerSettings()
            2 -> perms.openBatterySettings()
            3 -> startActivity(Intent(this, InstallActivity::class.java))
            4 -> perms.toggleDemo {
                startedDemo = NavBus.demo
                render()
            }
            else -> finish()
        }
    }
}
