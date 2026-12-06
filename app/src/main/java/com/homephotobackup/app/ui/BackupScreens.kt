package com.homephotobackup.app.ui

import android.Manifest
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homephotobackup.app.backup.BackupPhase
import com.homephotobackup.app.backup.BackupService
import com.homephotobackup.app.data.MediaItem
import com.homephotobackup.app.net.BackupMode
import com.homephotobackup.app.data.Permissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------- 권한 안내 ----------

@Composable
internal fun PermissionScreen(s: UiState, vm: AppViewModel) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.refreshPermissions()
    }
    val p = s.permissions

    Title("권한 허용", onBack = vm::backToHome)
    Muted("사진을 PC로 백업하려면 아래 두 권한이 모두 필요합니다. 이 앱은 사진을 읽기만 하며, 휴대폰의 사진을 지우거나 바꾸지 않습니다.")

    PermissionCard(
        title = "사진 및 동영상",
        granted = p.photos,
        statusText = when {
            p.photos -> "모두 허용됨"
            p.photosPartial -> "일부만 허용됨 — 이 상태로는 백업할 수 없습니다"
            else -> "허용 안 됨"
        },
        body = "휴대폰의 사진과 동영상을 읽어 PC로 보내는 데 필요합니다. 반드시 '모두 허용'을 선택해 주세요. " +
            "'일부만 허용'은 고른 사진만 보이므로 백업할 수 없습니다.",
    )
    PermissionCard(
        title = "사진 위치 정보",
        granted = p.mediaLocation,
        statusText = if (p.mediaLocation) "허용됨" else "허용 안 됨",
        body = "사진에 기록된 촬영 장소를 지우지 않고 원본 그대로 PC에 보내는 데 필요합니다. " +
            "휴대폰의 현재 위치는 사용하지 않습니다.",
    )

    if (p.photosPartial) {
        // '일부만 허용' 상태에서 다시 요청하면 사진 추가 선택 창만 뜨므로 설정 화면으로 보낸다.
        Button(onClick = { Permissions.openAppSettings(context) }, modifier = Modifier.fillMaxWidth()) {
            Text("설정 화면에서 '모두 허용'으로 바꾸기")
        }
    } else {
        Button(onClick = { launcher.launch(Permissions.requestList) }, modifier = Modifier.fillMaxWidth()) {
            Text("권한 허용하기")
        }
        OutlinedButton(onClick = { Permissions.openAppSettings(context) }, modifier = Modifier.fillMaxWidth()) {
            Text("설정 화면에서 허용하기")
        }
    }
    Muted(
        "권한 창이 뜨지 않으면 설정 화면에서 바꿔 주세요.\n" +
            "설정 화면 › 권한 › 사진 및 동영상 › '허용' (Android 14 이상은 '모두 허용')\n" +
            "사진 위치 정보는 사진 권한을 허용한 뒤 '권한 허용하기'를 누르면 함께 허용됩니다."
    )
}

@Composable
private fun PermissionCard(title: String, granted: Boolean, statusText: String, body: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    statusText,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (granted) Palette.Ok else MaterialTheme.colorScheme.error,
                )
            }
            Muted(body)
        }
    }
}

// ---------- 사진 고르기 ----------

@Composable
internal fun SelectScreen(s: UiState, vm: AppViewModel, modifier: Modifier) {
    Column(modifier) {
        Box(Modifier.padding(horizontal = 22.dp, vertical = 8.dp)) {
            Title("선택 백업", onBack = vm::backToHome) {
                TextButton(onClick = vm::clearSelection, enabled = s.selected.isNotEmpty()) { Text("선택 해제") }
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                s.mediaLoading -> Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("사진을 불러오는 중입니다…")
                }
                s.sections.isEmpty() -> Text(
                    "휴대폰에 사진이나 동영상이 없습니다.",
                    modifier = Modifier.align(Alignment.Center),
                )
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(96.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    s.sections.forEach { section ->
                        item(key = "h" + section.key, span = { GridItemSpan(maxLineSpan) }) {
                            val all = section.items.all { it.id in s.selected }
                            Row(
                                Modifier.fillMaxWidth().padding(start = 8.dp, top = 12.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "${section.label} · ${section.items.size}개",
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { vm.toggleMonth(section) }) {
                                    Text(if (all) "이 달 해제" else "이 달 전체 선택")
                                }
                            }
                        }
                        items(section.items, key = { it.id }) { item ->
                            MediaCell(item, selected = item.id in s.selected) { vm.toggle(item.id) }
                        }
                    }
                }
            }
        }

        Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (s.selected.isEmpty()) "백업할 사진을 눌러 고르세요" else "${s.selected.size}개 선택됨",
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = vm::startTransfer, enabled = s.selected.isNotEmpty()) { Text("PC로 백업") }
            }
        }
    }
}

