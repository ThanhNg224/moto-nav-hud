# Phone-to-watch data contract (v2.1)

This is the single source of truth for the data contract between `phone-app/` (Android) and `watch-app/` (Xiaomi watch quick app). It is written for developers of either app. Any change to the contract must be made in this file first.

## Version history

- **v1.0/v1.1 (2026-11-23):** initial contract, revised after an external design review.
- **v1.2:** revised after an external code review. Added the pairing code `p`, made the NAV characteristic Notify-only, added effective source age on the watch, and set realistic byte budgets.
- **v1.3 (2026-11-23):** added the optional key `y`, which marks demo frames from the phone.
- **v1.4 (2026-11-25, app 0.4.2):** payload unchanged. Changed the source-age rules for `k=1` (10 to 65 s of silence is "stale", not data loss) and the deadline after which the phone falls back to `k=0`.
- **v1.5 (2026-11-25):** payload unchanged. Long stops (for example at a red light) no longer lose guidance: the phone keeps `k=1` for up to 600 s while the Maps notification is still present (confirmed every 3 s, without refreshing `a`), and the watch reports `k=1` data lost only when source age exceeds 660 s.
- **v2.0 (2026-12-11):** BLE link layer v2 (see [BLE link v2](#ble-link-v2)): a watch-to-phone WRITE characteristic (hello, ack, keepalive, commands), a DATA notify characteristic with framed, chunked, CRC32-checked messages, and version negotiation with v1 fallback. The NAV JSON payload below is unchanged (`v` stays 1) and is carried as message kind NAV.
- **v2.1 (2026-12-14):** BLE link stability & Phase 2 readiness: `AdvertisingSet` kept alive across connections with 2 s post-subscribe resume & 30 s idle health check; keepalive tightened to 3 s (watch); phone drops a silent peer after 45 s; priority lanes `CTRL > NAV > MAP` with preemptable `MAP`; watch reassembly limit raised to 16384 bytes; `COMMAND` `0x01 MODE` (`0` = battery-saver HUD, `1` = full map).

## Payload

JSON, UTF-8. The size limit is measured on the serialized string: at most `min(180, MTU-3)` bytes.

```json
{"v":1,"p":"MOTONAV1","z":48211,"q":42,"i":7,"a":900,"k":1,"m":3,"x":0,"d":180,"s":"Nguyễn Văn Linh","e":"12:45","r":4200}
```

| Key | Meaning | Type | Notes |
| --- | --- | --- | --- |
| `v` | contract version | int | always 1 |
| `z` | phone session | int | random number generated each time the service starts |
| `q` | sequence number within the session | int | strictly increasing for every message sent |
| `i` | step identifier | int | the phone increments it when `(m, x, s)` changes or when `d` jumps up after passing a step; used to vibrate exactly once per step |
| `a` | source age, ms | int | time from the most recent real Maps update (`postTime`) to the moment of sending; heartbeats and the notification-alive check do NOT refresh `a` |
| `k` | state | int | 0 idle / not navigating, 1 navigating, 2 rerouting, 3 arrived. **`k` takes precedence over `m`** |
| `m` | maneuver | int | see [Maneuvers](#maneuvers-m) |
| `x` | roundabout exit | int | 0 if not applicable |
| `d` | distance to the maneuver, meters | int | -1 if unknown |
| `s` | street name or instruction | string | truncated at a character (grapheme) boundary; the byte size of the JSON is re-measured after truncation; empty if absent |
| `e` | estimated arrival time `HH:mm` | string | empty if unknown |
| `r` | remaining distance, meters | int | -1 if unknown |
| `p` | pairing code | string | up to 8 characters `[A-Za-z0-9]`, set identically in `phone-app` (Prefs) and `watch-app/src/common/config.js`. The watch drops every message with a different `p`. It is sent in clear text, so it only guards against accidental or casual spoofing; it is not encryption |
| `y` | demo marker | int | OPTIONAL. Present (value 1) only when the frame comes from the phone's demo mode; absent for real navigation. It is part of the core and is never truncated. The watch shows a "demo" label when `y`=1; older watches ignore unknown keys and are unaffected (`v` stays 1). Real Google Maps navigation always wins over demo: when Maps is navigating, the phone stops demo and sends real frames (no `y`) |

`t` (phone timestamp) has been removed from the contract; measure latency with RTT when needed.

### Byte budget and truncation

When a message exceeds the byte budget, drop fields in this order: `e`, then shorten `s` progressively, then drop `s`, then drop `r` if the core still does not fit (order: e, s, r).

- The minimal core is `v,z,q,i,a,k,m,x,d,p`, plus `y` (`,"y":1`, +6 bytes) on demo frames. With realistic maximum values it is about 100 bytes, so a negotiated MTU of at least 107 is required (113 for demo frames at maximum values).
- If the core does not fit in `min(180, MTU-3)`, the phone does NOT send (it returns a "does not fit" result and shows a warning on the phone screen). It must never send a message over budget.
- The watch cannot know the real MTU (the API does not return the negotiated value). If no valid message arrives within 8 seconds after subscribing, it subscribes again. The rider sees the watch's localized connection phase; the string "Không có dữ liệu BLE (MTU?)" ("no BLE data (MTU?)") is a debug diagnostic only.

## Phone rules

- Send on change (`k`, `m`, `x`, `s`, or `d` differing by 10 m or more) and send a heartbeat every 1000 ms. A heartbeat resends the last state with `a` advanced by exactly the elapsed time and `q` incremented.
- When the Maps notification disappears, the listener disconnects, or parsing fails: send `k=0` immediately (or `k=2` if the route is being recalculated).
- Expiry by source age, measured from the last real Maps post:
  - `k=1` expires after 75 s without a new Maps post. Maps only reposts when the displayed text changes, so 30 to 60 s of silence on a straight road or while stopped is normal.
  - Exception: if the most recent notification-alive check (within the last 15 s) confirmed that the selected Maps notification is still present and ongoing, keep `k=1` for up to 600 s after the real post (for example, a long red light).
  - `k=3` expires after 15 s.
  - `k=2` does not expire by time.
  - On expiry, send `k=0`; never keep the old state.
- Every 3 s the phone checks `getActiveNotifications` to detect a disappeared notification immediately, or to pick up a post with a newer `postTime` whose callback was missed. This check does NOT refresh `a`; `a` only grows with time since the most recent real Maps post.
- Send `k=3` only when arrival is clearly recognized; cancelling navigation is `k=0`.
- Use a new `z` each time the service starts; `q` starts at 1.

## Watch rules

- **Accepting messages:** drop messages with a wrong `v`, malformed JSON, a missing core field, or a `q` that is not greater than the last accepted `q` of the same `z` (duplicates are dropped and do not refresh the timer). On a new `z`: accept it immediately, reset `q` and the vibration state, and hide guidance until the first valid message of the session arrives.
- **Staleness (watch side):** if no message is accepted for more than 3000 ms (`STALE_MS`), show "MẤT DỮ LIỆU" (data lost) immediately and hide the arrow, even when in a quiet state described below. Effective source age is `a + (now - time received)`. The thresholds are `MAX_SOURCE_AGE_MS` = 10000 ms and `NAV_LOST_SOURCE_AGE_MS` = 660000 ms, applied by `k`:
  - `k=1` (navigating): up to 10000 ms is **fresh**. Above 10000 ms and up to 660000 ms (`NAV_LOST_SOURCE_AGE_MS`) is **quiet (stale)**: keep the arrow, distance and street name, and show a dim "cũ Ns" ("old Ns" in English) next to the distance. There is no banner, no "data lost" vibration, no proximity vibration, and no change of approach color or arc. Above 660000 ms: "MẤT DỮ LIỆU" as above, arrow hidden. The phone is the real decision maker: it sends `k=0` when the Maps notification disappears or after 600 s, so the 660 s threshold is only a safety net.
  - `k=2` (rerouting) and `k=3` (arrived): limit of 10000 ms as before; beyond it, show "MẤT DỮ LIỆU".
  - If the watch clock goes backwards (now < time received), treat it as data lost until a new message arrives.
  - When the channel disconnects, clear the displayed guidance immediately (keep only the last `z`/`q` so a duplicate cannot restore it) and stay hidden until a new valid message arrives.
  - The watch remembers a few superseded `z` values and drops their messages.
- **Range checks before changing state:** `q` >= 1, `a` >= 0, `d` >= -1, `x` >= 0, every integer within JavaScript's safe range, `p` matches. Drop messages with invalid UTF-8.
- **`k` takes precedence:** when `k` is not 1, immediately clear the arrow and every turn warning. `k=0` shows the idle screen, `k=2` shows "Đang tính lại" (rerouting), and `k=3` shows "Đã đến" (arrived).
- **Vibration:** only when `k=1`, `m` is not 0, `d >= 0` and the source is fresh (no vibration while quiet/"cũ Ns"). Each step (`i`) vibrates only once, at the most urgent threshold that applies: `d <= 50` gives 3 long pulses, otherwise `d <= 200` gives 2 short pulses. If the first observation is already inside a threshold, it still vibrates (once, at the most urgent applicable threshold). When a more urgent threshold is reached, cancel any vibration in progress before starting the new one. Data loss vibrates once per loss episode; the idle screen, arrival, and the startup timeout do not vibrate.

## Maneuvers (`m`)

| Value | Meaning |
| --- | --- |
| 0 | unknown |
| 1 | straight |
| 2 | slight left |
| 3 | left |
| 4 | sharp left |
| 5 | slight right |
| 6 | right |
| 7 | sharp right |
| 8 | U-turn |
| 9 | roundabout (with exit `x`) |
| 10 | keep left |
| 11 | keep right |
| 12 | arrived |
| 13 | depart |

## Transports

- **A, interconnect:** `connect.send` from the phone (XMS `MessageApi.sendMessage(nodeId, bytes)`); the watch receives `onmessage({data})` as the JSON string above. Not yet implemented on the phone side in this iteration.
- **C, BLE GATT** (Android is the peripheral, the quick app is the central):
  - Service UUID `6e4f0001-b5a3-f393-e0a9-e50e24dcca9e`, NAV characteristic `6e4f0002-b5a3-f393-e0a9-e50e24dcca9e` (Notify only, with CCCD 0x2902; no Read, so strangers cannot read a snapshot). The CCCD accepts only 0x0001 (enable) or 0x0000 (disable) at offset 0.
  - **Advertising:** the primary packet contains the flags and the 128-bit service UUID (31 bytes total at most). The scan response carries the same 128-bit service UUID (18 bytes) plus the device's Bluetooth name when it fits (name at most 11 characters: 18 + 2 + 11 = 31; Android cannot set an arbitrary name), so a scanner that reports only the scan-response packet still matches. A name that does not fit is dropped, leaving the UUID only. The watch does NOT depend on the name: every scan path filters by service UUID. The phone precomputes this from the adapter name (UTF-8 bytes <= 11); with legacy AdvertisingSet parameters an oversize scan response makes `startAdvertisingSet` throw `IllegalArgumentException` (not a `DATA_TOO_LARGE` callback), and a `DATA_TOO_LARGE` result or that exception both retry the set without the name. Check that `BluetoothLeAdvertiser` is non-null, that permissions are granted, and the start result.
  - **Watch-side order:** treat the `connect` callback only as acknowledgement that the command was issued; start MTU negotiation, service discovery and subscribe only after the CONNECTED state event.
  - **MTU:** the watch requests 185 (v1 watch) or 247 (v2 watch) after connecting; Android uses each peer's negotiated MTU to compute `min(180, MTU-3)` for v1. The default MTU of 23 holds only 20 bytes, which is not enough for v1; v2 chunks frames instead (see [BLE link v2](#ble-link-v2)).
  - **Advertising enable logging:** every explicit `enableAdvertising(true,0,0)` logs `adv_enable reason=health|resume|restart`; the matching `adv_set_enabled` carries that reason while the app's enable is pending, and `reason=stack` when the stack fired the callback by itself. `advEnableReason` is cleared only by an `enabled=true` callback (an `enabled=false` callback leaves it) and whenever advertising is stopped, so a stale reason never labels a later callback. On failure: the AdvertisingSet callback (`adv_set_failed`) calls `fail()` (closes the GATT server) only when no watch is subscribed (`subscriberCount == 0`); with a subscribed watch it only logs and leaves the retry to the health check. The legacy `AdvCb.onStartFailure` path (`adv_failed`, used only when AdvertisingSet is unsupported) calls `fail()` for every error except `ALREADY_STARTED` (ignored) and `DATA_TOO_LARGE` with a name (retried without the name), and, like the AdvertisingSet path, only when no watch is subscribed (`subscriberCount == 0`); with a subscribed watch it logs `adv_start_failed code=<n> kept_link=true` and keeps the link.
  - **Notify:** send only to peers that have written the CCCD; send a snapshot immediately when a peer subscribes; allow one notification in flight at a time, keeping only the latest message until `onNotificationSent`; the watch resubscribes by itself after a reconnect. Stall handling, keepalive and advertising rules of [BLE link v2](#ble-link-v2) also apply to v1 peers, except keepalive (v1 peers never write).
  - **Choosing the right peer:** the watch filters by service UUID; it can also pin the address of the first successfully connected device in its configuration (`config.js`) to avoid connecting to another phone.
- The phone sends the same JSON on every transport; the watch accepts a message from whichever transport delivers a valid one first, and every message goes through the same `z`/`q` filter.

## BLE link v2

Version 2 of the BLE link layer. It changes only how bytes travel over GATT; the NAV JSON payload, its byte budget (180 bytes) and every phone/watch rule above are unchanged. A v2 phone still serves v1 watches, and a v2 watch still works with a v1 phone.

### GATT layout (service `6e4f0001-b5a3-f393-e0a9-e50e24dcca9e`)

| UUID | Name | Properties | Direction | Since |
| --- | --- | --- | --- | --- |
| `6e4f0002-b5a3-f393-e0a9-e50e24dcca9e` | NAV | Notify (CCCD) | phone -> watch, one v1 JSON per notification | v1 |
| `6e4f0003-b5a3-f393-e0a9-e50e24dcca9e` | CTRL | Write, Write Without Response | watch -> phone, control packets | v2 |
| `6e4f0004-b5a3-f393-e0a9-e50e24dcca9e` | DATA | Notify (CCCD) | phone -> watch, frame packets and control replies | v2 |

No characteristic is readable. The CCCD rules of NAV apply to DATA. The phone accepts both write types on CTRL (the Vela API picks the write type from the characteristic properties and does not document which one); it answers a Write Request with success only for a well-formed packet. Malformed CTRL packets are answered with `GATT_INVALID_ATTRIBUTE_LENGTH` / `GATT_REQUEST_NOT_SUPPORTED` and otherwise ignored.

All multi-byte integers are little-endian. Byte 0 of every CTRL and DATA packet is the packet type.

### Negotiation and v1 fallback

1. Watch: connect, request MTU 247 and wait for the callback (at most 1.5 s), discover services.
2. If CTRL and DATA exist: enable notify on DATA, then write `HELLO`. Otherwise (v1 phone) subscribe NAV as in v1.
3. Phone: a peer becomes **v2** when it writes a valid `HELLO` with `version >= 2`. The phone answers `HELLO_ACK` and from then on sends NAV messages to that peer as frames on DATA (never on NAV).
4. A peer that subscribes NAV and never writes `HELLO` (a v1 watch) is served exactly as in v1: one JSON per notification on NAV, limited to `min(180, MTU-3)`.
5. If `HELLO_ACK` does not arrive within 3 s (or the write fails), the watch falls back to v1 on the same connection (subscribes NAV).

### Phone -> watch packets (DATA)

| Type | Name | Layout | Size |
| --- | --- | --- | --- |
| `0x01` | META | `[0x01, kind u8, frameId u8, totalLen u32, chunkCount u16, chunkSize u16, crc32 u32]` | 15 |
| `0x02` | CHUNK | `[0x02, frameId u8, idx u16, payload...]` | 4 + payload |
| `0x11` | HELLO_ACK | `[0x11, version u8, mtu u16]` (`mtu` = the phone's view of the negotiated ATT MTU, 23 if unknown) | 4 |
| `0x13` | KEEPALIVE_ACK | `[0x13, seq u8]` | 2 |

- A **frame** is one META followed by `chunkCount` CHUNK packets with the same `frameId` and `idx = 0..chunkCount-1` in order. `chunkCount = ceil(totalLen / chunkSize)`, every chunk carries exactly `chunkSize` bytes except the last (`totalLen - (chunkCount-1)*chunkSize`). `totalLen >= 1`.
- `crc32` is CRC-32/ISO-HDLC (zlib, poly `0xEDB88320` reflected, init and xorout `0xFFFFFFFF`) over the whole frame payload. Check value: `crc32("123456789") = 0xCBF43926`.
- `frameId` increments per frame per peer and wraps at 255.
- **Packet size:** before the phone has seen `onMtuChanged` for the peer every DATA packet is at most 20 bytes (`chunkSize = 16`); after it, at most `min(MTU - 3, 512)` bytes (`chunkSize = packet size - 4`).
- **Message kinds** (`kind`): `0x01` NAV (payload = the v1 JSON above, UTF-8, at most 180 bytes, same truncation rules), `0x02` VECTOR (reserved, Phase 4), `0x03` IMAGE (reserved, Phase 4). A watch ignores kinds it does not know (after the CRC check).
- **Watch reassembly:** a META starts a new frame and abandons any incomplete one. A CHUNK with another `frameId`, an out-of-range or duplicate `idx`, or a wrong length is dropped. When all chunks are present the watch checks the CRC; a mismatch drops the frame. A META whose `totalLen` exceeds 16384 bytes or whose fields are inconsistent is dropped.

### Watch -> phone packets (CTRL)

| Type | Name | Layout | Size |
| --- | --- | --- | --- |
| `0x10` | HELLO | `[0x10, version u8]` (this spec: 2) | 2 |
| `0x12` | KEEPALIVE | `[0x12, seq u8]` | 2 |
| `0x14` | ACK | `[0x14, frameId u8, status u8]` (`0` = frame accepted by CRC, `1` = CRC mismatch) | 3 |
| `0x15` | COMMAND | `[0x15, cmd u8, arg i8]`: `cmd 0x01` MODE (`arg` = `0` battery-saver HUD, `1` full map), `0x02` ZOOM (`arg` = step, signed). | 3 |
| `0x16` | WATCH_LOG | `[0x16, seq u8, utf8 text...]`: optional diagnostics. `text` is at most 120 bytes of ASCII lines `<t_ms_since_app_start> <event> <k=v>...` separated by `\n`; `seq` increments per packet (wraps at 255). The phone logs each line as event `watch_log seq=<n> <line>` (at most 20 lines per second, excess dropped) and otherwise ignores it. A phone that predates this type rejects the write as malformed (`ctrl_reject`); the watch then stops sending logs for that connection | 2-122 |

**Diagnostic channel (WATCH_LOG).** The watch console is not visible, so the watch mirrors its own log lines (scan, connect, MTU, getServices, CCCD, hello_ack, retry with backoff, hide/show) into a ring buffer of at most 60 lines (100 ASCII characters each, oldest dropped on overflow; MAC addresses masked, no user data). It flushes the buffer in order right after `HELLO_ACK`, then every `WATCH_LOG_MS` (10 s) while connected and the buffer is not empty. WATCH_LOG writes have the lowest priority: they go out only when no HELLO/ACK/KEEPALIVE write is queued. Like any CTRL write it counts as proof of life on the phone. The watch also pushes one `boot app=<versionName> code=<versionCode> ble_keep=<mode>` line right after the first `HELLO_ACK` of the watch process (once per process, not per reconnect; omitted if the app-info API is unavailable) and flushes immediately on `ev hide` (when BLE is kept) / `ev show` instead of waiting for the timer. On `ev hide` with BLE stopped and on destroy the watch only persists the ring to storage (no flush before the hub stops); the lines return as `prev ...` lines in the next session. The ring is flushed back to back after `HELLO_ACK` (no extra pacing; the phone's 20/s cap applies). `L.count` counters are console-only and never occupy ring slots. On the phone, `events.log` gets `bundled_rpk name=… code=…` at service start, an `install result=… from=… to=… ms=…` line per install run (`install result=fail kind=… ms=…` on failure), and a final `link_stats` line on every `link_down` and on service stop (besides the 60 s line); `link_stats` carries `wl_dropped=<n>` only when watch_log lines were dropped by the 20/s cap.

### Sending rules (phone)

- At most one notification in flight for the whole GATT server; the next packet is sent only after `onNotificationSent`. Per peer, control replies go before frame packets.
- **Priority & Latest wins:** per peer on `DATA`, priority is `CTRL` (`HELLO_ACK`, `KEEPALIVE_ACK`) > `NAV` (`0x01`) > `MAP` (`0x02` VECTOR / `0x03` IMAGE). Each peer holds at most one frame being sent, one pending `NAV` builder, and one pending `MAP` payload (latest wins for both). A `NAV` frame already started is finished (unless the peer stalls); an in-progress `MAP` frame with more than 4 packets remaining is preempted when a newer `NAV` or `MAP` frame is waiting (when ≤ 4 packets remain, it finishes first to avoid starving `MAP` under 1 Hz `NAV` heartbeats). Phase 2 map producers must also pace `MAP` frame size/cadence to negotiated MTU/throughput. Single-packet `CTRL` replies are sent ahead of frame packets without aborting an in-progress frame on the watch reassembler. The `NAV` JSON is built when its frame starts, so `a` is fresh.
- **Stall:** if `onNotificationSent` does not arrive within 2000 ms the phone releases the slot, drops the rest of that frame and continues with the newest state (retry). After 2 consecutive stalls on the same peer it disconnects **only that peer** (`cancelConnection`) and resumes advertising. The GATT server is never rebuilt for a stall and the service never stops itself because of BLE delivery problems.
- **Keepalive (phone side):** any CTRL write refreshes the peer. A v2 peer silent for more than 45000 ms is disconnected (`cancelConnection`) and advertising resumes. Confirmed notifies (`onNotificationSent` success) do NOT keep the peer alive: a watch app frozen by the OS (screen off) keeps its BLE link and keeps acking notifications at the link layer, so only CTRL writes prove the app is alive; a zombie link would keep the watch from ever seeing the phone as newly connectable. The watch writes every 3 s (ACKs for NAV frames count too). 45 s (not 12 s) lets a normal screen-off survive: the OS freezes the watch app, so a shorter limit drops the link on every screen-off and the reconnect needs a 17-60 s cold scan. Truly dead peers are also caught by the BLE supervision timeout / disconnect callbacks. When the watch app is destroyed (exit) it always stops its BLE hub, even in `BLE_KEEP_ON_HIDE=always`, so the GATT link drops immediately instead of lingering as a zombie until this timeout (hide with the screen off still keeps BLE). Diagnostics: `ctrl_rx` events (first CTRL write after link_up, then at most one per 10 s) and `ctrl_gap_max_ms` / `ctrl_silent_ms` in `link_stats`. v1 peers have no keepalive.
- **Advertising:** uses `AdvertisingSet` (legacy connectable+scannable, low-latency `INTERVAL_LOW` + `TX_POWER_HIGH`, parameters unchanged while a watch is subscribed so the watch can find the phone immediately after a disconnect) kept alive across connections (with legacy `startAdvertising` fallback if unsupported). If the BT controller disables advertising upon connection/subscribe, the phone re-enables it after 2000 ms (`POST_SUBSCRIBE_ADV_RESUME_DELAY_MS`) and runs a 30 s idle health check (`IDLE_ADV_HEALTH_CHECK_MS`), restarting the advertising set cleanly if hardware disabled it.
- GATT status codes on connection changes are logged with names: `0` SUCCESS, `8` CONN_TIMEOUT, `19` REMOTE_USER_TERMINATED, `22` LOCAL_HOST_TERMINATED, `133` GATT_ERROR; all lead to the same per-peer cleanup and advertising restart.

### Watch rules (v2)

- Write `KEEPALIVE` every 3000 ms (`BLE_KEEPALIVE_MS`) after `HELLO_ACK`; if `BLE_KEEPALIVE_MISS` (3) consecutive keepalives get no `KEEPALIVE_ACK`, close the connection and reconnect. Any valid frame received from the phone counts as proof of life and clears the miss count, so a busy-but-alive link never self-disconnects.
- Write `ACK` for every completed frame. CTRL writes are serialized (one at a time).
- Every NAV payload goes through the same `z`/`q` filter as v1; the 3 s staleness rule is unchanged.
- Scan windows: `BLE_SCAN_BURST_MS` 3000 each with a new scanner, `BLE_SCAN_SLEEP_MS` 300 between windows. To keep a long search from overflowing the 60-line ring, an unmatched `scan_sleep` window logs: where `w` counts windows since the last link-up (reset when the first frame arrives, so a search after a link drop logs full windows again; the UI `r<N>` label keeps the lifetime count), for `w` <= 3 the full set (`scan start`, histogram, `close`, `retry`); for `w` > 3 only one histogram line every 5th window (`w` % 5 == 0, suffixed with `v=<variant>`), with no `scan start` / `close` / `retry` lines (non-`scan_sleep` closes and every other line are unchanged). A 60 s search (about 18 windows) therefore adds at most about 19 lines. At each logged window deadline with no match the watch logs one line `scan w=<n> seen=<n> na=<noadv> nm=<nameonly> u16=<uuid16> ot=<other> st=<strong>` (st = rssi >= -75; at most about 60 characters, so it fits 100 with a timestamp prefix) and, only for the first 2 windows (`w` <= 2), up to two `scan top w=<n> n=<i> len=<n> types=<hex AD types>` lines for the strongest non-matching entries, deduplicated by device (no data bytes, addresses or names). The scan variant is rotated only after 2 consecutive windows with `seen=0` (the counter resets when any device is seen).
- Direct-connect to a remembered peer is disabled by default (`BLE_DIRECT_CONNECT: false`) because Android rotates its BLE advertising address (RPA); when enabled, it uses a 1200 ms timeout and falls back to scan at 0 ms (clearing the cached peer). Scan-to-connect uses a 25 ms settle between stopping scan and calling `connect`.
- Reconnect backoff depends on the cause: link loss (`BLE_BACKOFF_MS`), errors (`BLE_BACKOFF_ERROR_MS`), Bluetooth off (`BLE_BACKOFF_BT_OFF_MS`).

### Zombie link guards (v0.5.6)

- Watch direct connect deadline (`BLE_DIRECT_CONNECT_MS` = 1200) covers only the connect until the link is up; setup (MTU + getServices + CCCD) is bounded by `BLE_CONNECT_TIMEOUT_MS` (8000, since getServices alone takes 4-4.8 s on the S5); every failure path disconnects and closes the GATT device (log `dev close why=...`) before retry/scan.
- Phone drops a peer that has not subscribed (CCCD) or written CTRL within 15 s of connect: event `peer_drop reason=no_subscribe`, then advertising resumes.
