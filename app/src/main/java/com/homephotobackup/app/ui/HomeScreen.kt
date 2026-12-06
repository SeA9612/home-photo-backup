package com.homephotobackup.app.ui

import android.app.Activity
import android.os.CancellationSignal
import android.util.Size
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.homephotobackup.app.BuildConfig
import com.homephotobackup.app.backup.ItemState
import com.homephotobackup.app.backup.Overview
import com.homephotobackup.app.data.MediaRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val White = Color.White
private val WhiteSoft = Color.White.copy(alpha = 0.85f)

/**
 * 메인 화면(2차 3번 디자인). 위에서부터
 * 가운데 제목 막대 → 청록색 백업 현황 카드 → 색 타일 4개(전체·사진·동영상·보낼 파일) → 최근 사진,
 * 맨 아래에 탭 막대(가운데 둥근 버튼 = 전체 백업).
 */
@Composable
internal fun HomeScreen(s: UiState, vm: AppViewModel) {
    val pairing = s.pairing ?: return
    val connected = s.status == HomeStatus.Connected
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .padding(start = 22.dp, end = 22.dp, top = 8.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            HomeTopBar(s, vm)
            GaugeCard(s, pairing.serverName, pairing.deviceName, connected, vm)
            KindTiles(s.overview)
            s.overview?.let { if (it.recent.isNotEmpty()) RecentSection(it, connected, vm) }
        }
        BottomBar(connected, vm, Modifier.align(Alignment.BottomCenter))
    }
}

// ---------- 제목 막대 ----------

@Composable
private fun HomeTopBar(s: UiState, vm: AppViewModel) {
    val statusColor = when (s.status) {
        HomeStatus.Checking -> Palette.InkMuted
        HomeStatus.Connected -> Palette.Teal
        else -> Palette.Bad
    }
    TopBarRow(
        title = "사진 백업",
        left = { RoundIcon(AppIcons.Computer, "PC 연결 상태", tint = statusColor, onClick = null) },
        right = {
            RoundIcon(
                AppIcons.Refresh, "연결과 백업 현황 다시 확인",
                onClick = if (s.status != HomeStatus.Checking) vm::checkStatus else null,
            )
        },
    )
}

/** 가운데 제목, 양옆에 둥근 아이콘 버튼 자리(2차 3번의 Home·Overview 머리글). */
@Composable
internal fun TopBarRow(
    title: String,
    left: (@Composable () -> Unit)? = null,
    right: (@Composable () -> Unit)? = null,
) {
    Box(Modifier.fillMaxWidth().height(48.dp)) {
        Box(Modifier.align(Alignment.CenterStart)) { left?.invoke() }
        Text(
            title, style = MaterialTheme.typography.titleLarge, color = Palette.Ink,
            fontWeight = FontWeight.ExtraBold, modifier = Modifier.align(Alignment.Center),
        )
        Box(Modifier.align(Alignment.CenterEnd)) { right?.invoke() }
    }
}

/** 흰 둥근 사각형 안의 아이콘. onClick이 없으면 표시만 한다. */
@Composable
internal fun RoundIcon(icon: ImageVector, description: String, tint: Color = Palette.Ink, onClick: (() -> Unit)?) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .size(44.dp)
            .shadow(4.dp, shape, ambientColor = Palette.Shadow, spotColor = Palette.Shadow)
            .clip(shape)
            .background(White)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = description, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(20.dp))
    }
}

// ---------- 백업 현황(청록색 카드) ----------

