package dev.motonavhud.install

import android.content.Context

/**
 * Khóa ghép đồng hồ trong SharedPreferences MODE_PRIVATE (quyết định chủ dự án). Ứng dụng đặt allowBackup=false
 * nên file này không lên cloud backup. Không bao giờ log giá trị.
 */
class PairingKeyStore(ctx: Context) {
    class Saved(val key: ByteArray, val mac: String, val did: String?)

    private val prefs = ctx.getSharedPreferences("watch_pairing", Context.MODE_PRIVATE)

    fun load(): Saved? {
        val k = prefs.getString(K_KEY, null) ?: return null
        val mac = prefs.getString(K_MAC, null) ?: return null
        if (k.length != 32) return null
        return Saved(hexToBytes(k), mac, prefs.getString(K_DID, null))
    }

    fun save(key: ByteArray, mac: String, did: String?) {
        prefs.edit().putString(K_KEY, key.toHex()).putString(K_MAC, mac).putString(K_DID, did).apply()
    }

    fun forget() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val K_KEY = "auth_key"
        const val K_MAC = "mac"
        const val K_DID = "did"
    }
}
