package com.freesmoothvideo.app.home

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.freesmoothvideo.app.R
import com.freesmoothvideo.app.fillDarkScreen
import com.freesmoothvideo.app.player.PlayerActivity
import com.freesmoothvideo.app.probe.ProbeActivity

/** The first screen: pick a video. Neither way of picking needs a permission. */
class HomeActivity : ComponentActivity() {
    private val gallery = registerForActivityResult(PickVisualMedia(), ::play)
    private val files = registerForActivityResult(OpenDocument(), ::play)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fillDarkScreen()
        setContent { MaterialTheme(darkColorScheme()) { Screen() } }
    }

    private fun play(video: Uri?) {
        startActivity(PlayerActivity.intent(this, video ?: return))
    }

    private fun pick(open: () -> Unit) = try {
        open()
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, R.string.home_no_app, Toast.LENGTH_LONG).show()
    }

    @Composable
    private fun Screen() = Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 480.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.home_intro))
            Button({ pick { gallery.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly)) } }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.home_gallery))
            }
            // Some file apps do not know MKV as a video.
            OutlinedButton({ pick { files.launch(arrayOf("video/*", "application/x-matroska", "application/octet-stream")) } }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.home_files))
            }
            TextButton({ startActivity(Intent(this@HomeActivity, ProbeActivity::class.java)) }) {
                Text(stringResource(R.string.home_speed_test))
            }
        }
    }
}
