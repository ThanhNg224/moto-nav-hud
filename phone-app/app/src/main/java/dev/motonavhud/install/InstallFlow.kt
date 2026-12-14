package dev.motonavhud.install

enum class Stage { CONNECTING, HANDSHAKE, CHECKING, SENDING, VERIFYING, UNINSTALLING }

sealed class Outcome {
    class Installed(val versionCode: Long) : Outcome()
    class UpToDate(val versionCode: Long) : Outcome()
    object Uninstalled : Outcome()
    object NotInstalled : Outcome()
}

interface FlowListener {
    fun stage(s: Stage) {}
    fun progress(done: Long, total: Long) {}
}

/** Một lần chạy: mở link, bắt tay, rồi cài hoặc gỡ. Chặn; chạy trên luồng nền. [cancel] gọi được từ luồng khác. */
class InstallFlow(
    private val opener: LinkOpener,
    private val authKey: ByteArray,
    private val device: DeviceInfo,
    private val timing: Timing = Timing(),
    private val log: (String) -> Unit = {},
    private val connectRetries: Int = 3,
    private val connectRetryDelayMs: Long = 1_500,
) {
    @Volatile private var session: WatchSession? = null

    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        opener.cancel()
        session?.cancel()
    }

    /** Cài [rpk] nếu đồng hồ chưa có hoặc đang có versionCode khác. */
    fun install(rpk: Rpk, l: FlowListener): Outcome = run(l) { inst ->
        l.stage(Stage.CHECKING)
        val current = inst.list().firstOrNull { it.pkg == rpk.pkg }
        log("installed version=${current?.versionCode ?: "none"}, bundled=${rpk.versionCode}")
        if (current != null && current.versionCode == rpk.versionCode) return@run Outcome.UpToDate(current.versionCode)
        l.stage(Stage.SENDING)
        inst.transfer(rpk) { d, t -> l.progress(d, t) }
        l.stage(Stage.VERIFYING)
        Outcome.Installed(verifyWithReconnect(rpk, inst).versionCode)
    }

    /**
     * Link rớt khi/sau khi gửi xong không có nghĩa là cài lỗi (đồng hồ cài ở nền, app khác như Mi Fitness / Notify for Xiaomi
     * có thể làm rớt link). Mở lại link rồi liệt kê lại, tối đa [Timing.verifyAttempts] lần nối lại, cách nhau [Timing.verifyDelayMs].
     * Không gửi lại file.
     */
    private fun verifyWithReconnect(rpk: Rpk, first: RpkInstaller): InstalledApp {
        var inst = first
        var reconnects = 0
        val max = timing.verifyAttempts
        while (true) {
            val lost = try {
                return inst.verify(rpk)
            } catch (e: WatchException) {
                if (e.kind != FailKind.LINK_LOST || cancelled) throw e
                e
            }
            var next: RpkInstaller? = null
            while (next == null) {
                if (reconnects >= max) {
                    throw WatchException(FailKind.VERIFY_FAILED, "link lost after transfer; install may still have completed", lost)
                }
                reconnects++
                pause(timing.verifyDelayMs)
                log("verify-reconnect $reconnects/$max")
                session?.close()
                session = null
                next = try {
                    connect(null)
                } catch (e: WatchException) {
                    if (cancelled || e.kind !in RECONNECT_RETRYABLE) throw e
                    log("verify-reconnect $reconnects/$max failed: ${e.kind} ${e.message}")
                    null
                }
            }
            inst = next
        }
    }

    private fun pause(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cancelled && System.nanoTime() < end) Thread.sleep(minOf(50, ms.coerceAtLeast(1)))
        if (cancelled) throw WatchException(FailKind.CANCELLED, "cancelled")
    }

    fun uninstall(pkg: String, l: FlowListener): Outcome = run(l) { inst ->
        l.stage(Stage.CHECKING)
        val current = inst.list().firstOrNull { it.pkg == pkg } ?: return@run Outcome.NotInstalled
        l.stage(Stage.UNINSTALLING)
        inst.uninstall(pkg, current.signature)
        Outcome.Uninstalled
    }

    /** Mở link + bắt tay + xác thực. [l] != null: lần nối đầu, báo stage và thử lại CONNECT_FAILED. */
    private fun connect(l: FlowListener?): RpkInstaller {
        l?.stage(Stage.CONNECTING)
        var attempt = 1
        var opened: RfcommLink? = null
        while (opened == null) {
            try {
                opened = opener.open()
            } catch (e: WatchException) {
                if (l == null || cancelled || e.kind != FailKind.CONNECT_FAILED || attempt >= connectRetries) throw e
                log("connect $attempt/$connectRetries failed: ${e.message}")
                attempt++
                pause(connectRetryDelayMs)
            }
        }
        val s = WatchSession(opened, timing, log = log)
        session = s
        if (cancelled) throw WatchException(FailKind.CANCELLED, "cancelled")
        l?.stage(Stage.HANDSHAKE)
        s.start()
        s.authenticate(authKey, device)
        return RpkInstaller(s, timing, log)
    }

    private fun run(l: FlowListener, body: (RpkInstaller) -> Outcome): Outcome {
        try {
            return body(connect(l))
        } catch (e: WatchException) {
            throw if (cancelled) WatchException(FailKind.CANCELLED, "cancelled", e) else e
        } finally {
            session?.close()
            session = null
        }
    }

    private companion object {
        val RECONNECT_RETRYABLE = setOf(FailKind.CONNECT_FAILED, FailKind.LINK_LOST, FailKind.TIMEOUT)
    }
}
