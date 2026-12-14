# 04 — Xiaomi Watch S5 RFCOMM protocol (clean-room behavioural spec)

Purpose: let MotoNav (MIT, Android) open a Bluetooth Classic RFCOMM link to the user's own
Xiaomi Watch S5, authenticate with the user's own 16-byte pairing key, and install / list /
uninstall a Vela QuickApp `.rpk`. This document describes wire behaviour only. It contains no
code, identifiers or line references from any decompiled program. Implementers must not read
the decompiled sources.

## 0. Conventions

- Confidence tags: **[OBS-D]** observed in the decompiled sample app (a third-party S5 helper
  app); **[OBS-P]** observed in public documentation/source; **[INF]** inferred; **[UNK]**
  unknown, to be resolved by HCI capture (section 12).
- Public sources used: Gadgetbridge project (AGPL-3.0) website pairing guide and source files
  for the Xiaomi SPP v2 packet and data-upload service. Read for facts only; no text or code
  copied. Where the decompile and Gadgetbridge agree, both tags are given.
- "LE" = little-endian. Byte offsets are 0-based. "PB" = Protocol Buffers wire format
  (varint tags `field<<3 | wiretype`; wiretype 0 varint, 2 length-delimited, 5 fixed32).
- Phone = MotoNav, watch = Xiaomi Watch S5.

## 1. Transport

| Item | Value | Conf. |
|---|---|---|
| Link | Bluetooth Classic (BR/EDR) RFCOMM, phone is the client | OBS-D |
| Service UUID | `00001101-0000-1000-8000-00805F9B34FB` (Serial Port Profile), resolved via SDP | OBS-D |
| Socket security | secure (authenticated/encrypted) RFCOMM. Needs an existing BR/EDR bond, which Mi Fitness creates | OBS-D (secure socket); INF (bond reuse) |
| Pre-connect | cancel any ongoing discovery before connecting | OBS-D |
| Connect timeout | 20 s, then abort | OBS-D |
| Reconnect backoff | 2 s, 4 s, 8 s, 15 s, 30 s | OBS-D |
| Stream framing | byte stream. Frames can be split or coalesced across reads, so buffer and resync on the magic bytes | OBS-D |

## 2. Layer 1: v1 "version probe" frame (sent once, before v2)

Right after the socket opens, the phone sends one legacy v1 frame, then waits for a v1 reply on
channel 0. All later traffic uses v2 frames (section 3). [OBS-D] Gadgetbridge also has a v1/v2
split. [OBS-P]

v1 frame layout [OBS-D]:

| Off | Size | Field |
|---|---|---|
| 0 | 3 | magic `BA DC FE` |
| 3 | 2 | LE u16 flags. Bits 0-3 = channel. Bit 14 and bit 15 are flags with unknown meaning [UNK] |
| 5 | 2 | LE u16 `len` = 3 + payload length |
| 7 | 1 | opcode [INF] |
| 8 | 1 | frame serial [INF] |
| 9 | 1 | data type [INF] |
| 10 | len-3 | payload |
| 7+len | 1 | terminator `EF` |

- The phone sends exactly these bytes: `BA DC FE 00 C0 03 00 00 01 00 EF` (channel 0, flags
  0xC000, len 3, header bytes 00 01 00, empty payload). [OBS-D]
- Reply: any well-formed v1 frame on channel 0. Payload byte 0 is read as the protocol
  version. The sample logs it but does not check it. [OBS-D] Expected value (e.g. 2) [UNK].
- There is no CRC on v1. The receiver validates 3 ≤ len ≤ 32767 and `EF` at the end. [OBS-D]
- After the reply, any extra bytes already buffered are parsed as v2. [OBS-D]

## 3. Layer 2: v2 frame (all later traffic)

| Off | Size | Field | Conf. |
|---|---|---|---|
| 0 | 2 | magic `A5 A5` | OBS-D, OBS-P |
| 2 | 1 | low nibble = packet type, high nibble = flags (phone sends 0) | OBS-D, OBS-P |
| 3 | 1 | sequence number (u8, wraps mod 256) | OBS-D, OBS-P |
| 4 | 2 | LE u16 payload length N | OBS-D, OBS-P |
| 6 | 2 | LE u16 CRC-16 over the **payload only** (0 when N = 0) | OBS-D, OBS-P |
| 8 | N | payload | |

