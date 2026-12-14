# DEVLOG — history, measurements, open issues

Newest first. Facts that are not obvious from the code. Rules for agents live in `../AGENTS.md`; keep this file for history and test results.

## 2026-12-14 — 0.5.8–0.5.14: cold-connect latency, logging, reviews

**Result:** cold connect (watch app opened while the phone already advertises) went from 36–41 s to 15–19 s by shortening the watch scan window. Measured with 0.5.12 (code 24); 0.5.13 and 0.5.14 are build- and unit-tested only, not installed.

| Build | Change | Cold open → link_up (watch clock) |
|---|---|---|
| 0.5.9 (21) | scan diagnostics, UUID in scan response, scan sleep 300 ms | 36.2 s (match in window 4) |
| 0.5.10 (22) | destroy stops the hub, `adv_enable reason=` | 40.8 s |
| 0.5.11 (23) | `BLE_SCAN_BURST_MS` 4000 | 15.1 s (match in window 3, rssi −77, match → link_up 4.9 s) |
| 0.5.12 (24) | window 3000, explicit post-start enable removed | 19.0 s (match in window 4, rssi −59, match → link_up 4.7 s) |
| 0.5.13 (25) | review fixes (log volume, destroy persist, 2-window variant rotation) | not measured |
| 0.5.14 (26) | per-search window counter `win`, legacy adv failure keeps a subscribed link | not measured |

Each row is one run, so treat the numbers as indicative. With 10 s windows the watch missed the phone in the first 3 windows (60–70 devices seen, 0 matched) and matched in window 4. Shorter windows give the scanner more chances. Hypothesis, not proven: Vela reports a device once per scan and the first packet may carry no service UUID. After a match, connect + `getServices` (about 4 s) + hello take about 5 s.

**What the logs showed**
- The phone is on air from the start. `dumpsys bluetooth_manager` shows the app's advertiser connectable, duration 0, interval 160 (100 ms). The `adv_set_enabled` callback arrives about 0.2 s before every `peer_connect`: it is a stack callback, not a delayed start. An explicit `enableAdvertising(true,0,0)` 300 ms after start made no difference and was removed (a rejected redundant enable could have triggered restarts).
- Closing the watch app: `stopAll(destroy)` always stops the hub since 0.5.10. Once the phone saw an immediate `peer_disconnect` (app closed while CONNECTING). After a fully connected link the phone still only dropped it through the 45 s keepalive (0.5.12 run), so reopening the app within 45 s can wait. Not solved; see open items.
- `@system.app.getInfo()` works on the S5: the `boot app=… code=… ble_keep=…` line appears once per watch process. `system.app` must be declared in the manifest.
- Hide/show flush, `link_stats` on link_down/stop, `wl_dropped`, `install result=…` and `bundled_rpk …` lines all appeared in logs. The scan histogram lines (`scan w=N seen= na= nm= u16= ot= st=`) show 25–71 devices seen per window, almost all `other`.
- MotoNav respawns after `force-stop` because the system binds `NavNotificationListener` (notification access is granted). This is normal; use `demo_off` and do not expect the process to stay dead.

**Test-procedure traps (cost many runs)**
- In the in-app install screen "Install on watch" at the top is a heading; the real button is the enabled one at the bottom of the screen. Tapping the heading does nothing and the old watch version keeps running.
- `adb install` on the Oppo hangs until timeout when the phone is locked or dozing; the user must unlock it. A chained `npm test; sync-rpk` copies a stale rpk when `npm test` fails: stop at the first failure (`&&`).
- A `soak demo_on` that does not start leaves the watch scanning with nobody advertising; check `svc_start`/`adv_set_started` after T0 before telling the user to open the watch app.
- The watch logs reach the phone only after link-up, as `prev` lines on the watch clock; the user's open time is `ev link_up` prev ms.

