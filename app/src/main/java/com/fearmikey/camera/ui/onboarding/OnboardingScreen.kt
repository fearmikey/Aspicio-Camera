package com.fearmikey.camera.ui.onboarding

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HdrOn
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.Portrait
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.ScreenRotationAlt
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.fearmikey.camera.R
import com.fearmikey.camera.domain.model.CameraFacts
import com.fearmikey.camera.domain.model.CameraShortcut
import com.fearmikey.camera.domain.model.DeviceReport
import com.fearmikey.camera.domain.model.FeatureLevel
import com.fearmikey.camera.domain.model.FeatureSupport
import com.fearmikey.camera.domain.model.SecureLaunch
import com.fearmikey.camera.domain.model.ZoomEnhanceBackend
import com.fearmikey.camera.domain.model.ZoomEnhanceCheck
import com.fearmikey.camera.domain.model.ZoomEnhanceProblem
import com.fearmikey.camera.ui.camera.DeviceCheckUiState
import com.fearmikey.camera.ui.settings.LanguageDialog
import com.fearmikey.camera.ui.settings.currentLanguageName
import com.fearmikey.camera.ui.theme.ViewfinderTheme
import com.fearmikey.camera.ui.util.labelRes
import kotlin.math.roundToInt

/** The setup's pages, in order. */
enum class OnboardingStep { WELCOME, PERMISSIONS, SHORTCUT, CHECK, CALIBRATION }

private val LOCATION_PERMISSIONS = arrayOf(
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
)

/** A refusal that comes back faster than this was Android's own (it no longer shows the dialog). */
private const val INSTANT_DENIAL_MS = 400L

/** Android 13+ asks for notifications at run time; before that they are on unless turned off. */
private val NOTIFICATIONS_ASKED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

/** Only requested while [PermissionStatus.notifications] is false, so never below Android 13. */
@SuppressLint("InlinedApi")
private const val NOTIFICATION_PERMISSION = Manifest.permission.POST_NOTIFICATIONS

/**
 * Which of the app's permissions are granted. [notifications] (the "What's new" notification
 * after an update, WhatsNewNotifier) is true below Android 13, where no permission exists.
 */
data class PermissionStatus(
    val camera: Boolean,
    val microphone: Boolean,
    val location: Boolean,
    val notifications: Boolean = true,
) {
    companion object {
        fun read(context: Context): PermissionStatus {
            fun granted(permission: String) =
                ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
            return PermissionStatus(
                camera = granted(Manifest.permission.CAMERA),
                microphone = granted(Manifest.permission.RECORD_AUDIO),
                location = LOCATION_PERMISSIONS.any(::granted),
                notifications = !NOTIFICATIONS_ASKED || granted(NOTIFICATION_PERMISSION),
            )
        }
    }
}

/**
 * The first-launch setup, shown by MainActivity instead of the camera until it is finished or
 * skipped ([onFinish]): welcome, permissions (camera required; microphone and location
 * optional), the power button's double press ([ShortcutSetup]) and the device check
 * ([deviceCheck], started by [onRunDeviceCheck]) that decides whether Zoom Enhance is offered.
 * No camera is open while it shows.
 *
 * @param locationTagging the "Save location" setting; [onEnableLocation] turns it on once the
 *   location permission is granted.
 * @param calibrationOffered the last page suggests calibrating stabilization; without it the setup ends before.
 * @param zoomEnhance the Zoom Enhance setting, offered when the check passes.
 */
