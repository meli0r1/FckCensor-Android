package ru.fcensor.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.fcensor.android.FckCensorApplication
import ru.fcensor.android.data.*
import ru.fcensor.android.model.YandexTrack
import ru.fcensor.android.player.dsp.EQResponse
import java.util.Locale
import kotlin.math.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EqualizerEditorSheet(track: YandexTrack? = null, onDismiss: () -> Unit) {
    val store = FckCensorApplication.instance.equalizer
    val settings by store.state.collectAsState()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var trackMode by remember(track?.id) { mutableStateOf(track != null) }
    var selectedId by remember(track?.id) { mutableStateOf<String?>(null) }
    val profile = track?.let { settings.tracks[it.id] } ?: EQTrackProfile()
    val selected = profile.bands.firstOrNull { it.id == selectedId } ?: profile.bands.firstOrNull()
    fun updateProfile(update: (EQTrackProfile) -> EQTrackProfile) {
        track?.id?.let { store.setProfile(it, update(store.profileFor(it))) }
    }
    fun updateBand(id: String, update: (EQBand) -> EQBand) = updateProfile { current ->
        current.copy(bands = current.bands.map { if (it.id == id) update(it) else it })
    }
    fun addBand(frequency: Double = 1000.0, gain: Double = 0.0) {
        if (profile.bands.size >= 8) return
        val band = EQBand(frequency = frequency, gain = gain)
        selectedId = band.id
        updateProfile { it.copy(enabled = true, bands = it.bands + band) }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet, containerColor = Screen) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.95f).imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Эквалайзер", Modifier.weight(1f), fontSize = 23.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = onDismiss) { Text("Готово") }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                track?.let {
                    Text(it.title, fontWeight = FontWeight.SemiBold, maxLines = 2)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!trackMode, onClick = { trackMode = false }, label = { Text("Общий") })
                        FilterChip(trackMode, onClick = { trackMode = true }, label = { Text("Этот трек") })
                    }
                }
                if (!trackMode) {
                    EqToggle("Общий эквалайзер", settings.globalEnabled, store::setGlobalEnabled)
                    Text("Действует на все песни. Изменения слышны во время воспроизведения.", color = Muted, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        EQPreset.entries.forEach { preset ->
                            OutlinedButton(onClick = { store.applyPreset(preset) }, modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp)) {
                                Text(preset.title, fontSize = 12.sp, maxLines = 1)
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(horizontal = 5.dp, vertical = 14.dp)) {
                        EqualizerSettings.frequencies.forEachIndexed { index, frequency ->
                            EqFader(frequency, settings.globalGains.getOrElse(index) { 0.0 }, Modifier.weight(1f)) { store.setGlobalGain(index, it) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("−12 дБ … +12 дБ", Modifier.weight(1f), color = Muted, fontSize = 12.sp)
                        TextButton(onClick = { EqualizerSettings.frequencies.indices.forEach { store.setGlobalGain(it, 0.0) } }) { Text("Сбросить") }
                    }
                    Text("При усилении частот плеер оставляет запас громкости, чтобы уменьшить перегрузку звука.", color = Muted, fontSize = 12.sp)
                } else {
                    EqToggle("Настройки этого трека", profile.enabled) { enabled -> updateProfile { it.copy(enabled = enabled) } }
                    Text("Добавляются к общему эквалайзеру. Оригинал и версия без цензуры используют один профиль этой песни.", color = Muted, fontSize = 13.sp)
                    ParametricGraph(profile.bands, profile.enabled, selected?.id, onSelect = { selectedId = it },
                        onEdit = { id, frequency, gain -> updateBand(id) { it.copy(frequency = frequency, gain = if (it.type.usesGain) gain else 0.0) } },
                        onAdd = { frequency, gain -> addBand(frequency, gain) })
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("${profile.bands.size} из 8 полос", Modifier.weight(1f), color = Muted, fontSize = 12.sp)
                        OutlinedButton(enabled = profile.bands.size < 8, onClick = { addBand() }) { Icon(Icons.Default.Add, null); Text("Полоса") }
                    }
                    Text("Перетаскивай точки: по горизонтали — частота, по вертикали — усиление. Двойное касание добавляет полосу.", color = Muted, fontSize = 12.sp)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        profile.bands.forEachIndexed { index, band ->
                            FilterChip(selected?.id == band.id, onClick = { selectedId = band.id }, label = { Text("${index + 1}") }, modifier = Modifier.semantics { contentDescription = "Полоса ${index + 1}, ${frequencyLabel(band.frequency)}" })
                        }
                    }
                    selected?.let { band ->
                        EqBandControls(band, onChange = { updated -> updateBand(band.id) { updated } }, onRemove = {
                            updateProfile { it.copy(bands = it.bands.filterNot { candidate -> candidate.id == band.id }) }
                            selectedId = null
                        })
                    }
                    TextButton(onClick = { track?.id?.let(store::resetProfile); selectedId = null }, enabled = profile.enabled || profile.bands.isNotEmpty()) { Text("Сбросить настройки этой песни") }
                }
                Spacer(Modifier.height(20.dp))
            }
        }
    }
}