**Changes in this series (all in the working tree before the commit)**
- Logging: `boot` line, `L.persist(true)` before flush at hide/show, no flush right before a stop (the lines return as `prev`), `link_stats` on link_down/stop, `wl_dropped` (`wl_dropped=N` only when > 0), `bundled_rpk`, `install result=` with failure kinds, scan diagnostics with strict volume limits (full histogram for the first 3 windows of a search, `scan top` for the first 2, then one line every 5th window; about 19 lines for a 60 s search; the 60-line ring would otherwise overflow).
- Advertising: always fast (`INTERVAL_LOW` + `TX_POWER_HIGH`; battery cost not measured), UUID plus a name of at most 11 UTF-8 bytes in the scan response (the AdvertisingSet is retried without the name on `IllegalArgumentException`), `adv_enable reason=health|resume|restart`, `reason=stack` for callbacks the app did not trigger, a legacy `onStartFailure` no longer kills a subscribed link.
- Watch: `BLE_DIRECT_CONNECT` false by default, `BLE_SCAN_BURST_MS` 3000, `BLE_SCAN_SLEEP_MS` 300, variant rotation only after 2 consecutive empty windows, per-search window counter `win`.
- `BlePeripheralServer.start()` returns a sealed `StartResult`; `LinkScheduler` no longer sets `engaged` on a DATA CCCD disable.

**Reviews:** Codex (`gpt-6.3-astra`) failed every time (`Review thread ID unavailable`), so no Codex review passed at any point. Opus read-only `reviewer` runs: (1) scan/advertising change FAIL (legacy scan-response `IllegalArgumentException` path) fixed; (2) destroy and adv-enable change PASS with one medium (a rejected post-start enable could restart the set), fixed by removing it; (3) full uncommitted set PASS with two medium (log ring overflow, flush before stop) fixed; (4) verification PASS with one medium (`attempts` never reset, so reconnect searches were silent) fixed in 0.5.14. The 0.5.14 fixes are "fixed, not re-reviewed". Last checks: watch 124/124, phone unit tests BUILD SUCCESSFUL, lint 0 errors. Device state at the end: watch runs 0.5.12 (code 24).

**Still open**
- Closing the watch app does not release the link at once after a full connection (45 s keepalive). Idea: the watch sends a CTRL "bye" before exit and the phone closes the GATT link and re-advertises immediately. The watch may be killed before the write completes; unproven.
- Cold connect after 0.5.13/0.5.14 and a ride-length soak are not measured on hardware. Link drop → reconnect time was last 17–60 s with 10 s windows.
- Battery cost of continuous fast advertising and 3 s scan windows is not measured.
- Phone service start policy (user question): opening the app does not start the BLE service. It starts from the Start button, demo, the quick-launch activity, the tile, or a Google Maps navigation notification (`tryAutoStart`, default on). Advertising runs whenever the service runs; the service stops after 10 min idle (Off/5/10/15 options). No boot receiver. Undecided whether to auto-start more.
- Onboarding step 3 (battery optimisation) was skipped through the in-app "Skip this step" on the Oppo; check whether the real step still needs doing.
- Low: a MAP frame preempted by NAV is not re-queued; `ble-hub.js` `restart`/`sendCommand`/`onFrame`, `NavBus.watchMode`, `offerMap` have no callers; `NavForegroundService` matches Vietnamese error strings; phone UI shows IDLE instead of ADVERTISING after a drop; `from=` in the install log is the last recorded version, not the real one; `scan-diag.test.js` asserts `BLE_SCAN_SLEEP_MS === 300` and breaks when it is tuned; `startBle` retries non-recoverable start failures forever; README versions still say "0.5.0 (code 12)"; git tags stop at `v0.3.1`.
- The user still has to delete `Download/wearablelog` on the Oppo (it holds the pairing key).

## 2026-12-14 — 0.5.7 (code 19) hardware test, Oppo + Watch S5

Release rpk 0.5.7 installed from MotoNav in about 8 s (`verify 2/6`; the screen read "watch=19, bundled=19"). Install lines go to logcat (`MotoNavInstall`), not `events.log`. Onboarding step 4 is locked behind step 3 (battery optimisation); the runner used "Skip this step".

BLE test (demo on, user opened the watch app, lowered the wrist about 60 s with the screen off, raised it):
- Cold connect: link_up at +36 s on the phone, +41.5 s on the watch. The persisted-peer direct connect failed twice (1.2 s and 9 s timeouts), then the scan found the phone and connected in about 0.3 s. Services/CCCD/hello_ack ok, MTU 250.
- **Screen off no longer dropped the link:** 0 `link_down`, 0 reconnects, `ka_drops=0`; `ctrl_rx type=ack` kept arriving about every 10 s during hide/show with `keep_ble=1`; the user felt vibration with the screen dark. RTT p50 121 ms, p95 187 ms, `notify_n=239`.
- No `adv_set_failed` or `adv_fresh_restart` events.
- Caveats: the log has no screen-off marker and no `link_stats` after 14:01:32, so the longest CTRL silence during screen-off is unknown. One short run only; no 5-minute ride-length soak yet. Direct connect to the stored peer still does not work (consider `BLE_DIRECT_CONNECT: false`).

