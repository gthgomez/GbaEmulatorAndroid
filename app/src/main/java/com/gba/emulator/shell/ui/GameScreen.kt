package com.gba.emulator.shell.ui

import android.content.Context
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gba.emulator.shell.*
import com.gba.emulator.shell.R
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOG_TAG = "FlowframeEmu"
private const val PREFS_SPEED = "playback_speed"

@Composable
internal fun GameScreen(
    session: EmulatorSession,
    romTitle: String,
    activeRoute: Boolean,
    controller: ControllerInput,
    onExit: () -> Unit,
) {
    var hasPresentedFrame by remember { mutableStateOf(false) }
    var overlayText by rememberSaveable { mutableStateOf("") }
    var debugOverlay by remember(session) { mutableStateOf("") }
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    var failure by remember(session) { mutableStateOf(session.gameplayFailure) }
    val stopped = failure != null
    var loopActive by remember { mutableStateOf(false) }
    var reloading by remember { mutableStateOf(false) }
    val running = !menuOpen && !stopped
    var restartGeneration by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val gameId = remember(session) { session.loadedRom?.sha256 }
    val prefs = remember { gameplayPreferences(context, gameId) }
    val display = remember { context.getSharedPreferences("gameControls", Context.MODE_PRIVATE) }
    val profiles = remember { PlayPreferences(display) }
    var gamepad by remember { mutableStateOf(profiles.gamepad()) }
    var integerScale by remember { mutableStateOf(display.getBoolean("integer", false)) }
    var lcdFilter by remember { mutableStateOf(display.getBoolean("lcd", false)) }
    var audioMode by remember { mutableStateOf(AudioPlaybackMode.entries.firstOrNull {
        it.name == prefs.getString("audio", null)
    } ?: AudioPlaybackMode.Sync) }
    var selectedSpeed by remember { mutableStateOf(loadPersistedSpeed(prefs)) }
    var boosting by remember { mutableStateOf(false) }
    val playbackSpeed = if (boosting && selectedSpeed == PlaybackSpeedController.PlaybackSpeed.One)
        PlaybackSpeedController.PlaybackSpeed.Two else selectedSpeed
    val viewportController = remember { GameViewportSurfaceController() }
    val audioEngine = remember { ApuAudioEngine() }
    val emulation = remember {
        Executors.newSingleThreadExecutor { task -> Thread(task, "GBA-emulation") }.asCoroutineDispatcher()
    }
    val presentation = remember {
        Executors.newSingleThreadExecutor { task -> Thread(task, "GBA-presentation") }.asCoroutineDispatcher()
    }
    val latestDebugFrame = remember(session, restartGeneration) { AtomicReference<GameplayLoop.Metrics>() }
    val scope = rememberCoroutineScope()

    val runtimeErrorTemplate = stringResource(R.string.game_runtime_error)
    val stopReasonTemplate = stringResource(R.string.game_stop_reason)
    fun describe(frame: GbaRuntimeBridge.FrameResult): String =
        if (frame.status != GbaRuntimeBridge.RuntimeStatus.Ok) {
            String.format(runtimeErrorTemplate, frame.status.name)
        } else {
            String.format(
                stopReasonTemplate, frame.stopReason.name, frame.executedSteps,
                frame.unsupportedSteps, frame.finalPc.toUInt().toString(16),
            )
        }
    fun showStop(frame: GbaRuntimeBridge.FrameResult) {
        failure = frame
        Log.w(LOG_TAG, describe(frame))
    }
    val saveContext = remember(failure, gameId) {
        if (failure?.stopReason == GbaRuntimeBridge.StopReason.UnsupportedInstruction) {
            session.loadedRom?.let { saveNotice(it.validation.saveTypeHint, session.getCartridgeMetadata()?.saveType) }
        } else null
    }
    val statusText = listOfNotNull(failure?.let(::describe), saveContext, overlayText.takeIf { it.isNotBlank() })
        .joinToString("\n")
    val debugOverlayTemplate = stringResource(R.string.game_debug_overlay)
    val loadingGraphicsText = stringResource(R.string.game_loading_graphics)
    val activity = context.findActivity()
    val window = activity?.window
    val lifecycleOwner = LocalLifecycleOwner.current
    val keypad = remember(session, running, lifecycleOwner, restartGeneration, activeRoute) {
        GameplayKeypad()
    }
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val pausedByLifecycle = !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    // ON_PAUSE detaches input immediately, even while the previous worker
    // is still flushing to disk during a rapid pause/resume.
    var inputAttached by remember(keypad) { mutableStateOf(false) }
    val focused = LocalWindowInfo.current.isWindowFocused
    val acceptingInput = hasPresentedFrame && inputAttached && running && activeRoute && !pausedByLifecycle && focused
    TrackPlaytime(gameId, activeRoute && running && !pausedByLifecycle)
    val audioFocused = rememberGameAudioFocus(
        running && activeRoute && !pausedByLifecycle && audioMode != AudioPlaybackMode.Mute &&
            playbackSpeed != PlaybackSpeedController.PlaybackSpeed.Max,
    )
    val controls by rememberUpdatedState(
        GameplayLoop.Controls(playbackSpeed, if (audioFocused) audioMode else AudioPlaybackMode.Mute),
    )
    SideEffect {
        viewportController.integerScale = integerScale
        viewportController.lcdFilter = lcdFilter
    }

    DisposableEffect(lifecycleOwner, keypad) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                inputAttached = false
                controller.detach(keypad)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.detach(keypad)
        }
    }

    DisposableEffect(window) {
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val previousBehavior = bars?.systemBarsBehavior
        val lightStatus = bars?.isAppearanceLightStatusBars
        val lightNavigation = bars?.isAppearanceLightNavigationBars
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        bars?.apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            bars?.apply {
                show(WindowInsetsCompat.Type.systemBars())
                previousBehavior?.let { systemBarsBehavior = it }
                lightStatus?.let { isAppearanceLightStatusBars = it }
                lightNavigation?.let { isAppearanceLightNavigationBars = it }
            }
        }
    }

    DisposableEffect(session) {
        onDispose {
            viewportController.close()
            presentation.close()
            emulation.close()
        }
    }

    LaunchedEffect(viewportController) {
        withContext(presentation) { viewportController.presentFrames() }
    }

    LaunchedEffect(viewportController, restartGeneration) {
        viewportController.lastPresentedGeneration.collect { generation ->
            hasPresentedFrame = generation == restartGeneration
        }
    }

    fun pause() {
        inputAttached = false
        controller.detach(keypad)
        boosting = false
        menuOpen = true
    }

    fun chooseSpeed(value: PlaybackSpeedController.PlaybackSpeed) {
        selectedSpeed = value
        prefs.edit().putString(PREFS_SPEED, value.name).apply()
    }
    fun chooseAudio(value: AudioPlaybackMode) {
        audioMode = value
        prefs.edit().putString("audio", value.name).apply()
    }
    val observer = context.applicationContext as? PlaybackObserver
    if (observer != null) {
        SideEffect {
            observer.controls = PlaybackControls(
                menuOpen, loopActive && acceptingInput, audioFocused,
                ::pause, { if (!loopActive && !stopped) menuOpen = false },
                { speed, mode -> chooseSpeed(speed); chooseAudio(mode) }, keypad::setTouch,
            )
        }
        DisposableEffect(observer) { onDispose { observer.controls = null } }
    }

    fun newTimeline() {
        overlayText = ""
        failure = null
        hasPresentedFrame = false
        debugOverlay = ""
        restartGeneration += 1
        viewportController.invalidate(restartGeneration)
        menuOpen = false
    }

    BackHandler(enabled = activeRoute && !menuOpen, onBack = ::pause)

    // Only the pause menu displays debug details. Defer native readback and
    // formatting until the loop is idle. Keep live soak counters independent.
    LaunchedEffect(menuOpen, loopActive, reloading, latestDebugFrame) {
        if (BuildConfig.DEBUG && menuOpen && !loopActive && !reloading) {
            val metrics = latestDebugFrame.get() ?: return@LaunchedEffect
            val frame = metrics.step
            val videoSuffix = withContext(emulation) { session.getVideoDiagnostics() }?.let { diag ->
                " · Paused DISPCNT=0x${diag.dispcnt.toString(16)} nonZero=${diag.nonZeroPixelCount} " +
                    "sample=0x${diag.sampleRgb565.toString(16)}"
            }.orEmpty()
            debugOverlay = String.format(
                debugOverlayTemplate,
                metrics.completedFrames,
                metrics.stepMillis,
                frameStatusLabel(frame),
                frame.renderedScanlines,
                frame.executedSteps,
                frame.finalPc.toUInt().toString(16),
                metrics.underruns,
                frame.schedulerCyclesDelta,
                metrics.speedLabel,
                metrics.batchFrames,
                frame.audioUnderruns,
                if (metrics.behindSchedule) " behind" else "",
            ) + videoSuffix
        }
    }

    LaunchedEffect(keypad) {
        if (!running || !activeRoute) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            session.gameplayFailure?.let {
                showStop(it)
                return@repeatOnLifecycle
            }
            controller.attach(keypad, gamepad)
            inputAttached = true
            loopActive = true
            val returned = try {
                withContext(emulation) {
                    GameplayLoop(session, viewportController, audioEngine, PlaytestDataLogger(context), context.applicationContext)
                        .run(
                            restartGeneration, { controls }, keypad,
                            reportSaveError = { error ->
                                Log.w(LOG_TAG, "Save or checkpoint failed", error)
                                scope.launch {
                                    overlayText = "Save or checkpoint failed. Keep this session open and check storage. " +
                                        error.message.orEmpty()
                                }
                            },
                        ) { latestDebugFrame.set(it) }
                }
            } finally {
                inputAttached = false
                controller.detach(keypad)
                // A concurrent pause can cancel withContext after native execution
                // but before its return value is delivered to this screen.
                session.gameplayFailure?.let(::showStop)
                loopActive = false
            }
            if (returned != null && failure == null) showStop(returned)
        }
    }

    BoxWithConstraints(
        Modifier.fillMaxSize().background(FlowframeColors.PlayStageBlack).safeContentPadding(),
    ) {
        val wide = maxWidth > maxHeight
        var touch by remember(wide) { mutableStateOf(profiles.profile(wide)) }
        val deck = deckHeight(maxWidth.value, maxHeight.value, touch.visible).dp
        // Keep the SurfaceView mounted while the menu is open. On short screens the
        // controls overlay letterboxing instead of reducing the game to half the width.
        Box(
            Modifier.fillMaxSize().padding(top = if (deck > 0.dp) 48.dp else 0.dp, bottom = deck),
            contentAlignment = Alignment.Center,
        ) {
            GameViewportSurface(controller = viewportController, modifier = Modifier.fillMaxSize())
            if (!hasPresentedFrame && !stopped) {
                Text(loadingGraphicsText, color = FlowframeColors.ViewportOverlay)
            }
            if (pausedByLifecycle) {
                Text(stringResource(R.string.paused_overlay), color = Color.White,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.75f)).padding(12.dp))
            }
        }
        if (touch.visible) {
            key(keypad, acceptingInput) {
                TouchGameControls(
                    profile = touch,
                    enabled = acceptingInput,
                    onMaskChanged = keypad::setTouch,
                    modifier = if (deck == 0.dp) Modifier.fillMaxSize()
                        else Modifier.fillMaxWidth().height(deck).align(Alignment.BottomCenter),
                )
            }
        }
        Row(
            Modifier.align(if (touch.visible) Alignment.TopCenter else Alignment.TopStart)
                .width(when {
                    !touch.visible -> 48.dp
                    deck == 0.dp -> minOf(288.dp, maxWidth * 0.57f)
                    else -> maxWidth
                })
                .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(24.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = ::pause, enabled = !menuOpen) {
                Icon(Icons.Default.Pause, "Pause game", tint = Color.White)
            }
            if (touch.visible) {
                // Reserve both 48 dp buttons before measuring large title and speed text.
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        romTitle, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f),
                    )
                    if (playbackSpeed != PlaybackSpeedController.PlaybackSpeed.One) {
                        Text(playbackSpeed.label, color = FlowframeColors.SkyNeon, maxLines = 1)
                    }
                }
                Box(
                    Modifier.size(48.dp)
                        .semantics {
                            contentDescription = "Hold for double speed at 1×"
                            stateDescription = "Playback ${playbackSpeed.label}"
                            if (!acceptingInput) disabled()
                        }
                        .pointerInput(acceptingInput) {
                            if (!acceptingInput) return@pointerInput
                            // Keep cleanup in the pointer handler itself. An Android
                            // CANCEL can interrupt the gesture before a tap releases.
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                down.consume()
                                boosting = true
                                try {
                                    while (true) {
                                        val pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                                            ?: break
                                        if (!pointer.pressed || pointer.isConsumed ||
                                            pointer.isOutOfBounds(size, extendedTouchPadding)) break
                                        pointer.consume()
                                    }
                                } finally {
                                    boosting = false
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.FastForward, null, tint = if (boosting) FlowframeColors.SkyNeon else Color.White)
                }
            }
        }
        Box(Modifier.align(Alignment.TopCenter).padding(top = 52.dp)) {
            GuidedSoakIndicator(visible = !menuOpen)
            if (statusText.isNotBlank() && !menuOpen) {
                Text(statusText, color = Color.White, maxLines = 3, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.85f)).padding(8.dp))
            }
        }
        if (menuOpen) {
            PlayMenu(
                session = session,
                ready = !loopActive && !reloading,
                stopped = stopped,
                status = statusText,
                debugInfo = debugOverlay,
                speed = selectedSpeed,
                onSpeed = ::chooseSpeed,
                audio = audioMode,
                onAudio = ::chooseAudio,
                integerScale = integerScale,
                onIntegerScale = {
                    integerScale = it
                    display.edit().putBoolean("integer", it).apply()
                },
                lcdFilter = lcdFilter,
                onLcdFilter = {
                    lcdFilter = it
                    display.edit().putBoolean("lcd", it).apply()
                },
                wide = wide,
                touch = touch,
                onTouch = { touch = it; profiles.save(wide, it) },
                gamepad = gamepad,
                onGamepad = { gamepad = it; profiles.save(it) },
                onResume = { menuOpen = false },
                onRestored = ::newTimeline,
                onRestart = {
                    if (!reloading) {
                        reloading = true
                        scope.launch {
                            try {
                                val status = withContext(emulation) { session.reloadLastRom() }
                                if (status == GbaRuntimeBridge.RuntimeStatus.Ok) newTimeline()
                                else overlayText = String.format(runtimeErrorTemplate, status.name)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                overlayText = error.message ?: "Restart failed"
                            } finally {
                                reloading = false
                            }
                        }
                    }
                },
                onExit = {
                    menuOpen = false
                    onExit()
                },
            )
        }
    }
}

private fun loadPersistedSpeed(
    prefs: android.content.SharedPreferences,
): PlaybackSpeedController.PlaybackSpeed {
    val stored = prefs.getString(PREFS_SPEED, PlaybackSpeedController.PlaybackSpeed.One.name)
    return PlaybackSpeedController.PlaybackSpeed.entries.firstOrNull { it.name == stored }
        ?: PlaybackSpeedController.PlaybackSpeed.One
}

internal fun frameStatusLabel(frame: GbaRuntimeBridge.FrameResult): String {
    if (frame.frameComplete) {
        return if (frame.hasFreshVideo) "FrameComplete" else "WaitingForFullRaster"
    }
    if (frame.renderedScanlines == 0 &&
        frame.executedSteps >= EmulatorSession.DEFAULT_MAX_INSTRUCTIONS_PER_FRAME
    ) {
        return "MaxSteps"
    }
    if (frame.renderedScanlines == 0) {
        return "StepBudget"
    }
    return "Partial(${frame.renderedScanlines})"
}
