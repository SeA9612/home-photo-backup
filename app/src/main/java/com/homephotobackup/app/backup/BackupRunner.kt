package com.homephotobackup.app.backup

import android.content.Context
import android.provider.MediaStore
import com.homephotobackup.app.data.MediaItem
import com.homephotobackup.app.data.Pairing
import com.homephotobackup.app.data.Permissions
import com.homephotobackup.app.net.ApiError
import com.homephotobackup.app.net.ApiResult
import com.homephotobackup.app.net.BackupMode
import com.homephotobackup.app.net.CheckItem
import com.homephotobackup.app.net.KeyItem
import com.homephotobackup.app.net.LocalFileException
import com.homephotobackup.app.net.PcClient
import com.homephotobackup.app.net.RemoteState
import com.homephotobackup.app.net.UploadSource
import com.homephotobackup.app.net.UploadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** 파일 내용의 크기와 SHA-256. */
data class FileHash(val length: Long, val sha256: String)

data class FailedFile(val name: String, val reason: String)

/** 이미 백업되어 있어 보내지 않은 파일과 그 위치(선택 백업에서 안내용). reachable=false면 지금 연결되지 않은 위치. */
data class SkippedFile(val name: String, val where: String?, val reachable: Boolean = true)

enum class BackupPhase {
    /** PC가 저장 위치를 검사하고, 이미 아는 파일과 이미 백업된 것을 알려 주는 중. */
    Checking,
    /** PC가 모르는(새로 찍었거나 바뀐) 파일의 내용을 휴대폰에서 확인(해시 계산)하는 중. */
    Hashing,
    /** 파일을 보내는 중. */
    Uploading,
}

data class BackupProgress(
    val mode: BackupMode,
    val total: Int,
    val phase: BackupPhase = BackupPhase.Checking,
    /** 휴대폰에서 내용을 확인해야 하는 파일 수(PC가 모르는 파일). */
    val toHash: Int = 0,
    /** 내용 확인을 마친 파일 수. */
    val hashed: Int = 0,
    /** 실제로 보낼 파일 수(확인이 끝난 뒤 정해짐). */
    val toUpload: Int = 0,
    /** 보내기를 마친 파일 수. */
    val uploaded: Int = 0,
    val saved: Int = 0,
    /** 어느 저장 위치든 이미 백업되어 있어 건너뜀. */
    val skipped: Int = 0,
    /** PC에서 지운 파일이라 건너뜀(전체 백업만). */
    val skippedDeleted: Int = 0,
    /** 휴대폰 안에 같은 내용이 여러 개라 하나만 보냄. */
    val sameOnPhone: Int = 0,
    val failed: List<FailedFile> = emptyList(),
    val skippedFiles: List<SkippedFile> = emptyList(),
    val currentName: String? = null,
    val currentSent: Long = 0,
    val currentSize: Long = 0,
    val running: Boolean = true,
    /** 전체를 멈춘 이유(PC 용량 부족, 연결 끊김 등). 정상 완료면 null. */
    val stopMessage: String? = null,
)

/**
 * 백업 순서: ① PC에 확인(파일 키로, 해시 목록은 PC에 보관) ② PC가 모르는 파일만 내용 확인(해시) ③ 필요한 파일만 보내기.
 * - 전체 백업: 어느 저장 위치에든 이미 있거나 PC에서 지운 파일은 보내지 않는다.
 * - 선택 백업: 이미 있는 파일은 보내지 않고 위치를 알려 준다. PC에서 지운 파일은 다시 보낸다.
 * 휴대폰의 원본 파일은 읽기만 하고 절대 수정하거나 지우지 않는다.
 */
class BackupRunner(private val context: Context, private val pairing: Pairing) {