@Composable
private fun EqFader(frequency: Double, gain: Double, modifier: Modifier, onGain: (Double) -> Unit) {
    val latestGain by rememberUpdatedState(gain)
    val latestUpdate by rememberUpdatedState(onGain)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(String.format(Locale.ROOT, "%+.1f", gain), color = Muted, fontSize = 11.sp)
        Canvas(Modifier.fillMaxWidth().height(180.dp).semantics {
            contentDescription = "${frequencyLabel(frequency)}, усиление"
            stateDescription = "${String.format(Locale.ROOT, "%.1f", gain)} децибел"
            progressBarRangeInfo = ProgressBarRangeInfo(gain.toFloat(), -12f..12f)
            setProgress { latestUpdate(it.toDouble().coerceIn(-12.0, 12.0)); true }
        }.pointerInput(frequency) {
            var draft = 0.0
            detectVerticalDragGestures(onDragStart = { draft = latestGain }, onVerticalDrag = { change, amount ->
                change.consume(); draft = (draft - amount / size.height * 24).coerceIn(-12.0, 12.0); latestUpdate(draft)
            })
        }) {
            val top = 14.dp.toPx(); val bottom = size.height - top
            val y = top + ((12 - gain) / 24).toFloat() * (bottom - top)
            drawLine(Color.White.copy(alpha = .14f), Offset(size.width / 2, top), Offset(size.width / 2, bottom), 3.dp.toPx())
            drawLine(Accent, Offset(size.width / 2, size.height / 2), Offset(size.width / 2, y), 3.dp.toPx())
            drawCircle(Color.White, 7.dp.toPx(), Offset(size.width / 2, y))
        }
        Text(frequencyLabel(frequency), fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun EqBandControls(band: EQBand, onChange: (EQBand) -> Unit, onRemove: () -> Unit) {
    var typeMenu by remember { mutableStateOf(false) }
    var frequencyText by remember(band.id) { mutableStateOf(band.frequency.roundToInt().toString()) }
    var frequencyFocused by remember(band.id) { mutableStateOf(false) }
    LaunchedEffect(band.id, band.frequency, frequencyFocused) {
        if (!frequencyFocused) frequencyText = if (band.frequency % 1.0 == 0.0) band.frequency.roundToInt().toString() else String.format(Locale.ROOT, "%.1f", band.frequency)
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Panel).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                TextButton(onClick = { typeMenu = true }) { Text(band.type.title); Icon(Icons.Default.ExpandMore, null) }
                DropdownMenu(typeMenu, onDismissRequest = { typeMenu = false }) {
                    EQFilterType.entries.forEach { type -> DropdownMenuItem(text = { Text(type.title) }, onClick = { typeMenu = false; onChange(band.copy(type = type)) }) }
                }
            }
            IconButton(onClick = onRemove) { Icon(Icons.Default.DeleteOutline, "Удалить выбранную полосу", tint = Accent) }
        }
        OutlinedTextField(frequencyText, onValueChange = { value ->
            frequencyText = value
            value.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in 20.0..20000.0 }?.let { onChange(band.copy(frequency = it)) }
        }, label = { Text("Частота, Гц") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true,
            modifier = Modifier.fillMaxWidth().onFocusChanged { frequencyFocused = it.isFocused },
            isError = frequencyText.replace(',', '.').toDoubleOrNull()?.let { !it.isFinite() || it !in 20.0..20000.0 } ?: true,
            supportingText = { Text("20 — 20 000 Гц") })
        Slider(log10(band.frequency).toFloat(), onValueChange = { onChange(band.copy(frequency = 10.0.pow(it.toDouble()))) }, valueRange = log10(20f)..log10(20000f), modifier = Modifier.semantics { contentDescription = "Частота выбранной полосы" })
        if (band.type.usesGain) EqParameter("Усиление", band.gain, -12.0..12.0, "дБ") { onChange(band.copy(gain = it)) }
        EqParameter("Ширина Q", band.q, .1..12.0, "", 2) { onChange(band.copy(q = it)) }
        if (band.type == EQFilterType.BELL) {
            EqToggle("Динамическое подавление", band.dynamic) { onChange(band.copy(dynamic = it)) }
            if (band.dynamic) {
                Text("Ослабляет выбранную область выше порога, сохраняя обычную эквализацию тихих фрагментов.", color = Muted, fontSize = 12.sp)
                EqParameter("Порог", band.threshold, -60.0..0.0, "дБ") { onChange(band.copy(threshold = it)) }
                EqParameter("Соотношение", band.ratio, 1.0..12.0, ": 1") { onChange(band.copy(ratio = it)) }
                EqParameter("Атака", band.attack, 1.0..200.0, "мс", 0) { onChange(band.copy(attack = it)) }
                EqParameter("Восстановление", band.release, 20.0..2000.0, "мс", 0) { onChange(band.copy(release = it)) }
            }
        }
    }
}

