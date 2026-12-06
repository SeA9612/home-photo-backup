package com.homephotobackup.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.homephotobackup.app.update.AppUpdater
import com.homephotobackup.app.update.InstallState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.platform.LocalContext
import android.provider.Settings
import android.net.Uri
import android.content.Intent
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.homephotobackup.app.BuildConfig

@Composable
fun AppScreen(vm: AppViewModel) {
    val s = vm.state
    BackHandler(enabled = s.screen == ScreenKind.Register) { vm.backToConnect() }
    BackHandler(
        enabled = s.screen == ScreenKind.Permission || s.screen == ScreenKind.Select ||
            s.screen == ScreenKind.Folders || s.screen == ScreenKind.Settings,
    ) { vm.backToHome() }

    // 설정 화면에서 돌아오면 권한을 다시 확인한다.
    LifecycleResumeEffect(Unit) {
        vm.refreshPermissions()
        onPauseOrDispose { }
    }

    DarkSystemBarIcons()
    Scaffold(containerColor = Palette.Page, contentColor = Palette.Ink) { padding ->
        if (s.screen == ScreenKind.Home) {
            // 메인 화면은 카드 여러 장으로 직접 배치한다.
            HomeScreen(s, vm)
            return@Scaffold
        }
        val page = Modifier
            .padding(padding)
            .fillMaxSize()
        if (s.screen == ScreenKind.Select) {
            // 사진 격자는 자체적으로 스크롤하므로 바깥 스크롤을 쓰지 않는다.
            SelectScreen(s, vm, page)
            return@Scaffold
        }
        if (s.screen == ScreenKind.Folders) {
            FolderScreen(s, vm, page)
            return@Scaffold
        }
        Column(
            modifier = page
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (s.screen) {
                ScreenKind.Connect -> ConnectScreen(s, vm)
                ScreenKind.Register -> RegisterScreen(s, vm)
                ScreenKind.Home -> Unit
                ScreenKind.Permission -> PermissionScreen(s, vm)
                ScreenKind.Transfer -> TransferScreen(vm)
                ScreenKind.Settings -> SettingsScreen(s, vm)
                ScreenKind.Select, ScreenKind.Folders -> Unit
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** 화면 머리글: 가운데 제목, 왼쪽에 뒤로 버튼(있을 때). */
@Composable
internal fun Title(text: String, onBack: (() -> Unit)? = null, right: (@Composable () -> Unit)? = null) {
    TopBarRow(
        title = text,
        left = onBack?.let { back -> { RoundIcon(AppIcons.ArrowBack, "뒤로", onClick = back) } },
        right = right,
    )
}

@Composable
internal fun Muted(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun ErrorText(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
}

// ---------- PC 연결 ----------

@Composable
private fun ConnectScreen(s: UiState, vm: AppViewModel) {
    Title("PC 연결")
    Muted("PC에서 사진 백업 프로그램을 켜 두세요. 휴대폰과 PC는 같은 공유기에 연결되어 있어야 합니다.")

    Text("찾은 PC", style = MaterialTheme.typography.titleMedium)
    when {
        s.searching -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text("PC를 찾는 중입니다…")
        }
        s.found.isEmpty() && s.searchDone ->
            Muted("PC를 찾지 못했습니다. 아래에 PC 주소를 직접 입력하세요.")
    }
    s.found.forEach { pc ->
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !s.searching) { vm.selectFound(pc) },
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(pc.name, style = MaterialTheme.typography.titleMedium)
                Muted(pc.host)
            }
        }
    }
    OutlinedButton(onClick = vm::search, enabled = !s.searching) { Text("다시 찾기") }

    HorizontalDivider(Modifier.padding(vertical = 8.dp))

    Text("주소 직접 입력", style = MaterialTheme.typography.titleMedium)
    Muted("PC 프로그램 화면의 '이 PC의 주소'를 입력하세요.")
    OutlinedTextField(
        value = s.manualHost,
        onValueChange = vm::onManualHostChange,
        label = { Text("PC 주소 (예: 192.168.0.10)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { vm.connectManual() }),
        modifier = Modifier.fillMaxWidth(),
    )
    s.connectError?.let { ErrorText(it) }
    Button(
        onClick = vm::connectManual,
        enabled = !s.checkingManual && s.manualHost.isNotBlank(),
    ) {
        if (s.checkingManual) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
            Spacer(Modifier.width(8.dp))
        }
        Text("연결")
    }
}

// ---------- 기기 등록 ----------

@Composable
private fun RegisterScreen(s: UiState, vm: AppViewModel) {
    val target = s.target ?: return
    Title("기기 등록", onBack = if (s.registering) null else vm::backToConnect)
    Text("${target.name ?: "PC"} (${target.host})", style = MaterialTheme.typography.titleMedium)
    Muted("PC 프로그램에서 '기기 추가'를 누르면 6자리 숫자가 표시됩니다. 그 숫자를 입력하세요.")

    OutlinedTextField(
        value = s.pin,
        onValueChange = vm::onPinChange,
        label = { Text("PIN (6자리)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = s.deviceName,
        onValueChange = vm::onDeviceNameChange,
        label = { Text("기기 이름") },
        supportingText = { Text("PC에 이 이름으로 폴더가 만들어집니다. 예: 아빠 폰") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { vm.register() }),
        modifier = Modifier.fillMaxWidth(),
    )
    s.registerError?.let { ErrorText(it) }

    Button(
        onClick = vm::register,
        enabled = !s.registering && s.pin.length == 6 && s.deviceName.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (s.registering) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
            Spacer(Modifier.width(8.dp))
        }
        Text("등록")
    }
}

// ---------- 설정 ----------

@Composable
private fun SettingsScreen(s: UiState, vm: AppViewModel) {
    val pairing = s.pairing ?: return
    var confirmUnpair by remember { mutableStateOf(false) }

    Title("설정", onBack = vm::backToHome)

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("기기 이름", style = MaterialTheme.typography.titleMedium)
            Muted("PC에서 이 휴대폰의 사진이 저장되는 폴더 이름입니다. 바꾸면 PC의 지금 저장 위치에 있는 폴더 이름도 함께 바뀝니다.")
            OutlinedTextField(
                value = s.settingsName,
                onValueChange = vm::onSettingsNameChange,
                singleLine = true,
                enabled = !s.settingsBusy,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = vm::renameDevice,
                enabled = !s.settingsBusy && s.settingsName.trim().isNotEmpty() && s.settingsName.trim() != pairing.deviceName,
            ) { Text("이름 바꾸기") }
            s.settingsMessage?.let { Text(it, color = Palette.Ok) }
            s.settingsError?.let { ErrorText(it) }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("연결된 PC", style = MaterialTheme.typography.titleMedium)
            Text(pairing.serverName)
            Muted(pairing.host)
            OutlinedButton(onClick = { confirmUnpair = true }, enabled = !s.settingsBusy) { Text("PC 연결 해제") }
            Muted("다른 PC에 연결하거나 이 휴대폰의 백업을 그만둘 때 씁니다. PC에 백업된 파일은 그대로 남습니다.")
        }
    }

    UpdateCard(s, vm)

    if (confirmUnpair) {
        AlertDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text("PC 연결 해제") },
            text = {
                Text(
                    "PC에서 이 휴대폰의 등록을 해제하고, 이 휴대폰에 저장된 연결 정보를 지웁니다.\n\n" +
                        "PC에 백업된 파일과 기록은 그대로 남습니다. 다시 백업하려면 PC에서 '기기 추가'를 눌러 다시 등록해야 합니다. " +
                        "같은 이름으로 다시 등록하면 예전 기록을 이어 씁니다."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmUnpair = false; vm.unpairPc() }) { Text("연결 해제") }
            },
            dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text("취소") } },
        )
    }

    if (s.unpairLocalPrompt) {
        AlertDialog(
            onDismissRequest = vm::dismissUnpairPrompt,
            title = { Text("PC에 연결할 수 없습니다") },
            text = {
                Text(
                    "PC에 연결하지 못해 PC 쪽 등록은 해제하지 못했습니다.\n\n" +
                        "이 휴대폰의 연결 정보만 지울까요? 나중에 같은 이름으로 다시 등록하려면 " +
                        "PC 프로그램의 기기 목록에서 '등록 해제'를 먼저 눌러야 합니다."
                )
            },
            confirmButton = { TextButton(onClick = vm::forgetPcLocalOnly) { Text("이 휴대폰 정보만 지우기") } },
            dismissButton = { TextButton(onClick = vm::dismissUnpairPrompt) { Text("취소") } },
        )
    }
}

