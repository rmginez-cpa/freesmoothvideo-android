package com.freesmoothvideo.app.probe

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.freesmoothvideo.app.BuildConfig
import com.freesmoothvideo.app.R
import com.freesmoothvideo.app.fillDarkScreen
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Measures the phone and shows a report the user can share. */
class ProbeActivity : ComponentActivity(), SurfaceHolder.Callback {
    private enum class Mode { QUICK, FULL, PREVIEW }

    private val glThread = HandlerThread("smooth-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val glScope by lazy { CoroutineScope(SupervisorJob() + Handler(glThread.looper).asCoroutineDispatcher().immediate) }
    private val reportFile by lazy { File(filesDir, "speed-test.txt") }

    private var running by mutableStateOf<Mode?>(null)
    private var status by mutableStateOf("")
    private var report by mutableStateOf<String?>(null)
    private var holder by mutableStateOf<SurfaceHolder?>(null)
    private var job: Job? = null

    /** What to tell the user once a stopped test has really ended. */
    private var stopMessage: String? = null
    private var screenWidth = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fillDarkScreen()
        screenWidth = resources.configuration.smallestScreenWidthDp
        report = runCatching { reportFile.readText() }.getOrNull()
        setContent { MaterialTheme(darkColorScheme()) { Screen() } }
    }

    override fun onStop() {
        super.onStop()
        stop(getString(R.string.probe_stopped))
    }

    override fun onDestroy() {
        super.onDestroy()
        glScope.cancel()
        glThread.quitSafely()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (newConfig.smallestScreenWidthDp != screenWidth) {
            screenWidth = newConfig.smallestScreenWidthDp
            if (running == Mode.QUICK || running == Mode.FULL) stop(getString(R.string.probe_folded))
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // The buffers get the video's size and the screen hardware scales them.
        if (width != ProbeRunner.WIDTH || height != ProbeRunner.HEIGHT) {
            holder.setFixedSize(ProbeRunner.WIDTH, ProbeRunner.HEIGHT)
            return
        }
        val first = this.holder == null
        this.holder = holder
        if (first && BuildConfig.DEBUG) {
            // Lets tools/emulator-smoke.sh start a test without touching the screen.
            intent.getStringExtra("autorun")?.let { start(Mode.valueOf(it)) }
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        this.holder = null
        // Drawing must have ended when this method returns.
        val ended = stop(getString(R.string.probe_stopped)) ?: return
        ended.await(2, TimeUnit.SECONDS)
    }

    private fun start(mode: Mode) {
        val surface = holder?.surface ?: return
        if (running != null) return
        running = mode
        status = ""
        stopMessage = null
        // An old report must not look like the result of this test.
        if (mode != Mode.PREVIEW) report = null
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val runner = ProbeRunner(
            surface, window.decorView.display, ScreenRate(this, surface), PhoneHealth(applicationContext),
            BuildConfig.VERSION_NAME + " " + BuildConfig.BUILD_TYPE, describeTest(mode), describePhone(),
        ) { status = it }
        job = glScope.launch {
            var ending: String? = null
            try {
                if (mode == Mode.PREVIEW) {
                    runner.preview()
                } else {
                    val text = runner.test(full = mode == Mode.FULL).text()
                    reportFile.writeText(text)
                    report = text
                    ending = ""
                    if (BuildConfig.DEBUG) text.lines().forEach { Log.i(TAG, it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Test failed", e)
                ending = getString(R.string.probe_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                val message = ending
                runOnUiThread {
                    (message ?: stopMessage)?.let { status = it }
                    running = null
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    /** Returns a latch that opens when drawing has ended, or null when nothing was running. */
    private fun stop(message: String): CountDownLatch? {
        // A cancelled job may still be drawing, so wait for it as well.
        val current = job?.takeIf { !it.isCompleted } ?: return null
        if (current.isActive) {
            stopMessage = if (running == Mode.PREVIEW) "" else message
            status = stopMessage.orEmpty()
        }
        val ended = CountDownLatch(1)
        current.invokeOnCompletion { ended.countDown() }
        current.cancel()
        return ended
    }

    private fun describeTest(mode: Mode): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())
        return (if (mode == Mode.FULL) "Full test" else "Quick test") + ", " + time
    }

    /** Model and screen facts only, nothing that identifies the owner. */
    private fun describePhone(): List<String> {
        val display = window.decorView.display
        val chip = if (Build.VERSION.SDK_INT >= 31) ", chip ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else ""
        val modes = display.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${"%.0f".format(it.refreshRate)}" }
        return listOf(
            "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})$chip",
            "Screen modes $modes",
            PhoneHealth(applicationContext).describe(),
        )
    }

    private fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.probe_report_subject))
            .putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, null))
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.probe_report_subject), text))
        // Newer versions of Android show their own message.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.probe_copied, Toast.LENGTH_SHORT).show()
    }

    @Composable
    private fun Screen() = Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.probe_title), style = MaterialTheme.typography.headlineSmall)
            AndroidView(
                factory = { SurfaceView(it).apply { holder.addCallback(this@ProbeActivity) } },
                // On wide screens the height is the limit, so the buttons stay in reach.
                modifier = Modifier.widthIn(max = (LocalConfiguration.current.screenHeightDp * 0.6f * 16 / 9).dp)
                    .fillMaxWidth().aspectRatio(16f / 9f),
            )
            val mode = running
            if (mode == null) {
                Text(stringResource(R.string.probe_intro))
                val ready = holder != null
                Button({ start(Mode.QUICK) }, enabled = ready) { Text(stringResource(R.string.probe_quick)) }
                Button({ start(Mode.FULL) }, enabled = ready) { Text(stringResource(R.string.probe_full)) }
                OutlinedButton({ start(Mode.PREVIEW) }, enabled = ready) { Text(stringResource(R.string.probe_preview)) }
            } else {
                Text(stringResource(if (mode == Mode.PREVIEW) R.string.probe_preview_hint else R.string.probe_quiet))
                OutlinedButton({ stop(getString(R.string.probe_stopped)) }) { Text(stringResource(R.string.probe_stop)) }
            }
            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.titleMedium)
            report?.takeIf { mode == null }?.let { text ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button({ share(text) }) { Text(stringResource(R.string.probe_share)) }
                    OutlinedButton({ copy(text) }) { Text(stringResource(R.string.probe_copy)) }
                }
                SelectionContainer {
                    Text(text, Modifier.horizontalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace, fontSize = 12.sp, softWrap = false)
                }
            }
        }
    }

    private companion object {
        const val TAG = "FreeSmoothVideo"
    }
}
