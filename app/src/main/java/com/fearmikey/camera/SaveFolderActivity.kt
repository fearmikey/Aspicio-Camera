package com.fearmikey.camera

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.fearmikey.camera.data.repository.UserPreferencesRepository
import com.fearmikey.camera.domain.model.UserPreferences
import com.fearmikey.camera.ui.settings.SaveFolderScreen
import com.fearmikey.camera.ui.theme.CameraAppTheme
import com.fearmikey.camera.ui.util.AppLanguage
import kotlinx.coroutines.launch

/** Settings > General > Save folder: which folder new photos and videos go to, also per type. */
class SaveFolderActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val repository = UserPreferencesRepository(this)
        setContent {
            val prefs by remember { repository.userPreferencesFlow }.collectAsState(initial = UserPreferences())
            val scope = rememberCoroutineScope()
            CameraAppTheme {
                SaveFolderScreen(
                    folders = prefs.saveFolders,
                    onDefault = { scope.launch { repository.updateSaveFolder(it) } },
                    onKind = { kind, folder -> scope.launch { repository.updateSaveFolder(kind, folder) } },
                    onBack = ::finish,
                )
            }
        }
    }
}
