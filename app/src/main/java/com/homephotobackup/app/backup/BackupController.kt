package com.homephotobackup.app.backup

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.homephotobackup.app.data.MediaItem
import com.homephotobackup.app.data.Pairing
import com.homephotobackup.app.net.BackupMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 백업 한 번의 요청. items가 null이면 휴대폰의 모든 사진·동영상(전체 백업)에서 excludedFolders에 든 폴더를 뺀 것.
 */
class BackupRequest(
    val pairing: Pairing,
    val mode: BackupMode,
    val items: List<MediaItem>?,
    val excludedFolders: Set<Long> = emptySet(),
)

/**
 * 진행 중인 백업 하나를 앱 전체에서 공유한다. 실제 전송은 [BackupService]가 하고,
 * 화면은 [progress]를 지켜보기만 한다. 앱 화면을 닫아도 전송은 계속된다.
 */
object BackupController {

    private val _progress = MutableStateFlow<BackupProgress?>(null)
    /** null이면 백업을 하고 있지 않거나, 사진 목록을 불러오는 중(running이 true일 때). */
    val progress: StateFlow<BackupProgress?> = _progress.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Volatile
    internal var pending: BackupRequest? = null
        private set

    /** 백업을 시작한다. 이미 진행 중이면 false. */
    fun start(context: Context, request: BackupRequest): Boolean {
        synchronized(this) {
            if (_running.value) return false
            _running.value = true
            pending = request
            _progress.value = request.items?.let { BackupProgress(mode = request.mode, total = it.size) }
        }
        ContextCompat.startForegroundService(context, Intent(context, BackupService::class.java))
        return true
    }

    /** 사용자가 멈추기를 눌렀을 때. 서비스가 전송을 끊고 정리한다. */
    fun stop(context: Context) {
        if (!_running.value) return
        context.startService(Intent(context, BackupService::class.java).setAction(BackupService.ACTION_STOP))
    }

    /** 결과 화면을 닫을 때. 진행 중이면 아무것도 하지 않는다. */
    fun clear() {
        if (!_running.value) _progress.value = null
    }

    internal fun takeRequest(): BackupRequest? = synchronized(this) { pending.also { pending = null } }

    internal fun report(p: BackupProgress) {
        _progress.value = p
    }

    internal fun finished(final: BackupProgress) {
        _progress.value = final
        _running.value = false
    }
}