CRC variant: **CRC-16/ARC** (reflected polynomial 0x8005, table constant 0xA001), init 0x0000,
refin/refout true, xorout 0x0000. Standard check value for ASCII "123456789" = `0xBB3D`.
[OBS-D, OBS-P]

Receiver: scan for `A5 A5`, wait until the full frame is buffered, verify the CRC. On a
mismatch, advance one byte and rescan. [OBS-D]

### 3.1 Packet types

| Type | Name | Payload | Conf. |
|---|---|---|---|
| 0 | NACK | empty. seq = next sequence the receiver expects | OBS-P. Sample behaviour is consistent (3.3) |
| 1 | ACK | empty. seq = sequence being acknowledged | OBS-P, OBS-D |
| 2 | Session config | see 3.2 | OBS-D, OBS-P |
| 3 | Data | `[channel u8][opcode u8][body]` | OBS-D, OBS-P |

Data channel byte (low nibble): 1 = protobuf command / auth, 2 = bulk "mass" data, 5 =
activity/fitness files. Opcode: 1 = plaintext body, 2 = encrypted body (section 5). [OBS-D,
OBS-P]

| Direction | Channel | Opcode |
|---|---|---|
| Phone → auth messages (4.x) | 1 | 1 (plain) |
| Phone → normal commands after auth | 1 | 2 (encrypted) |
| Phone → rpk / icon chunks | 2 | 1 (plain, **not** encrypted) |
| Watch → commands | 1 or 5 | 1 or 2. Decrypt when opcode = 2 |

### 3.2 Session config (type 2)

The phone sends this after the v1 reply, with seq 0. Payload [OBS-D, OBS-P]:

`01` (opcode: start request), then TLVs `[key u8][len LE u16][value]`:

| Key | Len | Value phone sends | Meaning |
|---|---|---|---|
| 1 | 3 | `01 00 00` | protocol version 1.0.0 |
| 2 | 2 | 64512 (`00 FC`) | max frame payload size |
| 3 | 2 | 32 | TX window (frames) |
| 4 | 2 | 10000 | send timeout, ms |

Full bytes: `01 01 03 00 01 00 00 02 02 00 00 FC 03 02 00 20 00 04 02 00 10 27`.

Watch reply: type 2, payload byte 0 = `02` (start response), same TLV format from offset 1. The
sample adopts key 2 (accepts 64..65535; default 64512), key 3 (accepts 1..64; default 4) and
key 4 (>0; default 10000). [OBS-D] Payload byte 0 = `03` (stop request) means the watch ends
the session; the sample closes the socket. [OBS-D] Opcode 4 = stop response. [OBS-P]

### 3.3 Sequencing, ACK/NACK, retransmission

- The phone keeps one global u8 sequence counter for every data frame it sends (auth,
  commands, chunks). [OBS-D]
- **Every** inbound type-3 frame is answered at once with a type-1 ACK: empty payload, same seq.
  [OBS-D]
- Inbound ACK (type 1) with seq S: every outstanding frame whose `(S - seq) mod 256 < 128` is
  acknowledged. This is cumulative and includes S itself. [OBS-D]
- Inbound NACK (type 0) with seq S: outstanding frames with `(S - seq) mod 256` in 1..127 are
  acknowledged. Frames at or after S are retransmitted byte-for-byte, with the same seq, in
  seq-distance order. [OBS-D, consistent with OBS-P]
- Ack timeouts (timer starts after the write): control/command frames 2 s, up to 2 retransmits.
  rpk chunks 10 s, up to 4 retransmits. After that, the operation fails. [OBS-D]
- TX priority: retransmits and protocol frames go ahead of queued new frames. [OBS-D]

## 4. Authentication handshake

Inputs: `authKey` (16 bytes from the 32-hex key, section 9). Random 16-byte `phoneNonce`
(CSPRNG). [OBS-D]

All auth messages are PB `Command` messages sent as data frames on channel 1, opcode 1
(plaintext). [OBS-D, OBS-P]

PB Command envelope (shared by every message in this document) [OBS-D, OBS-P]:

| Field | Type | Meaning |
|---|---|---|
| 1 | varint | type |
| 2 | varint | subtype |
| 3 | msg | Auth |
| 22 | msg | ThirdPartyApp (rpk) |
| 24 | msg | DataUpload (mass) |
| 100 | varint | status (0 = OK) |
| other | | other features, not needed here |

### 4.1 Message sequence