    suspend fun run(items: List<MediaItem>, mode: BackupMode, report: (BackupProgress) -> Unit) {
        var p = BackupProgress(mode = mode, total = items.size)
        report(p)
        removeOldPhoneCache()

        // 시작 전에 PC 상태를 확인한다.
        when (val me = PcClient.me(pairing)) {
            is ApiResult.Fail -> return report(p.copy(running = false, stopMessage = stopMessageFor(me.error)))
            is ApiResult.Ok -> if (!me.value.saveLocationReady) {
                return report(p.copy(running = false, stopMessage = me.value.saveLocationMessage ?: "PC의 저장 위치를 확인해 주세요."))
            }
        }
        val keepLocation = Permissions.check(context).mediaLocation
        val keyOf = items.associateWith { fileKey(it, keepLocation) }

        // ① 파일 키로 PC에 묻는다. 첫 묶음에서 PC가 이 기기의 모든 저장 위치를 검사한다.
        //    PC가 전에 본 파일(키가 같음)은 내용을 다시 읽지 않는다.
        val hashes = LinkedHashMap<MediaItem, FileHash>()
        val remote = HashMap<String, CheckItem>()
        val unknown = ArrayList<MediaItem>()
        val batches = items.chunked(PcClient.CHECK_BATCH).ifEmpty { listOf(emptyList()) }
        for ((i, batch) in batches.withIndex()) {
            coroutineContext.ensureActive()
            when (val r = checkWithRetry(rescan = i == 0, items = batch.map { KeyItem(keyOf.getValue(it)) })) {
                is ApiResult.Fail -> return stopBeforeUpload(p, r.error, report)
                is ApiResult.Ok -> r.value.forEachIndexed { n, c ->
                    val item = batch.getOrNull(n) ?: return@forEachIndexed
                    val sha = c.sha256
                    if (sha == null) unknown += item
                    else {
                        hashes[item] = FileHash(item.size, sha)
                        remote[sha] = c
                    }
                }
            }
        }

        // ② PC가 모르는 파일만 휴대폰에서 내용을 읽어 해시를 계산하고, 키와 함께 PC에 알려 준다.
        p = p.copy(phase = BackupPhase.Hashing, toHash = unknown.size)
        report(p)
        var lastReport = 0L
        var lastFlush = System.nanoTime()
        val pending = ArrayList<Pair<MediaItem, FileHash>>()
        suspend fun flush(): ApiError? {
            if (pending.isEmpty()) return null
            val r = checkWithRetry(rescan = false, items = pending.map { (it, h) -> KeyItem(keyOf.getValue(it), h.sha256) })
            when (r) {
                is ApiResult.Fail -> return r.error
                is ApiResult.Ok -> r.value.forEach { c -> c.sha256?.let { remote[it] = c } }
            }
            pending.clear()
            lastFlush = System.nanoTime()
            return null
        }
        for (item in unknown) {
            coroutineContext.ensureActive()
            when (val r = hashItem(item, keepLocation)) {
                is HashOutcome.Ok -> {
                    hashes[item] = r.hash
                    pending += item to r.hash
                }
                is HashOutcome.Failed -> p = p.copy(failed = p.failed + FailedFile(item.name, r.reason))
            }
            p = p.copy(hashed = p.hashed + 1, currentName = item.name)
            // 계산한 해시는 조금씩(200개 또는 30초마다) PC에 알려 둔다. 도중에 멈춰도 다음에는 다시 읽지 않고,
            // 큰 동영상을 오래 읽는 동안에도 PC가 절전 모드로 들어가지 않는다.
            if (pending.size >= HASH_FLUSH || System.nanoTime() - lastFlush > FLUSH_INTERVAL_NS) {
                flush()?.let { return stopBeforeUpload(p, it, report) }
            }
            val now = System.nanoTime()
            if (now - lastReport > 200_000_000L) {
                lastReport = now
                report(p)
            }
        }
        flush()?.let { return stopBeforeUpload(p, it, report) }
        p = p.copy(currentName = null)
        report(p)

        // 원래 순서(휴대폰 목록 순서)대로 보낸다.
        val ordered = LinkedHashMap<MediaItem, FileHash>()
        items.forEach { item -> hashes[item]?.let { ordered[item] = it } }

        // 보낼 파일 정하기. 휴대폰 안에 같은 내용이 여러 개면 하나만 보낸다.
        val plan = ArrayList<Pair<MediaItem, FileHash>>()
        val planned = HashSet<String>()
        var skipped = 0
        var skippedDeleted = 0
        var sameOnPhone = 0
        val skippedFiles = ArrayList<SkippedFile>()
        for ((item, h) in ordered) {
            val r = remote[h.sha256]
            val state = r?.state ?: RemoteState.New
            when {
                state == RemoteState.BackedUp -> {
                    skipped++
                    if (mode == BackupMode.Selective) {
                        skippedFiles += SkippedFile(item.name, r?.where, r?.reachable ?: true)
                    }
                }
                state == RemoteState.Deleted && mode == BackupMode.Full -> skippedDeleted++
                planned.add(h.sha256) -> plan += item to h
                else -> sameOnPhone++ // 휴대폰 안의 같은 내용 사본
            }
        }
        p = p.copy(
            phase = BackupPhase.Uploading, toUpload = plan.size,
            skipped = skipped, skippedDeleted = skippedDeleted, sameOnPhone = sameOnPhone, skippedFiles = skippedFiles,
        )
        report(p)

        // ③ 보내기
        for ((item, h) in plan) {
            coroutineContext.ensureActive()
            p = p.copy(currentName = item.name, currentSent = 0, currentSize = h.length)
            report(p)

            lastReport = 0L
            val outcome = uploadOne(item, h, mode, keepLocation, keyOf.getValue(item)) { sent, size ->
                // 화면 갱신은 0.2초에 한 번이면 충분하다.
                val now = System.nanoTime()
                if (now - lastReport > 200_000_000L || sent == size) {
                    lastReport = now
                    p = p.copy(currentSent = sent, currentSize = size)
                    report(p)
                }
            }
            // 취소로 연결이 끊긴 경우 '연결 끊김'으로 잘못 알리지 않는다.
            coroutineContext.ensureActive()
            p = when (outcome) {
                is Outcome.Saved -> p.copy(uploaded = p.uploaded + 1, saved = p.saved + 1)
                is Outcome.Skipped -> p.copy(
                    uploaded = p.uploaded + 1, skipped = p.skipped + 1,
                    skippedFiles = if (mode == BackupMode.Selective) p.skippedFiles + SkippedFile(item.name, outcome.where) else p.skippedFiles,
                )
                is Outcome.SkippedDeleted -> p.copy(uploaded = p.uploaded + 1, skippedDeleted = p.skippedDeleted + 1)
                is Outcome.FileFailed -> p.copy(uploaded = p.uploaded + 1, failed = p.failed + FailedFile(item.name, outcome.reason))
                is Outcome.Stop -> return report(p.copy(running = false, currentName = null, stopMessage = outcome.message))
            }
            report(p)
        }
        report(p.copy(running = false, currentName = null))
    }

