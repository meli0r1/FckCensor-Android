package ru.fcensor.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import ru.fcensor.android.data.*
import ru.fcensor.android.model.TrackVersionChoice
import ru.fcensor.android.model.YandexTrack

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun TrackDownloadButton(state: AppState, track: YandexTrack, modifier: Modifier = Modifier,
                                 choice: TrackVersionChoice = state.choiceFor(track.id), onStart: (() -> Unit)? = null) {
    val presentation = state.downloadPresentation(track, choice)
    val phase = presentation.phase
    val entry = presentation.entry
    var menu by remember(track.id, choice) { mutableStateOf(false) }
    val start = { onStart?.invoke() ?: state.downloadOffline(track, choice) }
    val action: () -> Unit = {
        when (phase) {
            DownloadUiPhase.PAUSED -> if (entry != null) state.resumeDownload(entry) else start()
            DownloadUiPhase.ERROR -> if (entry != null) state.retryDownload(entry) else start()
            DownloadUiPhase.DOWNLOADING, DownloadUiPhase.WAITING -> if (entry != null) state.pauseDownload(entry)
            DownloadUiPhase.IDLE -> start()
            else -> Unit
        }
    }
    val enabled = phase !in setOf(DownloadUiPhase.SAVING, DownloadUiPhase.COMPLETE, DownloadUiPhase.PREPARING)
    Box(modifier) {
        Box(Modifier.size(44.dp).combinedClickable(enabled = enabled, role = Role.Button, onClick = action,
            onLongClick = { if (entry != null) menu = true }).semantics {
            contentDescription = downloadActionLabel(phase) + ": " + track.title
            stateDescription = downloadProgressLabel(phase, presentation.fraction)
        }, contentAlignment = Alignment.Center) { DownloadRing(phase, presentation.fraction) }
        DropdownMenu(menu, onDismissRequest = { menu = false }) {
            if (entry != null) {
                if (phase in setOf(DownloadUiPhase.PAUSED, DownloadUiPhase.ERROR)) DropdownMenuItem(text = { Text("Продолжить загрузку") }, onClick = { menu = false; if (phase == DownloadUiPhase.ERROR) state.retryDownload(entry) else state.resumeDownload(entry) })
                else if (phase != DownloadUiPhase.COMPLETE && phase != DownloadUiPhase.SAVING) DropdownMenuItem(text = { Text("Приостановить") }, onClick = { menu = false; state.pauseDownload(entry) })
                if (phase != DownloadUiPhase.COMPLETE) DropdownMenuItem(text = { Text("Отменить загрузку", color = Accent) }, onClick = {
                    menu = false; state.removeOfflineDownloads(listOf(entry), OfflineCleanupScope.UNFINISHED)
                })
            }
        }
    }
}

@Composable
internal fun BatchDownloadButton(state: AppState, tracks: List<YandexTrack>, modifier: Modifier = Modifier, title: String = "Скачать") {
    val aggregate = state.downloadAggregate(tracks)
    val phases = tracks.distinctBy(YandexTrack::id).map { state.downloadPresentation(it).phase }
    val phase = aggregateDownloadPhase(phases, aggregate.saved, aggregate.total)
    val active = phase in setOf(DownloadUiPhase.PREPARING, DownloadUiPhase.DOWNLOADING, DownloadUiPhase.SAVING, DownloadUiPhase.WAITING)
    OutlinedButton(onClick = {
        // Freeze the list and each requested version before starting the first transfer.
        tracks.toList().distinctBy(YandexTrack::id).map { it to state.choiceFor(it.id) }.forEach { (track, choice) -> state.downloadOffline(track, choice) }
    }, enabled = aggregate.total > 0 && !active && phase != DownloadUiPhase.COMPLETE, modifier = modifier,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        DownloadRing(phase, aggregate.fraction)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(if (phase == DownloadUiPhase.IDLE) title else downloadProgressLabel(phase, null), fontSize = 13.sp)
            if (aggregate.total > 1 && (aggregate.saved > 0 || phase != DownloadUiPhase.IDLE)) Text("Сохранено ${aggregate.saved} из ${aggregate.total}", color = Muted, fontSize = 10.sp)
        }
    }
}