@Composable
private fun GaugeCard(s: UiState, serverName: String, deviceName: String, connected: Boolean, vm: AppViewModel) {
    val o = s.overview
    val shape = RoundedCornerShape(22.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .shadow(12.dp, shape, ambientColor = Palette.Teal, spotColor = Palette.Teal)
            .clip(shape)
            .background(Palette.Teal),
    ) {
        // 2차 3번처럼 비스듬한 옅은 면을 겹친다.
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            drawPath(
                Path().apply { moveTo(w * 0.42f, 0f); lineTo(w, 0f); lineTo(w, h * 0.55f); close() },
                Color.White.copy(alpha = 0.10f),
            )
            drawPath(
                Path().apply { moveTo(0f, 0f); lineTo(w * 0.30f, 0f); lineTo(0f, h * 0.75f); close() },
                Color.White.copy(alpha = 0.08f),
            )
            drawPath(
                Path().apply { moveTo(w * 0.55f, h); lineTo(w, h * 0.35f); lineTo(w, h); close() },
                Color.Black.copy(alpha = 0.05f),
            )
        }
        Row(Modifier.padding(horizontal = 24.dp, vertical = 26.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) {
                Gauge(o?.ratio ?: 0f, Modifier.fillMaxSize())
                when {
                    o != null -> Text("${(o.ratio * 100).toInt()}%", style = MaterialTheme.typography.titleLarge, color = White, fontWeight = FontWeight.ExtraBold)
                    s.overviewLoading -> CircularProgressIndicator(Modifier.size(26.dp), color = White, strokeWidth = 2.dp)
                    else -> Text("–", style = MaterialTheme.typography.titleLarge, color = WhiteSoft)
                }
            }
            Spacer(Modifier.width(22.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("백업 현황", style = MaterialTheme.typography.titleMedium, color = White, fontWeight = FontWeight.ExtraBold)
                val sub = when {
                    s.status == HomeStatus.VersionMismatch -> s.statusMessage ?: "설정에서 업데이트해 주세요"
                    o != null -> "PC에 ${number(o.backedUp)}개 · 보낼 파일 ${number(o.pending)}개"
                    !s.permissions.photos -> "사진 권한을 허용하면 보여 드립니다"
                    !connected -> "PC에 연결되면 보여 드립니다"
                    else -> "확인하는 중…"
                }
                Text(sub, style = MaterialTheme.typography.bodySmall, color = WhiteSoft)
                val status = when (s.status) {
                    HomeStatus.Checking -> "연결 확인 중…"
                    HomeStatus.Connected -> "$serverName 연결됨 · $deviceName"
                    HomeStatus.Unreachable -> "PC에 연결할 수 없습니다"
                    HomeStatus.Unregistered -> "PC에서 등록이 해제되었습니다"
                    HomeStatus.CertificateChanged -> "PC 보안 인증서가 바뀌었습니다"
                    HomeStatus.VersionMismatch -> "앱과 PC 프로그램의 버전이 맞지 않습니다"
                }
                Text(status, style = MaterialTheme.typography.labelSmall, color = WhiteSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (o != null && o.deleted > 0) {
                    Text("PC에서 지운 파일 ${number(o.deleted)}개는 보내지 않음", style = MaterialTheme.typography.labelSmall, color = WhiteSoft)
                }
                if (s.status == HomeStatus.Unregistered || s.status == HomeStatus.CertificateChanged) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "다시 등록", color = Palette.Teal, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(White)
                            .clickable(onClick = vm::forgetPc)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Gauge(ratio: Float, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = 12.dp.toPx()
        val inset = stroke / 2
        val arcSize = androidx.compose.ui.geometry.Size(size.width - stroke, size.height - stroke)
        drawArc(Color.White.copy(alpha = 0.25f), -90f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
        if (ratio > 0f) {
            drawArc(
                Color.White, -90f, 360f * ratio.coerceIn(0f, 1f), false, Offset(inset, inset), arcSize,
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
    }
}

// ---------- 색 타일: 전체·사진·동영상·보낼 파일 ----------

@Composable
private fun KindTiles(o: Overview?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Tile("전체", o?.let { "${number(it.backedUp)}/${number(it.total - it.deleted)}" }, AppIcons.GridView, Palette.Blue)
        Tile("사진", o?.let { "${number(it.photosBackedUp)}/${number(it.photos)}" }, AppIcons.Image, Palette.Sky)
        Tile("동영상", o?.let { "${number(it.videosBackedUp)}/${number(it.videos)}" }, AppIcons.Videocam, Palette.Orange)
        Tile("보낼 파일", o?.let { "${number(it.pending)}개" }, AppIcons.CloudUpload, Palette.Pink)
    }
}

@Composable
private fun Tile(label: String, value: String?, icon: ImageVector, color: Color) {
    Column(Modifier.width(72.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(54.dp)
                .shadow(8.dp, RoundedCornerShape(16.dp), ambientColor = color, spotColor = color)
                .clip(RoundedCornerShape(16.dp))
                .background(color),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = White, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = Palette.Ink, maxLines = 1)
        Text(value ?: "–", style = MaterialTheme.typography.labelSmall, color = Palette.InkMuted, maxLines = 1)
    }
}

// ---------- 최근 사진 ----------

@Composable
private fun RecentSection(o: Overview, connected: Boolean, vm: AppViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("최근 사진", style = MaterialTheme.typography.titleMedium, color = Palette.Ink, fontWeight = FontWeight.ExtraBold, modifier = Modifier.weight(1f))
            if (connected) {
                Text(
                    "골라서 백업 ›", style = MaterialTheme.typography.labelLarge, color = Palette.Teal, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = vm::startSelectiveBackup).padding(4.dp),
                )
            }
        }
        o.recent.forEach { r ->
            AppCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    val thumb = rememberThumbnail(r.item)
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(Palette.Line)) {
                        if (thumb != null) Image(thumb, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.item.name, style = MaterialTheme.typography.titleSmall, color = Palette.Ink, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(2.dp))
                        Text(date(r.item.takenAt), style = MaterialTheme.typography.labelSmall, color = Palette.InkMuted)
                    }
                    val (label, color) = when (r.state) {
                        ItemState.BackedUp -> "백업됨" to Palette.Ok
                        ItemState.Pending -> "보낼 예정" to Palette.Orange
                        ItemState.Deleted -> "PC에서 지움" to Palette.InkMuted
                    }
                    Text(label, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

// ---------- 아래 탭 막대 ----------

@Composable
private fun BottomBar(connected: Boolean, vm: AppViewModel, modifier: Modifier) {
    val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .shadow(16.dp, shape, ambientColor = Palette.Shadow, spotColor = Palette.Shadow)
                .clip(shape)
                .background(White)
                .navigationBarsPadding()
                .height(72.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceAround,
        ) {
            TabIcon(AppIcons.Home, "홈", selected = true, enabled = true) { }
            TabIcon(AppIcons.Folder, "백업할 폴더", selected = false, enabled = true, onClick = vm::openFolders)
            // 가운데 둥근 버튼 자리
            Spacer(Modifier.width(64.dp))
            TabIcon(AppIcons.PhotoLibrary, "선택 백업", selected = false, enabled = connected, onClick = vm::startSelectiveBackup)
            TabIcon(AppIcons.Settings, "설정", selected = false, enabled = true, onClick = vm::openSettings)
        }
        // 가운데 청록색 둥근 버튼: 전체 백업
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .offset(y = (-22).dp)
                .size(60.dp)
                .shadow(10.dp, CircleShape, ambientColor = Palette.Teal, spotColor = Palette.Teal)
                .clip(CircleShape)
                .background(if (connected) Palette.Teal else Palette.InkMuted)
                .clickable(enabled = connected, role = Role.Button, onClickLabel = "전체 백업", onClick = vm::startFullBackup),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AppIcons.CloudUpload, contentDescription = "전체 백업", tint = White, modifier = Modifier.size(28.dp))
        }
    }
}

@Composable
private fun TabIcon(icon: ImageVector, label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .width(64.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, role = Role.Tab, onClickLabel = label, onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val color = if (selected) Palette.Teal else Palette.InkMuted
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(3.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}

// ---------- 카드 ----------

/** 흰 카드. 옅은 그림자로 바탕에서 살짝 떠 보인다. */
@Composable
internal fun AppCard(
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(24.dp),
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier
            .shadow(5.dp, shape, ambientColor = Palette.Shadow, spotColor = Palette.Shadow)
            .clip(shape)
            .background(Color.White),
        content = content,
    )
}

// ---------- 도우미 ----------

/** 밝은 바탕이므로 상태 표시줄·내비게이션 아이콘을 늘 어두운 색으로. */
@Composable
internal fun DarkSystemBarIcons() {
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (view.context as? Activity)?.window
        window?.let {
            val c = WindowCompat.getInsetsController(it, view)
            c.isAppearanceLightStatusBars = true
            c.isAppearanceLightNavigationBars = true
        }
        onDispose { }
    }
}

private fun number(n: Int) = NumberFormat.getIntegerInstance().format(n)

private val dateFormat = DateTimeFormatter.ofPattern("yyyy.MM.dd")
private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")

private fun date(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(dateFormat)
private fun time(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(timeFormat)
