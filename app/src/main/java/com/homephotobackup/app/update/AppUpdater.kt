package com.homephotobackup.app.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.homephotobackup.app.MainActivity
import com.homephotobackup.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext

/** GitHub 릴리스의 첨부 파일 하나. sha256은 GitHub가 알려 주는 파일 지문(없을 수도 있음). */
data class ReleaseAsset(val name: String, val url: String, val size: Long, val sha256: String?)

/** 최신 릴리스. apk가 null이면 이 릴리스에 앱 파일이 없다. */
data class ReleaseInfo(val version: String, val notes: String, val apk: ReleaseAsset?) {
    val isNewer: Boolean get() = AppUpdater.isNewer(version, BuildConfig.VERSION_NAME)
}

/** 업데이트 설치 진행 상태. */
sealed interface InstallState {
    data object Idle : InstallState
    data class Downloading(val received: Long, val total: Long) : InstallState
    /** 휴대폰의 설치 확인 창을 기다리는 중. */
    data object Confirming : InstallState
    data class Failed(val message: String) : InstallState
}

/**
 * 앱 업데이트. 설계안 6항.
 * - "최신 정보 가져오기"를 누를 때만 GitHub에 접속한다(자동 확인 없음).
 * - 받은 APK는 앱 전용 임시 폴더(cache/update)에만 두고, 설치는 안드로이드 설치 창(PackageInstaller)이 맡는다.
 * - 사진·동영상이나 PC의 백업 파일은 건드리지 않는다. 지우는 것은 이 임시 폴더의 받다 만/설치가 끝난 APK뿐이다.
 */
object AppUpdater {
    /** 앱과 PC 프로그램을 함께 배포하는 공개 저장소. */
    const val REPO = "SeA9612/home-photo-backup"
    private const val LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val TIMEOUT_MS = 20_000

    private val _state = MutableStateFlow<InstallState>(InstallState.Idle)
    val state: StateFlow<InstallState> = _state.asStateFlow()

    /** 진행 중인 설치 세션 번호(없으면 -1). 다시 시도할 때 이전 세션을 버린다. */
    @Volatile private var sessionId = -1
    /** 휴대폰의 설치 확인 창을 여는 Intent. 앱이 뒤에 있어 창이 뜨지 못했을 때 화면에서 다시 연다. */
    @Volatile private var pendingConfirm: Intent? = null

