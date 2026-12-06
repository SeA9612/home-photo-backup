package com.homephotobackup.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException

data class FoundPc(val serverId: String, val name: String, val host: String, val port: Int)

/** 같은 공유기의 PC 프로그램을 UDP 브로드캐스트로 찾는다. 통신규약.md 2항. */
object Discovery {

    private val request = """{"type":"discover","protocol":${Protocol.VERSION}}""".toByteArray(Charsets.UTF_8)

    suspend fun find(context: Context, timeoutMs: Long = 2_500): List<FoundPc> = withContext(Dispatchers.IO) {
        val targets = (broadcastAddresses(context) + InetAddress.getByName("255.255.255.255")).distinct()
        val found = LinkedHashMap<String, FoundPc>()

        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 300

                // UDP는 가끔 사라지므로 두 번 보낸다.
                repeat(2) {
                    for (target in targets) {
                        try {
                            socket.send(DatagramPacket(request, request.size, target, Protocol.DISCOVERY_PORT))
                        } catch (_: IOException) {
                            // 보낼 수 없는 주소는 건너뛴다.
                        }
                    }
                }

                val buffer = ByteArray(2048)
                val deadline = SystemClock.elapsedRealtime() + timeoutMs
                while (SystemClock.elapsedRealtime() < deadline) {
                    ensureActive()
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    parse(packet)?.let { found[it.serverId] = it }
                }
            }
        } catch (_: IOException) {
            // 네트워크가 없으면 빈 목록.
        }
        found.values.toList()
    }

    private fun parse(packet: DatagramPacket): FoundPc? = try {
        val json = JSONObject(String(packet.data, packet.offset, packet.length, Charsets.UTF_8))
        if (json.optString("type") != "announce") null
        else FoundPc(
            serverId = json.getString("serverId"),
            name = json.optString("name").ifEmpty { "PC" },
            host = packet.address.hostAddress ?: return null,
            port = json.optInt("port", Protocol.HTTPS_PORT),
        )
    } catch (_: JSONException) {
        null
    }

    /** 연결된 Wi-Fi(없으면 기본 네트워크)의 브로드캐스트 주소. 예: 192.168.0.255 */
    private fun broadcastAddresses(context: Context): List<InetAddress> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val active = cm.activeNetwork ?: return emptyList()

        return listOf(active).flatMap { network ->
            cm.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { link ->
                val address = link.address as? Inet4Address ?: return@mapNotNull null
                val prefix = link.prefixLength
                if (prefix !in 1..30) return@mapNotNull null
                val ip = address.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
                val broadcast = ip or ((1 shl (32 - prefix)) - 1)
                InetAddress.getByAddress(ByteArray(4) { i -> (broadcast shr (24 - 8 * i)).toByte() })
            }
        }
    }
}
