package com.homephotobackup.app.backup

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.homephotobackup.app.MainActivity
import com.homephotobackup.app.data.MediaRepository
import com.homephotobackup.app.net.BackupMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 화면을 끄거나 다른 앱을 써도 백업을 계속하는 서비스(포그라운드 서비스, dataSync).
 * 진행 상황은 알림으로 보여 준다(알림 권한이 없으면 알림만 안 보이고 전송은 계속된다).
 * 휴대폰 원본 파일은 읽기만 한다.
 */
class BackupService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    /** 사용자가 멈춘 것이 아닌 이유로 멈출 때의 안내(안드로이드 시간 제한 등). */
    @Volatile
    private var stopReason: String? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "백업 진행 상황", NotificationManager.IMPORTANCE_LOW).apply {
                description = "PC로 사진·동영상을 보내는 동안 진행 상황을 보여 줍니다."
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_RESULT, "백업 결과", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "백업이 끝나거나 멈췄을 때 알려 줍니다."
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 시작 요청을 받으면 바로 포그라운드로 올려야 한다(늦으면 안드로이드가 앱을 멈춘다).
        try {
            ServiceCompat.startForeground(
                this, ID_PROGRESS, progressNotification(BackupController.progress.value),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: RuntimeException) {
            // 안드로이드가 백그라운드 전송을 허락하지 않은 경우 등. 화면이 '진행 중'에 갇히지 않게 알린다.
            job?.cancel()
            BackupController.takeRequest()
            BackupController.finished(
                (BackupController.progress.value ?: BackupProgress(BackupMode.Full, 0)).copy(
                    running = false, currentName = null,
                    stopMessage = "휴대폰이 백그라운드 전송을 허락하지 않아 시작하지 못했습니다. 앱 화면을 연 채로 다시 시도해 주세요.",
                )
            )
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            job?.cancel()
            if (job?.isActive != true) finish()
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY // 끝나는 대로 남은 요청을 이어서 처리한다.
        startNext()
        return START_NOT_STICKY
    }

    /** 기다리는 요청이 있으면 시작하고, 없으면 서비스를 끝낸다. 항상 메인 스레드에서 부른다. */
    private fun startNext() {
        val request = BackupController.takeRequest()
        if (request == null) {
            finish()
            return
        }
        stopReason = null
        job = scope.launch { runBackup(request) }
    }

    /** Android 15부터 dataSync 서비스는 하루 6시간까지만 돌 수 있다. 제한에 걸리면 정리하고 멈춘다. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopReason = "휴대폰의 백그라운드 전송 시간 제한으로 멈췄습니다. 앱을 열어 다시 시작하면 남은 파일을 이어서 보냅니다."
        job?.cancel()
    }

    @SuppressLint("WakelockTimeout")
    private suspend fun runBackup(request: BackupRequest) {
        // 화면이 꺼져도 CPU와 와이파이가 잠들지 않게 한다. 백업이 끝나면 바로 놓는다.
        val wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhotoBackup:transfer")
        @Suppress("DEPRECATION")
        val wifi = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhotoBackup:transfer")
        wake.setReferenceCounted(false)
        wifi.setReferenceCounted(false)
        wake.acquire()
        wifi.acquire()

        var last: BackupProgress = BackupController.progress.value ?: BackupProgress(request.mode, 0)
        var final: BackupProgress
        try {
            val items = request.items
                ?: MediaRepository.loadAll(this).filter { it.bucketId !in request.excludedFolders }
            BackupRunner(this, request.pairing).run(items, request.mode) { p ->
                last = p
                BackupController.report(p)
                val now = System.nanoTime()
                if (now - lastNotify > 1_000_000_000L || !p.running) {
                    lastNotify = now
                    notifyIfAllowed(ID_PROGRESS, progressNotification(p))
                }
            }
            final = last.copy(running = false, currentName = null)
        } catch (e: CancellationException) {
            final = last.copy(running = false, currentName = null, stopMessage = stopReason ?: "멈추기를 눌러 멈췄습니다. 이미 저장된 파일은 그대로 남고, 남은 파일은 다음 백업 때 보냅니다.")
        } catch (e: Exception) {
            // 사진 목록을 읽지 못하는 등. 화면이 '불러오는 중'에 멈춰 있지 않게 한다.
            final = last.copy(running = false, currentName = null, stopMessage = "백업하지 못했습니다. (${e.javaClass.simpleName})")
        } finally {
            if (wifi.isHeld) wifi.release()
            if (wake.isHeld) wake.release()
        }
        // 마무리는 메인 스레드에서 한다. 그 사이 들어온 새 요청(onStartCommand도 메인 스레드)을 놓치지 않는다.
        withContext(Dispatchers.Main + NonCancellable) {
            BackupController.finished(final)
            notifyIfAllowed(ID_RESULT, resultNotification(final))
            startNext()
        }
    }

    private fun finish() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ---------- 알림 ----------

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(p: BackupProgress?) = NotificationCompat.Builder(this, CHANNEL_PROGRESS).apply {
        setSmallIcon(android.R.drawable.stat_sys_upload)
        setOngoing(true)
        setOnlyAlertOnce(true)
        setSilent(true)
        setContentIntent(openAppIntent())
        setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        addAction(
            0, "멈추기",
            PendingIntent.getService(
                this@BackupService, 1,
                Intent(this@BackupService, BackupService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        )
        val title = if (p?.mode == BackupMode.Selective) "선택 백업 중" else "전체 백업 중"
        setContentTitle(title)
        when {
            p == null -> {
                setContentText("사진 목록을 불러오는 중")
                setProgress(0, 0, true)
            }
            p.phase == BackupPhase.Checking -> {
                setContentText("PC에 이미 있는지 확인하는 중")
                setProgress(0, 0, true)
            }
            p.phase == BackupPhase.Hashing -> {
                setContentText("새 파일 확인 중 ${p.hashed} / ${p.toHash}개")
                setProgress(p.toHash.coerceAtLeast(1), p.hashed, false)
            }
            else -> {
                setContentText("보내는 중 ${p.uploaded} / ${p.toUpload}개")
                p.currentName?.let { setSubText(it) }
                // 지금 보내는 파일의 진행분까지 반영한다.
                val part = if (p.currentSize > 0) (p.currentSent.toDouble() / p.currentSize).coerceIn(0.0, 1.0) else 0.0
                val max = p.toUpload.coerceAtLeast(1) * 100
                setProgress(max, ((p.uploaded + part) * 100).toInt().coerceAtMost(max), false)
            }
        }
    }.build()

    private fun resultNotification(p: BackupProgress) = NotificationCompat.Builder(this, CHANNEL_RESULT).apply {
        setSmallIcon(android.R.drawable.stat_sys_upload_done)
        setAutoCancel(true)
        setContentIntent(openAppIntent())
        val counts = buildString {
            append("새로 저장 ${p.saved}개 · 건너뜀 ${p.skipped + p.skippedDeleted}개")
            if (p.failed.isNotEmpty()) append(" · 실패 ${p.failed.size}개")
        }
        if (p.stopMessage != null) {
            setContentTitle("백업을 멈췄습니다")
            setContentText(p.stopMessage)
            setStyle(NotificationCompat.BigTextStyle().bigText("${p.stopMessage}\n$counts"))
        } else {
            setContentTitle("백업 완료")
            setContentText(counts)
        }
    }.build()

    /** 알림 권한이 없으면 알림만 보이지 않는다(전송은 계속). */
    private fun notifyIfAllowed(id: Int, notification: android.app.Notification) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            NotificationManagerCompat.from(this).notify(id, notification)
        }
    }

    companion object {
        const val ACTION_STOP = "com.homephotobackup.app.STOP_BACKUP"
        private const val CHANNEL_PROGRESS = "backup_progress"
        private const val CHANNEL_RESULT = "backup_result"
        private const val ID_PROGRESS = 1
        private const val ID_RESULT = 2

        fun notificationsAllowed(context: Context) =
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
}