@Composable
fun OnboardingScreen(
    locationTagging: Boolean,
    zoomEnhance: Boolean,
    deviceCheck: DeviceCheckUiState,
    onEnableLocation: () -> Unit,
    onRunDeviceCheck: () -> Unit,
    onZoomEnhanceChange: (Boolean) -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
    calibrationOffered: Boolean = false,
    calibrated: Boolean = false,
    onCalibrate: () -> Unit = {},
) {
    val context = LocalContext.current
    val activity = context as? Activity
    var step by rememberSaveable { mutableStateOf(OnboardingStep.WELCOME) }
    var permissions by remember { mutableStateOf(PermissionStatus.read(context)) }
    var shortcut by remember { mutableStateOf(ShortcutSetup.read(context)) }
    // Permissions Android no longer asks for: only its settings can grant them.
    var blocked by remember { mutableStateOf(emptySet<String>()) }
    var requestedAt by remember { mutableLongStateOf(0L) }
    val locationOn by rememberUpdatedState(locationTagging)

    // Back from a system dialog or a settings page: what is granted or chosen may have changed.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissions = PermissionStatus.read(context)
                shortcut = ShortcutSetup.read(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val openAppSettings = {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissions = PermissionStatus.read(context)
        if (LOCATION_PERMISSIONS.any { result[it] == true } && !locationOn) onEnableLocation()
        val refused = result.filterValues { !it }.keys.filter { activity?.shouldShowRequestPermissionRationale(it) == false }
        blocked = blocked - result.filterValues { it }.keys + refused
        // Refused at once, without a dialog: Android has stopped asking, so go where it can be changed.
        if (refused.isNotEmpty() && SystemClock.elapsedRealtime() - requestedAt < INSTANT_DENIAL_MS) openAppSettings()
    }
    val request: (Array<String>) -> Unit = { wanted ->
        if (wanted.any { it in blocked }) {
            openAppSettings()
        } else {
            requestedAt = SystemClock.elapsedRealtime()
            launcher.launch(wanted)
        }
    }

    BackHandler(enabled = step != OnboardingStep.WELCOME) {
        step = OnboardingStep.entries[step.ordinal - 1]
    }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 24.dp, vertical = 16.dp)
        ) {
            StepDots(step, OnboardingStep.entries.filter { it != OnboardingStep.CALIBRATION || calibrationOffered || step == it })
            AnimatedContent(
                targetState = step,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "onboarding step",
                modifier = Modifier.weight(1f),
            ) { shown ->
                when (shown) {
                    OnboardingStep.WELCOME -> WelcomePage(
                        onStart = { step = OnboardingStep.PERMISSIONS },
                        onSkip = onFinish,
                    )
                    OnboardingStep.PERMISSIONS -> PermissionsPage(
                        permissions = permissions,
                        locationTagging = locationTagging,
                        onAllowCamera = { request(arrayOf(Manifest.permission.CAMERA)) },
                        onAllowMicrophone = { request(arrayOf(Manifest.permission.RECORD_AUDIO)) },
                        onAllowLocation = { if (permissions.location) onEnableLocation() else request(LOCATION_PERMISSIONS) },
                        onAllowNotifications = { request(arrayOf(NOTIFICATION_PERMISSION)) },
                        onAllowRequired = {
                            // In one go: camera and microphone, as the camera screen itself asks, then
                            // notifications, so "What's new" works without finding its own row.
                            request(
                                listOfNotNull(
                                    Manifest.permission.CAMERA,
                                    Manifest.permission.RECORD_AUDIO.takeIf { !permissions.microphone && it !in blocked },
                                    NOTIFICATION_PERMISSION.takeIf { !permissions.notifications && it !in blocked },
                                ).toTypedArray()
                            )
                        },
                        onContinue = { step = OnboardingStep.SHORTCUT },
                    )
                    OnboardingStep.SHORTCUT -> ShortcutPage(
                        status = shortcut,
                        onPick = { ShortcutSetup.pickDefault(context, it) },
                        onOpenApp = { ShortcutSetup.openAppInfo(context, it) },
                        onOpenGestureSettings = { ShortcutSetup.openGestureSettings(context) },
                        onContinue = { step = OnboardingStep.CHECK },
                    )
                    OnboardingStep.CHECK -> {
                        LaunchedEffect(Unit) { onRunDeviceCheck() }
                        DeviceCheckPage(
                            state = deviceCheck,
                            zoomEnhance = zoomEnhance,
                            onZoomEnhanceChange = onZoomEnhanceChange,
                            more = calibrationOffered,
                            onFinish = { if (calibrationOffered) step = OnboardingStep.CALIBRATION else onFinish() },
                        )
                    }
                    OnboardingStep.CALIBRATION -> CalibrationPage(calibrated, onCalibrate = onCalibrate, onFinish = onFinish)
                }
            }
        }
    }
}

