package com.homephotobackup.app.net

import com.homephotobackup.app.data.Pairing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

data class PcInfo(
    val serverId: String,
    val name: String,
    val protocol: Int,
    val version: String,
    val pairingOpen: Boolean,
)

data class PairSuccess(
    val deviceId: String,
    val deviceName: String,
    val token: String,
    val serverId: String,
    val serverName: String,
    val fingerprint: String,
)

data class Me(
    val deviceId: String,
    val deviceName: String,
    val saveLocationReady: Boolean,
    val saveLocationMessage: String?,
    /** 최근 2분 안에 PC가 백업을 멈춘 이유(용량 부족 등). 연결이 끊긴 진짜 이유를 알 때 쓴다. */
    val lastError: ApiError.Server? = null,
)

enum class UploadStatus { Saved, Skipped, Deleted }

/** Saved: 새로 저장, Skipped: 어느 저장 위치든 이미 있음, Deleted: PC에서 지운 파일이라 받지 않음(전체 백업). */
data class UploadResult(val status: UploadStatus, val path: String)

enum class BackupMode(val header: String) { Full("full"), Selective("selective") }

enum class RemoteState { New, BackedUp, Deleted }

/**
 * /check 결과 하나. where: 이미 백업된 경우 PC의 전체 경로. reachable: 그 위치에 지금 접근할 수 있는지.
 * sha256이 null이면 PC가 이 파일 키를 모른다는 뜻(휴대폰이 내용을 읽어 해시를 계산해야 함).
 */
data class CheckItem(val sha256: String?, val state: RemoteState, val where: String?, val reachable: Boolean, val key: String? = null)

/** 휴대폰 파일 키와(계산했으면) 그 해시. 해시 목록은 PC에 보관하고 휴대폰에는 저장하지 않는다. */
data class KeyItem(val key: String, val sha256: String? = null)

/** 휴대폰 쪽에서 파일을 읽다가 난 오류. PC 연결 문제와 구분해 그 파일만 실패로 처리한다. */
class LocalFileException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** 올릴 파일. open은 호출할 때마다 처음부터 읽는 새 스트림을 돌려준다. */
class UploadSource(
    val name: String,
    val length: Long,
    val sha256: String,
    val takenAt: Long,
    val modifiedAt: Long,
    val open: () -> InputStream,
)

/** PC 프로그램 API 호출. 통신규약.md 4항. */
object PcClient {

    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 10_000
    /** 큰 동영상은 PC가 받은 뒤 검사하는 데 시간이 걸린다. */
    private const val UPLOAD_READ_TIMEOUT_MS = 120_000
    /** 파일을 보내는 도중 이만큼 한 바이트도 못 보내면(PC가 꺼짐·잠듦) 연결을 끊는다. */
    private const val STALL_TIMEOUT_MS = 60_000L
    /** 처음 검사할 때 PC가 기존 백업 파일을 모두 읽으므로 오래 걸릴 수 있다. */
    private const val SCAN_READ_TIMEOUT_MS = 30 * 60_000
    /** PC가 한 번에 받는 해시 수(2,000)보다 작게 나눈다. */
    const val CHECK_BATCH = 1_000

    suspend fun info(host: String, port: Int = Protocol.HTTPS_PORT, pinned: String? = null): ApiResult<PcInfo> =
        call(host, port, pinned, "GET", "api/v1/info") { json, _ ->
            PcInfo(
                serverId = json.getString("serverId"),
                name = json.getString("name"),
                protocol = json.getInt("protocol"),
                version = json.optString("version"),
                pairingOpen = json.optBoolean("pairingOpen"),
            )
        }

