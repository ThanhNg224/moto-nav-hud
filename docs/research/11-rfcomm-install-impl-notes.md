# 11 — RFCOMM installer: implementation choices and bring-up

Implemented clean-room from `04-xiaomi-rfcomm-protocol.md` only. Code: `phone-app/app/src/main/java/dev/motonavhud/install/`.

## Spec UNKNOWN / tunable choices (all constants in code)

| # | Choice | Where | Resolve with |
|---|---|---|---|
| U1 | First data-frame seq = 0 (session config also uses 0) | `WatchSession.FIRST_DATA_SEQ` | E3/E4 capture: watch ACK seq |
| U2 | DeviceInfo region = "VN" | `WatchSession.REGION` | E4 |
| U3 | Auth status: fail if Auth.3 or Command.100 non-zero | `WatchSession.authenticate` | E4/E5 |
| U4 | No post-auth GET_DEVICE_INFO / status / time; no keep-alive | — | E14, E8 (if watch refuses install) |
| U5 | Chunk window = min(watch key 3, 8); halve on NACK/timeout, floor 1; never widen | `RpkInstaller.MAX_CHUNK_WINDOW` | E8 |
| U6 | R2 with Command.100 = 0 but no field 22.3: treated as status 0 | `RpkInstaller.transfer` | E8 |
| U7 | R4 Command.100 = 1: continue from offset 0 with R2 slice (sample behaviour, meaning unknown) | `RpkInstaller.transfer` | E12 |
| U8 | No install-complete message: verify by listing up to 6 times, 3 s apart, until package + versionCode match | `Timing.verifyAttempts/verifyDelayMs` | E9/E10 |
| U9 | "Up to date" = installed versionCode == bundled versionCode (no force reinstall) | `InstallFlow.install` | — |
| U10 | NACK-triggered retransmits count against the per-frame retry budget | `WatchSession.retransmit` | E8 |
| U11 | Inbound data frame with the same seq as the previous one is ACKed but not processed again | `WatchSession.onData` | — |
| U12 | Empty-payload v2 frames accepted regardless of CRC field | `FrameDecoder` | — |
| U13 | Single connect attempt (20 s); spec backoff (2/4/8/15/30 s) left to the user tapping retry | `BtLinkOpener` | E1/E7 |
| U14 | Log parser ignores the generic `token` name (OBS-P) to avoid matching cloud tokens; key/MAC paired by nearest MAC within 1500 chars | `MiLogParser` | real log export |
| U15 | `cancelDiscovery()` only below API 31 (needs BLUETOOTH_SCAN, which MotoNav does not hold or use) | `BtLinkOpener` | — |

## Test coverage

JUnit (`app/src/test/java/dev/motonavhud/install/`): CRC-16/ARC and CRC-32 check values, frame bytes vs spec, decoder split/coalesce/resync, protobuf, slice clamp and chunk layout, HKDF (RFC 5869 case 1), key derivation and HMACs (independent Python vector), AES-CTR with IV = key (OpenSSL vector), AES-CCM (RFC 3610 vectors 1 and 2, plus an M=4/L=3 vector from BouncyCastle), and full flows against `FakeWatch` (success, background-install lag, up to date, NACK, ACK timeout, resume, MD5 mismatch, wrong key, auth rejected, disconnect, busy, silent watch, cancel, uninstall, window 1). Log parser: synthetic zips (JSON, escaped JSON, loose, MAC|key, placeholders, binary entries, block boundary, oversized entry).

## Bring-up

Follow the experiments in `04` section 12. App logcat tag: `MotoNavInstall` (stages, v1 version, maxFrame/window, slice, chunk count, failure kind; never keys or nonces).