/** Where the setup is: one dot per page, the current one wider. */
@Composable
private fun StepDots(step: OnboardingStep, steps: List<OnboardingStep> = OnboardingStep.entries) {
    val description = stringResource(R.string.setup_step, steps.indexOf(step) + 1, steps.size)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        steps.forEach {
            val current = it == step
            Box(
                Modifier
                    .height(6.dp)
                    .width(if (current) 20.dp else 6.dp)
                    .background(
                        if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest,
                        CircleShape,
                    )
            )
        }
    }
}

/** One page: icon, title and text above [content] (scrolls), the buttons fixed at the bottom. */
@Composable
private fun PageScaffold(
    icon: ImageVector,
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    primaryEnabled: Boolean = true,
    secondaryLabel: String? = null,
    onSecondary: () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit = {},
) {
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(32.dp))
            Box(
                Modifier
                    .size(64.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(32.dp))
            }
            Spacer(Modifier.height(24.dp))
            Text(title, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(12.dp))
            Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(24.dp))
            content()
            Spacer(Modifier.height(16.dp))
        }
        Button(
            onClick = onPrimary,
            enabled = primaryEnabled,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp),
        ) { Text(primaryLabel) }
        if (secondaryLabel != null) {
            TextButton(onClick = onSecondary, modifier = Modifier.fillMaxWidth()) { Text(secondaryLabel) }
        } else {
            Spacer(Modifier.height(48.dp)) // the primary button stays where it is from page to page
        }
    }
}

/** A rounded card of [InfoRow]s, like a settings group. */
@Composable
private fun InfoCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 4.dp), content = content)
    }
}

@Composable
private fun InfoRow(
    icon: ImageVector,
    title: String,
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (trailing != null) {
            Spacer(Modifier.width(12.dp))
            trailing()
        }
    }
}

@Composable
private fun DoneMark(description: String) {
    Icon(Icons.Filled.CheckCircle, contentDescription = description, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
}

@Composable
private fun RowButton(label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) { Text(label) }
}

@Composable
private fun WelcomePage(onStart: () -> Unit, onSkip: () -> Unit) {
    PageScaffold(
        icon = Icons.Outlined.CameraAlt,
        title = stringResource(R.string.setup_welcome),
        body = stringResource(R.string.setup_welcome_text),
        primaryLabel = stringResource(R.string.setup_start),
        onPrimary = onStart,
        secondaryLabel = stringResource(R.string.setup_skip),
        onSecondary = onSkip,
    ) {
        // The same choice as in Settings > General. The page stays (step is saved) and comes back in the new language.
        var choosing by rememberSaveable { mutableStateOf(false) }
        InfoCard {
            InfoRow(
                Icons.Outlined.Language, stringResource(R.string.language), currentLanguageName(),
                Modifier.clickable(role = Role.Button) { choosing = true },
            )
        }
        if (choosing) LanguageDialog(onDismiss = { choosing = false })
    }
}

@Composable
private fun PermissionsPage(
    permissions: PermissionStatus,
    locationTagging: Boolean,
    onAllowCamera: () -> Unit,
    onAllowMicrophone: () -> Unit,
    onAllowLocation: () -> Unit,
    onAllowNotifications: () -> Unit,
    onAllowRequired: () -> Unit,
    onContinue: () -> Unit,
    askNotifications: Boolean = NOTIFICATIONS_ASKED,
) {
    PageScaffold(
        icon = Icons.Outlined.Lock,
        title = stringResource(R.string.permissions),
        body = stringResource(R.string.permissions_text),
        primaryLabel = when {
            permissions.camera -> stringResource(R.string.continue_button)
            askNotifications && !permissions.notifications -> stringResource(R.string.permissions_allow_access)
            else -> stringResource(R.string.permissions_allow_camera_microphone)
        },
        onPrimary = if (permissions.camera) onContinue else onAllowRequired,
    ) {
        InfoCard {
            InfoRow(Icons.Outlined.CameraAlt, stringResource(R.string.permission_camera), stringResource(R.string.permission_camera_text)) {
                if (permissions.camera) DoneMark(stringResource(R.string.permission_allowed)) else RowButton(stringResource(R.string.permission_allow), onAllowCamera)
            }
            InfoRow(Icons.Outlined.Mic, stringResource(R.string.microphone), stringResource(R.string.permission_microphone_text)) {
                if (permissions.microphone) DoneMark(stringResource(R.string.permission_allowed)) else RowButton(stringResource(R.string.permission_allow), onAllowMicrophone)
            }
            InfoRow(
                Icons.Outlined.LocationOn, stringResource(R.string.permission_location),
                stringResource(R.string.permission_location_text),
            ) {
                if (permissions.location && locationTagging) DoneMark(stringResource(R.string.option_on)) else RowButton(stringResource(R.string.permission_turn_on), onAllowLocation)
            }
            if (askNotifications) {
                InfoRow(
                    Icons.Outlined.Notifications, stringResource(R.string.permission_notifications),
                    stringResource(R.string.permission_notifications_text),
                ) {
                    if (permissions.notifications) DoneMark(stringResource(R.string.permission_allowed)) else RowButton(stringResource(R.string.permission_allow), onAllowNotifications)
                }
            }
        }
    }
}