| # | Dir | Command type/subtype | Content |
|---|---|---|---|
| A1 | P→W | 1 / 26 | Auth(3) → field 30 { 1: bytes phoneNonce(16) } |
| A2 | W→P | 1 / 26 | Auth(3) → field 31 { 1: bytes watchNonce(16), 2: bytes watchHmac(32) }. Optional Auth status field 3 (varint) and/or Command status 100. Non-zero = reject |
| A3 | P→W | 1 / 27 | Auth(3) → field 32 { 1: bytes phoneHmac(32), 2: bytes encDeviceInfo } |
| A4 | W→P | 1 / 27 | status (Auth field 3 or Command 100). 0 = authenticated, else failure code |

All [OBS-D]. Field numbers 30/31/32 agree with public Gadgetbridge descriptions. [OBS-P]

A per-step timeout of 10 s covers v1 reply → session config → A2 → A4. [OBS-D]

### 4.2 Key derivation (after A2)

The sample requires authKey, phoneNonce and watchNonce to be exactly 16 bytes and watchHmac
to be 32 bytes, else it reports an invalid response. [OBS-D]

```
salt   = phoneNonce || watchNonce                      (32 bytes, that order)
PRK    = HMAC-SHA256(key = salt, msg = authKey)
T(0)   = empty
T(i)   = HMAC-SHA256(key = PRK, msg = T(i-1) || "miwear-auth" || byte(i)),  i = 1,2
OKM    = first 64 bytes of T(1) || T(2)
decKey = OKM[0..16)    encKey = OKM[16..32)
decNonce = OKM[32..36) encNonce = OKM[36..40)          (OKM[40..64) unused)
```
This is HKDF-SHA256 (RFC 5869) with salt = nonces, IKM = authKey, info = ASCII "miwear-auth"
(11 bytes, no terminator), L = 64. [OBS-D; label also OBS-P]

Verify the watch: `HMAC-SHA256(decKey, watchNonce || phoneNonce)` must equal watchHmac
(compare in constant time). A mismatch means a wrong key. The sample then tells the user to
export a fresh log and force-stop Mi Fitness. [OBS-D]

Phone proof: `phoneHmac = HMAC-SHA256(encKey, phoneNonce || watchNonce)`. [OBS-D]

### 4.3 Encrypted device info (A3 field 2)

Plaintext = PB DeviceInfo [OBS-D]:

| Field | Type | Sample value |
|---|---|---|
| 1 | varint | 0 |
| 2 | fixed32 float | Android API level (e.g. 34.0) |
| 3 | string | `Build.MODEL` (fallback "Android") |
| 4 | varint | 0 |
| 5 | string | region code. Sample hard-codes "VN". Whether "CN"/other affects anything [UNK] |

Cipher: **AES-128-CCM** with key = encKey, nonce = `encNonce(4) || 00×8` (12 bytes, so L = 3),
tag length M = 4, no associated data. Output = ciphertext || 4-byte tag. [OBS-D] (B0 flag
byte 0x0A, counter blocks flag 0x02, payload counters start at 1, counter 0 masks the tag;
standard CCM, so any RFC 3610 implementation with these parameters matches.)

## 5. Session encryption (after A4 = 0)

- Phone → watch commands: body = **AES-128-CTR**(key = encKey, initial counter block = encKey
  itself), no padding. **The counter restarts for every message** (a new cipher per message).
  [OBS-D; also OBS-P that Gadgetbridge uses CTR on SPP v2]
- Watch → phone opcode-2 bodies: AES-128-CTR with key = decKey, IV = decKey, restarted per
  message. [OBS-D]
- encNonce/decNonce are used only for CCM in A3. [OBS-D] (Keystream reuse is a weakness of the
  vendor protocol, not ours to fix.)
- Mass-channel (2) chunks are plaintext. [OBS-D, OBS-P]
- After auth the sample sends GET_DEVICE_INFO (2/2) and GET_DEVICE_STATUS (2/1), then sets the
  time. These are optional for rpk install. [OBS-D] A 60 s post-auth timer exists; whether the
  watch needs keep-alive traffic [UNK].

## 6. RPK install sequence

Inputs: the `.rpk` bytes (ZIP, starts with `PK`). From its `manifest.json`: `package`
(required), `versionCode` (int ≥ 0, required), `versionName`, `name`. `md5 = MD5(whole rpk
file)`. The sample limits size to ≤ 10 MiB. [OBS-D]