    /**
     * /check를 부른다. 와이파이가 잠깐 끊기면 업로드처럼 기다렸다가 다시 묻는다.
     * PC 응답이 보낸 키와 개수·순서가 맞는지도 확인한다(맞지 않으면 파일이 백업에서 조용히 빠질 수 있다).
     */
    private suspend fun checkWithRetry(rescan: Boolean, items: List<KeyItem>): ApiResult<List<CheckItem>> {
        var attempt = 0
        while (true) {
            val r = PcClient.check(pairing, rescan, items)
            if (r is ApiResult.Ok) {
                val ok = r.value.size == items.size && r.value.withIndex().all { (n, c) -> c.key == items[n].key }
                return if (ok) r else ApiResult.Fail(ApiError.Network("PC 응답이 요청과 맞지 않습니다."))
            }
            val e = (r as ApiResult.Fail).error
            coroutineContext.ensureActive()
            if (e !is ApiError.Network || attempt >= RETRY_DELAYS_MS.size) return r
            if (explain(e) !is ApiError.Network) return r
            delay(RETRY_DELAYS_MS[attempt++])
        }
    }

    private suspend fun stopBeforeUpload(p: BackupProgress, e: ApiError, report: (BackupProgress) -> Unit) {
        coroutineContext.ensureActive()
        report(p.copy(running = false, currentName = null, stopMessage = stopMessageFor(explain(e))))
    }

    /**
     * 휴대폰 파일을 알아보는 키: 번호·크기·수정 시각·변경 번호. 하나라도 바뀌면 PC가 모르는 파일로 보고 다시 읽는다.
     * 위치 정보까지 포함한 원본을 읽었는지도 넣는다(읽는 방식에 따라 내용이 다르다).
     */
    private fun fileKey(item: MediaItem, original: Boolean) = BackupOverviewLoader.fileKey(item, original)

    /** 3단계에서 휴대폰에 두던 해시 기록 파일(이 앱이 만든 것)을 지운다. 해시 목록은 이제 PC에 보관한다. */
    private fun removeOldPhoneCache() {
        listOf("hash-cache.txt", "hash-cache.txt.tmp").forEach { java.io.File(context.filesDir, it).delete() }
    }

    private sealed interface HashOutcome {
        data class Ok(val hash: FileHash) : HashOutcome
        data class Failed(val reason: String) : HashOutcome
    }

    private sealed interface Outcome {
        data object Saved : Outcome
        data class Skipped(val where: String?) : Outcome
        data object SkippedDeleted : Outcome
        data class FileFailed(val reason: String) : Outcome
        data class Stop(val message: String) : Outcome
    }