@Composable
private fun ShortcutPage(
    status: ShortcutStatus,
    onPick: (String) -> Unit,
    onOpenApp: (String) -> Unit,
    onOpenGestureSettings: () -> Unit,
    onContinue: () -> Unit,
) {
    PageScaffold(
        icon = Icons.Outlined.PowerSettingsNew,
        title = stringResource(R.string.shortcut_title),
        body = if (status.allSet) {
            stringResource(R.string.shortcut_text_set)
        } else {
            stringResource(R.string.shortcut_text)
        },
        primaryLabel = stringResource(R.string.continue_button),
        onPrimary = onContinue,
    ) {
        if (status.gestureOff) {
            InfoCard {
                InfoRow(
                    Icons.Outlined.ErrorOutline, stringResource(R.string.shortcut_off),
                    stringResource(R.string.shortcut_off_text),
                ) { RowButton(stringResource(R.string.settings), onOpenGestureSettings) }
            }
            Spacer(Modifier.height(12.dp))
        }
        InfoCard {
            HandlerRow(Icons.Outlined.LockOpen, stringResource(R.string.shortcut_unlocked), status.unlocked, CameraShortcut.ACTION_STILL_IMAGE_CAMERA, onPick, onOpenApp)
            HandlerRow(Icons.Outlined.Lock, stringResource(R.string.shortcut_locked), status.locked, SecureLaunch.ACTION_STILL_IMAGE_CAMERA_SECURE, onPick, onOpenApp)
        }
        val hints = buildList {
            if (!status.allSet) add(stringResource(R.string.shortcut_hint_name))
            if (status.unlocked.target == CameraShortcut.Target.OTHER_APP || status.locked.target == CameraShortcut.Target.OTHER_APP) {
                add(stringResource(R.string.shortcut_hint_other))
            }
        }
        hints.forEach {
            Spacer(Modifier.height(12.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
        }
    }
}

@Composable
private fun HandlerRow(
    icon: ImageVector,
    title: String,
    handler: ShortcutHandler,
    action: String,
    onPick: (String) -> Unit,
    onOpenApp: (String) -> Unit,
) {
    when (handler.target) {
        CameraShortcut.Target.THIS_APP -> InfoRow(icon, title, stringResource(R.string.shortcut_opens_this)) { DoneMark(stringResource(R.string.shortcut_set)) }
        CameraShortcut.Target.ASK -> InfoRow(icon, title, stringResource(R.string.shortcut_will_ask)) {
            RowButton(stringResource(R.string.shortcut_choose)) { onPick(action) }
        }
        CameraShortcut.Target.OTHER_APP -> InfoRow(icon, title, handler.label?.let { stringResource(R.string.shortcut_opens_other, it) } ?: stringResource(R.string.shortcut_opens_another)) {
            handler.packageName?.let { other -> RowButton(stringResource(R.string.shortcut_change)) { onOpenApp(other) } }
        }
    }
}

@Composable
private fun DeviceCheckPage(
    state: DeviceCheckUiState,
    zoomEnhance: Boolean,
    onZoomEnhanceChange: (Boolean) -> Unit,
    onFinish: () -> Unit,
    /** Another page follows. */
    more: Boolean = false,
) {
    val report = state.report
    PageScaffold(
        icon = Icons.Outlined.Memory,
        title = stringResource(R.string.check_title),
        body = if (report == null) {
            stringResource(R.string.check_text)
        } else {
            stringResource(R.string.check_text_done)
        },
        primaryLabel = if (state.running) stringResource(R.string.check_running) else if (more) stringResource(R.string.continue_button) else stringResource(R.string.setup_open_camera),
        onPrimary = onFinish,
        primaryEnabled = !state.running,
        secondaryLabel = if (state.running) stringResource(R.string.check_skip) else null,
        onSecondary = onFinish,
    ) {
        if (report == null) {
            if (state.running) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 16.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    Spacer(Modifier.width(16.dp))
                    Text(
                        stringResource(state.step?.labelRes ?: R.string.check_starting),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        } else {
            InfoCard {
                ZoomEnhanceRow(report.zoomEnhance, zoomEnhance, onZoomEnhanceChange)
                // Only where this phone's memory makes a difference.
                when (report.limits.hdr) {
                    FeatureLevel.FULL -> Unit
                    FeatureLevel.LIGHT -> InfoRow(Icons.Outlined.HdrOn, stringResource(R.string.check_hdr), stringResource(R.string.check_hdr_light))
                    FeatureLevel.OFF -> InfoRow(Icons.Outlined.HdrOn, stringResource(R.string.check_hdr), stringResource(R.string.check_hdr_off))
                }
                when (report.limits.portraitDepth) {
                    FeatureLevel.FULL -> Unit
                    FeatureLevel.LIGHT -> InfoRow(Icons.Outlined.Portrait, stringResource(R.string.mode_portrait), stringResource(R.string.check_portrait_light))
                    FeatureLevel.OFF -> InfoRow(Icons.Outlined.Portrait, stringResource(R.string.mode_portrait), stringResource(R.string.check_portrait_off))
                }
                report.camera?.let { camera ->
                    InfoRow(
                        Icons.Outlined.Tune, stringResource(R.string.check_manual),
                        if (camera.manualExposure) stringResource(R.string.check_manual_yes) else stringResource(R.string.check_manual_no),
                    )
                    InfoRow(Icons.Outlined.Photo, stringResource(R.string.format_raw_jpeg), if (camera.raw) stringResource(R.string.check_supported) else stringResource(R.string.check_not_supported))
                    InfoRow(
                        Icons.Outlined.SlowMotionVideo, stringResource(R.string.mode_slow_motion),
                        if (camera.slowMotionFps > 0) stringResource(R.string.check_slow_motion, camera.slowMotionFps) else stringResource(R.string.check_not_supported),
                    )
                }
            }
        }
    }
}

/** The optional calibration (StabilizerCalibrationActivity), as easy to leave out as to do. */
@Composable
private fun CalibrationPage(done: Boolean, onCalibrate: () -> Unit, onFinish: () -> Unit) {
    PageScaffold(
        icon = if (done) Icons.Filled.CheckCircle else Icons.Outlined.ScreenRotationAlt,
        title = stringResource(R.string.calibration_title),
        body = if (done) {
            stringResource(R.string.calibration_done)
        } else {
            stringResource(R.string.calibration_text)
        },
        primaryLabel = if (done) stringResource(R.string.setup_open_camera) else stringResource(R.string.calibration_start),
        onPrimary = if (done) onFinish else onCalibrate,
        secondaryLabel = if (done) null else stringResource(R.string.not_now),
        onSecondary = onFinish,
    )
}

/** Zoom Enhance's verdict; where it works the whole row is its switch. */
@Composable
private fun ZoomEnhanceRow(check: ZoomEnhanceCheck, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val available = check.support == FeatureSupport.AVAILABLE
    InfoRow(
        Icons.Outlined.AutoAwesome,
        stringResource(R.string.zoom_enhance),
        zoomEnhanceSummary(check),
        modifier = if (available) Modifier.toggleable(value = enabled, role = Role.Switch, onValueChange = onChange) else Modifier,
        trailing = if (available) {
            { Switch(checked = enabled, onCheckedChange = null) } // the row toggles (one accessibility node)
        } else null,
    )
}

@Composable
private fun zoomEnhanceSummary(check: ZoomEnhanceCheck): String = when {
    check.support == FeatureSupport.AVAILABLE -> {
        val time = check.secondsPerPhoto?.let {
            val works = when (check.backend) {
                ZoomEnhanceBackend.GPU -> R.string.check_zoom_enhance_time_gpu
                ZoomEnhanceBackend.NNAPI -> R.string.check_zoom_enhance_time_npu
                else -> R.string.check_zoom_enhance_time
            }
            stringResource(works, it.roundToInt().coerceAtLeast(1))
        }
        listOfNotNull(stringResource(R.string.check_zoom_enhance), time).joinToString(" ")
    }
    check.problem == ZoomEnhanceProblem.TOO_SLOW -> stringResource(R.string.check_zoom_enhance_slow)
    else -> stringResource(R.string.check_zoom_enhance_failed)
}

// ---------------------------------------------------------------------
// Previews
// ---------------------------------------------------------------------

@Composable
private fun PagePreview(step: OnboardingStep, content: @Composable () -> Unit) {
    ViewfinderTheme {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 16.dp)) {
                StepDots(step)
                content()
            }
        }
    }
}