| Step | Dir | Command | Fields | Conf. |
|---|---|---|---|---|
| R1 prepare | P→W enc | 20 / 1 | 22 → field 2 { 1: string package, 2: varint versionCode, 3: varint fileSize } | OBS-D |
| R2 prepare resp | W→P | 20 / 1 | Command 100 status (non-zero = reject). 22 → field 3 { 1: varint status, 2: varint expectedSliceLength } | OBS-D |
| R3 mass prepare | P→W enc | 22 / 0 | 24 → field 1 { 1: varint dataType = **64** (rpk), 2: bytes md5(16), 3: varint fileSize } | OBS-D. Type 22/0 and fields also OBS-P |
| R4 mass resp | W→P | 22 / 0 | Command 100 status. 24 → field 2 { 1: bytes dataId, 2: varint status, 3: varint compressMode, 4: varint resumeOffset, 5: varint expectedSliceLength } | OBS-D. OBS-P mentions resume and chunk size |
| R5 chunks | P→W plain ch 2 | — | see 6.1 | OBS-D, OBS-P |
| R6 done | — | — | complete when **every chunk is ACKed**. No explicit "installed" message was observed. The watch installs in the background | OBS-D. Completion-report message [UNK] |
| R7 verify | P→W enc | 20 / 0 | list (section 7). Check package + versionCode | INF |

R2 `22.3.status` [OBS-D]: 0 = OK, 1 = storage full or watch busy, 2 = incompatible package or
invalid version, other = generic failure. Watch-face / icon upload uses dataType 16 / 50 for
comparison. [OBS-D, OBS-P]

R4 handling [OBS-D]:
- Command status = 1: proceed from offset 0, slice = R2 expectedSliceLength. Meaning of
  status 1 (e.g. "already have it") [UNK].
- Other non-zero Command status, missing field 24, or `24.2.status ≠ 0`: abort.
- Otherwise slice = R4 field 5 if > 0, else R2 field 2 if > 0, else 4096. offset =
  clamp(R4 field 4, 0, fileSize). If offset ≥ fileSize: done.
- compressMode is recorded but data is always sent uncompressed. Valid modes [UNK].

### 6.1 Mass payload and chunking

Mass payload [OBS-D, OBS-P]:

| Off | Size | Field |
|---|---|---|
| 0 | 1 | `00` |
| 1 | 1 | dataType (64) |
| 2 | 16 | MD5 of the whole file |
| 18 | 4 | LE u32 remainingLen = fileSize − offset |
| 22 | remainingLen | file bytes [offset, fileSize) |
| end | 4 | LE u32 CRC-32 (IEEE 802.3 / zlib) over **all preceding bytes** (header + data) |

Slice size: `slice = clamp(sliceFromWatch, 64, clamp(maxFrame − 2, 256, 64500))`, where maxFrame
is session key 2. Data per chunk = slice − 4, minimum 60. [OBS-D]

Chunk i (1-based) of T = ceil(payloadLen / (slice−4)) [OBS-D, OBS-P]:

| Off | Size | Field |
|---|---|---|
| 0 | 2 | LE u16 T (total parts) |
| 2 | 2 | LE u16 i (part index, 1..T) |
| 4 | ≤ slice−4 | next slice of the mass payload |

Each chunk becomes one v2 data frame: channel 2, opcode 1, body = chunk, own sequence number.
The frame payload is slice + 2 bytes. [OBS-D]

Window / flow control [OBS-D]:
- Control commands obey the watch's session window (key 3).
- For rpk chunks the sample uses its own AIMD window: start 48 in flight, max 64. Each 12 acked
  chunks add +2 (after any loss, each 16 add +1). Halve on a NACK or timeout, with a floor of
  6. **Recommendation [INF]:** start at the watch-advertised window (key 3), never above 32,
  and widen only after a capture shows the watch tolerates more.
- Transfer inactivity watchdog: 30 s with no progress means failure. [OBS-D]
- Partial progress persists only through resumeOffset. Resume after reconnect [UNK] (6.2).

### 6.2 Resume / retry

On reconnect, repeat R1→R4. If R4 returns resumeOffset > 0, send only the remainder. The mass
header remainingLen and CRC cover only the remainder. [OBS-D] Whether the watch really returns
a non-zero offset [UNK]. Gadgetbridge treats a non-zero value as an error. [OBS-P]

## 7. List installed apps / uninstall

