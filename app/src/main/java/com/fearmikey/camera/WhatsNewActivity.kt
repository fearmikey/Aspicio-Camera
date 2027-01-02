package com.fearmikey.camera

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.fearmikey.camera.ui.theme.CameraAppTheme
import com.fearmikey.camera.ui.util.AppLanguage

/**
 * "What's new": this version's release notes (the fastlane changelog shipped as
 * WhatsNew.NOTES_ASSET). Opened by the notification WhatsNewNotifier posts after an update and by
 * Settings > About > What's new. Read from the APK: no network.
 */
class WhatsNewActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val notes = WhatsNewNotifier.readNotes(this)
        setContent {
            CameraAppTheme {
                WhatsNewScreen(
                    versionName = BuildConfig.VERSION_NAME,
                    notes = notes,
                    onBack = ::finish,
                    onFullChangelog = ::openChangelog,
                )
            }
        }
    }

    /** The full changelog on GitHub, in the browser (the app itself has no network access). */
    private fun openChangelog() {
        val intent = Intent(Intent.ACTION_VIEW, AppLinks.CHANGELOG.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_app_to_open_url, AppLinks.CHANGELOG), Toast.LENGTH_LONG).show()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhatsNewScreen(versionName: String, notes: String?, onBack: () -> Unit, onFullChangelog: () -> Unit) {
    val barColor = MaterialTheme.colorScheme.surfaceContainer
    Scaffold(
        containerColor = barColor,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.whats_new)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = barColor),
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceBright,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(20.dp)) {
                    Text(
                        stringResource(R.string.whats_new_version, versionName),
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        notes ?: stringResource(R.string.whats_new_no_notes),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            OutlinedButton(
                onClick = onFullChangelog,
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.whats_new_full_changelog)) }
        }
    }
}

@Preview(name = "What's new", widthDp = 393, heightDp = 852)
@Composable
private fun WhatsNewScreenPreview() {
    CameraAppTheme {
        WhatsNewScreen(
            versionName = "1.4.0",
            notes = "• HDR video (10-bit HLG) and H.265 video format\n• Ultra HDR photos; Rich color (Display P3) option",
            onBack = {},
            onFullChangelog = {},
        )
    }
}