    private fun opener(item: MediaItem, keepLocation: Boolean): () -> InputStream {
        // 위치 정보까지 포함한 원본을 읽는다(권한이 있을 때).
        val uri = if (keepLocation) MediaStore.setRequireOriginal(item.uri) else item.uri
        return { context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException(item.name) }
    }

    private suspend fun hashItem(item: MediaItem, keepLocation: Boolean): HashOutcome = try {
        HashOutcome.Ok(hash(opener(item, keepLocation)))
    } catch (_: FileNotFoundException) {
        HashOutcome.Failed("휴대폰에서 파일을 찾을 수 없습니다(삭제되었거나 옮겨짐).")
    } catch (_: SecurityException) {
        HashOutcome.Failed("파일을 읽을 권한이 없습니다.")
    } catch (e: IOException) {
        HashOutcome.Failed("파일을 읽지 못했습니다. (${e.message})")
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        HashOutcome.Failed("파일을 읽지 못했습니다. (${e.javaClass.simpleName})")
    }

    private suspend fun uploadOne(
        item: MediaItem,
        known: FileHash,
        mode: BackupMode,
        keepLocation: Boolean,
        key: String,
        progress: (Long, Long) -> Unit,
    ): Outcome {
        val open = opener(item, keepLocation)
        var h = known
        var lastError: ApiError? = null
        var rehashed = false
        var resumeAllowed = true
        var lastOffset = -1L
        var mismatches = 0
        for (attempt in 0 until MAX_ATTEMPTS) {
            if (attempt > 0 && lastError is ApiError.Network) {
                // 와이파이가 잠깐 끊긴 경우 등. 잠시 기다렸다가 받은 데까지 이어서 보낸다.
                delay(RETRY_DELAYS_MS[minOf(attempt - 1, RETRY_DELAYS_MS.lastIndex)])
            }
            // 이어받기: 큰 파일은 PC가 받아 둔 데서부터 보낸다.
            var offset = 0L
            if (resumeAllowed && h.length >= RESUME_MIN_BYTES) {
                val r = PcClient.partial(pairing, h.sha256)
                if (r is ApiResult.Ok && r.value in 1..h.length) offset = r.value
                // 지난번에도 같은 위치에서 이어 보냈는데 PC가 더 받지 못했다면, 이어받기 대신 처음부터 보낸다.
                if (offset > 0 && offset == lastOffset) offset = 0
            }
            lastOffset = offset
            val source = UploadSource(item.name, h.length, h.sha256, item.takenAt, item.modifiedAt, open)
            val result = try {
                PcClient.upload(pairing, source, mode, offset) { sent -> progress(sent, h.length) }
            } catch (e: LocalFileException) {
                coroutineContext.ensureActive()
                // 저장 중이라 크기가 바뀌는 파일 등. 내용을 새로 확인해 처음부터 한 번 더 보낸다.
                if (rehashed) return Outcome.FileFailed(e.message ?: "파일을 읽지 못했습니다.")
                h = rehash(item, keepLocation, key) ?: return Outcome.FileFailed("파일을 읽지 못했습니다.")
                rehashed = true
                resumeAllowed = false
                lastError = null
                continue
            }
            when (result) {
                is ApiResult.Ok -> return when (result.value.status) {
                    UploadStatus.Saved -> Outcome.Saved
                    UploadStatus.Skipped -> Outcome.Skipped(result.value.path)
                    UploadStatus.Deleted -> Outcome.SkippedDeleted
                }
                is ApiResult.Fail -> {
                    val e = result.error
                    lastError = e
                    coroutineContext.ensureActive()
                    when {
                        // PC가 받아 둔 부분과 맞지 않음: 처음부터 다시 보낸다.
                        // PC가 받아 둔 길이가 그새 바뀌었으면(끊긴 연결을 PC가 정리하며 마저 쓴 경우) 한 번 더 물어 이어 보내고,
                        // 그래도 맞지 않으면 처음부터 다시 보낸다.
                        e is ApiError.Server && e.code == "offset_mismatch" -> {
                            if (++mismatches >= 2) resumeAllowed = false
                            lastOffset = -1L
                        }
                        // 받은 내용이 다름: 파일이 바뀌었을 수 있으므로 내용을 새로 확인해 한 번 더 보낸다.
                        e is ApiError.Server && e.code in rehashCodes -> {
                            if (rehashed) return outcomeFor(e)
                            h = rehash(item, keepLocation, key) ?: return Outcome.FileFailed("파일을 읽지 못했습니다.")
                            rehashed = true
                            resumeAllowed = false
                        }
                        // 같은 파일을 PC가 아직 받는 중(끊긴 연결을 PC가 정리하는 중)이거나
                        // PC에서 이 기기의 이름을 바꾸는 중: 잠시 뒤 다시.
                        e is ApiError.Server && (e.code == "upload_busy" || e.code == "device_busy") -> delay(RETRY_DELAYS_MS[0])
                        e is ApiError.Network -> {
                            // 정말 연결이 끊긴 것인지, PC가 용량 부족 등으로 거절한 것인지 확인한다.
                            val real = explain(e)
                            if (real !is ApiError.Network) return outcomeFor(real)
                        }
                        else -> return outcomeFor(e)
                    }
                }
            }
        }
        return outcomeFor(explain(lastError ?: ApiError.Network("알 수 없음")))
    }