| Op | Dir | Command | Fields | Conf. |
|---|---|---|---|---|
| List | P→W enc | 20 / 0 | no body | OBS-D |
| List resp | W→P | 20 / 0 | Command 100 status. 22 → field 1 { repeated 1: AppInfo } | OBS-D |
| Uninstall | P→W enc | 20 / 3 | 22 → field 5 { 1: string package, 2: bytes signature (optional, copied from AppInfo.2) } | OBS-D |
| Uninstall resp | W→P | 20 / 3 | Command 100 status: 0 = removed. Sample then re-lists | OBS-D |

AppInfo [OBS-D]: 1 string package, 2 bytes signature, 3 varint versionCode, 4 varint/bool
flag (meaning [UNK]), 5 string display name.

Uninstall response timeout in the sample: 10 s. [OBS-D]

## 8. Error / status summary

| Where | Value | Meaning |
|---|---|---|
| Command field 100 | 0 / non-zero | OK / error (code meanings [UNK]) |
| Auth A2 status | non-zero | watch rejected the auth request |
| Auth A4 status | non-zero | authentication failed (e.g. wrong phoneHmac) |
| HMAC mismatch at A2 | — | wrong authKey (stale key after re-pair or reset) |
| R2 22.3.1 | 1 / 2 / other | storage full or busy / incompatible package or version / other |
| R4 24.2.2 | non-zero | watch refuses the transfer |
| Retries exhausted | — | link failure. Close, back off, reconnect |
| v2 session config `03` | — | watch-initiated session stop |
| RFCOMM EOF/IOException | — | link lost (e.g. Mi Fitness took the channel) [INF] |

## 9. Getting the auth key (Mi Fitness log export)

User procedure, as the sample app tells the user [OBS-D]: open Mi Fitness → Profile → About
this app → tap the logo (not the version text) quickly ≥ 10 times → confirm. A `…log.zip` is
saved to `Download/wearablelog/`. Pick the newest one. Do **not** unpair or reset the watch,
because that creates a new key. [OBS-D; invalidation on unpair also OBS-P]

Parser behaviour [OBS-D]:
- Open the zip and scan text-like entries: `.log`, `.txt`, `.json`, names containing `.log.`
  or `.bak`, or no extension. Skip `.png/.jpg/.webp/.bin/.so/.db`.
- Key: a JSON-ish key (quotes may be backslash-escaped) named `encryptKey`, `authKey`,
  `auth_key` or `secretKey`, followed by exactly 32 hex chars. Loose `name=value` / `name: value`
  forms are also accepted for `encryptKey|authKey|auth_key|key`, as is a pattern of a MAC
  followed by a separator and 32 hex chars. Reject all-`0` or all-`F` keys.
- MAC: a `"mac"` JSON value (colon hex) or `mac=`/`mac:` forms. Device id: a `"did"` value of
  4–24 decimal digits. Also `"model"`, `"name"`, `"isCurrent": true|false`, and `width`/`height`
  (450–500 hints at a watch screen).
- Device filter: model or name contains `p62`, `o62` or `n62`, or "watch s5/s4/s3". That `p62`
  = S5 [INF]. The key is bound to the record whose MAC matches the bonded device chosen by the
  user.
- Public guidance: the key can also appear as `encryptKey`, `token`, `authKey`,
  `huamiAuthKey`, `encrypt_key` in Mi Fitness logs under
  `Android/data/com.xiaomi.wearable/files/log/` (e.g. `XiaomiFit.device.log`). The
  last-occurring key is usually current. [OBS-P]
- Key bytes = hex-decode of the 32 chars (16 bytes). [OBS-D] Never log or upload the key.

## 10. Coexistence with Mi Fitness

- Known: the sample tells the user to force-stop Mi Fitness (and disable its autostart /
  notification access) before connecting, "so it won't compete for Bluetooth". It shows a
  "Mi Fitness conflict detected" warning and attaches "force-stop Mi Fitness" to the
  wrong-key error. [OBS-D]
- Unknown: whether the S5 accepts a second SPP connection while Mi Fitness holds one,
  whether a new connection kicks the old one, and whether Mi Fitness reconnecting
  steals the channel mid-transfer [UNK]. Assume [INF] **one active SPP client at a time**:
  the watch probably runs one RFCOMM server channel with one session state, and per-session
  nonces/keys would let the two apps break each other's sessions.