@Preview(name = "Onboarding: welcome", widthDp = 393, heightDp = 852)
@Composable
private fun WelcomePagePreview() {
    PagePreview(OnboardingStep.WELCOME) { WelcomePage(onStart = {}, onSkip = {}) }
}

@Preview(name = "Onboarding: permissions", widthDp = 393, heightDp = 852)
@Composable
private fun PermissionsPagePreview() {
    PagePreview(OnboardingStep.PERMISSIONS) {
        PermissionsPage(
            permissions = PermissionStatus(camera = true, microphone = false, location = false),
            locationTagging = false,
            onAllowCamera = {}, onAllowMicrophone = {}, onAllowLocation = {}, onAllowNotifications = {},
            onAllowRequired = {}, onContinue = {}, askNotifications = true,
        )
    }
}

@Preview(name = "Onboarding: power button", widthDp = 393, heightDp = 852)
@Composable
private fun ShortcutPagePreview() {
    PagePreview(OnboardingStep.SHORTCUT) {
        ShortcutPage(
            status = ShortcutStatus(
                unlocked = ShortcutHandler(CameraShortcut.Target.THIS_APP),
                locked = ShortcutHandler(CameraShortcut.Target.OTHER_APP, "Pixel Camera", "com.example.camera"),
                gestureOff = true,
            ),
            onPick = {}, onOpenApp = {}, onOpenGestureSettings = {}, onContinue = {},
        )
    }
}