@Composable
private fun EqParameter(title: String, value: Double, range: ClosedFloatingPointRange<Double>, unit: String, decimals: Int = 1, onValue: (Double) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth()) { Text(title, Modifier.weight(1f), fontSize = 14.sp); Text(String.format(Locale.ROOT, "%.${decimals}f", value) + " " + unit, color = Muted, fontSize = 13.sp) }
        Slider(value.toFloat(), { onValue(it.toDouble()) }, valueRange = range.start.toFloat()..range.endInclusive.toFloat(), modifier = Modifier.semantics { contentDescription = title })
    }
}

@Composable
private fun EqToggle(title: String, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(title, Modifier.weight(1f), fontWeight = FontWeight.SemiBold); Switch(enabled, onCheckedChange = onChange) }
}

private val bandColors = listOf(Accent, Color(0xFFFF9F0A), Color(0xFFFFD60A), Color(0xFF30D158), Color(0xFF64D2FF), Color(0xFF0A84FF), Color(0xFFBF5AF2), Color(0xFFFF375F))

@Composable
private fun ParametricGraph(bands: List<EQBand>, enabled: Boolean, selected: String?, onSelect: (String) -> Unit,
                            onEdit: (String, Double, Double) -> Unit, onAdd: (Double, Double) -> Unit) {
    val latestBands by rememberUpdatedState(bands)
    val latestSelect by rememberUpdatedState(onSelect)
    val latestEdit by rememberUpdatedState(onEdit)
    val latestAdd by rememberUpdatedState(onAdd)
    val inset = with(LocalDensity.current) { 16.dp.toPx() }
    val radius = with(LocalDensity.current) { 24.dp.toPx() }
    fun point(band: EQBand, width: Float, height: Float) = Offset(inset + eqFrequencyFraction(band.frequency) * (width - 2 * inset), inset + eqGainFraction(band.gain) * (height - 2 * inset))
    Canvas(Modifier.fillMaxWidth().height(250.dp).clip(RoundedCornerShape(18.dp)).background(Panel)
        .semantics { contentDescription = "График эквалайзера: 20 герц — 20 килогерц, от минус 12 до плюс 12 децибел. Выбрать полосу и изменить её значения также можно ниже." }
        .pointerInput(Unit) {
            detectTapGestures(onTap = { p -> latestBands.minByOrNull { (point(it, size.width.toFloat(), size.height.toFloat()) - p).getDistance() }?.takeIf { (point(it, size.width.toFloat(), size.height.toFloat()) - p).getDistance() <= radius }?.let { latestSelect(it.id) } },
                onDoubleTap = { p -> latestAdd(eqFrequencyAt((p.x - inset) / (size.width - 2 * inset)), eqGainAt((p.y - inset) / (size.height - 2 * inset))) })
        }.pointerInput(Unit) {
            var dragged: String? = null
            var position = Offset.Zero
            detectDragGestures(onDragStart = { p ->
                latestBands.minByOrNull { (point(it, size.width.toFloat(), size.height.toFloat()) - p).getDistance() }?.takeIf { (point(it, size.width.toFloat(), size.height.toFloat()) - p).getDistance() <= radius }?.let {
                    dragged = it.id; position = point(it, size.width.toFloat(), size.height.toFloat()); latestSelect(it.id)
                }
            }, onDragEnd = { dragged = null }, onDragCancel = { dragged = null }, onDrag = { change, amount ->
                dragged?.let { id -> change.consume(); position += amount; latestEdit(id, eqFrequencyAt((position.x - inset) / (size.width - 2 * inset)), eqGainAt((position.y - inset) / (size.height - 2 * inset))) }
            })
        }) {
        val width = size.width - 2 * inset; val height = size.height - 2 * inset
        listOf(-12.0, -6.0, 0.0, 6.0, 12.0).forEach { gain -> val y = inset + eqGainFraction(gain) * height; drawLine(Color.White.copy(alpha = if (gain == 0.0) .25f else .07f), Offset(inset, y), Offset(size.width - inset, y)) }
        listOf(50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0).forEach { hz -> val x = inset + eqFrequencyFraction(hz) * width; drawLine(Color.White.copy(alpha = .07f), Offset(x, inset), Offset(x, size.height - inset)) }
        val path = Path()
        for (step in 0..160) {
            val x = step / 160f
            val response = EQResponse.decibels(eqFrequencyAt(x), bands).coerceIn(-12.0, 12.0)
            val y = inset + eqGainFraction(response) * height
            if (step == 0) path.moveTo(inset, y) else path.lineTo(inset + x * width, y)
        }
        drawPath(path, Color.White.copy(alpha = if (enabled) .95f else .35f), style = Stroke(2.dp.toPx()))
        bands.forEachIndexed { index, band ->
            val centre = point(band, size.width, size.height)
            drawCircle(bandColors[index % bandColors.size], 9.dp.toPx(), centre)
            if (band.id == selected) drawCircle(Color.White, 11.dp.toPx(), centre, style = Stroke(2.dp.toPx()))
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("20 Гц · +12/−12 дБ", color = Muted, fontSize = 11.sp); Text("20 кГц", color = Muted, fontSize = 11.sp) }
}

internal fun eqFrequencyFraction(hz: Double): Float = (log10(hz.coerceIn(20.0, 20000.0) / 20) / 3).toFloat()
internal fun eqFrequencyAt(fraction: Float): Double = 20 * 1000.0.pow(fraction.coerceIn(0f, 1f).toDouble())
internal fun eqGainFraction(gain: Double): Float = ((12 - gain.coerceIn(-12.0, 12.0)) / 24).toFloat()
internal fun eqGainAt(fraction: Float): Double = 12 - fraction.coerceIn(0f, 1f) * 24.0
private fun frequencyLabel(hz: Double): String = if (hz >= 1000) {
    if (hz % 1000 == 0.0) "${(hz / 1000).roundToInt()}к" else String.format(Locale.ROOT, "%.1fк", hz / 1000)
} else hz.roundToInt().toString()
