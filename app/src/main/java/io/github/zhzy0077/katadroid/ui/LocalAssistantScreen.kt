package io.github.zhzy0077.katadroid.ui

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.zhzy0077.katadroid.R
import io.github.zhzy0077.katadroid.assistant.AssistantPreferences
import io.github.zhzy0077.katadroid.assistant.LocalAssistantService
import io.github.zhzy0077.katadroid.assistant.NextPlayerMode
import io.github.zhzy0077.katadroid.assistant.SUPPORTED_BOARD_SIZES
import io.github.zhzy0077.katadroid.ui.theme.GoColors

@Composable
internal fun LocalAssistantScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val state by LocalAssistantService.uiState.collectAsState()
    val projectionManager = remember { context.getSystemService(MediaProjectionManager::class.java) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var nextPlayer by remember { mutableStateOf(AssistantPreferences.nextPlayer(context)) }
    var boardSize by remember { mutableStateOf(AssistantPreferences.boardSize(context)) }
    var quarterTurns by remember { mutableStateOf(AssistantPreferences.quarterTurns(context)) }
    val owner = LocalLifecycleOwner.current

    // Auto-detection can switch a 19-line board to 13/9 lines; keep the selection chips in sync.
    LaunchedEffect(state.boardSize, state.running) {
        if (state.running) boardSize = state.boardSize
    }

    DisposableEffect(owner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) overlayGranted = Settings.canDrawOverlays(context)
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    val capture = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && Settings.canDrawOverlays(context)) {
            ContextCompat.startForegroundService(context, LocalAssistantService.startIntent(context, result.resultCode, data))
        }
    }

    Column(Modifier.fillMaxSize().testTag("assistant-screen")) {
        PageHeader(resources.getString(R.string.assistant_title), onBack)
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard {
                SectionTitle(resources.getString(R.string.assistant_local_title))
                Hint(resources.getString(R.string.assistant_description))
                Hint(resources.getString(R.string.assistant_privacy))
                Text(resources.getString(R.string.assistant_manual_only), color = GoColors.Ink)
            }
            SettingsCard {
                SectionTitle(resources.getString(R.string.assistant_status_title))
                Text(resources.getString(state.status.labelRes), color = GoColors.Ink)
                if (state.running) {
                    Hint(resources.getString(R.string.assistant_status_format,
                        resources.getString(state.status.labelRes), state.blackStones, state.whiteStones,
                        state.unknownStones, state.visits))
                }
                state.error?.let { Hint(resources.getString(R.string.assistant_error_format, resources.getString(R.string.assistant_status_error), it)) }
            }
            SettingsCard {
                SectionTitle(resources.getString(R.string.assistant_permissions))
                Text(resources.getString(R.string.assistant_overlay_permission), color = GoColors.Ink)
                Hint(resources.getString(R.string.assistant_overlay_permission_hint))
                OutlinedButton(
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
                    },
                    modifier = Modifier.fillMaxWidth().testTag("assistant-overlay-permission"),
                ) {
                    Text(resources.getString(if (overlayGranted) R.string.assistant_overlay_granted else R.string.assistant_grant_overlay))
                }
                Button(
                    onClick = { capture.launch(projectionManager.createScreenCaptureIntent()) },
                    enabled = overlayGranted && !state.running,
                    modifier = Modifier.fillMaxWidth().testTag("assistant-start"),
                ) { Text(resources.getString(R.string.assistant_start)) }
                if (state.running) {
                    OutlinedButton(
                        onClick = { LocalAssistantService.stop(context) },
                        modifier = Modifier.fillMaxWidth().testTag("assistant-stop"),
                    ) { Text(resources.getString(R.string.assistant_stop)) }
                }
            }
            SettingsCard {
                SectionTitle(resources.getString(R.string.assistant_board_settings))
                Text(resources.getString(R.string.assistant_board_size), color = GoColors.Ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SUPPORTED_BOARD_SIZES.forEach { size ->
                        FilterChip(
                            selected = boardSize == size,
                            onClick = {
                                boardSize = size
                                AssistantPreferences.setBoardSize(context, size)
                            },
                            label = { Text("$size × $size") },
                            modifier = Modifier.testTag("assistant-board-size-$size"),
                        )
                    }
                }
                Hint(resources.getString(R.string.assistant_board_size_hint))
                HorizontalDivider(color = GoColors.Outline)
                Text(resources.getString(R.string.assistant_next_player), color = GoColors.Ink)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NextPlayerMode.entries.forEach { mode ->
                        FilterChip(
                            selected = nextPlayer == mode,
                            onClick = {
                                nextPlayer = mode
                                AssistantPreferences.setNextPlayer(context, mode)
                            },
                            label = { Text(resources.getString(mode.labelRes())) },
                            modifier = Modifier.testTag("assistant-next-${mode.name}"),
                        )
                    }
                }
                Hint(resources.getString(R.string.assistant_next_player_hint))
                HorizontalDivider(color = GoColors.Outline)
                Text(resources.getString(R.string.assistant_rotation), color = GoColors.Ink)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (0..3).forEach { turns ->
                        FilterChip(
                            selected = quarterTurns == turns,
                            onClick = {
                                quarterTurns = turns
                                AssistantPreferences.setQuarterTurns(context, turns)
                            },
                            label = { Text("${turns * 90}°") },
                            modifier = Modifier.testTag("assistant-rotation-$turns"),
                        )
                    }
                }
            }
            SettingsCard {
                SectionTitle(resources.getString(R.string.assistant_how_to))
                Hint(resources.getString(R.string.assistant_instructions))
                Hint(resources.getString(R.string.assistant_engine_hint))
            }
        }
    }
}

private fun NextPlayerMode.labelRes() = when (this) {
    NextPlayerMode.AUTO -> R.string.mode_auto
    NextPlayerMode.BLACK -> R.string.black
    NextPlayerMode.WHITE -> R.string.white
}