    suspend fun pair(host: String, port: Int, pin: String, deviceName: String): ApiResult<PairSuccess> {
        val body = JSONObject().put("pin", pin).put("deviceName", deviceName).toString().toByteArray(Charsets.UTF_8)
        return call(
            host, port, pinned = null, method = "POST", path = "api/v1/pair",
            body = Body("application/json; charset=utf-8", body.size.toLong()) { it.write(body) },
        ) { json, fingerprint ->
            PairSuccess(
                deviceId = json.getString("deviceId"),
                deviceName = json.getString("deviceName"),
                token = json.getString("token"),
                serverId = json.getString("serverId"),
                serverName = json.getString("serverName"),
                fingerprint = fingerprint ?: throw JSONException("인증서 지문 없음"),
            )
        }
    }

    suspend fun me(pairing: Pairing, host: String = pairing.host, port: Int = pairing.port): ApiResult<Me> =
        call(host, port, pairing.fingerprint, "GET", "api/v1/me", token = pairing.token) { json, _ ->
            Me(
                deviceId = json.getString("deviceId"),
                deviceName = json.getString("deviceName"),
                saveLocationReady = json.optBoolean("saveLocationReady", true),
                saveLocationMessage = json.optString("saveLocationMessage").ifEmpty { null },
                lastError = json.optJSONObject("lastError")?.let { e ->
                    val code = e.optString("code")
                    ApiError.Server(
                        status = if (code == "disk_full") 507 else 503,
                        code = code,
                        message = e.optString("message").ifEmpty { "PC가 백업을 멈췄습니다." },
                        remainingAttempts = null,
                    )
                },
            )
        }

    /**
     * 파일 키(와 해시)의 백업 상태를 묻는다. rescan이면 PC가 먼저 이 기기의 모든 저장 위치를 검사한다.
     * 해시 없이 보낸 키는 PC가 기억해 둔 해시를 찾아 주고, 해시와 함께 보낸 키는 PC가 기억한다.
     */
    suspend fun check(pairing: Pairing, rescan: Boolean, items: List<KeyItem>): ApiResult<List<CheckItem>> {
        val arr = org.json.JSONArray()
        items.forEach { arr.put(JSONObject().put("k", it.key).apply { if (it.sha256 != null) put("h", it.sha256) }) }
        val json = JSONObject().put("rescan", rescan).put("items", arr)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        return call(
            pairing.host, pairing.port, pairing.fingerprint, "POST", "api/v1/check",
            token = pairing.token,
            body = Body("application/json; charset=utf-8", bytes.size.toLong()) { it.write(bytes) },
            readTimeoutMs = if (rescan) SCAN_READ_TIMEOUT_MS else READ_TIMEOUT_MS,
        ) { obj, _ ->
            val arr = obj.getJSONArray("results")
            (0 until arr.length()).map { i ->
                val r = arr.getJSONObject(i)
                val state = r.getString("state")
                CheckItem(
                    sha256 = if (state == "unknown" || r.isNull("h")) null else r.getString("h").uppercase(),
                    state = when (state) {
                        "backed_up" -> RemoteState.BackedUp
                        "deleted" -> RemoteState.Deleted
                        else -> RemoteState.New
                    },
                    where = if (r.isNull("where")) null else r.optString("where").ifEmpty { null },
                    reachable = r.optBoolean("reachable", true),
                    key = if (r.isNull("k")) null else r.optString("k").ifEmpty { null },
                )
            }
        }
    }

    /** 이 휴대폰의 이름을 바꾼다. PC의 기기 폴더 이름도 바뀐다. 성공하면 PC가 정한 새 이름. */
    suspend fun rename(pairing: Pairing, name: String): ApiResult<String> {
        val bytes = JSONObject().put("name", name).toString().toByteArray(Charsets.UTF_8)
        return call(
            pairing.host, pairing.port, pairing.fingerprint, "POST", "api/v1/me/name", token = pairing.token,
            body = Body("application/json; charset=utf-8", bytes.size.toLong()) { it.write(bytes) },
            readTimeoutMs = 60_000,
        ) { json, _ -> json.getString("deviceName") }
    }

