package com.gba.emulator.shell.ui

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.gba.emulator.shell.BuildConfig
import com.gba.emulator.shell.DiagnosticProbe
import com.gba.emulator.shell.ProbeResult
import com.gba.emulator.shell.ProbeBuild
import com.gba.emulator.shell.ProbeBaseline
import com.gba.emulator.shell.probeArchitecture
import com.gba.emulator.shell.digestHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Suppress("DEPRECATION")
private fun signer(context: Context) = runCatching {
    val pm = context.packageManager
    val signatures = if (Build.VERSION.SDK_INT >= 28) {
        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners
    } else pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
    signatures?.singleOrNull()?.toByteArray()?.digestHex()
}.getOrNull() ?: "unavailable"

// Never collect the exit description, process name, stack, files or trace attachments.
private fun lastExit(context: Context): String {
    if (Build.VERSION.SDK_INT < 30) return "unavailable"
    return runCatching {
        val exit = context.getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessExitReasons(null, 0, 1)?.firstOrNull()
        when (exit?.reason) {
            null -> "unavailable"
            ApplicationExitInfo.REASON_ANR -> "unresponsive"
            ApplicationExitInfo.REASON_CRASH -> "crash"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
            else -> "other"
        }
    }.getOrDefault("unavailable")
}

internal fun probeBuild() = ProbeBuild(BuildConfig.VERSION_CODE, BuildConfig.APP_REVISION,
    DiagnosticProbe.engine(), Build.VERSION.SDK_INT, probeArchitecture(System.getProperty("os.arch")), BuildConfig.BUILD_TYPE)

internal fun installedBuild(context: Context, identity: ProbeBuild = probeBuild()): String = buildString {
    appendLine("${BuildConfig.APPLICATION_ID} • ${BuildConfig.BUILD_TYPE} • API ${identity.api} • ${identity.arch}")
    appendLine("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) • ${BuildConfig.APP_REVISION}")
    appendLine("Engine ${identity.engine}")
    appendLine("Signer SHA-256 ${signer(context)}")
    val runtime = Runtime.getRuntime()
    appendLine("Heap MiB • JVM ${(runtime.totalMemory() - runtime.freeMemory()) / 1048576} • native ${Debug.getNativeHeapAllocatedSize() / 1048576}")
    append("Previous process exit (any build) • ${lastExit(context)}")
}

private val checks = listOf(
    "Touch • hold diagonal + A/B, release all",
    "Controller • disconnect and reconnect",
    "Audio • speakers, Bluetooth and a focus interruption",
    "Display • rotate and compare 60/120 Hz",
    "Thermals • check late-session speed and audio",
    "Saves • reopen a disposable game after update",
)
private val answers = listOf("Untested", "Pass", "Issue")

// Keep the most recent disposable probe available after leaving to play a game.
private object LatestChecks {
    var result: ProbeResult? = null
    var integrity = "Unavailable • run save check"
}

@Composable
internal fun DiagnosticsCenter() {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text("Diagnostics Center") }
    if (open) Dialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) { DiagnosticsPanel { open = false } }
    }
}