@Preview(name = "Onboarding: device check", widthDp = 393, heightDp = 852)
@Composable
private fun DeviceCheckPagePreview() {
    PagePreview(OnboardingStep.CHECK) {
        DeviceCheckPage(
            state = DeviceCheckUiState(
                report = DeviceReport(
                    zoomEnhance = ZoomEnhanceCheck(FeatureSupport.AVAILABLE, ZoomEnhanceBackend.GPU, 8.0),
                    camera = CameraFacts(manualExposure = true, raw = true, slowMotionFps = 240),
                ),
            ),
            zoomEnhance = true,
            onZoomEnhanceChange = {},
            onFinish = {},
        )
    }
}

@Preview(name = "Onboarding: calibration", widthDp = 393, heightDp = 852)
@Composable
private fun CalibrationPagePreview() {
    PagePreview(OnboardingStep.CALIBRATION) { CalibrationPage(done = false, onCalibrate = {}, onFinish = {}) }
}

@Preview(name = "Onboarding: device check running", widthDp = 393, heightDp = 852)
@Composable
private fun DeviceCheckRunningPreview() {
    PagePreview(OnboardingStep.CHECK) {
        DeviceCheckPage(
            state = DeviceCheckUiState(running = true, step = com.fearmikey.camera.domain.model.DeviceCheckStep.ZOOM_ENHANCE),
            zoomEnhance = false,
            onZoomEnhanceChange = {},
            onFinish = {},
        )
    }
}
