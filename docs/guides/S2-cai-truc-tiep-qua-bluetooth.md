# Cài MotoNav lên Xiaomi Watch S5 trực tiếp từ điện thoại (không cần Notify)

English summary: MotoNav installs its bundled watch app over Bluetooth Classic (RFCOMM) using your own pairing key, imported from a Mi Fitness log export; force-stop Mi Fitness and Notify for Xiaomi (or revoke their Nearby devices permission) during the install, since other watch companion apps can drop the link; after the transfer MotoNav reconnects up to 6 times to verify without re-sending. If this route fails, use the Notify route in `S1-cai-rpk-len-s5.md`.

- Viết: 2026-12-11. Trạng thái: **chưa kiểm chứng trên đồng hồ thật** (giao thức hiện thực theo `docs/research/04-xiaomi-rfcomm-protocol.md`).
- Cần: Xiaomi Watch S5 đã ghép với điện thoại qua Mi Fitness, MotoNav bản có màn "Cài MotoNav lên đồng hồ".
- Đường dự phòng: hướng dẫn Notify for Xiaomi ở `S1-cai-rpk-len-s5.md` vẫn giữ nguyên.

## Các bước

Mở MotoNav lần đầu sẽ hiện hướng dẫn thiết lập đi qua các bước dưới đây (mở lại: Cài đặt → Kết nối đồng hồ → Hướng dẫn thiết lập). Gửi log lỗi cho nhà phát triển: Cài đặt → Trạng thái liên kết → Xuất log chẩn đoán (đã lọc khóa, MAC, tên đường).

1. **Xuất log trong Mi Fitness.** Mở Mi Fitness → Hồ sơ → Giới thiệu ứng dụng → chạm nhanh vào **logo** (không phải dòng phiên bản) từ 10 lần → xác nhận. File `…log.zip` được lưu vào `Download/wearablelog/`.
   - Không hủy ghép, không đặt lại đồng hồ: làm vậy khóa ghép sẽ đổi và phải xuất log lại.
2. **Nhập khóa.** MotoNav → Cài đặt → Kết nối đồng hồ → **Cài MotoNav lên đồng hồ** → **Nhập khóa** → chọn file log.zip mới nhất.
   - Nếu MotoNav hỏi quyền **Thiết bị lân cận**, hãy cho phép.
   - Nếu MotoNav hỏi chọn đồng hồ, chọn đúng Xiaomi Watch S5 của bạn.
   - MotoNav chỉ đọc file trong bộ nhớ, không giải nén ra đĩa, và chỉ lưu khóa trên máy này (không sao lưu lên cloud, không chuyển sang máy mới).
   - **Sau đó hãy xóa thư mục `Download/wearablelog`**: log có chứa khóa ghép.
3. **Tạm tắt các app đồng hồ khác.** Chạm **Buộc dừng Mi Fitness** → trong màn thông tin ứng dụng chạm **Buộc dừng**. Làm tương tự với **Notify for Xiaomi** (và app nào khác nói chuyện với đồng hồ), hoặc thu hồi quyền **Thiết bị ở gần** (Bluetooth) của chúng, hoặc tắt chúng trong lúc cài. Lý do: đồng hồ nhiều khả năng chỉ nhận một kết nối cài đặt tại một thời điểm; một app khác mở kết nối Bluetooth tới đồng hồ có thể làm rớt link giữa chừng. Nếu link rớt sau khi gửi xong, MotoNav tự nối lại (tối đa 6 lần) để kiểm tra phiên bản mà không gửi lại file; nếu vẫn báo lỗi, việc cài có thể đã xong: mở app MotoNav trên đồng hồ hoặc thử lại.
4. **Cài.** Bật sáng màn hình đồng hồ, để gần điện thoại, chạm **Cài lên đồng hồ**. Chờ "Đã cài MotoNav". Mở lại Mi Fitness sau khi xong.

Nút **Gỡ app khỏi đồng hồ** gỡ MotoNav; nút **Quên khóa** xóa khóa đã lưu.

## Khi gặp lỗi

| Thông báo | Làm gì |
|---|---|
| Không nối được đồng hồ | Buộc dừng Mi Fitness, tắt/bật Bluetooth, để đồng hồ gần, thử lại. |
| Đồng hồ không phản hồi | Buộc dừng Mi Fitness, bật sáng màn hình đồng hồ, thử lại. |
| Khóa sai hoặc đã cũ | Xuất log mới (bước 1), nhập lại (bước 2), buộc dừng Mi Fitness, thử lại. |
| Đồng hồ không còn ghép | Ghép lại bằng Mi Fitness, rồi làm lại từ bước 1. |
| Đã gửi xong nhưng chưa thấy | Mở danh sách app trên đồng hồ. Nếu chưa có, thử lại hoặc dùng đường Notify. |

Dòng chữ nhỏ dưới thông báo (ví dụ `TIMEOUT: timeout waiting for v1 reply`) là mã kỹ thuật, không chứa khóa. Gửi kèm khi báo lỗi.
