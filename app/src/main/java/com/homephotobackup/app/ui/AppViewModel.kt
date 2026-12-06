package com.homephotobackup.app.ui

import android.app.Application
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.homephotobackup.app.backup.BackupController
import com.homephotobackup.app.backup.BackupOverviewLoader
import com.homephotobackup.app.backup.Overview
import com.homephotobackup.app.backup.BackupProgress
import com.homephotobackup.app.backup.BackupRequest
import com.homephotobackup.app.data.FolderPrefs
import com.homephotobackup.app.data.MediaItem
import com.homephotobackup.app.data.MediaRepository
import com.homephotobackup.app.data.Pairing
import com.homephotobackup.app.data.PairingStore
import com.homephotobackup.app.data.PermissionState
import com.homephotobackup.app.data.Permissions
import com.homephotobackup.app.net.ApiError
import com.homephotobackup.app.net.ApiResult
import com.homephotobackup.app.net.Discovery
import com.homephotobackup.app.net.BackupMode
import com.homephotobackup.app.net.FoundPc
import com.homephotobackup.app.net.PcClient
import com.homephotobackup.app.net.Protocol
import com.homephotobackup.app.update.AppUpdater
import com.homephotobackup.app.update.InstallState
import com.homephotobackup.app.update.ReleaseInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

enum class ScreenKind { Connect, Register, Home, Permission, Select, Transfer, Folders, Settings }

/** 폴더 설정 화면의 폴더 하나. cover는 대표 사진(가장 최근). */
data class FolderInfo(val id: Long, val name: String, val path: String, val count: Int, val cover: MediaItem)

/** 권한 화면을 거친 뒤 이어서 할 일. */
private enum class AfterPermission { Selective, Full, Folders }

/** 선택 화면에서 촬영 연월별로 묶은 묶음. */
data class MonthSection(val key: String, val label: String, val items: List<MediaItem>)

/** VersionMismatch: 앱과 PC 프로그램의 통신 버전이 다름. 안내문은 UiState.statusMessage. */
enum class HomeStatus { Checking, Connected, Unreachable, Unregistered, CertificateChanged, VersionMismatch }

/** 등록하려는 PC. 자동 검색 또는 주소 직접 입력으로 정한다. */
data class Target(val host: String, val port: Int, val name: String?)

