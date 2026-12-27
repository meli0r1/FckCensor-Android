package ru.fcensor.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshablePage(onRefresh: suspend () -> Unit, content: @Composable BoxScope.() -> Unit) {
    val scope = rememberCoroutineScope()
    val latestRefresh by rememberUpdatedState(onRefresh)
    var refreshing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    PullToRefreshBox(isRefreshing = refreshing, onRefresh = {
        if (!refreshing) {
            refreshing = true
            scope.launch {
                try { error = false; latestRefresh() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error = true }
                finally { refreshing = false }
            }
        }
    }, modifier = Modifier.fillMaxSize()) {
        content()
        if (error) Text("Не удалось обновить. Потяни вниз, чтобы повторить.", Modifier.align(Alignment.TopCenter).padding(12.dp), color = Accent, fontSize = 12.sp)
    }
}

@Composable
internal fun RefreshNotice(message: String, modifier: Modifier = Modifier, onRetry: () -> Unit) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f), color = Muted, fontSize = 12.sp)
        Spacer(Modifier.width(6.dp))
        TextButton(onClick = onRetry) { Text("Повторить", fontSize = 12.sp) }
    }
}
