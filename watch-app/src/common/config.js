module.exports = {
  // true: hiện đủ dòng chẩn đoán A/C (cho debug S1); false: 1 dòng ngắn cho người lái
  DEBUG_STATUS: false,
  // true: ghi log console có tiền tố [MotoNav] (sự kiện quét/nối/frame/mất tin/rung)
  DEBUG_LOG: true,
  // Mã ghép: phải trùng Prefs của phone-app (tối đa 8 ký tự [A-Za-z0-9]); tin có p khác bị bỏ
  PAIR_TOKEN: 'MOTONAV1',
  // true: bỏ dấu tiếng Việt khỏi tên đường (S5 chưa xác nhận hiển thị được glyph tiếng Việt trong <text>)
  FOLD_DIACRITICS: false,
  // Quá ngần này ms kể từ tin hợp lệ gần nhất (đồng hồ tự đếm) thì báo MẤT DỮ LIỆU
  STALE_MS: 3000,
  // Giới hạn "tươi" của tuổi nguồn (trường a + thời gian đã trôi). Quá mức này, tin k=1 chuyển sang 'yên lặng'
  // (Maps chỉ đăng lại khi chữ đổi nên đoạn đường thẳng dài là bình thường); với k khác 1 đây là ngưỡng MẤT DỮ LIỆU.
  // Chỉ tin có a <= mức này mới được rung/nạp lại rung báo mất.
  MAX_SOURCE_AGE_MS: 10000,
  // k=1: tuổi nguồn vượt ngần này ms mới MẤT DỮ LIỆU thật (banner đỏ + rung 'lost').
  // Phone là bên quyết định: nó giữ k=1 tới 600000 ms khi thông báo Maps còn sống (đèn đỏ lâu) rồi gửi k=0,
  // nên ngưỡng này (11 phút) chỉ là lưới an toàn nằm trên mốc đó.
  NAV_LOST_SOURCE_AGE_MS: 660000,
  // Ngưỡng rung (mét)
  VIBE_FAR_M: 200,
  VIBE_NEAR_M: 50,
  // false: chỉ dùng kênh C (BLE); tắt hẳn vòng poll kênh A (interconnect) để tiết kiệm pin đồng hồ
  ENABLE_INTERCONNECT: false,
  // BLE
  BLE_MTU: 247,
  // Chờ callback setBLEMtuSize tối đa ngần này ms rồi mới khám phá service
  BLE_MTU_WAIT_MS: 1500,
  BLE_FIRST_FRAME_MS: 8000,
  BLE_SCAN_BURST_MS: 3000,
  BLE_SCAN_SLEEP_MS: 300,
  BLE_SCAN_CONNECT_SETTLE_MS: 25,
  // Hạn cho một lần nối và cho bước thiết lập (MTU tối đa 1,5 s + getServices 4-4.8 s trên S5)
  BLE_CONNECT_TIMEOUT_MS: 8000,
  BLE_SILENCE_MS: 10000,
  // Link v2 (docs/protocol.md "BLE link v2"); false = luôn dùng v1 (NAV notify)
  BLE_V2: true,
  // Không có HELLO_ACK sau ngần này ms => lùi về v1 trên cùng kết nối
  BLE_HELLO_TIMEOUT_MS: 3000,
  // Chu kỳ ghi KEEPALIVE và số phản hồi lỡ liên tiếp trước khi nối lại
  BLE_KEEPALIVE_MS: 3000,
  BLE_KEEPALIVE_MISS: 3,
  // Nối thẳng tới điện thoại đã nhận tin gần nhất (bỏ quét): tắt mặc định vì Android xoay địa chỉ BLE (RPA)
  BLE_DIRECT_CONNECT: false,
  BLE_DIRECT_CONNECT_MS: 1200,
  // Ghim địa chỉ BLE của điện thoại (vd 'AA:BB:CC:DD:EE:FF'); '' = nhận máy đầu tiên khớp service
  BLE_PINNED_ADDRESS: '',
  // Backoff theo nguyên nhân. Mất link/không thấy máy: ngắn (tối đa 3 s) để nối ngay khi điện thoại vừa bật Google Maps
  BLE_BACKOFF_MS: [500, 1000, 2000, 3000],
  // Lỗi API/timeout khi nối, khám phá, đăng ký
  BLE_BACKOFF_ERROR_MS: [1000, 2000, 3000, 5000],
  // Bluetooth đồng hồ tắt (mã 10001)
  BLE_BACKOFF_BT_OFF_MS: [3000],
  // Giữ BLE khi app nền/tắt màn hình: 'always' để giơ tay lên là thấy dữ liệu ngay, 0 ms reconnect
  BLE_KEEP_ON_HIDE: 'always',
  // Kênh chẩn đoán: gửi nhật ký của đồng hồ lên phone (CTRL WATCH_LOG 0x16) ngay sau HELLO_ACK rồi mỗi WATCH_LOG_MS khi buffer không rỗng
  WATCH_LOG: true,
  WATCH_LOG_MS: 10000,
  // Mỗi bước demo kéo dài 4 s, phát nhịp 1 s (luôn nhỏ hơn STALE_MS = 3000 để không bao giờ báo MẤT DỮ LIỆU)
  DEMO_STEP_MS: 4000,
  DEMO_TICK_MS: 1000
}