data class UiState(
    val screen: ScreenKind,
    // PC 연결 화면
    val searching: Boolean = false,
    val searchDone: Boolean = false,
    val found: List<FoundPc> = emptyList(),
    val manualHost: String = "",
    val checkingManual: Boolean = false,
    val connectError: String? = null,
    // 기기 등록 화면
    val target: Target? = null,
    val pin: String = "",
    val deviceName: String = "",
    val registering: Boolean = false,
    val registerError: String? = null,
    // 메인 화면
    val pairing: Pairing? = null,
    val status: HomeStatus = HomeStatus.Checking,
    /** 상태에 덧붙일 안내(통신 버전이 다를 때 PC가 보낸 문장). */
    val statusMessage: String? = null,
    /** 메인 화면의 백업 현황. null이면 아직 모름. */
    val overview: Overview? = null,
    val overviewLoading: Boolean = false,
    // 권한
    val permissions: PermissionState = PermissionState(photos = false, photosPartial = false, mediaLocation = false),
    // 선택 백업
    val mediaLoading: Boolean = false,
    val sections: List<MonthSection> = emptyList(),
    val selected: Set<Long> = emptySet(),
    // 폴더 설정(전체 백업에서 뺄 폴더)
    val folders: List<FolderInfo> = emptyList(),
    val excludedFolders: Set<Long> = emptySet(),
    // 설정
    val settingsName: String = "",
    val settingsBusy: Boolean = false,
    val settingsMessage: String? = null,
    val settingsError: String? = null,
    /** PC에 연결하지 못해 PC 쪽 등록 해제를 못 했을 때, 이 휴대폰 정보만 지울지 묻는다. */
    val unpairLocalPrompt: Boolean = false,
    // 앱 업데이트
    val updateChecking: Boolean = false,
    val updateInfo: ReleaseInfo? = null,
    val updateError: String? = null,
    /** 전체 백업 준비 화면: 전체 백업 버튼을 눌렀지만 아직 "전체 백업하기"는 누르지 않은 상태. */
    val fullReady: Boolean = false,
)

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val store = PairingStore(app)
    private var searchJob: Job? = null
    private var statusJob: Job? = null
    /** 이 휴대폰에서 이름을 바꿀 때마다 늘린다. 그 전에 출발한 /me 응답이 옛 이름으로 덮어쓰지 않게 한다. */
    private var renameGeneration = 0
    private var mediaJob: Job? = null
    private var overviewJob: Job? = null
    private var media: List<MediaItem> = emptyList()
    /** 권한 화면을 거쳐 온 경우, 허용 후 이어서 할 일. */
    private var afterPermission = AfterPermission.Selective
    private val folderPrefs = FolderPrefs(app)

    var state by mutableStateOf(initialState())
        private set

    /** 전송 진행 상황. 전송은 백그라운드 서비스가 하고, 화면은 지켜보기만 한다. */
    var transfer by mutableStateOf(BackupController.progress.value)
        private set

    /** 이번 실행에서 알림 권한을 이미 물어봤는지(한 번만 묻는다). */
    var askedNotifications = false

    /** 백그라운드 전송이 진행 중인지(사진 목록을 불러오는 중 포함). */
    var transferRunning by mutableStateOf(BackupController.running.value)
        private set

    /** 업데이트 설치 진행 상태(받는 중, 확인 창 대기, 실패). */
    var installState by mutableStateOf<InstallState>(AppUpdater.state.value)
        private set

    init {
        viewModelScope.launch { BackupController.progress.collect { transfer = it } }
        viewModelScope.launch { BackupController.running.collect { transferRunning = it } }
        viewModelScope.launch { AppUpdater.state.collect { installState = it } }
        // 지난번에 받아 둔 업데이트 파일(설치가 끝났거나 받다 만 것)을 지운다. 앱 전용 임시 폴더만 정리한다.
        if (AppUpdater.state.value == InstallState.Idle) AppUpdater.cleanup(app)
        AppUpdater.clearUpdatedNotice(app)
        if (state.screen == ScreenKind.Connect) search() else checkStatus()
    }

    private fun initialState(): UiState {
        val pairing = store.load()
        val permissions = Permissions.check(getApplication())
        return when {
            pairing == null -> UiState(screen = ScreenKind.Connect, permissions = permissions)
            // 앱을 닫았다 열어도 진행 중이거나 막 끝난 백업 화면으로 돌아온다.
            BackupController.running.value || BackupController.progress.value != null ->
                UiState(screen = ScreenKind.Transfer, pairing = pairing, permissions = permissions)
            else -> UiState(screen = ScreenKind.Home, pairing = pairing, permissions = permissions)
        }
    }

    // ---------- PC 연결 ----------

    fun search() {
        if (searchJob?.isActive == true) return
        state = state.copy(searching = true, connectError = null)
        searchJob = viewModelScope.launch {
            val found = Discovery.find(getApplication())
            state = state.copy(searching = false, searchDone = true, found = found)
        }
    }

    fun onManualHostChange(value: String) {
        state = state.copy(manualHost = value.trim(), connectError = null)
    }

    fun connectManual() {
        val (host, port) = parseHost(state.manualHost) ?: run {
            state = state.copy(connectError = "주소 형식이 올바르지 않습니다. 예: 192.168.0.10")
            return
        }
        state = state.copy(checkingManual = true, connectError = null)
        viewModelScope.launch {
            state = when (val r = PcClient.info(host, port)) {
                is ApiResult.Ok -> openRegister(Target(host, port, r.value.name)).copy(checkingManual = false)
                is ApiResult.Fail -> state.copy(
                    checkingManual = false,
                    connectError = "이 주소에서 PC 프로그램을 찾지 못했습니다. PC 프로그램이 켜져 있는지, " +
                        "휴대폰과 PC가 같은 공유기에 연결되어 있는지 확인하세요.",
                )
            }
        }
    }

    fun selectFound(pc: FoundPc) {
        state = openRegister(Target(pc.host, pc.port, pc.name))
    }

    private fun openRegister(target: Target) = state.copy(
        screen = ScreenKind.Register,
        target = target,
        pin = "",
        deviceName = state.deviceName.ifEmpty { defaultDeviceName() },
        registerError = null,
    )

    // ---------- 기기 등록 ----------

    fun onPinChange(value: String) {
        state = state.copy(pin = value.filter { it.isDigit() }.take(6), registerError = null)
    }

    fun onDeviceNameChange(value: String) {
        state = state.copy(deviceName = value.take(30), registerError = null)
    }

    fun backToConnect() {
        state = state.copy(screen = ScreenKind.Connect, registerError = null)
    }

    fun register() {
        val target = state.target ?: return
        val name = state.deviceName.trim()
        if (state.pin.length != 6 || name.isEmpty()) return

        state = state.copy(registering = true, registerError = null)
        viewModelScope.launch {
            when (val r = PcClient.pair(target.host, target.port, state.pin, name)) {
                is ApiResult.Ok -> {
                    val v = r.value
                    val pairing = Pairing(
                        serverId = v.serverId,
                        serverName = v.serverName,
                        host = target.host,
                        port = target.port,
                        fingerprint = v.fingerprint,
                        deviceId = v.deviceId,
                        deviceName = v.deviceName,
                        token = v.token,
                    )
                    store.save(pairing)
                    state = UiState(
                        screen = ScreenKind.Home, pairing = pairing, status = HomeStatus.Connected,
                        permissions = Permissions.check(getApplication()),
                    )
                }
                is ApiResult.Fail -> state = state.copy(
                    registering = false,
                    pin = if (r.error is ApiError.Server && r.error.code in pinResetCodes) "" else state.pin,
                    registerError = registerMessage(r.error),
                )
            }
        }
    }

    private val pinResetCodes = setOf("wrong_pin", "pin_expired", "too_many_attempts", "pairing_closed")

    private fun registerMessage(error: ApiError) = when (error) {
        is ApiError.Server -> error.message
        ApiError.CertificateChanged -> "PC의 보안 인증서를 확인하지 못했습니다. 다시 시도해 주세요."
        is ApiError.Network -> "PC에 연결하지 못했습니다. PC 프로그램이 켜져 있는지 확인하세요."
    }

    // ---------- 메인 ----------

    fun checkStatus() {
        val pairing = state.pairing ?: return
        if (statusJob?.isActive == true) return
        state = state.copy(status = HomeStatus.Checking)
        val generation = renameGeneration
        statusJob = viewModelScope.launch {
            var result = PcClient.me(pairing)

            // PC 주소가 바뀌었을 수 있다(공유기가 새 주소를 준 경우). 같은 PC를 검색으로 다시 찾는다.
            if (result is ApiResult.Fail && result.error is ApiError.Network) {
                val again = Discovery.find(getApplication()).firstOrNull { it.serverId == pairing.serverId }
                if (again != null && (again.host != pairing.host || again.port != pairing.port)) {
                    val retry = PcClient.me(pairing, again.host, again.port)
                    if (retry is ApiResult.Ok) {
                        val moved = pairing.copy(host = again.host, port = again.port)
                        store.save(moved)
                        state = state.copy(pairing = moved)
                    }
                    result = retry
                }
            }

            // PC에서 이름을 바꿨으면 이 휴대폰의 기록도 맞춘다.
            val latest = state.pairing
            if (result is ApiResult.Ok && latest != null && generation == renameGeneration &&
                result.value.deviceName != latest.deviceName
            ) {
                val renamed = latest.copy(deviceName = result.value.deviceName)
                store.save(renamed)
                state = state.copy(pairing = renamed)
            }

            val error = (result as? ApiResult.Fail)?.error
            state = state.copy(
                status = when (error) {
                    null -> HomeStatus.Connected
                    ApiError.CertificateChanged -> HomeStatus.CertificateChanged
                    is ApiError.Server -> when {
                        error.code == "protocol_mismatch" -> HomeStatus.VersionMismatch
                        error.status == 401 -> HomeStatus.Unregistered
                        else -> HomeStatus.Unreachable
                    }
                    is ApiError.Network -> HomeStatus.Unreachable
                },
                statusMessage = (error as? ApiError.Server)?.takeIf { it.code == "protocol_mismatch" }?.message,
            )
            if (state.status == HomeStatus.Connected) refreshOverview()
        }
    }

    /**
     * 메인 화면의 백업 현황을 새로 계산한다. PC에 파일 키만 보내 묻는다(파일을 읽지 않음).
     * 백업 중이거나 사진 권한이 없으면 하지 않는다.
     */
    fun refreshOverview() {
        val pairing = state.pairing ?: return
        if (transferRunning || overviewJob?.isActive == true) return
        if (!Permissions.check(getApplication()).photos) return
        state = state.copy(overviewLoading = true)
        overviewJob = viewModelScope.launch {
            val r = BackupOverviewLoader.load(getApplication(), pairing, folderPrefs.excluded())
            state = state.copy(
                overviewLoading = false,
                overview = (r as? ApiResult.Ok)?.value ?: state.overview,
            )
        }
    }

    /** 이 휴대폰에 저장한 PC 연결 정보만 지운다. PC의 파일과 기록은 건드리지 않는다. */
    fun forgetPc() {
        statusJob?.cancel()
        store.clear()
        state = UiState(
            screen = ScreenKind.Connect,
            deviceName = state.pairing?.deviceName.orEmpty(),
            permissions = state.permissions,
        )
        search()
    }

    // ---------- 권한 ----------

    /** 화면에 돌아올 때마다(설정 화면에서 돌아온 경우 포함) 권한을 다시 확인한다. */
    fun refreshPermissions() {
        val p = Permissions.check(getApplication())
        state = state.copy(permissions = p)
        if (state.screen == ScreenKind.Permission && p.allGranted) {
            when (afterPermission) {
                AfterPermission.Full -> startFullBackup()
                AfterPermission.Folders -> openFolders()
                AfterPermission.Selective -> openSelect()
            }
        }
        if ((state.screen == ScreenKind.Select || state.screen == ScreenKind.Folders) && !p.allGranted) {
            state = state.copy(screen = ScreenKind.Permission)
        }
    }

    // ---------- 선택 백업 ----------

    fun startSelectiveBackup() {
        afterPermission = AfterPermission.Selective
        val p = Permissions.check(getApplication())
        state = state.copy(permissions = p)
        if (p.allGranted) openSelect() else state = state.copy(screen = ScreenKind.Permission)
    }

    /** 휴대폰의 모든 사진·동영상 중 PC에 없는 것만 보낸다. PC에서 지운 파일은 보내지 않는다. */
    fun startFullBackup() {
        afterPermission = AfterPermission.Full
        val pairing = state.pairing ?: return
        val p = Permissions.check(getApplication())
        state = state.copy(permissions = p)
        if (!p.allGranted) {
            state = state.copy(screen = ScreenKind.Permission)
            return
        }
        // 이미 백업 중이면 그 진행 화면을 보여 준다.
        if (transferRunning) {
            state = state.copy(screen = ScreenKind.Transfer, fullReady = false)
            return
        }
        // 바로 보내지 않고 준비 화면을 먼저 보여 준다. 보내기는 confirmFullBackup()에서 시작한다.
        BackupController.clear()
        state = state.copy(screen = ScreenKind.Transfer, fullReady = true, excludedFolders = folderPrefs.excluded())
    }

    /** 준비 화면에서 "전체 백업하기"를 눌렀을 때 실제로 보내기 시작한다. */
    fun confirmFullBackup() {
        val pairing = state.pairing ?: return
        if (!Permissions.check(getApplication()).allGranted) {
            afterPermission = AfterPermission.Full
            state = state.copy(screen = ScreenKind.Permission, fullReady = false)
            return
        }
        BackupController.start(
            getApplication(),
            BackupRequest(pairing, BackupMode.Full, items = null, excludedFolders = folderPrefs.excluded()),
        )
        state = state.copy(screen = ScreenKind.Transfer, fullReady = false)
    }

    // ---------- 폴더 설정 ----------

    /** 휴대폰에서 찾은 폴더를 보여 주고, 전체 백업에 넣을지 고르게 한다. */
    fun openFolders() {
        afterPermission = AfterPermission.Folders
        val p = Permissions.check(getApplication())
        state = state.copy(permissions = p)
        if (!p.allGranted) {
            state = state.copy(screen = ScreenKind.Permission)
            return
        }
        state = state.copy(screen = ScreenKind.Folders, mediaLoading = true, excludedFolders = folderPrefs.excluded())
        mediaJob?.cancel()
        mediaJob = viewModelScope.launch {
            val all = MediaRepository.loadAll(getApplication())
            val folders = all.groupBy { it.bucketId }.map { (id, list) ->
                FolderInfo(
                    id = id,
                    name = list.first().bucketName.ifEmpty { "(이름 없는 폴더)" },
                    path = list.first().folderPath,
                    count = list.size,
                    cover = list.maxBy { it.takenAt },
                )
            }.sortedWith(compareByDescending<FolderInfo> { it.count }.thenBy { it.name })
            // 휴대폰에서 폴더 이름을 바꾸거나 지워 없어진 폴더는 제외 목록에서도 뺀다(남겨 두면 안내 숫자가 틀린다).
            val present = folders.map { it.id }.toSet()
            val excluded = folderPrefs.excluded()
            val cleaned = excluded intersect present
            if (cleaned.size != excluded.size) folderPrefs.setExcluded(cleaned)
            state = state.copy(mediaLoading = false, folders = folders, excludedFolders = cleaned)
        }
    }

    fun toggleFolder(id: Long) {
        val ex = state.excludedFolders
        val next = if (id in ex) ex - id else ex + id
        folderPrefs.setExcluded(next)
        state = state.copy(excludedFolders = next)
    }

    fun setAllFolders(include: Boolean) {
        val next = if (include) emptySet() else state.folders.map { it.id }.toSet()
        folderPrefs.setExcluded(next)
        state = state.copy(excludedFolders = next)
    }

    /** 메인 화면 안내용: 전체 백업에서 뺀 폴더 수. */
    fun excludedFolderCount() = folderPrefs.excluded().size

    // ---------- 설정 ----------

    fun openSettings() {
        state = state.copy(
            screen = ScreenKind.Settings,
            settingsName = state.pairing?.deviceName.orEmpty(),
            settingsMessage = null,
            settingsError = null,
        )
    }

    fun onSettingsNameChange(value: String) {
        state = state.copy(settingsName = value.take(30), settingsMessage = null, settingsError = null)
    }

    /** 기기 이름을 바꾼다. PC의 기기 폴더 이름도 바뀐다. 백업 중에는 바꿀 수 없다. */
    fun renameDevice() {
        val pairing = state.pairing ?: return
        val name = state.settingsName.trim()
        if (name.isEmpty() || name == pairing.deviceName || state.settingsBusy) return
        if (transferRunning) {
            state = state.copy(settingsError = "백업하는 동안에는 이름을 바꿀 수 없습니다. 백업이 끝난 뒤 다시 시도해 주세요.")
            return
        }
        state = state.copy(settingsBusy = true, settingsMessage = null, settingsError = null)
        renameGeneration++
        viewModelScope.launch {
            state = when (val r = PcClient.rename(pairing, name)) {
                is ApiResult.Ok -> {
                    renameGeneration++
                    val updated = (state.pairing ?: pairing).copy(deviceName = r.value)
                    store.save(updated)
                    state.copy(
                        settingsBusy = false, pairing = updated, settingsName = r.value,
                        settingsMessage = "이름을 '${r.value}'(으)로 바꿨습니다. PC 저장 위치의 기기 폴더 이름도 함께 바뀝니다.",
                    )
                }
                is ApiResult.Fail -> state.copy(settingsBusy = false, settingsError = registerMessage(r.error))
            }
        }
    }

    /**
     * PC 연결 해제: PC에서 이 휴대폰의 등록을 해제하고, 이 휴대폰의 연결 정보를 지운다.
     * PC에 백업된 파일과 기록은 그대로 남는다. PC에 연결할 수 없으면 이 휴대폰 정보만 지울지 한 번 더 묻는다.
     */
    fun unpairPc() {
        val pairing = state.pairing ?: return
        if (state.settingsBusy) return
        if (transferRunning) {
            state = state.copy(settingsError = "백업하는 동안에는 연결을 해제할 수 없습니다. 먼저 백업을 멈춰 주세요.")
            return
        }
        state = state.copy(settingsBusy = true, settingsMessage = null, settingsError = null)
        viewModelScope.launch {
            val r = PcClient.unpair(pairing)
            val done = r is ApiResult.Ok ||
                (r is ApiResult.Fail && r.error is ApiError.Server && (r.error as ApiError.Server).status == 401) // 이미 해제됨
            if (done) forgetPc()
            else state = state.copy(settingsBusy = false, unpairLocalPrompt = true)
        }
    }

    /** PC에 연결하지 못했을 때: PC 쪽 등록은 그대로 두고 이 휴대폰의 연결 정보만 지운다. */
    fun forgetPcLocalOnly() {
        state = state.copy(unpairLocalPrompt = false)
        forgetPc()
    }

    fun dismissUnpairPrompt() {
        state = state.copy(unpairLocalPrompt = false)
    }

    private fun openSelect() {
        state = state.copy(screen = ScreenKind.Select, selected = emptySet(), mediaLoading = true)
        mediaJob?.cancel()
        mediaJob = viewModelScope.launch {
            media = MediaRepository.loadAll(getApplication())
            state = state.copy(mediaLoading = false, sections = groupByMonth(media))
        }
    }

    fun toggle(id: Long) {
        val sel = state.selected
        state = state.copy(selected = if (id in sel) sel - id else sel + id)
    }

    /** 한 달 전체를 고르거나, 이미 전부 골라져 있으면 모두 뺀다. */
    fun toggleMonth(section: MonthSection) {
        val ids = section.items.map { it.id }
        val sel = state.selected
        state = state.copy(selected = if (sel.containsAll(ids)) sel - ids.toSet() else sel + ids)
    }

    fun clearSelection() {
        state = state.copy(selected = emptySet())
    }

    fun backToHome() {
        mediaJob?.cancel()
        state = state.copy(
            screen = ScreenKind.Home, selected = emptySet(), sections = emptyList(), mediaLoading = false,
            folders = emptyList(),
            fullReady = false,
        )
        media = emptyList()
        BackupController.clear()
        checkStatus()
    }

    fun startTransfer() {
        val pairing = state.pairing ?: return
        val chosen = media.filter { it.id in state.selected }
        if (chosen.isEmpty()) return
        BackupController.start(getApplication(), BackupRequest(pairing, BackupMode.Selective, chosen))
        state = state.copy(screen = ScreenKind.Transfer)
    }

    fun cancelTransfer() {
        BackupController.stop(getApplication())
    }

    // ---------- 앱 업데이트 ----------

    /** "최신 정보 가져오기": 이때만 GitHub에 접속한다. */
    fun checkUpdate() {
        if (state.updateChecking) return
        AppUpdater.dismiss()
        state = state.copy(updateChecking = true, updateError = null)
        viewModelScope.launch {
            val r = AppUpdater.latest()
            state = state.copy(
                updateChecking = false,
                updateInfo = r.getOrNull() ?: state.updateInfo,
                updateError = r.exceptionOrNull()?.message,
            )
        }
    }

    /** "업데이트": 새 버전 APK를 받아 설치 창을 띄운다. 백업 중에는 하지 않는다(설치하면 앱이 다시 시작된다). */
    fun startUpdate() {
        val apk = state.updateInfo?.takeIf { it.isNewer }?.apk ?: return
        if (transferRunning) {
            state = state.copy(updateError = "백업하는 동안에는 업데이트할 수 없습니다. 백업이 끝난 뒤 다시 눌러 주세요.")
            return
        }
        state = state.copy(updateError = null)
        viewModelScope.launch { AppUpdater.downloadAndInstall(getApplication(), apk) }
    }

    fun canInstallUpdates(): Boolean = AppUpdater.canInstall(getApplication())

    private fun groupByMonth(items: List<MediaItem>): List<MonthSection> {
        val zone = ZoneId.systemDefault()
        return items
            .groupBy { Instant.ofEpochMilli(it.takenAt).atZone(zone).let { d -> d.year * 100 + d.monthValue } }
            .map { (ym, list) -> MonthSection(ym.toString(), "${ym / 100}년 ${ym % 100}월", list) }
    }

    private fun defaultDeviceName(): String {
        val resolver = getApplication<Application>().contentResolver
        val name = Settings.Global.getString(resolver, Settings.Global.DEVICE_NAME)?.trim()
        return (if (name.isNullOrEmpty()) Build.MODEL else name).take(30)
    }

    companion object {
        /** "192.168.0.10", "192.168.0.10:47821", "https://192.168.0.10" 형태를 받는다. */
        fun parseHost(input: String): Pair<String, Int>? {
            var s = input.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
            if (s.isEmpty() || s.any { it.isWhitespace() }) return null
            var port = Protocol.HTTPS_PORT
            val colon = s.lastIndexOf(':')
            if (colon > 0 && s.count { it == ':' } == 1) {
                port = s.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                s = s.substring(0, colon)
            }
            return s to port
        }
    }
}