@Composable
private fun DiagnosticsPanel(close: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember {
        SoakMonitor.attach(context)
        context.getSharedPreferences("diagnostic-checks", Context.MODE_PRIVATE)
    }
    val scope = rememberCoroutineScope()
    var build by remember { mutableStateOf("Reading build…") }
    var identity by remember { mutableStateOf<ProbeBuild?>(null) }
    LaunchedEffect(context) {
        val (info, description) = withContext(Dispatchers.IO) {
            val info = probeBuild()
            info to installedBuild(context, info)
        }
        identity = info
        build = description
    }
    val installed = identity
    val gameplay = remember { GameplayTelemetry.latest?.report() ?: "Speed, frame distribution, input and audio unavailable • play first" }
    val legacyBaseline = remember { prefs.contains("workload") || prefs.contains("baseline-v2") }
    var baseline by remember { mutableStateOf(ProbeBaseline.decode(prefs.all["baseline-v2"] as? String)) }
    var result by remember { mutableStateOf(LatestChecks.result) }
    var status by remember { mutableStateOf(result?.summary() ?: "Benchmark unavailable • run below") }
    var integrity by remember { mutableStateOf(LatestChecks.integrity) }
    var job by remember { mutableStateOf<Job?>(null) }
    var step by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<String?>(null) }
    var shareFailed by remember { mutableStateOf(false) }
    val soak = SoakMonitor.checkpoint
    var responses by remember {
        mutableStateOf(checks.indices.map { prefs.getInt("${BuildConfig.VERSION_CODE}.$it", 0).coerceIn(0, 2) })
    }
    val comparison = if (installed == null) "" else result?.let { current ->
        baseline?.report(current, installed) ?: if (legacyBaseline)
            "Previous baseline incomplete • comparison skipped" else "No baseline selected"
    }.orEmpty()
    fun report() = buildString {
        appendLine(build)
        appendLine("Latest gameplay\n$gameplay")
        appendLine("Disposable saves • $integrity")
        appendLine(status)
        appendLine(comparison)
        appendLine("Guided soak\n${soak.summary()}")
        checks.forEachIndexed { i, item -> appendLine("$item • ${answers[responses[i]]}") }
    }

    Column(Modifier.safeDrawingPadding().padding(horizontal = 20.dp, vertical = 8.dp)) {
        TextButton(onClick = { if (preview != null) preview = null else close() }) {
            Text(if (preview == null) "Back to library" else "Back to diagnostics")
        }
        val panelScroll = rememberScrollState()
        val previewScroll = rememberScrollState()
        val scroll = if (preview == null) panelScroll else previewScroll
        Column(Modifier.fillMaxSize().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(12.dp)) body@{
            val text = preview
            if (text != null) {
                Text("Report preview", style = MaterialTheme.typography.headlineSmall)
                Text("Only this text goes to the app you choose.")
                SelectionContainer { Text(text) }
                if (shareFailed) Text("Sharing unavailable. Select and copy the text instead.")
                Button(onClick = {
                    val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    shareFailed = runCatching {
                        context.startActivity(Intent.createChooser(intent, "Share diagnostics"))
                    }.isFailure
                }) { Text("Share report") }
                return@body
            }

            Text("Diagnostics Center", style = MaterialTheme.typography.headlineSmall)
            OutlinedButton(enabled = job == null && build != "Reading build…", onClick = { preview = report() }) { Text("Preview report") }
            Text("Latest gameplay", style = MaterialTheme.typography.titleLarge)
            Text(gameplay)
            Text("Touch-to-display latency and speaker quality require physical checks.")
            HorizontalDivider()
            Text("Offline checks", style = MaterialTheme.typography.titleLarge)
            Text("Synthetic CPU, video and audio at full speed without display or speakers. Keep your phone cool and use the same power mode for comparisons.")
            Text(status)
            if (comparison.isNotEmpty()) Text(comparison)
            Text("Disposable saves • $integrity")
            if (job != null) {
                if (step >= 0) Text(if (step < DiagnosticProbe.WARMUP) "Warming up…"
                    else "Measured frames ${step - DiagnosticProbe.WARMUP}/${DiagnosticProbe.SAMPLES}")
                OutlinedButton(onClick = { job?.cancel() }) { Text("Cancel") }
            } else {
                Button(onClick = {
                    LatestChecks.result = null
                    result = null
                    status = "Benchmark running"
                    step = 0
                    job = scope.launch {
                        try {
                            val measured = withContext(Dispatchers.Default) {
                                val coroutine = currentCoroutineContext()
                                DiagnosticProbe.run(context.cacheDir) {
                                    coroutine.ensureActive()
                                    step = it
                                }
                            }
                            LatestChecks.result = measured
                            result = measured
                            status = measured.summary()
                            integrity = if (measured.savesOk) "Passed" else "Failed"
                            LatestChecks.integrity = integrity
                        } catch (e: CancellationException) {
                            status = "Benchmark cancelled"
                            throw e
                        } catch (_: Exception) {
                            status = "Benchmark failed • check native frame and audio contracts"
                        } finally {
                            job = null
                        }
                    }
                }) { Text("Run benchmark") }
                if (installed != null) result?.takeIf { it.savesOk }?.let { measured ->
                    OutlinedButton(onClick = {
                        val selected = ProbeBaseline.select(installed, measured)
                        prefs.edit().putString("baseline-v2", selected.encode()).apply()
                        baseline = selected
                    }) { Text(if (baseline == null) "Set as known good" else "Replace known good") }
                }
                Text("Reopens scratch SRAM, damages a copy, checks rejection and restores a synthetic state. Your saves stay untouched.")
                OutlinedButton(onClick = {
                    step = -1
                    job = scope.launch {
                        try {
                            val ok = withContext(Dispatchers.IO) { DiagnosticProbe.checkSaves(context.cacheDir) }
                            integrity = if (ok) "Passed" else "Failed"
                            LatestChecks.integrity = integrity
                        } finally {
                            job = null
                        }
                    }
                }) { Text("Check save integrity") }
            }
            HorizontalDivider()
            Text("Guided 60-minute soak", style = MaterialTheme.typography.titleLarge)
            Text("Start, then play at 1× with audio on. Aim for one uninterrupted hour. Return here to record observations. Active play checkpoints every 15 seconds and on pause. A new run clears previous observations.")
            Text(soak.summary().substringBefore("\nCumulative"))
            if (soak.active) {
                OutlinedButton(onClick = { SoakMonitor.stop() }) { Text("Stop recording") }
            } else {
                Button(onClick = {
                    responses = List(checks.size) { 0 }
                    val editor = prefs.edit()
                    checks.indices.forEach { editor.remove("${BuildConfig.VERSION_CODE}.$it") }
                    editor.apply()
                    SoakMonitor.start()
                    close()
                }) { Text(if (soak.elapsed > 0) "Start new soak" else "Start soak") }
            }
            Text("Tap each item to cycle through Untested, Pass and Issue.")
            checks.forEachIndexed { i, item ->
                OutlinedButton(onClick = {
                    val next = (responses[i] + 1) % answers.size
                    responses = responses.toMutableList().also { it[i] = next }
                    prefs.edit().putInt("${BuildConfig.VERSION_CODE}.$i", next).apply()
                }, modifier = Modifier.fillMaxWidth()) { Text("$item • ${answers[responses[i]]}") }
            }
            HorizontalDivider()
            Text("Installed build", style = MaterialTheme.typography.titleLarge)
            SelectionContainer { Text(build) }
            OutlinedButton(enabled = job == null && build != "Reading build…", onClick = { preview = report() }) { Text("Preview report") }
        }
    }
}
