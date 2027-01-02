package com.fearmikey.camera.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import com.fearmikey.camera.ChoiceDialog
import com.fearmikey.camera.R
import com.fearmikey.camera.ui.theme.CameraAppTheme
import com.fearmikey.camera.ui.util.AppLanguage
import com.fearmikey.camera.ui.util.Language

// The language choice of the setup's first page and of Settings > General.

/** What the app is set to now: "Follow system" or the language's own name. */
@Composable
fun currentLanguageName(): String = languageName(AppLanguage.current(LocalContext.current))

@Composable
private fun languageName(language: Language?): String = language?.nativeName ?: stringResource(R.string.language_system)

/** "Follow system" and every [Language]. A pick restarts the activity, which comes back in that language. */
@Composable
fun LanguageDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    ChoiceDialog(
        title = stringResource(R.string.language),
        options = listOf(null) + Language.entries,
        selected = AppLanguage.current(context),
        label = { languageName(it) },
        onSelect = {
            onDismiss()
            AppLanguage.set(context, it)
        },
        onDismiss = onDismiss,
    )
}

@Preview
@Composable
private fun LanguageDialogPreview() {
    CameraAppTheme { LanguageDialog(onDismiss = {}) }
}
