package com.gba.emulator.shell

import android.app.Application
import android.content.Context
import android.hardware.input.InputManager
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import com.gba.emulator.shell.ui.GbaEmulatorScreen
import com.gba.emulator.shell.ui.GbaEmulatorTheme
import com.gba.emulator.shell.ui.GameScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val gameplay by viewModels<GameplayViewModel>()
    private val keypad = GameplayKeypad()
    private val controller = ControllerInput(keypad::setController)

    override fun onStart() {
        super.onStart()
        getSystemService(InputManager::class.java)?.registerInputDeviceListener(controller, null)
    }

    override fun onStop() {
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(controller)
        controller.clear()
        keypad.clear()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            controller.clear()
            keypad.clear()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        (gameplay.route.value is AppRoute.Play && controller.key(event)) || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        (gameplay.route.value is AppRoute.Play && controller.motion(event)) || super.dispatchGenericMotionEvent(event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("FlowframeEmu", "engine=${GbaRuntimeBridge.nativeEngineIdentity()}")
        enableEdgeToEdge()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        setContent {
            val prefs = remember { getSharedPreferences("settings", Context.MODE_PRIVATE) }
            var darkModeOverrideStr by remember {
                mutableStateOf(prefs.getString("dark_mode_override", "system") ?: "system")
            }
            val darkModeOverride = when (darkModeOverrideStr) {
                "light" -> false
                "dark" -> true
                else -> null
            }

            GbaEmulatorTheme(darkModeOverride = darkModeOverride) {
                val session = gameplay.session
                var route by gameplay.route

                LaunchedEffect(Unit) {
                    val context = this@MainActivity
                    if (BuildConfig.DEBUG && session.loadedRom == null && PushedRomLoader.hasPushedRom(context)) {
                        withContext(Dispatchers.IO) {
                            PushedRomLoader.load(context).mapCatching { loaded ->
                                check(session.loadRom(loaded) == GbaRuntimeBridge.RuntimeStatus.Ok)
                                loaded
                            }
                        }.onSuccess { loaded ->
                            route = AppRoute.Play(loaded.title)
                        }.onFailure { error ->
                            Log.w("FlowframeEmu", "Could not load debug ROM", error)
                        }
                    }
                }

                AnimatedContent(
                    targetState = route,
                    transitionSpec = {
                        if (targetState is AppRoute.Play) {
                            (slideInVertically(animationSpec = tween(300), initialOffsetY = { it }) + fadeIn(animationSpec = tween(300)))
                                .togetherWith(fadeOut(animationSpec = tween(150)))
                        } else {
                            fadeIn(animationSpec = tween(200))
                                .togetherWith(slideOutVertically(animationSpec = tween(200), targetOffsetY = { it }) + fadeOut(animationSpec = tween(150)))
                        }
                    },
                    label = "screenTransition",
                    modifier = androidx.compose.ui.Modifier.fillMaxSize()
                ) { currentRoute ->
                    when (currentRoute) {
                        AppRoute.Home -> {
                            GbaEmulatorScreen(
                                session = session,
                                darkModeOverride = darkModeOverrideStr,
                                onDarkModeOverrideChanged = { newMode ->
                                    darkModeOverrideStr = newMode
                                    prefs.edit().putString("dark_mode_override", newMode).apply()
                                },
                                onPlayRom = { loaded ->
                                    route = AppRoute.Play(loaded.title)
                                },
                                onResumePlay = {
                                    val title = session.getCartridgeMetadata()?.title ?: "Game"
                                    route = AppRoute.Play(title)
                                },
                            )
                        }

                        is AppRoute.Play -> {
                            GameScreen(
                                session = session,
                                romTitle = currentRoute.title,
                                activeRoute = route == currentRoute,
                                keypad = keypad,
                                onExit = {
                                    controller.clear()
                                    route = AppRoute.Home
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    internal sealed interface AppRoute {
        data object Home : AppRoute
        data class Play(val title: String) : AppRoute
    }
}

internal class GameplayViewModel(application: Application) : AndroidViewModel(application) {
    val session = EmulatorSession(CartridgeSaveStore(application.filesDir))
    val route = mutableStateOf<MainActivity.AppRoute>(MainActivity.AppRoute.Home)

    override fun onCleared() {
        session.destroy().onFailure { Log.w("FlowframeEmu", "Final cartridge save failed", it) }
    }
}