@Composable
private fun MediaCell(item: MediaItem, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .aspectRatio(1f)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
    ) {
        val bitmap = rememberThumbnail(item)
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                alpha = if (selected) 0.6f else 1f,
            )
        }
        if (item.isVideo) {
            Text(
                formatDuration(item.durationMs),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp)
                    .background(Color(0x99000000))
                    .padding(horizontal = 4.dp),
            )
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .size(22.dp)
                .background(if (selected) MaterialTheme.colorScheme.primary else Color(0x44000000), CircleShape)
                .border(1.5.dp, Color.White, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Text("✓", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium)
        }
    }
}

private fun formatDuration(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val sec = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** 미리보기 그림 보관. 메모리를 너무 많이 쓰지 않도록 바이트 수로 제한한다(약 32MB). */
private object ThumbnailCache {
    val cache = object : LruCache<Long, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: ImageBitmap) = value.width * value.height * 4
    }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val dispatcher = Dispatchers.IO.limitedParallelism(4)
}

/** 미리보기 그림. 화면 밖으로 나가면 불러오기를 멈춘다. */
@Composable
internal fun rememberThumbnail(item: MediaItem): ImageBitmap? {
    val context = LocalContext.current
    val bitmap by produceState(ThumbnailCache.cache.get(item.id), item.id) {
        if (value != null) return@produceState
        value = withContext(ThumbnailCache.dispatcher) {
            val signal = CancellationSignal()
            // loadThumbnail은 막히는 호출이라, 옆에서 지켜보다가 취소되면 신호를 보낸다.
            val watcher = launch {
                try {
                    awaitCancellation()
                } finally {
                    signal.cancel()
                }
            }
            try {
                runCatching {
                    context.contentResolver.loadThumbnail(item.uri, Size(256, 256), signal).asImageBitmap()
                }.getOrNull()
            } finally {
                watcher.cancel()
            }
        }?.also { ThumbnailCache.cache.put(item.id, it) }
    }
    return bitmap
}

// ---------- 전송 ----------

