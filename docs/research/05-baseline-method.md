# 05 – Phương pháp đo baseline liên kết BLE (Phase 0)

Ngày: 2026-12-11. Mục tiêu: có số liệu để so sánh trước/sau Phase 1 (link v2). Chưa có số đo: cần người dùng cài rpk lên đồng hồ.

## Nguyên tắc
- Chỉ dùng **điện thoại thật + Watch S5 thật**. `tools/soak.sh` từ chối emulator (serial `emulator-*`, `ro.kernel.qemu=1`, `ro.hardware` goldfish/ranchu).
- Bản phone phải là **debug** (cần `run-as` để lấy `files/events.log` và hook demo chỉ có ở debug).
- Script không xoá log, không cài app. `--bt-toggle` (tắt/bật Bluetooth điện thoại) và `--doze` (ép Doze) chỉ chạy khi truyền cờ.
- Baseline cũ (phone 0.5.0 + watch 0.4.5, link v1) đo bằng cùng kịch bản nhưng thiếu các sự kiện mới; với bản cũ chỉ đếm được `peer_connect`/`peer_disconnect`/`notify_inflight_timeout`/`ble_failure`/`svc_stop` (đã có sẵn trong log cũ).

## Sự kiện ghi (phone, logcat tag `MotoNav` và `files/events.log`)
| Sự kiện | Ý nghĩa |
| --- | --- |
| `peer_connect addr status cause` | đồng hồ nối GATT; `cause` = tên mã GATT (SUCCESS/CONN_TIMEOUT/REMOTE_USER_TERMINATED/LOCAL_HOST_TERMINATED/GATT_ERROR) |
| `peer_disconnect addr status cause connected_ms` | đồng hồ ngắt, kèm mã trạng thái (8, 19, 22, 133...) |
| `link_up addr proto=v1\|v2 reconnect_ms` | link sẵn sàng nhận tin (v1: CCCD NAV bật; v2: HELLO). `reconnect_ms` = từ `link_down` gần nhất tới đây (-1 lần đầu) |
| `link_down addr reason up_ms` | link mất: `disconnect_<status>`, `keepalive` (v2 im lặng > 15 s), `stall` (2 lần notify kẹt), `unsubscribe` |
| `notify_inflight_timeout addr ms stalls` | notify không được xác nhận sau 2000 ms |
| `keepalive_miss addr silent_ms` | phone loại peer v2 im lặng |
| `ble_failure retry backoff_ms reason` | lỗi cấp phiên (đăng ký service/quảng bá), dựng lại có backoff |
| `svc_stop reason` | service dừng (manual, idle, error, task_removed, destroy) |
| `link_stats ...` (mỗi 60 s) | tổng cộng dồn: connects, disconnects theo status, stalls, stall/keepalive drops, notify rejected, crc_err (NACK), `notify_p50/p95` (gửi -> onNotificationSent), `rtt_p50/p95` (META -> ACK của đồng hồ, chỉ v2), `reconnect_p50/p95` |

## Sự kiện ghi (đồng hồ, `console.log` tiền tố `[MotoNav]`, `cfg.DEBUG_LOG`)
`ev link_up proto reconnect_ms direct`, `ev link_down reason proto`, `ev ka_miss n`, `ev frame_err err id`, `ev hello_ack ver mtu`, `ev hello_fallback why`, `ev hide keep_ble`, `ev show resume_ble hidden_rx`. Mỗi dòng `ev` kèm bộ đếm cộng dồn `up down ka_miss ka_dead crc hello_fb direct=ok/thử`. S5 không có debugger chính thức; log đồng hồ chỉ đọc được nếu có công cụ kéo log firmware (Mi Fitness → Debug). Số liệu chính lấy từ phía phone.

## Kịch bản
```bash
# 30 và 60 phút, demo mode, không đụng trạng thái hệ thống
tools/soak.sh -m 30
tools/soak.sh -m 60
# thêm tắt/bật Bluetooth điện thoại giữa phiên, và Doze
tools/soak.sh -m 30 --bt-toggle
tools/soak.sh -m 30 --doze
# trích lại số liệu từ log đã lưu
tools/soak.sh --report out/soak-<ts>/logcat.txt
```
Trong lúc chạy, người dùng làm các thao tác tay trên đồng hồ và ghi giờ vào `out/soak-<ts>/notes.txt`: tắt màn hình đồng hồ, hạ tay, chuyển sang app khác rồi quay lại, mang đồng hồ ra xa ~10 m rồi quay lại.

Trước khi chạy: `am force-stop com.mc.xiaomi1` (Notify for Xiaomi giữ kết nối LE), mở MotoNav trên đồng hồ.

## Bảng baseline (điền sau khi đo)
| Phiên | Bản phone/watch | Phút | Rớt link/giờ (`link_down`, trừ thao tác chủ động) | Nối lại P50 / P95 (ms) | Notify kẹt | Service tự dừng | Ghi chú |
| --- | --- | --- | --- | --- | --- | --- | --- |
| | 0.5.0 / 0.4.5 (v1) | 30 | | | | | |
| | 0.5.0 / 0.4.5 (v1) | 60 | | | | | |
| | v2 / 0.5.0 (v2) | 30 | | | | | |
| | v2 / 0.5.0 (v2) | 60 | | | | | |

Tiêu chí Phase 1 (chốt sau khi có baseline): rớt ngoài ý muốn ≤ baseline/2, 0 lần service tự dừng, nối lại P95 dưới ngưỡng sẽ đặt.