@Composable
private fun DownloadRing(phase: DownloadUiPhase, rawFraction: Float?) {
    val reduced = LocalReducedMotion.current
    val foreground = rememberDownloadForeground()
    val view = LocalView.current
    var visible by remember { mutableStateOf(false) }
    val fraction = rawFraction?.takeIf(Float::isFinite)?.coerceIn(0f, 1f)
    val unknown = fraction == null && phase in setOf(DownloadUiPhase.PREPARING, DownloadUiPhase.DOWNLOADING, DownloadUiPhase.SAVING)
    Box(Modifier.size(30.dp).onGloballyPositioned {
        val bounds = it.boundsInWindow()
        visible = bounds.height > 0 && bounds.width > 0 && bounds.bottom > 0 && bounds.top < view.height
    }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(2.dp)) {
            drawCircle(Color.White.copy(alpha = .18f), style = Stroke(2.dp.toPx()))
            if (fraction != null) drawArc(Accent, -90f, fraction * 360f, false, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
            else if (unknown && (reduced || !foreground || !visible)) drawArc(Accent, -90f, 90f, false, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
        }
        if (unknown && !reduced && foreground && visible) CircularProgressIndicator(Modifier.fillMaxSize().padding(2.dp), color = Accent, strokeWidth = 2.5.dp)
        val icon = when (phase) {
            DownloadUiPhase.COMPLETE -> Icons.Default.Check
            DownloadUiPhase.ERROR -> Icons.Default.Refresh
            DownloadUiPhase.PAUSED -> Icons.Default.PlayArrow
            DownloadUiPhase.WAITING -> Icons.Default.Schedule
            DownloadUiPhase.SAVING -> Icons.Default.MoreHoriz
            else -> Icons.Default.ArrowDownward
        }
        Icon(icon, null, Modifier.size(15.dp), tint = if (phase == DownloadUiPhase.IDLE) Muted else Accent)
    }
}

@Composable
private fun rememberDownloadForeground(): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var active by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> active = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    return active
}

internal fun aggregateDownloadPhase(phases: List<DownloadUiPhase>, saved: Int, total: Int): DownloadUiPhase = when {
    total > 0 && saved >= total -> DownloadUiPhase.COMPLETE
    DownloadUiPhase.SAVING in phases -> DownloadUiPhase.SAVING
    DownloadUiPhase.DOWNLOADING in phases -> DownloadUiPhase.DOWNLOADING
    DownloadUiPhase.PREPARING in phases -> DownloadUiPhase.PREPARING
    DownloadUiPhase.WAITING in phases -> DownloadUiPhase.WAITING
    DownloadUiPhase.PAUSED in phases -> DownloadUiPhase.PAUSED
    DownloadUiPhase.ERROR in phases -> DownloadUiPhase.ERROR
    else -> DownloadUiPhase.IDLE
}

private fun downloadActionLabel(phase: DownloadUiPhase) = when (phase) {
    DownloadUiPhase.IDLE -> "Скачать"
    DownloadUiPhase.COMPLETE -> "Скачано"
    DownloadUiPhase.PAUSED -> "Продолжить загрузку"
    DownloadUiPhase.ERROR -> "Повторить загрузку"
    DownloadUiPhase.DOWNLOADING, DownloadUiPhase.WAITING -> "Приостановить загрузку"
    else -> "Загрузка"
}

private fun downloadProgressLabel(phase: DownloadUiPhase, fraction: Float?) = when (phase) {
    DownloadUiPhase.IDLE -> "Не скачано"
    DownloadUiPhase.PREPARING -> "Подготовка…"
    DownloadUiPhase.WAITING -> "Ожидает загрузки"
    DownloadUiPhase.PAUSED -> "Приостановлено"
    DownloadUiPhase.DOWNLOADING -> fraction?.let { "Скачивается ${(it.coerceIn(0f, 1f) * 100).toInt()}%" } ?: "Скачивается…"
    DownloadUiPhase.SAVING -> "Сохраняется…"
    DownloadUiPhase.COMPLETE -> "Скачано"
    DownloadUiPhase.ERROR -> "Повторить загрузку"
}