## 2026-12-14 — review fixes, shared BLE hub (`1c0e5a1`)

Another agent added (uncommitted, not hardware-tested): AdvertisingSet kept alive across connections, `watch-app/src/common/ble-hub.js`, a MAP lane in `LinkScheduler`, `BLE_DIRECT_CONNECT_MS` 1200, `BLE_KEEP_ON_HIDE` `'always'`.

A read-only Opus review (Codex failed twice: `model_not_found`, then `Review thread ID unavailable`; so no Codex review) found three high issues, fixed in this commit:
- Phone keepalive 12 s dropped the link on every screen-off. Back to 45 s.
- `BLE_CONNECT_TIMEOUT_MS` 5000 was shorter than MTU wait plus `getServices`. Now 8000.
- `wait_expired` left the hub scanning while hidden. Now stops the hub.

Also fixed: a failed advertising restart no longer calls `fail()` while a watch is subscribed; `onAdvertisingEnabled` honours `status`.

Not re-reviewed after the fixes, not tested on devices. Checks: watch 115/115, `aiot build` OK; phone 206 tests, lint 0 errors.

**Still open (medium/low):**
- Continuous `INTERVAL_LOW` + `TX_POWER_HIGH` advertising during a ride.
- A MAP frame preempted by NAV is not re-queued (no MAP producer exists yet).
- Direct connect treats the transient state 0 as failure and erases the stored peer; consider `BLE_DIRECT_CONNECT: false`.
- Phone UI shows IDLE instead of ADVERTISING after a drop.
- `engaged` is set on a DATA CCCD disable.
- `NavForegroundService` matches Vietnamese error strings.
- No callers for `ble-hub.js` `restart`/`sendCommand`/`onFrame`, `NavBus.watchMode`, `offerMap`.

## 2026-12-13/14 — v0.5.x hardware testing (Oppo CPH2873 + Watch S5)

- RFCOMM install works end to end: versionCode 15, 16, 17, 18 each `Installed`, `verify 2/6`. Two earlier failures (LINK_LOST, "Broken pipe", "link closed by watch") happened while Mi Fitness had Bluetooth permission.
- BLE v2 with the watch awake: MTU 250, notify p50 about 9 ms / p95 about 13 ms, round trip p50 115–145 ms.
- **Cold start is slow:** 17–31 s typical, sometimes about 60 s. The watch scans in 8 s windows (backoff 500/1000/2000/3000 ms); some windows see 50–60 devices and no match. Cause unknown.
- **`getServices` alone takes 4–4.8 s** on the watch.
- **Screen off:** the OS freezes the watch app (no CTRL writes, no logs); the GATT link stays and the stack acks notifications, so the phone showed "connected" while the watch showed "searching". The earlier "confirmed notify counts as alive" exception kept these zombie links and was removed. Verified in a log: `keepalive_miss silent_ms=45132`, then `link_down reason=keepalive`, then advertising restarted. A peer that never subscribes is dropped after 15 s (`no_subscribe`).
- **Persisted-peer direct connect failed** with a 9 s deadline: no `peer_connect` on the phone, then fallback to scanning. Suspected cause: Android rotates the advertising address. Unproven.
- Watch behaviour after wake/reconnect on 0.5.6 was never confirmed.
- WATCH_LOG (`0x16`) works, including `prev` lines persisted across app runs.

## Not done / unknown

- **No independent review** was completed for Phases 0–3 (BLE v2, RFCOMM install, onboarding, diagnostics) or for 0.5.6. The user waived it while Codex was failing; a later attempt failed with the wrong model ID (`astra-6.3`; the ID is `gpt-6.3-astra`, which then also failed).
- 15 choices where the spec was unknown (U1–U15): `research/11-rfcomm-install-impl-notes.md`.
- Meaning of watch command `20/2`.
- `.github/workflows/ci.yml` never seen running; a release-signed rpk never installed on a fresh device.
- Ideas, none started: map frames over BLE v2 (IMAGE kind 3); UI redesign (clean-room, do not copy the proprietary "G Navigation" app: no code, UI or assets); filter the device picker to watch-like names.
- Stale: README files still say "0.5.0 (code 12)". Git tags stop at `v0.3.1`.
