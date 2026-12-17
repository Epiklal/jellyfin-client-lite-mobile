package io.github.epiklal.jfclite.ui

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import io.github.epiklal.jfclite.Graph

class MainActivity : ComponentActivity() {
    private val vm: PlayerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val prefs by Graph.settings.prefs.collectAsState()
            val dark = prefs.isDark()
            // Symbole der Statusleiste passend zum App-Design, nicht nur zum System
            DisposableEffect(dark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark },
                    navigationBarStyle = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { dark },
                )
                onDispose {}
            }
            AppTheme(prefs, dark) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    val login by Graph.settings.login.collectAsState()
                    if (login == null) {
                        SetupScreen(onDone = vm::loggedIn)
                    } else {
                        val screen by vm.screen.collectAsState()
                        when (screen) {
                            Screen.MAIN -> LibraryScreen(vm)
                            Screen.NOW_PLAYING -> {
                                BackHandler { vm.open(Screen.MAIN) }
                                NowPlayingScreen(vm)
                            }
                            Screen.SETTINGS -> {
                                BackHandler { vm.open(Screen.MAIN) }
                                SettingsScreen(vm)
                            }
                        }
                    }
                }
            }
        }
    }
}

// Wie androidx.activity sie für die Navigationsleiste ohne Gesten nimmt
private val LIGHT_SCRIM = Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
