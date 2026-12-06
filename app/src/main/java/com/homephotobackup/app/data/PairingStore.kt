package com.homephotobackup.app.data

import android.content.Context
import androidx.core.content.edit

/** 등록한 PC 정보. 앱 전용 저장소에만 두며 백업·기기 이전에서 제외한다. */
data class Pairing(
    val serverId: String,
    val serverName: String,
    val host: String,
    val port: Int,
    val fingerprint: String,
    val deviceId: String,
    val deviceName: String,
    val token: String,
)

class PairingStore(context: Context) {

    private val prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)

    fun load(): Pairing? {
        val serverId = prefs.getString(KEY_SERVER_ID, null) ?: return null
        return Pairing(
            serverId = serverId,
            serverName = prefs.getString(KEY_SERVER_NAME, null) ?: "PC",
            host = prefs.getString(KEY_HOST, null) ?: return null,
            port = prefs.getInt(KEY_PORT, 0).takeIf { it > 0 } ?: return null,
            fingerprint = prefs.getString(KEY_FINGERPRINT, null) ?: return null,
            deviceId = prefs.getString(KEY_DEVICE_ID, null) ?: return null,
            deviceName = prefs.getString(KEY_DEVICE_NAME, null) ?: "",
            token = prefs.getString(KEY_TOKEN, null) ?: return null,
        )
    }

    fun save(p: Pairing) = prefs.edit(commit = true) {
        putString(KEY_SERVER_ID, p.serverId)
        putString(KEY_SERVER_NAME, p.serverName)
        putString(KEY_HOST, p.host)
        putInt(KEY_PORT, p.port)
        putString(KEY_FINGERPRINT, p.fingerprint)
        putString(KEY_DEVICE_ID, p.deviceId)
        putString(KEY_DEVICE_NAME, p.deviceName)
        putString(KEY_TOKEN, p.token)
    }

    fun clear() = prefs.edit(commit = true) { clear() }

    private companion object {
        const val KEY_SERVER_ID = "serverId"
        const val KEY_SERVER_NAME = "serverName"
        const val KEY_HOST = "host"
        const val KEY_PORT = "port"
        const val KEY_FINGERPRINT = "fingerprint"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_DEVICE_NAME = "deviceName"
        const val KEY_TOKEN = "token"
    }
}