    /** 내용을 다시 읽어 해시를 구하고, 새 값을 PC에 알려 둔다. */
    private suspend fun rehash(item: MediaItem, keepLocation: Boolean, key: String): FileHash? =
        when (val r = hashItem(item, keepLocation)) {
            is HashOutcome.Ok -> r.hash.also { PcClient.check(pairing, rescan = false, items = listOf(KeyItem(key, it.sha256))) }
            is HashOutcome.Failed -> null
        }

    /**
     * PC가 파일을 다 받기 전에 거절하면(등록 해제, 저장 위치 분리 등) 휴대폰에는 '연결 끊김'으로만 보일 수 있다.
     * 그럴 때 PC 상태를 한 번 물어 실제 이유를 알아낸다.
     */
    private suspend fun explain(e: ApiError): ApiError {
        if (e !is ApiError.Network) return e
        return when (val me = PcClient.me(pairing)) {
            is ApiResult.Fail -> if (me.error is ApiError.Network) e else me.error
            is ApiResult.Ok -> when {
                // PC 용량 부족 등으로 PC가 받다가 거절한 경우.
                me.value.lastError != null -> me.value.lastError
                !me.value.saveLocationReady -> ApiError.Server(
                    503, "save_location_unavailable", me.value.saveLocationMessage ?: "PC의 저장 위치를 확인해 주세요.", null,
                )
                else -> e
            }
        }
    }

    /**
     * 백업 전체를 멈출 오류: 등록 해제(401), 통신 버전 불일치(426), 저장 위치 문제(503), PC 용량 부족(507), 인증서 불일치, 연결 끊김.
     * 그 밖의 서버 오류(손상, 형식 오류, 파일 사용 중 등)는 그 파일만 실패로 적고 다음 파일로 넘어간다.
     */
    private fun outcomeFor(e: ApiError): Outcome = when {
        e is ApiError.Server && e.status !in stopStatuses -> Outcome.FileFailed(e.message)
        else -> Outcome.Stop(stopMessageFor(e))
    }

    private val rehashCodes = setOf("hash_mismatch", "incomplete")
    /** 426: 앱과 PC 프로그램의 통신 버전이 달라 어느 쪽이든 업데이트해야 한다. */
    private val stopStatuses = setOf(401, 426, 503, 507)

    private companion object {
        /** 계산한 해시를 PC에 알려 두는 단위. */
        const val HASH_FLUSH = 200
        const val FLUSH_INTERVAL_NS = 30_000_000_000L
        /** 이보다 큰 파일만 이어받기를 묻는다(작은 파일은 처음부터 보내는 편이 빠르다). */
        const val RESUME_MIN_BYTES = 4L * 1024 * 1024
        /** 파일 하나를 보내는 최대 횟수(연결이 잠깐 끊겨도 이어서 보낸다). */
        const val MAX_ATTEMPTS = 4
        val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000, 10_000)
    }

    private fun stopMessageFor(e: ApiError): String = when (e) {
        is ApiError.Server -> if (e.status == 401) "PC에서 이 휴대폰의 등록이 해제되었습니다. 다시 등록해 주세요." else e.message
        ApiError.CertificateChanged -> "PC의 보안 인증서가 등록할 때와 다릅니다. 안전을 위해 백업을 멈췄습니다."
        is ApiError.Network -> "PC와 연결이 끊겼습니다. PC 프로그램이 켜져 있는지, 같은 공유기에 연결되어 있는지 확인하세요."
    }

    /** 파일 전체를 읽어 크기와 SHA-256을 구한다. PC가 받은 내용과 비교하는 데 쓴다. */
    private suspend fun hash(open: () -> InputStream): FileHash = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        var length = 0L
        open().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                length += n
            }
        }
        FileHash(length, digest.digest().joinToString("") { "%02X".format(it) })
    }
}
