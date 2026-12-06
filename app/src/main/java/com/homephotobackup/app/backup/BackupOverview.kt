package com.homephotobackup.app.backup

import android.content.Context
import com.homephotobackup.app.data.MediaItem
import com.homephotobackup.app.data.MediaRepository
import com.homephotobackup.app.data.Pairing
import com.homephotobackup.app.data.Permissions
import com.homephotobackup.app.net.ApiError
import com.homephotobackup.app.net.ApiResult
import com.homephotobackup.app.net.KeyItem
import com.homephotobackup.app.net.PcClient
import com.homephotobackup.app.net.RemoteState

/** 최근 사진 하나의 백업 상태. */
enum class ItemState { BackedUp, Pending, Deleted }

data class RecentItem(val item: MediaItem, val state: ItemState)

/**
 * 메인 화면의 백업 현황. 전체 백업 대상(뺀 폴더 제외)만 센다.
 * - backedUp: PC 어느 저장 위치에든 있는 파일
 * - deleted: PC에서 지운 파일(전체 백업이 다시 보내지 않음)
 * - pending: 아직 보내지 않은 파일. PC가 아직 내용을 확인하지 못한 파일(한 번도 백업을 돌리지 않은 파일)도 여기 든다.
 */
data class Overview(
    val total: Int,
    val backedUp: Int,
    val deleted: Int,
    val pending: Int,
    val photos: Int,
    val photosBackedUp: Int,
    val videos: Int,
    val videosBackedUp: Int,
    val recent: List<RecentItem>,
    val checkedAt: Long,
) {
    /** 백업할 파일(지운 파일 제외) 중 PC에 있는 비율, 0~1. */
    val ratio: Float get() = (total - deleted).let { if (it <= 0) 1f else backedUp.toFloat() / it }
}

object BackupOverviewLoader {
    private const val CHUNK = 1000
    private const val RECENT = 6

    /**
     * PC에 파일 키만 보내 상태를 묻는다(파일을 읽거나 해시를 계산하지 않으므로 빠르다).
     * PC 기록을 새로 검사하지는 않는다(rescan=false).
     */
    suspend fun load(context: Context, pairing: Pairing, excludedFolders: Set<Long>): ApiResult<Overview> {
        val items = MediaRepository.loadAll(context).filter { it.bucketId !in excludedFolders }
        val keepLocation = Permissions.check(context).mediaLocation
        val states = HashMap<Long, ItemState>(items.size)
        for (chunk in items.chunked(CHUNK)) {
            val keys = chunk.map { KeyItem(fileKey(it, keepLocation)) }
            when (val r = PcClient.check(pairing, rescan = false, keys)) {
                is ApiResult.Fail -> return r
                is ApiResult.Ok -> {
                    if (r.value.size != chunk.size) return ApiResult.Fail(ApiError.Network("PC 응답이 요청과 맞지 않습니다."))
                    chunk.forEachIndexed { n, item ->
                        val c = r.value[n]
                        states[item.id] = when {
                            c.sha256 == null -> ItemState.Pending // PC가 아직 모르는 파일
                            c.state == RemoteState.BackedUp -> ItemState.BackedUp
                            c.state == RemoteState.Deleted -> ItemState.Deleted
                            else -> ItemState.Pending
                        }
                    }
                }
            }
        }
        fun count(filter: (MediaItem) -> Boolean, state: ItemState? = null) =
            items.count { filter(it) && (state == null || states[it.id] == state) }
        return ApiResult.Ok(
            Overview(
                total = items.size,
                backedUp = count({ true }, ItemState.BackedUp),
                deleted = count({ true }, ItemState.Deleted),
                pending = count({ true }, ItemState.Pending),
                photos = count({ !it.isVideo }),
                photosBackedUp = count({ !it.isVideo }, ItemState.BackedUp),
                videos = count({ it.isVideo }),
                videosBackedUp = count({ it.isVideo }, ItemState.BackedUp),
                recent = items.take(RECENT).map { RecentItem(it, states[it.id] ?: ItemState.Pending) },
                checkedAt = System.currentTimeMillis(),
            )
        )
    }

    /** 백업할 때와 같은 파일 키(BackupRunner와 같아야 PC가 알아본다). */
    internal fun fileKey(item: MediaItem, original: Boolean) =
        "${item.id}:${item.size}:${item.modifiedAt}:${item.generation}:${if (original) "o" else "r"}"
}