    /** GitHub에서 최신 릴리스 정보를 가져온다. */
    suspend fun latest(): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL(LATEST_URL).openConnection() as HttpsURLConnection
            try {
                c.connectTimeout = TIMEOUT_MS
                c.readTimeout = TIMEOUT_MS
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", "PhotoBackup-App")
                when (c.responseCode) {
                    HttpURLConnection.HTTP_OK -> Unit
                    HttpURLConnection.HTTP_NOT_FOUND -> throw IOException("아직 배포된 버전이 없습니다.")
                    403, 429 -> throw IOException("GitHub 요청이 너무 많습니다. 잠시 뒤 다시 시도해 주세요.")
                    else -> throw IOException("GitHub 응답 오류 (${c.responseCode})")
                }
                val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val assets = json.optJSONArray("assets")
                var apk: ReleaseAsset? = null
                if (assets != null) for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.getString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apk = ReleaseAsset(
                            name = name,
                            url = a.getString("browser_download_url"),
                            size = a.optLong("size", -1),
                            sha256 = a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
                        )
                        break
                    }
                }
                ReleaseInfo(
                    version = json.getString("tag_name").removePrefix("v"),
                    notes = json.optString("body").trim(),
                    apk = apk,
                )
            } finally {
                c.disconnect()
            }
        }.recoverCatching { e ->
            throw if (e is IOException && e.message?.any { it in '가'..'힣' } == true) e
            else IOException("최신 정보를 가져오지 못했습니다. 인터넷 연결을 확인해 주세요.", e)
        }
    }

    /** "0.1.10"처럼 점으로 나눈 숫자를 차례로 비교한다. 숫자가 아닌 부분(예: -beta)은 무시한다. */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(remote)
        val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** 이 앱이 다른 앱(APK)을 설치해도 되는지. 안 되면 설정 화면에서 허용해야 한다. */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    private fun updateDir(context: Context) = File(context.cacheDir, "update")

    /** 받다 만 APK나 이미 설치한 APK(앱 전용 임시 폴더)를 지운다. */
    fun cleanup(context: Context) {
        updateDir(context).listFiles()?.forEach { it.delete() }
    }

    /** APK를 받아 지문을 확인하고 설치 창을 띄운다. */
    suspend fun downloadAndInstall(context: Context, asset: ReleaseAsset) {
        if (_state.value is InstallState.Downloading) return
        abandonSession(context)
        _state.value = InstallState.Downloading(0, asset.size)
        val file = try {
            withContext(Dispatchers.IO) { download(context, asset) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            _state.value = InstallState.Idle
            cleanup(context)
            throw e
        } catch (e: Exception) {
            fail(
                context,
                (e as? IOException)?.message?.takeIf { m -> m.any { it in '가'..'힣' } }
                    ?: "업데이트 파일을 받지 못했습니다. 인터넷 연결을 확인하고 다시 시도해 주세요.",
            )
            return
        }
        try {
            withContext(Dispatchers.IO) { install(context, file) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            abandonSession(context)
            fail(context, "설치를 준비하지 못했습니다. 휴대폰 저장 공간을 확인하고 다시 시도해 주세요.")
        }
    }

    /** 설치 확인 창이 뜨지 않았거나 닫혔을 때 화면에서 다시 연다. */
    fun reopenConfirm(context: Context): Boolean {
        val confirm = pendingConfirm ?: return false
        return try {
            context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            false
        }
    }

    internal fun onConfirmNeeded(confirm: Intent) {
        pendingConfirm = confirm
    }

    /** 끝나지 않은 이전 설치 세션을 버린다(같은 앱을 두 번 설치하려 하지 않게). */
    private fun abandonSession(context: Context) {
        val id = sessionId
        sessionId = -1
        pendingConfirm = null
        prefs(context).edit().remove(KEY_SESSION).apply()
        if (id >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(id) }
    }

    private suspend fun download(context: Context, asset: ReleaseAsset): File {
        val dir = updateDir(context)
        dir.mkdirs()
        cleanup(context)
        val target = File(dir, "update.apk")
        val c = URL(asset.url).openConnection() as HttpsURLConnection
        try {
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "PhotoBackup-App")
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("다운로드 오류 (${c.responseCode})")
            val total = c.contentLengthLong.takeIf { it > 0 } ?: asset.size
            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            var lastReport = 0L
            c.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        received += n
                        if (received - lastReport > 256 * 1024) {
                            lastReport = received
                            _state.value = InstallState.Downloading(received, total)
                        }
                    }
                }
            }
            if (asset.size > 0 && received != asset.size) throw IOException("받은 파일 크기가 맞지 않습니다. 다시 시도해 주세요.")
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            if (asset.sha256 != null && !hex.equals(asset.sha256, ignoreCase = true)) {
                throw IOException("받은 파일이 GitHub의 파일과 다릅니다(지문 불일치). 다시 시도해 주세요.")
            }
            return target
        } finally {
            c.disconnect()
        }
    }

    private fun install(context: Context, file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(file.length())
        }
        val id = installer.createSession(params)
        sessionId = id
        // 앱이 닫혔다 다시 켜져도 이 세션의 결과인지 알아볼 수 있게 남겨 둔다.
        prefs(context).edit().putInt(KEY_SESSION, id).apply()
        installer.openSession(id).use { session ->
            session.openWrite("update.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(context, UpdateReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            // 결과 방송이 먼저 와서 덮어쓰지 않도록 commit 전에 '확인 대기'로 바꾼다.
            _state.value = InstallState.Confirming
            // 설치가 끝나면 이 앱은 닫힌다. 새 버전이 시작될 때 '열기' 알림을 띄우도록 표시해 둔다.
            prefs(context).edit().putLong(KEY_SELF_UPDATE, System.currentTimeMillis()).apply()
            session.commit(pending.intentSender)
        }
    }

    internal fun onInstallResult(context: Context, status: Int, message: String?) {
        sessionId = -1
        pendingConfirm = null
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                cleanup(context)
                _state.value = InstallState.Idle
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                prefs(context).edit().remove(KEY_SELF_UPDATE).remove(KEY_SESSION).apply()
                cleanup(context)
                _state.value = InstallState.Failed("설치를 취소했습니다.")
            }
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                fail(context, "지금 설치된 앱과 서명이 달라 업데이트할 수 없습니다. 앱을 지우고 새로 설치해야 합니다. (PC의 백업 파일은 그대로 남습니다)")
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                fail(context, "이 휴대폰에서 쓸 수 없는 버전이라 설치하지 못했습니다.")
            PackageInstaller.STATUS_FAILURE_INVALID ->
                fail(context, "받은 설치 파일이 올바르지 않습니다. 다시 시도해 주세요.")
            PackageInstaller.STATUS_FAILURE_STORAGE -> fail(context, "휴대폰 저장 공간이 부족해 설치하지 못했습니다.")
            else -> fail(context, "설치하지 못했습니다." + (message?.let { " ($it)" } ?: ""))
        }
    }

    internal fun fail(context: Context, message: String) {
        prefs(context).edit().remove(KEY_SELF_UPDATE).remove(KEY_SESSION).apply()
        cleanup(context)
        _state.value = InstallState.Failed(message)
    }

    private const val PREFS = "app_update"
    /** 이 앱의 '업데이트'로 설치를 맡긴 시각. 오래되면(설치를 끝내지 않고 둔 경우) 무시한다. */
    private const val KEY_SELF_UPDATE = "self_update_at"
    private const val KEY_SESSION = "session_id"
    private const val SELF_UPDATE_VALID_MS = 30 * 60 * 1000L
    private const val CHANNEL_UPDATE = "app_update"
    private const val NOTIFY_UPDATED = 3001

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 알림으로 '열기'를 보여 줄 수 있는지(알림 권한). 없으면 설치 뒤 앱을 직접 열어야 한다. */
    fun canNotify(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            && NotificationManagerCompat.from(context).areNotificationsEnabled()
            // '앱 업데이트' 알림 종류만 꺼 둔 경우도 알림이 보이지 않는다.
            && context.getSystemService(NotificationManager::class.java)
                .getNotificationChannel(CHANNEL_UPDATE)?.importance != NotificationManager.IMPORTANCE_NONE

    /** 이 설치 결과가 지금 진행 중인 세션의 것인지(버린 이전 세션의 결과는 무시한다). */
    internal fun isCurrentSession(context: Context, id: Int): Boolean =
        id >= 0 && id == prefs(context).getInt(KEY_SESSION, -1)

    /**
     * 앱 화면이 열릴 때 부른다. '업데이트 완료' 알림을 지우고, 설치가 진행 중이 아니면 남은 표시도 지운다
     * (알림보다 앱을 먼저 연 경우 뒤늦게 알림이 뜨지 않게).
     */
    fun onAppOpened(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFY_UPDATED)
        if (_state.value == InstallState.Idle) prefs(context).edit().remove(KEY_SELF_UPDATE).remove(KEY_SESSION).apply()
    }

    /**
     * 새 버전으로 바뀐 직후(안드로이드가 알려 줌) 부른다. 이 앱의 '업데이트'로 설치했으면 '열기' 버튼이 있는 알림을 띄운다.
     * (설치하면 앱이 닫히고, 안드로이드는 뒤에서 앱 화면을 바로 열지 못하게 하므로 알림으로 연다.)
     */
    internal fun onPackageReplaced(context: Context) {
        val p = prefs(context)
        val at = p.getLong(KEY_SELF_UPDATE, 0L)
        p.edit().remove(KEY_SELF_UPDATE).remove(KEY_SESSION).apply()
        if (at == 0L || System.currentTimeMillis() - at !in 0..SELF_UPDATE_VALID_MS) return
        cleanup(context)
        if (!canNotify(context)) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_UPDATE, "앱 업데이트", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "앱 업데이트가 끝나면 앱을 여는 버튼을 보여 줍니다."
            }
        )
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_UPDATE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("업데이트 완료")
            .setContentText("버전 ${BuildConfig.VERSION_NAME}(으)로 업데이트했습니다.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(0, "열기", open)
            .build()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            runCatching { NotificationManagerCompat.from(context).notify(NOTIFY_UPDATED, notification) }
        }
    }

    fun dismiss() {
        if (_state.value is InstallState.Failed) _state.value = InstallState.Idle
    }
}

/** 설치 결과를 받는다. 확인이 필요하면 휴대폰의 설치 확인 창을 띄운다. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // 다시 시도하며 버린 이전 세션의 결과는 무시한다(지금 받는 파일이나 상태를 건드리지 않게).
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (!AppUpdater.isCurrentSession(context, id)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            if (confirm == null) {
                AppUpdater.fail(context, "설치 확인 창을 열지 못했습니다.")
                return
            }
            // 앱이 뒤에 있으면 안드로이드가 창 열기를 말없이 막을 수 있어, 화면에서 다시 열 수 있게 보관한다.
            AppUpdater.onConfirmNeeded(confirm)
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(confirm) }
            return
        }
        AppUpdater.onInstallResult(context, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}

/** 새 버전 설치가 끝나면 안드로이드가 새 버전의 이 앱에 알려 준다(MY_PACKAGE_REPLACED). */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) AppUpdater.onPackageReplaced(context)
    }
}
