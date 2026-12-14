package dev.motonavhud.install

import java.io.IOException

/** Kênh byte hai chiều tới đồng hồ (RFCOMM thật hoặc đồng hồ giả trong test). */
interface RfcommLink {
    /** Đọc chặn; trả -1 khi hết luồng. Ném [IOException] khi link lỗi hoặc bị [close]. */
    fun read(buf: ByteArray): Int

    fun write(data: ByteArray)

    /** Đóng link; một [read] đang chặn phải thoát ra. */
    fun close()
}

/** Mở link (có thể chặn tới khi kết nối xong) và hủy một lần mở đang chạy. */
interface LinkOpener {
    fun open(): RfcommLink

    fun cancel() {}
}

enum class FailKind {
    BT_OFF,
    PERMISSION,
    NO_KEY,
    NOT_PAIRED,
    /** Socket không mở được: thường do Mi Fitness đang giữ kênh, hoặc đồng hồ ở xa / tắt Bluetooth. */
    CONNECT_FAILED,
    /** Đồng hồ không trả lời một bước giao thức trong thời hạn. */
    TIMEOUT,
    /** Đồng hồ trả dữ liệu không đúng spec. */
    PROTOCOL,
    /** Đồng hồ từ chối bắt tay (mã trạng thái khác 0 ở A2). */
    AUTH_REJECTED,
    /** Sai khóa (HMAC không khớp) hoặc A4 thất bại: khóa cũ sau khi ghép lại. */
    AUTH_FAILED,
    INSTALL_BUSY,
    INSTALL_INCOMPATIBLE,
    INSTALL_REJECTED,
    TRANSFER_FAILED,
    LINK_LOST,
    VERIFY_FAILED,
    UNINSTALL_FAILED,
    BAD_RPK,
    CANCELLED,
}

/** [message] không bao giờ chứa khóa, nonce hay dữ liệu bí mật. */
class WatchException(val kind: FailKind, message: String, cause: Throwable? = null) : Exception(message, cause)

/** Thời hạn theo spec 04; test truyền giá trị nhỏ để chạy nhanh. */
data class Timing(
    /** Mỗi bước v1 -> cấu hình phiên -> A2 -> A4, và chờ phản hồi lệnh (spec 4.1, 7). */
    val stepMs: Long = 10_000,
    /** Lệnh điều khiển: chờ ACK 2 s, gửi lại tối đa 2 lần (spec 3.3). */
    val controlAckMs: Long = 2_000,
    val controlRetries: Int = 2,
    /** Chunk rpk: chờ ACK 10 s, gửi lại tối đa 4 lần (spec 3.3). */
    val chunkAckMs: Long = 10_000,
    val chunkRetries: Int = 4,
    /** Không có tiến độ truyền trong 30 s thì thất bại (spec 6.1). */
    val transferIdleMs: Long = 30_000,
    /**
     * spec UNKNOWN (mục 13.4): không thấy thông báo "đã cài xong"; đồng hồ cài ở nền. Sau khi mọi chunk được ACK,
     * liệt kê app tối đa [verifyAttempts] lần, cách nhau [verifyDelayMs], tới khi thấy đúng versionCode.
     */
    val verifyAttempts: Int = 6,
    val verifyDelayMs: Long = 3_000,
)