@Composable
internal fun TransferScreen(vm: AppViewModel) {
    if (vm.state.fullReady && !vm.transferRunning && vm.transfer == null) {
        FullBackupReady(vm)
        return
    }
    val p = vm.transfer
    var confirmStop by remember { mutableStateOf(false) }
    val running = vm.transferRunning && p?.running != false

    // 진행 상황을 알림으로 보여 주려면 알림 권한이 필요하다(선택). 거절해도 전송은 계속된다.
    val context = LocalContext.current
    val notifyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(running) {
        if (running && !vm.askedNotifications && !BackupService.notificationsAllowed(context)) {
            vm.askedNotifications = true
            notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    // 전송 중에 뒤로 가기를 누르면 앱 화면만 닫히고 전송은 계속된다.
    BackHandler(enabled = !running) { vm.backToHome() }

    val full = p?.mode == BackupMode.Full || (p == null)
    Title(
        when {
            running -> if (full) "전체 백업 중" else "선택 백업 중"
            p?.stopMessage != null -> "백업을 멈췄습니다"
            else -> "백업 완료"
        }
    )

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                p == null -> {
                    Text("사진 목록을 불러오는 중…", style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                !running && p.phase != BackupPhase.Uploading -> {
                    Text("보내기 전에 멈췄습니다", style = MaterialTheme.typography.titleMedium)
                    if (p.toHash > 0) Text("새 파일 확인 ${p.hashed} / ${p.toHash}개", style = MaterialTheme.typography.bodyLarge)
                }
                p.phase == BackupPhase.Checking -> {
                    Text("1/3 PC에 이미 있는지 확인 중", style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Muted("PC가 지금까지 쓴 모든 저장 위치를 살펴봅니다. 처음에는 오래 걸릴 수 있습니다.")
                }
                p.phase == BackupPhase.Hashing -> {
                    Text("2/3 새 파일 내용 확인 중", style = MaterialTheme.typography.titleMedium)
                    Text("${p.hashed} / ${p.toHash}개", style = MaterialTheme.typography.titleLarge)
                    LinearProgressIndicator(
                        progress = { if (p.toHash == 0) 1f else p.hashed.toFloat() / p.toHash },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (running) Muted("PC가 처음 보는 파일만 읽습니다. 처음 백업할 때는 오래 걸리고, 다음부터는 새로 찍었거나 바뀐 파일만 읽습니다.")
                }
                else -> {
                    if (running) Text("3/3 PC로 보내는 중", style = MaterialTheme.typography.titleMedium)
                    if (!running && p.toUpload == 0 && p.stopMessage == null) {
                        Text("새로 보낼 파일이 없습니다", style = MaterialTheme.typography.titleLarge)
                    } else {
                        Text("${p.uploaded} / ${p.toUpload}개 보냄", style = MaterialTheme.typography.titleLarge)
                    }
                    LinearProgressIndicator(
                        progress = { if (p.toUpload == 0) 1f else p.uploaded.toFloat() / p.toUpload },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (running && p.currentName != null) {
                        Spacer(Modifier.size(4.dp))
                        Text(p.currentName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        LinearProgressIndicator(
                            progress = { if (p.currentSize <= 0) 0f else (p.currentSent.toFloat() / p.currentSize).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Muted("${formatBytes(p.currentSent)} / ${formatBytes(p.currentSize)}")
                    }
                }
            }
        }
    }

    if (p != null) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CountRow(if (p.mode == BackupMode.Full) "휴대폰의 사진·동영상" else "휴대폰에서 고른 파일", p.total)
                CountRow("새로 저장", p.saved)
                CountRow("이미 PC에 있어 건너뜀", p.skipped)
                if (p.mode == BackupMode.Full) CountRow("PC에서 지운 파일이라 건너뜀", p.skippedDeleted)
                if (p.sameOnPhone > 0) CountRow("휴대폰 안의 같은 파일(하나만 보냄)", p.sameOnPhone)
                CountRow("실패", p.failed.size)
            }
        }

        p.stopMessage?.let { ErrorText(it) }

        if (p.failed.isNotEmpty()) {
            Text("실패한 파일", style = MaterialTheme.typography.titleMedium)
            p.failed.take(MAX_LIST).forEach { f ->
                Column {
                    Text(f.name, style = MaterialTheme.typography.bodyMedium)
                    Muted(f.reason)
                }
                HorizontalDivider()
            }
            if (p.failed.size > MAX_LIST) Muted("외 ${p.failed.size - MAX_LIST}개")
        }

        if (!running && p.skippedFiles.isNotEmpty()) {
            Text("이미 PC에 있는 파일", style = MaterialTheme.typography.titleMedium)
            p.skippedFiles.take(MAX_LIST).forEach { f ->
                Column {
                    Text(f.name, style = MaterialTheme.typography.bodyMedium)
                    f.where?.let {
                        Muted(if (f.reachable) "PC 위치: $it" else "PC 위치: $it (지금 찾을 수 없음: 드라이브 분리 또는 폴더 이름 변경)")
                    }
                }
                HorizontalDivider()
            }
            if (p.skippedFiles.size > MAX_LIST) Muted("외 ${p.skippedFiles.size - MAX_LIST}개")
        }
    }

    if (running) {
        OutlinedButton(onClick = { confirmStop = true }, modifier = Modifier.fillMaxWidth()) { Text("멈추기") }
        Muted("화면을 끄거나 다른 앱을 써도 계속 보냅니다. 진행 상황은 알림에서도 볼 수 있습니다.")
    } else {
        Button(onClick = vm::backToHome, modifier = Modifier.fillMaxWidth()) { Text("확인") }
    }

    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("백업 멈추기") },
            text = { Text("이미 저장된 파일은 그대로 남습니다. 보내던 파일은 다음에 백업할 때 다시 보냅니다(큰 파일은 받은 데부터 이어서).") },
            confirmButton = {
                TextButton(onClick = { confirmStop = false; vm.cancelTransfer() }) { Text("멈추기") }
            },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("계속 보내기") } },
        )
    }
}

/** 전체 백업 준비: 무엇을 보낼지 보여 주고, "전체 백업하기"를 눌러야 보내기 시작한다. */
@Composable
private fun FullBackupReady(vm: AppViewModel) {
    val s = vm.state
    val o = s.overview
    BackHandler { vm.backToHome() }

    Title("전체 백업", onBack = vm::backToHome)

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (o != null) {
                Text(
                    if (o.pending == 0) "새로 보낼 파일이 없어 보입니다" else "약 ${o.pending}개를 보냅니다",
                    style = MaterialTheme.typography.titleLarge,
                )
                LinearProgressIndicator(progress = { o.ratio }, modifier = Modifier.fillMaxWidth())
            } else {
                Text("PC에 없는 사진·동영상만 보냅니다", style = MaterialTheme.typography.titleMedium)
            }
            Muted("휴대폰의 사진·동영상 중 PC에 없는 것만 보냅니다. PC에서 지운 파일은 다시 보내지 않습니다.")
        }
    }

    if (o != null) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CountRow("휴대폰의 사진·동영상", o.total)
                CountRow("이미 PC에 있음", o.backedUp)
                CountRow("PC에서 지운 파일(보내지 않음)", o.deleted)
                CountRow("보낼 파일(예상)", o.pending)
            }
        }
    }
    if (s.excludedFolders.isNotEmpty()) Muted("백업할 폴더에서 뺀 폴더 ${s.excludedFolders.size}개는 보내지 않습니다.")

    Button(onClick = vm::confirmFullBackup, modifier = Modifier.fillMaxWidth()) { Text("전체 백업하기") }
    OutlinedButton(onClick = vm::backToHome, modifier = Modifier.fillMaxWidth()) { Text("돌아가기") }
}

