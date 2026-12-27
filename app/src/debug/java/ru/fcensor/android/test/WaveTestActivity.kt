package ru.fcensor.android.test

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ru.fcensor.android.ui.LocalReducedMotion
import ru.fcensor.android.ui.WaveHero
import java.util.concurrent.atomic.AtomicInteger

/** Debug-only fixture host. It never opens the library or connects to an account. */
class WaveTestActivity : ComponentActivity() {
    var playing by mutableStateOf(false)
    var artworkEnabled by mutableStateOf(true)
    var reducedMotion by mutableStateOf(false)
    var offscreen by mutableStateOf(false)
    val parentCompositions = AtomicInteger()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            SideEffect { parentCompositions.incrementAndGet() }
            MaterialTheme {
                CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
                    Box(Modifier.fillMaxSize().background(Color.Black).clipToBounds()) {
                        Box(Modifier.fillMaxWidth().offset(y = if (offscreen) 2000.dp else 0.dp).padding(16.dp)) {
                            WaveHero("Проверка PCM", playing, busy = false, visualsEnabled = artworkEnabled, onPlay = {})
                        }
                    }
                }
            }
        }
    }
}

/** Covers the host using a real activity transition, exercising its native lifecycle. */
class WaveCoverActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        setContent { Box(Modifier.fillMaxSize().background(Color.Black)) }
    }
    override fun onDestroy() { if (current === this) current = null; super.onDestroy() }
    companion object { @Volatile var current: WaveCoverActivity? = null }
}
