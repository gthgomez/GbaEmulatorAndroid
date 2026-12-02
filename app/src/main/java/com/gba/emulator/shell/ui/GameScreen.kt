package com.gba.emulator.shell.ui

import android.content.Context
import android.util.Log
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gba.emulator.shell.ApuAudioEngine
import com.gba.emulator.shell.AudioPlaybackMode
import com.gba.emulator.shell.BuildConfig
import com.gba.emulator.shell.ControllerInput
import com.gba.emulator.shell.EmulatorSession
import com.gba.emulator.shell.GbaRuntimeBridge
import com.gba.emulator.shell.GameplayKeypad
import com.gba.emulator.shell.PlaybackSpeedController
import com.gba.emulator.shell.PlaytestDataLogger
import com.gba.emulator.shell.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOG_TAG = "FlowframeEmu"
private const val DEBUG_OVERLAY_AUTO_HIDE_MS = 3_000L
private const val PREFS_NAME = "gameplay"
private const val PREFS_SPEED = "playback_speed"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GameScreen(
    session: EmulatorSession,
    romTitle: String,
    activeRoute: Boolean,
    controller: ControllerInput,
    onExit: () -> Unit,
) {
    var hasPresentedFrame by remember { mutableStateOf(false) }
    var overlayText by remember { mutableStateOf("") }
    var debugOverlay by remember { mutableStateOf("") }
    var showDebugOverlay by remember { mutableStateOf(BuildConfig.DEBUG) }
    var running by remember { mutableStateOf(true) }
    var ignoreAbnormalStop by remember { mutableStateOf(false) }
    var restartGeneration by remember { mutableIntStateOf(0) }
    var audioMode by remember { mutableStateOf(AudioPlaybackMode.Sync) }
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    var playbackSpeed by remember { mutableStateOf(loadPersistedSpeed(prefs)) }
    val controls by rememberUpdatedState(GameplayLoop.Controls(playbackSpeed, audioMode))
    val viewportController = remember { GameViewportSurfaceController() }
    val audioEngine = remember { ApuAudioEngine() }
    val emulation = remember {
        Executors.newSingleThreadExecutor { task -> Thread(task, "GBA-emulation") }.asCoroutineDispatcher()
    }
    val presentation = remember {
        Executors.newSingleThreadExecutor { task -> Thread(task, "GBA-presentation") }.asCoroutineDispatcher()
    }
    val updates = remember { Channel<GameplayLoop.Metrics>(Channel.CONFLATED) }
    val scope = rememberCoroutineScope()

    val runtimeErrorTemplate = stringResource(R.string.game_runtime_error)
    val stopReasonTemplate = stringResource(R.string.game_stop_reason)
    val debugOverlayTemplate = stringResource(R.string.game_debug_overlay)
    val loadingGraphicsText = stringResource(R.string.game_loading_graphics)
    val steadyMusicHelper = stringResource(R.string.game_steady_music_helper)
    val activity = context.findActivity()
    val window = activity?.window
    val lifecycleOwner = LocalLifecycleOwner.current
    val keypad = remember(session, running, lifecycleOwner, ignoreAbnormalStop, restartGeneration, activeRoute) {
        GameplayKeypad()
    }
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val pausedByLifecycle = !lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    DisposableEffect(lifecycleOwner, keypad) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) controller.detach(keypad)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.detach(keypad)
        }
    }

    SideEffect {
        if (window == null) {
            return@SideEffect
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    DisposableEffect(window) {
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (window != null) {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = true
                    isAppearanceLightNavigationBars = true
                }
            }
        }
    }

    DisposableEffect(session) {
        onDispose {
            viewportController.close()
            updates.cancel()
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

    LaunchedEffect(debugOverlay) {
        if (!BuildConfig.DEBUG || debugOverlay.isEmpty()) {
            return@LaunchedEffect
        }
        showDebugOverlay = true
        delay(DEBUG_OVERLAY_AUTO_HIDE_MS)
        showDebugOverlay = false
    }

    BackHandler(onBack = onExit)

    LaunchedEffect(updates) {
        for (metrics in updates) {
            if (!BuildConfig.DEBUG) continue
            val frame = metrics.step
            val videoSuffix = metrics.video?.let { diag ->
                " · DISPCNT=0x${diag.dispcnt.toString(16)} nonZero=${diag.nonZeroPixelCount} " +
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
                playbackSpeed.label,
                metrics.batchFrames,
                frame.audioUnderruns,
                if (metrics.behindSchedule) " behind" else "",
            ) + videoSuffix
        }
    }

    LaunchedEffect(keypad) {
        if (!running || !activeRoute) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            controller.attach(keypad)
            val failure = try {
                withContext(emulation) {
                    GameplayLoop(session, viewportController, audioEngine, PlaytestDataLogger(context))
                        .run(
                            romTitle, restartGeneration, ignoreAbnormalStop, { controls }, keypad,
                            reportSaveError = { error ->
                                Log.w(LOG_TAG, "Cartridge save could not be written", error)
                                scope.launch { overlayText = "Cartridge save could not be written. ${error.message}" }
                            },
                        ) { updates.trySend(it) }
                }
            } finally {
                controller.detach(keypad)
            } ?: return@repeatOnLifecycle
            overlayText = if (failure.status != GbaRuntimeBridge.RuntimeStatus.Ok) {
                String.format(runtimeErrorTemplate, failure.status.name)
            } else {
                String.format(
                    stopReasonTemplate, failure.stopReason.name, failure.executedSteps,
                    failure.unsupportedSteps, failure.finalPc.toUInt().toString(16),
                )
            }
            Log.w(LOG_TAG, overlayText)
            running = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FlowframeColors.PlayStageBlack),
    ) {
        TopAppBar(
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = romTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = FlowframeColors.ViewportOverlay,
                    )
                    if (playbackSpeed != PlaybackSpeedController.PlaybackSpeed.One) {
                        Text(
                            text = playbackSpeed.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = FlowframeColors.AccentSpeed,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
            },
            navigationIcon = {
                IconButton(onClick = onExit) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.exit_game),
                        tint = FlowframeColors.ViewportOverlay,
                    )
                }
            },
            actions = {
                IconButton(
                    onClick = {
                        if (!running && overlayText.isEmpty()) return@IconButton
                        controller.detach(keypad)
                        running = false
                        overlayText = ""
                        scope.launch {
                            val reload = withContext(emulation) { runCatching { session.reloadLastRom() } }
                            val status = reload.getOrElse { error ->
                                overlayText = error.message ?: "Restart failed"
                                return@launch
                            }
                            if (status != GbaRuntimeBridge.RuntimeStatus.Ok) {
                                overlayText = String.format(runtimeErrorTemplate, status.name)
                                return@launch
                            }
                            ignoreAbnormalStop = false
                            hasPresentedFrame = false
                            restartGeneration += 1
                            viewportController.invalidate(restartGeneration)
                            running = true
                        }
                    },
                    modifier = Modifier.padding(end = 8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.restart_game),
                        tint = FlowframeColors.ViewportOverlay,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = FlowframeColors.PlayStageBlack,
                titleContentColor = FlowframeColors.ViewportOverlay,
                navigationIconContentColor = FlowframeColors.ViewportOverlay,
            ),
        )

        val playbackOptions: @Composable () -> Unit = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(FlowframeColors.ChromeBar)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.game_steady_music),
                    style = MaterialTheme.typography.bodySmall,
                    color = FlowframeColors.ChromeText,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = audioMode == AudioPlaybackMode.SteadyMusic,
                    onCheckedChange = { enabled ->
                        audioMode = if (enabled) {
                            AudioPlaybackMode.SteadyMusic
                        } else {
                            AudioPlaybackMode.Sync
                        }
                    },
                )
            }
            SpeedSelectorRow(
                selected = playbackSpeed,
                onSelect = { speed ->
                    playbackSpeed = speed
                    prefs.edit().putString(PREFS_SPEED, speed.name).apply()
                },
            )

            if (audioMode == AudioPlaybackMode.SteadyMusic &&
                playbackSpeed != PlaybackSpeedController.PlaybackSpeed.One
            ) {
                Text(
                    text = steadyMusicHelper,
                    style = MaterialTheme.typography.bodySmall,
                    color = FlowframeColors.ChromeTextDim,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }
        }

        val viewport: @Composable (Modifier) -> Unit = { modifier ->
            GameViewportFrame(
                screenWidth = GbaRuntimeBridge.SCREEN_WIDTH,
                screenHeight = GbaRuntimeBridge.SCREEN_HEIGHT,
                modifier = modifier
                    .fillMaxWidth(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    GameViewportSurface(
                        controller = viewportController,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (!hasPresentedFrame) {
                        Text(
                            text = loadingGraphicsText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = FlowframeColors.ChromeTextDim,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    // Frosted pause overlay
                    if (pausedByLifecycle) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.7f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Pause,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.6f),
                                    modifier = Modifier.size(48.dp)
                                )
                                Text(
                                    text = stringResource(R.string.paused_overlay),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color.White.copy(alpha = 0.8f)
                                )
                            }
                        }
                    }
                }
            }
        }

        val status: @Composable () -> Unit = {
            if (BuildConfig.DEBUG && showDebugOverlay && debugOverlay.isNotEmpty()) {
                Surface(
                    color = Color.Black.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = debugOverlay,
                        style = MaterialTheme.typography.bodySmall,
                        color = FlowframeColors.ChromeTextDim,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }

            if (overlayText.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(FlowframeColors.PlayStageBlack)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = overlayText,
                        style = MaterialTheme.typography.bodySmall,
                        color = FlowframeColors.ChromeText,
                    )
                    if (BuildConfig.DEBUG && !running) {
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    ignoreAbnormalStop = true
                                    overlayText = ""
                                    running = true
                                },
                            ) {
                                Text(stringResource(R.string.continue_anyway))
                            }
                        }
                    }
                }
            }
        }

        val touchControls: @Composable () -> Unit = {
            key(keypad, pausedByLifecycle) {
                TouchGameControls(
                    enabled = hasPresentedFrame && running && activeRoute && !pausedByLifecycle,
                    onMaskChanged = keypad::setTouch,
                    modifier = Modifier.background(FlowframeColors.PlayStageBlack),
                )
            }
        }

        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            if (maxWidth > maxHeight) {
                val optionsHeight = maxHeight * 0.32f
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        viewport(Modifier.weight(1f))
                        Column(Modifier.heightIn(max = optionsHeight).verticalScroll(rememberScrollState())) {
                            playbackOptions()
                            status()
                        }
                    }
                    Box(Modifier.weight(1.1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        touchControls()
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    playbackOptions()
                    viewport(Modifier.weight(1f))
                    status()
                    touchControls()
                }
            }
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
