package io.github.epiklal.jfclite.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import io.github.epiklal.jfclite.Graph

class MainActivity : ComponentActivity() {
    private val vm: PlayerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AppTheme {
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

private val Red = Color(0xFFE63946)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = Red, secondary = Red, background = Color(0xFF111318), surface = Color(0xFF111318))
        else -> lightColorScheme(primary = Color(0xFFC1121F), secondary = Color(0xFFC1121F))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