    /** PC에서 이 휴대폰의 등록을 해제한다. PC의 백업 파일과 기록은 그대로 남는다. */
    suspend fun unpair(pairing: Pairing): ApiResult<Unit> =
        call(pairing.host, pairing.port, pairing.fingerprint, "DELETE", "api/v1/me", token = pairing.token) { _, _ -> }

    /** 이어받기: 보내다 끊긴 이 파일을 PC가 몇 바이트까지 받아 두었는지. */
    suspend fun partial(pairing: Pairing, sha256: String): ApiResult<Long> =
        call(pairing.host, pairing.port, pairing.fingerprint, "GET", "api/v1/partial?sha=$sha256", token = pairing.token) { json, _ ->
            json.optLong("length", 0)
        }

    /**
     * 파일 하나를 올린다. offset이 0보다 크면 PC가 받아 둔 앞부분은 건너뛰고 나머지만 보낸다(이어받기).
     * onProgress(파일 전체 기준 보낸 바이트)는 전송 스레드에서 불린다.
     */
    suspend fun upload(
        pairing: Pairing,
        source: UploadSource,
        mode: BackupMode,
        offset: Long = 0,
        onProgress: (Long) -> Unit,
    ): ApiResult<UploadResult> {
        val stall = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
        val headers = mutableMapOf(
            "X-Backup-Mode" to mode.header,
            "X-File-Name" to URLEncoder.encode(source.name, "UTF-8").replace("+", "%20"),
            "X-Taken-At" to source.takenAt.toString(),
            "X-Modified-At" to source.modifiedAt.toString(),
            "X-Content-SHA256" to source.sha256,
        )
        if (offset > 0) headers["X-Upload-Offset"] = offset.toString()
        val body = Body("application/octet-stream", source.length - offset) { out ->
            val input = try {
                source.open()
            } catch (e: Exception) {
                throw LocalFileException("휴대폰에서 파일을 열지 못했습니다.", e)
            }
            input.use {
                val buffer = ByteArray(128 * 1024)
                // PC가 이미 받아 둔 앞부분은 건너뛴다(원본 파일은 읽기만 한다). 건너뛰기가 안 되면 읽고 버린다.
                var skipped = 0L
                while (skipped < offset) {
                    val n = try {
                        val s = input.skip(offset - skipped)
                        if (s > 0) s
                        else input.read(buffer, 0, minOf(buffer.size.toLong(), offset - skipped).toInt()).toLong()
                    } catch (e: IOException) {
                        throw LocalFileException("휴대폰에서 파일을 읽지 못했습니다.", e)
                    }
                    if (n < 0) throw LocalFileException("보내는 동안 파일 크기가 바뀌었습니다.")
                    skipped += n
                    stall.set(System.nanoTime())
                }
                var sent = offset
                while (true) {
                    val n = try {
                        input.read(buffer)
                    } catch (e: IOException) {
                        throw LocalFileException("휴대폰에서 파일을 읽지 못했습니다.", e)
                    }
                    if (n < 0) break
                    if (sent + n > source.length) throw LocalFileException("보내는 동안 파일 크기가 바뀌었습니다.")
                    out.write(buffer, 0, n)
                    sent += n
                    stall.set(System.nanoTime())
                    onProgress(sent)
                }
                if (sent != source.length) throw LocalFileException("보내는 동안 파일 크기가 바뀌었습니다.")
            }
            stall.set(Long.MAX_VALUE) // 다 보냈다. 이제부터는 PC의 검사를 기다린다(읽기 시간 제한이 맡는다).
        }
        return call(
            pairing.host, pairing.port, pairing.fingerprint, "POST", "api/v1/upload",
            token = pairing.token, body = body, headers = headers,
            // 이어받으면 PC가 이미 받은 앞부분을 다시 읽어 검사하므로 그만큼 더 기다린다(초당 20MB 기준).
            readTimeoutMs = (UPLOAD_READ_TIMEOUT_MS + offset / 20_000).coerceAtMost(30L * 60_000).toInt(),
            stall = stall,
        ) { json, _ ->
            UploadResult(
                status = when (json.getString("status")) {
                    "saved" -> UploadStatus.Saved
                    "deleted" -> UploadStatus.Deleted
                    else -> UploadStatus.Skipped
                },
                path = json.optString("path"),
            )
        }
    }