// ---------- 앱 업데이트 ----------

/** 설정 화면의 업데이트 칸. "최신 정보 가져오기"를 누를 때만 GitHub에 접속하고, 새 버전이 있을 때만 "업데이트"가 켜진다. */
@Composable
private fun UpdateCard(s: UiState, vm: AppViewModel) {
    val context = LocalContext.current
    val info = s.updateInfo
    val install = vm.installState
    // 설정 화면에서 "출처를 알 수 없는 앱 설치"를 허용하고 돌아오면 다시 확인한다.
    var canInstall by remember { mutableStateOf(vm.canInstallUpdates()) }
    LifecycleResumeEffect(Unit) {
        canInstall = vm.canInstallUpdates()
        onPauseOrDispose { }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("앱 업데이트", style = MaterialTheme.typography.titleMedium)
            Text("현재 버전 ${BuildConfig.VERSION_NAME}")
            when {
                s.updateChecking -> Muted("최신 정보를 가져오는 중…")
                info == null -> Muted("'최신 정보 가져오기'를 누르면 GitHub에서 새 버전이 있는지 확인합니다.")
                !info.isNewer -> Text("최신 버전입니다. (GitHub 최신 ${info.version})", color = Palette.Ok)
                info.apk == null -> ErrorText("새 버전 ${info.version}이 있지만 앱 파일이 아직 올라오지 않았습니다.")
                else -> {
                    Text("새 버전 ${info.version}이 있습니다.", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    if (info.notes.isNotBlank()) ReleaseNotesView(info.notes)
                }
            }
            when (install) {
                is InstallState.Downloading -> {
                    LinearProgressIndicator(
                        progress = { if (install.total <= 0) 0f else (install.received.toFloat() / install.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Muted("받는 중… ${install.received / (1024 * 1024)} / ${install.total / (1024 * 1024)} MB")
                }
                InstallState.Confirming -> {
                    Muted(
                        "휴대폰의 설치 확인 창에서 '업데이트'를 눌러 주세요. 설치가 끝나면 앱이 닫히고 " +
                            if (AppUpdater.canNotify(context)) "알림에 '열기' 버튼이 나옵니다." else "홈 화면으로 돌아갑니다. 사진 백업 앱을 다시 열어 주세요."
                    )
                    // 앱이 뒤에 있는 동안 확인 창이 막혔거나, 창을 닫고 돌아왔을 때 다시 연다.
                    OutlinedButton(onClick = { AppUpdater.reopenConfirm(context) }) { Text("설치 확인 창 다시 열기") }
                }
                is InstallState.Failed -> ErrorText(install.message)
                InstallState.Idle -> Unit
            }
            s.updateError?.let { ErrorText(it) }

            val newer = info?.isNewer == true && info.apk != null
            if (newer && !canInstall) {
                Muted("업데이트하려면 이 앱이 앱을 설치할 수 있도록 한 번 허용해야 합니다. (설정 › 출처를 알 수 없는 앱 설치 › 사진 백업 › 허용)")
                Button(
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                        )
                    },
                ) { Text("설치 허용하러 가기") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = vm::checkUpdate,
                    enabled = !s.updateChecking && install !is InstallState.Downloading,
                ) { Text("최신 정보 가져오기") }
                Button(
                    onClick = vm::startUpdate,
                    enabled = newer && canInstall && install !is InstallState.Downloading,
                ) { Text("업데이트") }
            }
            Muted("업데이트해도 휴대폰의 사진과 PC 연결 정보는 그대로 남습니다.")
        }
    }
}