/** 결과 목록은 너무 길어지지 않게 앞부분만 보여 준다. */
private const val MAX_LIST = 50

@Composable
private fun CountRow(label: String, count: Int) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1f))
        Text("${count}개", fontWeight = FontWeight.SemiBold)
    }
}

private fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> "%.1f GB".format(b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
    b >= 1L shl 10 -> "%.0f KB".format(b / (1L shl 10).toDouble())
    else -> "$b B"
}

// ---------- 폴더 설정 ----------

/**
 * 휴대폰에서 찾은 폴더를 2열 카드(대표 사진·이름·개수)로 보여 주고, 눌러서 전체 백업에 넣거나 뺀다(기본값: 전부 포함).
 * 2차 3번 디자인의 Folder 화면 배치를 따른다.
 */
@Composable
internal fun FolderScreen(s: UiState, vm: AppViewModel, modifier: Modifier) {
    Column(modifier) {
        Box(Modifier.padding(horizontal = 22.dp, vertical = 8.dp)) {
            Title("백업할 폴더", onBack = vm::backToHome)
        }
        val ready = !s.mediaLoading && s.folders.isNotEmpty()
        val includedCount = s.folders.count { it.id !in s.excludedFolders }
        if (ready) {
            // 위쪽 둥근 두 칸 버튼(2차 3번의 My Drive / Shared Drive 자리)
            Row(
                Modifier
                    .padding(horizontal = 22.dp, vertical = 6.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White)
                    .padding(4.dp),
            ) {
                Segment("모두 포함", includedCount == s.folders.size, Modifier.weight(1f)) { vm.setAllFolders(true) }
                Segment("모두 제외", includedCount == 0, Modifier.weight(1f)) { vm.setAllFolders(false) }
            }
            val files = s.folders.filter { it.id !in s.excludedFolders }.sumOf { it.count }
            Row(Modifier.padding(horizontal = 24.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("폴더 ${s.folders.size}개 중 ${includedCount}개 포함", style = MaterialTheme.typography.titleSmall, color = Palette.Ink, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("백업 대상 ${files}개", style = MaterialTheme.typography.labelMedium, color = Palette.InkMuted)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                s.mediaLoading -> Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("폴더를 찾는 중입니다…")
                }
                s.folders.isEmpty() -> Text("휴대폰에 사진이나 동영상이 없습니다.", modifier = Modifier.align(Alignment.Center))
                else -> LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 4.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    items(s.folders, key = { it.id }) { f ->
                        FolderCard(f, included = f.id !in s.excludedFolders) { vm.toggleFolder(f.id) }
                    }
                    item(span = { GridItemSpan(2) }) {
                        Text(
                            "카드를 눌러 전체 백업에 넣거나 뺄 수 있습니다. 새로 생기는 폴더는 자동으로 포함됩니다. 선택 백업은 이 설정과 관계없이 모든 폴더에서 고를 수 있습니다.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.InkMuted,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Segment(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) Palette.Teal else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
            color = if (selected) Color.White else Palette.InkMuted,
        )
    }
}

/** 폴더 카드: 위는 대표 사진(빠진 폴더는 흐리게), 오른쪽 위 포함 표시, 아래는 이름과 개수. */
@Composable
private fun FolderCard(f: FolderInfo, included: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(role = androidx.compose.ui.semantics.Role.Checkbox, onClickLabel = if (included) "전체 백업에서 빼기" else "전체 백업에 넣기", onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1.1f)
                .clip(RoundedCornerShape(18.dp))
                .background(Palette.TealSoft),
        ) {
            val thumb = rememberThumbnail(f.cover)
            if (thumb != null) {
                Image(
                    thumb, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().alpha(if (included) 1f else 0.3f),
                )
            } else {
                Icon(AppIcons.Folder, contentDescription = null, tint = Palette.Teal, modifier = Modifier.size(40.dp).align(Alignment.Center))
            }
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (included) Palette.Teal else Color.White.copy(alpha = 0.9f))
                    .border(1.5.dp, if (included) Color.White else Palette.InkMuted, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (included) Icon(AppIcons.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
        Spacer(Modifier.size(8.dp))
        Text(
            f.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
            color = if (included) Palette.Ink else Palette.InkMuted,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 4.dp),
        )
        Text(
            "${f.count}개 · ${if (included) "포함" else "뺌"}",
            style = MaterialTheme.typography.labelSmall,
            color = if (included) Palette.InkMuted else Palette.Bad,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}