    private class Body(val contentType: String, val length: Long, val write: (java.io.OutputStream) -> Unit)

    private suspend fun <T> call(
        host: String,
        port: Int,
        pinned: String?,
        method: String,
        path: String,
        token: String? = null,
        body: Body? = null,
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        stall: java.util.concurrent.atomic.AtomicLong? = null,
        parse: (JSONObject, String?) -> T,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        val trust = FingerprintTrustManager(pinned)
        try {
            val sslContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
            val hostPart = if (host.contains(':')) "[$host]" else host
            val connection = URL("https://$hostPart:$port/$path").openConnection() as HttpsURLConnection
            // 사용자가 취소하면 전송 중이거나 응답을 기다리는 연결을 바로 끊는다.
            // 아래 작업은 막히는(blocking) 입출력이라 취소 신호를 스스로 보지 못하므로, 옆에서 지켜보다가 끊는다.
            val watcher = launch {
                try {
                    if (stall == null) awaitCancellation()
                    // 보내는 도중 PC가 갑자기 꺼지면 쓰기가 몇 분씩 막힐 수 있다. 진행이 멈추면 끊는다.
                    while (true) {
                        delay(5_000)
                        val last = stall.get()
                        if (last != Long.MAX_VALUE && System.nanoTime() - last > STALL_TIMEOUT_MS * 1_000_000) break
                    }
                } finally {
                    connection.disconnect()
                }
            }
            try {
                connection.sslSocketFactory = sslContext.socketFactory
                // 주소 대신 인증서 지문으로 PC를 확인하므로 이름 검사는 하지 않는다.
                connection.hostnameVerifier = HostnameVerifier { _, _ -> true }
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = readTimeoutMs
                connection.requestMethod = method
                connection.setRequestProperty("Accept", "application/json")
                // 통신 버전. PC 프로그램과 다르면 PC가 어느 쪽을 업데이트해야 하는지 알려 준다(protocol_mismatch).
                connection.setRequestProperty("X-PhotoBackup-Protocol", Protocol.VERSION.toString())
                if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
                headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
                if (body != null) {
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(body.length)
                    connection.setRequestProperty("Content-Type", body.contentType)
                    connection.outputStream.use { body.write(it) }
                }

                val status = connection.responseCode
                val stream = if (status >= 400) connection.errorStream else connection.inputStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val json = if (text.isBlank()) JSONObject() else JSONObject(text)

                if (status in 200..299) {
                    ApiResult.Ok(parse(json, trust.seenFingerprint))
                } else {
                    ApiResult.Fail(
                        ApiError.Server(
                            status = status,
                            code = json.optString("error").ifEmpty { "http_$status" },
                            message = json.optString("message").ifEmpty { "PC가 요청을 거부했습니다. ($status)" },
                            remainingAttempts = if (json.has("remainingAttempts")) json.optInt("remainingAttempts") else null,
                        )
                    )
                }
            } finally {
                watcher.cancel()
                connection.disconnect()
            }
        } catch (e: SSLException) {
            if (trust.mismatch) ApiResult.Fail(ApiError.CertificateChanged)
            else ApiResult.Fail(ApiError.Network(e.message ?: "보안 연결 실패"))
        } catch (e: LocalFileException) {
            throw e
        } catch (e: IOException) {
            ApiResult.Fail(ApiError.Network(e.message ?: e.javaClass.simpleName))
        } catch (e: JSONException) {
            ApiResult.Fail(ApiError.Network("PC 응답 형식이 올바르지 않습니다."))
        }
    }
}