- Also unknown: whether MotoNav's later BLE nav link (separate doc) can coexist with Mi Fitness
  [UNK]. Bulk rpk install should be a short, exclusive window.

## 11. Implementation state machine (summary)

`IDLE → RFCOMM_CONNECTING (20 s) → V1_PROBE (10 s) → SESSION_CONFIG (10 s) → AUTH_NONCE (10 s)
→ AUTH_PROOF (10 s) → READY`. From READY: `RPK_PREPARE → MASS_PREPARE → SENDING → SENT →
VERIFY(list)`. Any auth failure goes to `CLOSED` with a user-facing reason. Do not auto-retry
auth with the same key more than once. [INF]

## 12. Bring-up checklist (real watch, with HCI snoop)

HCI snoop capture on Android:
1. Developer options → enable "Bluetooth HCI snoop log" (choose "Enabled", not "Filtered").
   Toggle Bluetooth off/on.
2. Run the experiment.
3. `adb bugreport bugreport.zip`. The log is at `FS/data/misc/bluetooth/logs/btsnoop_hci.log`
   (path varies by vendor; on some devices `adb pull /sdcard/btsnoop_hci.log`).
4. Open it in Wireshark with filter `btrfcomm` / `btspp`. Export RFCOMM payload bytes.
   Payloads are encrypted after auth, so decrypt offline with keys derived per 4.2 from the
   captured nonces and **your own** key.

Experiments in order:

| # | Experiment | Expected observation | Resolves |
|---|---|---|---|
| E1 | Mi Fitness force-stopped. Connect to the SPP UUID | socket opens < 20 s | SDP/UUID, bond reuse |
| E2 | Send v1 probe | v1 frame on ch 0. Record version byte and flags | v1 reply, version value |
| E3 | Send session config | type-2 reply `02` + TLVs. Record max size, window, timeout | watch window/maxFrame |
| E4 | Auth A1–A4 with exported key | watchHmac verifies. A4 status 0 | KDF, CCM params, status field used |
| E5 | Repeat E4 with a wrong key | HMAC mismatch locally (no A3 sent) | key validation |
| E6 | Encrypted 20/0 list | AppInfo list decrypts and parses | CTR per-message restart |
| E7 | Mi Fitness running and connected, then attempt E1 | refused / kicks Mi Fitness / both | coexistence (10) |
| E8 | Install a tiny rpk (≤ 50 KB), window 8 | R2 status 0, R4 status 0 with slice size, all chunks ACKed | R2/R4 fields, slice length, compressMode values |
| E9 | After E8, list | package with the new versionCode present | verification |
| E10 | Capture Mi Fitness itself installing an rpk (if possible) | compare R1/R3 fields, window, any completion message | R6 completion message, dataType 64 |
| E11 | Kill the link at ~50 % and reconnect | R4 resumeOffset > 0 or 0 | resume semantics |
| E12 | Install the same rpk twice | R2/R4 status values for the same version | status 1 meaning |
| E13 | Uninstall via 20/3 with signature | status 0, gone from list | uninstall |
| E14 | Idle 2–5 min after auth | does the watch drop the session? | keep-alive need |

## 13. Open UNKNOWNs (to close via capture)

1. v1 reply version value and meaning of v1 flag bits 14/15 and the 3 header bytes.
2. Which auth status field the S5 uses (Auth.3 vs Command.100). Failure code meanings.
3. Whether a region string in DeviceInfo matters.
4. Explicit install-complete / install-failed notification after the last chunk (none seen).
5. R4 status 1 meaning. compressMode values. Real resumeOffset behaviour.
6. Safe in-flight chunk window for the S5 (sample uses 48–64; session advertises its own).
7. AppInfo field 4 semantics. Whether uninstall needs the signature bytes.
8. Coexistence with a live Mi Fitness SPP session. Keep-alive requirement.
9. Whether the rpk must be signed by a specific key (sample rpk has `META-INF/CERT`).
   Assume the standard Vela toolchain signature is required [INF].

## 14. Riskiest gaps

- Coexistence (10): if the watch allows one SPP client, every MotoNav install needs Mi
  Fitness stopped. That is a UX cost.
- No observed completion message (R6): "all chunks ACKed" does not prove install success.
  Always verify with the list.
- Window size: copying the sample's 48–64 in-flight chunks may overrun the watch. Start
  conservative.
- Key lifecycle: the key breaks on unpair/reset. The log export UI is undocumented by Xiaomi
  and may change.
