# DEVLOG — history, measurements, open issues

Newest first. Facts that are not obvious from the code. Rules for agents live in `../AGENTS.md`; keep this file for history and test results.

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
