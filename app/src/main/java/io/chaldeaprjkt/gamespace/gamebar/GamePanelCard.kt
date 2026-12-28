/*
 * Copyright (C) 2025 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalAnimationApi::class, ExperimentalFoundationApi::class)

package io.chaldeaprjkt.gamespace.gamebar

import android.app.*
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.android.internal.policy.DesktopModeCompatPolicy
import com.android.internal.policy.WindowingExemptionsInfo
import com.android.settingslib.display.BrightnessUtils.*
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.collection.LruCache
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.painter.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import io.chaldeaprjkt.gamespace.R
import io.chaldeaprjkt.gamespace.data.AppSettings
import io.chaldeaprjkt.gamespace.data.SystemSettings
import io.chaldeaprjkt.gamespace.gamebar.brightness.BrightnessInteractor
import io.chaldeaprjkt.gamespace.gamebar.fps.FpsInteractor
import io.chaldeaprjkt.gamespace.gamebar.tiles.*
import io.chaldeaprjkt.gamespace.settings.SettingsActivity
import io.chaldeaprjkt.gamespace.utils.GameModeUtils
import io.chaldeaprjkt.gamespace.utils.GameStateOwner
import io.github.miner7222.gamespace.FitLabel
import io.github.miner7222.gamespace.FpsLimitModel
import io.github.miner7222.gamespace.FpsLimitState
import io.github.miner7222.gamespace.GameAspectRatioTile
import io.github.miner7222.gamespace.gamebar.DashboardDetailSheet
import io.github.miner7222.gamespace.gamebar.FpsGraphScale
import io.github.miner7222.gamespace.gamebar.MediaVolumeController
import io.github.miner7222.gamespace.gamebar.RecordingPhase
import io.github.miner7222.gamespace.gamebar.RecordingState
import io.github.miner7222.gamespace.gamebar.CrosshairSheet
import io.github.miner7222.gamespace.gamebar.PerfOverlaySheet
import io.github.miner7222.gamespace.gamebar.TileLayout
import io.github.miner7222.gamespace.gamebar.TouchSensitivitySheet
import io.github.miner7222.gamespace.gamebar.overlayBorder
import io.github.miner7222.gamespace.gamebar.overlayInnerAlpha
import io.github.miner7222.gamespace.gamebar.overlayPanelAlpha
import io.github.miner7222.gamespace.library.*
import io.github.miner7222.gamespace.shortLabelResource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.*

private const val TAG = "GamePanelCard"

@Composable
fun GamePanelCard(
    interactor: BrightnessInteractor,
    fpsInteractor: FpsInteractor,
    apps: List<AppInfo>,
    gameModeUtils: GameModeUtils,
    systemSettings: SystemSettings,
    tileRepository: TileRepository,
    mediaVolume: MediaVolumeController,
    music: MusicController,
    gamePackage: String,
    onDismiss: () -> Unit,
    panelWidth: Dp,
    maxHeight: Dp,
    handleOnLeft: Boolean = false,
    initialGraphExpanded: Boolean = false,
    onEditingChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val tablet = config.smallestScreenWidthDp >= 600
    val compact = !tablet && config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val mainCount = if (tablet) 12 else 8
    val columns = if (tablet) 3 else 4
    val px = if (compact) 12.dp else 16.dp
    val tileHeight = if (tablet) 64.dp else if (compact)
        ((maxHeight - 213.dp) / 2).coerceIn(48.dp, 60.dp) else 72.dp
    var editing by remember { mutableStateOf(false) }
    val editingChanged by rememberUpdatedState(onEditingChanged)
    LaunchedEffect(editing) { editingChanged(editing) }
    var optionsOpen by remember { mutableStateOf(false) }
    var graphExpanded by remember { mutableStateOf(initialGraphExpanded) }
    var moreExpanded by remember { mutableStateOf(false) }
    var dialogTile by remember { mutableStateOf<TileAction?>(null) }
    BackHandler {
        when {
            dialogTile != null -> dialogTile = null
            optionsOpen -> optionsOpen = false
            editing -> editing = false
            else -> onDismiss()
        }
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val store = remember(context) { InGameOptions(context) }
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(store) {
        val observation = store.observe { revision++ }
        onDispose { observation.close() }
    }
    val selectedMode = remember(revision, gamePackage) {
        fromSystemGameMode(SessionOptions.mode(context) ?: gameModeUtils.activeGame?.mode
            ?: systemSettings.userGames.firstOrNull { it.packageName == gamePackage }?.mode ?: 1)
    }
    val openSettings: (GameSettingsDestination) -> Unit = { target ->
        if (target == GameSettingsDestination.IN_GAME_OPTIONS) optionsOpen = true
        else {
            onDismiss()
            context.startActivity(LibraryActivity.gameSettingsIntent(context, gamePackage, target))
        }
    }
    val message: (String) -> Unit = { text -> scope.launch {
        snackbar.currentSnackbarData?.dismiss()
        snackbar.showSnackbar(text)
    } }
    val undoLabel = stringResource(R.string.library_undo)
    val undoable: (String, () -> Unit) -> Unit = { text, undo -> scope.launch {
        snackbar.currentSnackbarData?.dismiss()
        if (snackbar.showSnackbar(text, undoLabel, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) undo()
    } }
    val aspect = tileRepository.catalogue.filterIsInstance<GameAspectRatioTile>().firstOrNull()
    DisposableEffect(aspect) {
        val listener: (String) -> Unit = { message(it) }
        aspect?.onFailureMessage = listener
        onDispose { aspect?.let { if (it.onFailureMessage === listener) it.onFailureMessage = null } }
    }
    val noneMessage = stringResource(R.string.dashboard_modes_off)
    val settingsLabel = stringResource(R.string.tile_settings)
    val noneAction = { scope.launch {
        snackbar.currentSnackbarData?.dismiss()
        if (snackbar.showSnackbar(noneMessage, settingsLabel, duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
            openSettings(GameSettingsDestination.MODE)
        }
    }; Unit }
    val chooseMode: (GameMode) -> Unit = { mode ->
        scope.launch {
            val result = SessionOptions.chooseMode(context, mode.toSystemGameMode())
            if (result != GameStateOwner.Result.OK) {
                message(context.getString(R.string.game_mode_change_failed))
            }
        }
    }
    val tuning = remember(context, gamePackage) { resolveTuning(context, gamePackage) }
    val openTuning: () -> Unit = {
        if (tuning != null) {
            onDismiss()
            context.startActivity(tuning.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
    val fpsLimit = remember(context, gamePackage, selectedMode) {
        FpsLimitModel(context, gamePackage, selectedMode.toSystemGameMode())
    }
    val currentFpsLimit by rememberUpdatedState(fpsLimit)
    var limitExpanded by remember(fpsLimit) { mutableStateOf(false) }
    val changeLimit: (Int) -> Unit = { limit ->
        scope.launch {
            fpsLimit.change(limit) {
                // The user may have moved on to another mode.
                if (fpsLimit === currentFpsLimit) message(context.getString(R.string.fps_limit_change_failed))
            }
        }
    }
    LaunchedEffect(tileRepository) {
        tileRepository.actionResults.collect { completion -> message(completion.result.message) }
    }
    val activateTile: (TileAction) -> Unit = { tile -> if (tileRepository.activate(tile)) dialogTile = tile }
    DisposableEffect(music, gamePackage) {
        music.register(gamePackage)
        onDispose { music.unregister() }
    }
    val recording by tileRepository.recordingState.collectAsState()
    val tiles = tileRepository.tiles
    val tilesFromHandle = remember(context) { AppSettings(context).tilesFromHandle }
    // Rows start on the left, or on the right in a right-to-left language.
    val mirrored = tilesFromHandle && handleOnLeft == (LocalLayoutDirection.current == LayoutDirection.Rtl)
    val scroll = rememberScrollState()
    val scrolled by remember { derivedStateOf { scroll.value > 0 } }
    val toggleLimit: () -> Unit = {
        limitExpanded = !limitExpanded
        // The card is the first item of the scrolling body.
        if (limitExpanded) scope.launch { scroll.animateScrollTo(0) }
    }
    val panelMotion = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Surface(Modifier.width(panelWidth).height(maxHeight), shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = overlayPanelAlpha()),
            contentColor = MaterialTheme.colorScheme.onSurface, border = overlayBorder()) {
            Box(Modifier.fillMaxSize()) {
                AnimatedContent(targetState = optionsOpen, transitionSpec = {
                    if (targetState) slideInHorizontally(panelMotion) { it } togetherWith slideOutHorizontally(panelMotion) { -it }
                    else slideInHorizontally(panelMotion) { -it } togetherWith slideOutHorizontally(panelMotion) { it }
                }, label = "dashboard_options") { showOptions ->
                    if (showOptions) {
                        GameOptionsContent(gamePackage, expanded = false, overlay = true,
                            onBack = { optionsOpen = false })
                    } else if (editing) {
                        TileEditPanel(tileRepository, apps, mainCount, columns, tablet, compact,
                            onClose = { editing = false }, onMessage = message, onUndoable = undoable,
                            onEditApps = {
                                onDismiss()
                                context.startActivity(Intent(context, SettingsActivity::class.java)
                                    .putExtra(SettingsActivity.EXTRA_EDIT_QUICK_APPS, true)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            })
                    } else Column(Modifier.fillMaxSize()) {
                        if (!tablet && !compact) SheetGrip()
                        DashboardHeader(gamePackage, fpsInteractor, graphExpanded, compact,
                            onGraph = { graphExpanded = !graphExpanded }, onEdit = { editing = true },
                            onSettings = { openSettings(GameSettingsDestination.IN_GAME_OPTIONS) })
                        DashboardModes(selectedMode, compact, Modifier.padding(horizontal = px).padding(top = if (compact) 4.dp else 8.dp),
                            onNone = noneAction, onMode = chooseMode)
                        DashboardPreset(fpsLimit, selectedMode, tuning != null, revision, edge = px, expanded = limitExpanded,
                            onExpand = toggleLimit, onOpen = openTuning)
                        if (rememberThermalSevere()) DashboardHeat(
                            Modifier.padding(horizontal = px).padding(top = 4.dp, bottom = 4.dp),
                            onBalanced = if (selectedMode == GameMode.Performance) ({ chooseMode(GameMode.Balanced) })
                                else null)
                        ScrollEdge(scrolled, gap = 2.dp)
                        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)
                            .padding(horizontal = px).padding(top = 8.dp, bottom = if (tablet) 8.dp else 12.dp)) {
                            val limitState = fpsLimit.state
                            if (limitExpanded && tuning != null && limitState != null && limitState.editable) {
                                DashboardFpsLimit(limitState, enabled = !fpsLimit.changing,
                                    onLimit = changeLimit, onOpen = openTuning)
                            }
                            if (graphExpanded) FpsGraph(Modifier.padding(bottom = 10.dp), fpsInteractor)
                            DashboardSliders(interactor, mediaVolume, compact, onOutput = {
                                onDismiss()
                                mediaVolume.openOutputSwitcher()
                            })
                            Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
                            DashboardGrid(tiles.take(mainCount), columns, tablet, compact, tileHeight, recording, mirrored,
                                onTile = activateTile,
                                onDefault = { openSettings(GameSettingsDestination.IN_GAME_OPTIONS) },
                                onDetail = { dialogTile = it })
                            if (apps.isNotEmpty()) QuickStartAppSidebar(apps, compact, message, onDismiss)
                            if (tablet) {
                                if (tiles.size > mainCount && moreExpanded) {
                                    Spacer(Modifier.height(8.dp))
                                    LaunchedEffect(Unit) {
                                        withFrameNanos { }
                                        scroll.animateScrollTo(scroll.maxValue)
                                    }
                                    DashboardGrid(tiles.drop(mainCount), columns, tablet, compact, tileHeight, recording, mirrored,
                                        onTile = activateTile,
                                        onDefault = { openSettings(GameSettingsDestination.IN_GAME_OPTIONS) },
                                        onDetail = { dialogTile = it })
                                }
                                // Last in the scrolling body, so no tile moves when media starts or stops.
                                MusicRow(music, Modifier.padding(top = 8.dp))
                            } else {
                                MusicRow(music, Modifier.padding(top = if (compact) 6.dp else 8.dp))
                            }
                            if (!tablet && tiles.size > mainCount) {
                                Spacer(Modifier.height(if (compact) 7.dp else 9.dp))
                                MoreRow(tiles.size - mainCount, moreExpanded, onToggle = { moreExpanded = !moreExpanded })
                                if (moreExpanded) {
                                    LaunchedEffect(Unit) {
                                        withFrameNanos { }
                                        scroll.animateScrollTo(scroll.maxValue)
                                    }
                                    DashboardGrid(tiles.drop(mainCount), columns, tablet, compact, tileHeight, recording, mirrored,
                                        onTile = activateTile,
                                        onDefault = { openSettings(GameSettingsDestination.IN_GAME_OPTIONS) },
                                        onDetail = { dialogTile = it })
                                }
                            }
                        }
                        if (tablet && tiles.size > mainCount) {
                            Spacer(Modifier.height(1.dp))
                            MoreRow(tiles.size - mainCount, moreExpanded, onToggle = { moreExpanded = !moreExpanded },
                                Modifier.padding(horizontal = px).padding(bottom = 4.dp))
                        }
                    }
                }
                dialogTile?.let { tile ->
                    if (tile.id == "touch_sensitivity") {
                        TouchSensitivitySheet(onDismiss = { dialogTile = null })
                    } else if (tile.id == "fps_info") {
                        PerfOverlaySheet(onDismiss = { dialogTile = null })
                    } else if (tile.id == "crosshair") {
                        CrosshairSheet(tileRepository.crosshairSettings, onDismiss = { dialogTile = null })
                    } else {
                        DashboardOptionSheet(tile, onDismiss = { dialogTile = null })
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(8.dp))
            }
        }
    }
}

@Composable
private fun MoreRow(count: Int, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Row(modifier.fillMaxWidth().height(48.dp).clickable(onClick = onToggle)
        .semantics { stateDescription = context.getString(if (expanded) R.string.dashboard_expanded else R.string.dashboard_collapsed) }
        .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.dashboard_more), style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.width(8.dp))
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Text(count.toString(), Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall)
        }
        Spacer(Modifier.weight(1f))
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
    }
}

@Composable
private fun DashboardPreset(fpsLimit: FpsLimitModel, mode: GameMode, tunerInstalled: Boolean, revision: Int, edge: Dp,
    expanded: Boolean, onExpand: () -> Unit, onOpen: () -> Unit) {
    val context = LocalContext.current
    val off = mode == GameMode.None
    LaunchedEffect(fpsLimit, tunerInstalled, revision) {
        if (tunerInstalled && !off) fpsLimit.refresh()
    }
    if (tunerInstalled) {
        val enabled = !off
        val state = fpsLimit.state
        val editable = enabled && state?.editable == true
        Box(Modifier.fillMaxWidth().height(40.dp), contentAlignment = Alignment.CenterStart) {
            Row(Modifier
                // The profile sits centred under the button of the mode it belongs to, within the row.
                .layout { measurable, constraints ->
                    val edgePx = edge.roundToPx()
                    val gapPx = 2.dp.roundToPx()
                    val placeable = measurable.measure(constraints.copy(minWidth = 0,
                        maxWidth = (constraints.maxWidth - edgePx * 2).coerceAtLeast(0)))
                    val width = constraints.maxWidth
                    val button = (width - 2 * edgePx - 2 * gapPx) / 3f
                    val index = when (mode) {
                        GameMode.PowerSave -> 0
                        GameMode.Balanced -> 1
                        GameMode.Performance -> 2
                        else -> -1
                    }
                    val x = if (index < 0) edgePx
                        else (edgePx + button * (index + 0.5f) + gapPx * index - placeable.width / 2f).toInt()
                            .coerceIn(edgePx, (width - edgePx - placeable.width).coerceAtLeast(edgePx))
                    layout(width, placeable.height) { placeable.place(x, 0) }
                }
                .clip(RoundedCornerShape(16.dp))
                .clickable(enabled = enabled, onClick = if (editable) onExpand else onOpen)
                .then(if (editable) Modifier.semantics {
                    stateDescription = context.getString(if (expanded) R.string.dashboard_expanded else R.string.dashboard_collapsed)
                } else Modifier)
                .height(32.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.Speed, null, Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (off) stringResource(R.string.library_tuning_off)
                        else fpsLimit.preset ?: stringResource(R.string.per_app_performance_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f, fill = false).alpha(if (off) 0.42f else 1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (enabled && state != null && state.limit > 0) Text(stringResource(R.string.dashboard_fps, state.limit),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                if (enabled) Icon(when {
                    !editable -> Icons.Rounded.ChevronRight
                    expanded -> Icons.Rounded.ExpandLess
                    else -> Icons.Rounded.ExpandMore
                }, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Shows the limit Game Tuner reported, never the tapped one; [enabled] is false while a change runs. */
@Composable
private fun DashboardFpsLimit(state: FpsLimitState, enabled: Boolean, onLimit: (Int) -> Unit, onOpen: () -> Unit) {
    // An imported preset can have a limit that is not offered.
    val limits = if (state.limit in state.options) state.options else (state.options + state.limit).sorted()
    Surface(Modifier.fillMaxWidth().padding(bottom = 10.dp), shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = overlayInnerAlpha()),
        contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 4.dp)) {
            Text(stringResource(R.string.fps_limit_title), style = MaterialTheme.typography.titleSmall)
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 48.dp) {
                FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    limits.forEach { limit -> key(limit) {
                        FilterChip(selected = limit == state.limit, onClick = { onLimit(limit) },
                            modifier = Modifier.semantics { role = Role.RadioButton }, enabled = enabled,
                            label = { Text(if (limit == 0) stringResource(R.string.dashboard_off) else limit.toString()) })
                    } }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (state.refreshRate > 0) Text(stringResource(R.string.fps_limit_refresh, state.refreshRate),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = onOpen) { Text(stringResource(R.string.game_performance)) }
                }
            }
        }
    }
}

/** Tells that the device is hot; [onBalanced] offers the cooler mode when the game runs in Performance. */
@Composable
private fun DashboardHeat(modifier: Modifier, onBalanced: (() -> Unit)?) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer) {
        Row(Modifier.heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Thermostat, null, Modifier.size(20.dp))
            Text(stringResource(R.string.thermal_hot), Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 8.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelLarge)
            // Both wrap with large text, so the button cannot push the warning out.
            if (onBalanced != null) TextButton(onClick = onBalanced,
                modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer)) {
                Text(stringResource(R.string.thermal_switch_balanced))
            }
        }
    }
}

@Composable
private fun DashboardHeader(packageName: String, fps: FpsInteractor, expanded: Boolean, compact: Boolean,
    onGraph: () -> Unit, onEdit: () -> Unit, onSettings: () -> Unit) {
    val context = LocalContext.current
    val app = remember(packageName) { runCatching {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        info.loadLabel(context.packageManager).toString() to info.loadIcon(context.packageManager)
    }.getOrElse { packageName to null } }
    val reading by fps.currentFps.collectAsState()
    val current = reading?.let { FpsInteractor.roundFps(it) }
    val battery = rememberBatteryInfo()
    val severe = rememberThermalSevere()
    val time = rememberCurrentTime()
    val network = rememberNetworkTransport()
    Row(Modifier.fillMaxWidth().height(if (compact) 48.dp else 56.dp)
        .padding(start = if (compact) 12.dp else 16.dp, end = 4.dp, top = if (compact) 6.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp)) {
        Image(rememberDrawablePainter(app.second), null, Modifier.size(if (compact) 32.dp else 40.dp).clip(RoundedCornerShape(10.dp)))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(app.first, Modifier.weight(1f), fontSize = if (compact) 14.sp else 16.sp,
                    lineHeight = if (compact) 18.sp else 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box(Modifier.widthIn(min = 58.dp).height(24.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (expanded) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = overlayInnerAlpha()))
                    .clickable(onClick = onGraph).padding(horizontal = 8.dp).semantics {
                        contentDescription = current?.let { context.getString(R.string.dashboard_fps_graph, it) }
                            ?: context.getString(R.string.fps_graph)
                        stateDescription = context.getString(if (expanded) R.string.dashboard_expanded else R.string.dashboard_collapsed)
                    }, contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(current?.let { stringResource(R.string.dashboard_fps, it) } ?: "–",
                            fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            color = if (expanded) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"))
                        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(16.dp),
                            tint = if (expanded) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
                Text(time, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
                Icon(when (network) { 1 -> Icons.Rounded.Wifi; 2 -> Icons.Rounded.SignalCellularAlt; else -> Icons.Rounded.SignalWifiOff },
                    stringResource(when (network) { 1 -> R.string.dashboard_wifi; 2 -> R.string.dashboard_mobile; else -> R.string.dashboard_offline }),
                    Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                    Icon(if (battery.charging) Icons.Rounded.BatteryChargingFull else Icons.Rounded.BatteryFull, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (battery.level >= 0) "${battery.level}%" else "–", fontSize = 12.sp, lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                    val thermalColor = if (severe) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    Icon(Icons.Rounded.Thermostat, null, Modifier.size(15.dp), tint = thermalColor)
                    Text(stringResource(R.string.dashboard_temperature, battery.temperatureC.roundToInt()), fontSize = 12.sp,
                        lineHeight = 16.sp, color = thermalColor)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 4.dp)) {
            IconButton(onClick = onEdit, modifier = Modifier.size(if (compact) 40.dp else 44.dp)) {
                Icon(Icons.Rounded.Edit, stringResource(R.string.dashboard_edit), Modifier.size(20.dp))
            }
            IconButton(onClick = onSettings, modifier = Modifier.size(if (compact) 40.dp else 44.dp)) {
                Icon(Icons.Rounded.Settings, stringResource(R.string.library_game_settings), Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun rememberNetworkTransport(): Int {
    val context = LocalContext.current
    val connectivity = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    var transport by remember { mutableIntStateOf(0) }
    DisposableEffect(connectivity) {
        fun refresh() {
            val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            transport = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 1
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> 2
                else -> 0
            }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        }
        refresh()
        connectivity.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        onDispose { connectivity.unregisterNetworkCallback(callback) }
    }
    return transport
}

@Composable
private fun DashboardModes(selected: GameMode, compact: Boolean, modifier: Modifier,
    onNone: () -> Unit, onMode: (GameMode) -> Unit) {
    val modes = listOf(GameMode.PowerSave, GameMode.Balanced, GameMode.Performance)
    val none = selected == GameMode.None
    val context = LocalContext.current
    val explanation = stringResource(R.string.dashboard_modes_off)
    val inner = overlayInnerAlpha()
    Row(modifier.fillMaxWidth().height(if (compact) 40.dp else 48.dp)
        .then(if (none) Modifier.clip(RoundedCornerShape(24.dp))
            .semantics(mergeDescendants = true) { stateDescription = explanation }
            .clickable(role = Role.Button, onClickLabel = explanation, onClick = onNone) else Modifier.selectableGroup()),
        horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        modes.forEachIndexed { index, mode ->
            val checked = !none && selected == mode
            val shape = if (checked) RoundedCornerShape(24.dp) else when (index) {
                0 -> RoundedCornerShape(24.dp, 8.dp, 8.dp, 24.dp)
                2 -> RoundedCornerShape(8.dp, 24.dp, 24.dp, 8.dp)
                else -> RoundedCornerShape(8.dp)
            }
            Surface(Modifier.weight(1f).fillMaxHeight().then(if (!none)
                Modifier.clip(shape).selectable(checked, role = Role.RadioButton, onClick = { onMode(mode) }) else Modifier), shape = shape,
                color = when { none -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = inner)
                    checked -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = inner) },
                contentColor = when { none -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.42f)
                    checked -> MaterialTheme.colorScheme.onPrimary; else -> MaterialTheme.colorScheme.onSecondaryContainer },
                border = if (none) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null) {
                Box(Modifier.padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                    FitLabel(context.getString(mode.displayNameRes), shortLabelResource(mode.shortNameRes),
                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun DashboardAuxButton(compact: Boolean, secondRow: Boolean, selected: Boolean?, enabled: Boolean,
    label: String, icon: ImageVector, onClick: () -> Unit) {
    val context = LocalContext.current
    val outerOffset = if (!compact) 0.dp else if (secondRow) 2.dp else (-2).dp
    val innerOffset = -outerOffset
    val shape = RoundedCornerShape(if (selected == true) 20.dp else 14.dp)
    // The 48dp touch target stays square, but the press feedback follows the visible shape.
    val interaction = remember { MutableInteractionSource() }
    Box(Modifier.size(44.dp, if (compact) 40.dp else 48.dp)) {
        Box(Modifier.requiredSize(48.dp).offset(y = outerOffset)
            .then(if (selected != null) Modifier.toggleable(value = selected, interactionSource = interaction,
                    indication = null, enabled = enabled, role = Role.Switch, onValueChange = { onClick() })
                else Modifier.clickable(interactionSource = interaction, indication = null, enabled = enabled,
                    role = Role.Button, onClick = onClick))
            .semantics {
                contentDescription = label
                if (selected != null) stateDescription = context.getString(if (selected) R.string.dashboard_on else R.string.dashboard_off)
            }, contentAlignment = Alignment.Center) {
            Box(Modifier.offset(y = innerOffset).size(44.dp, if (compact) 32.dp else 40.dp).clip(shape)
                .background(if (selected == true) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = overlayInnerAlpha()))
                .indication(interaction, LocalIndication.current)
                .then(if (selected == true) Modifier else Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)),
                contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(22.dp),
                    tint = (if (selected == true) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                        .copy(alpha = if (enabled) 1f else 0.38f))
            }
        }
    }
}

@Composable
private fun DashboardSliders(brightness: BrightnessInteractor, media: MediaVolumeController, compact: Boolean,
    onOutput: () -> Unit) {
    val info by brightness.brightnessInfo.collectAsState()
    val auto by brightness.isAuto.collectAsState()
    val volume by media.state.collectAsState()
    val context = LocalContext.current
    val value = (info?.let { convertLinearToGammaFloat(it.brightness, it.brightnessMinimum, it.brightnessMaximum)
        .toFloat() / GAMMA_SPACE_MAX } ?: 0f).coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 2.dp)) {
        Row(Modifier.height(if (compact) 40.dp else 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
            DashboardSlider(value, info != null, stringResource(R.string.dashboard_brightness),
                if (info == null) "–" else stringResource(R.string.crosshair_value_percent, (value * 100).roundToInt()),
                Icons.Rounded.BrightnessMedium,
                compact, Modifier.weight(1f)) { brightness.onUserInteracted(); brightness.setBrightness(it) }
            DashboardAuxButton(compact, secondRow = false, selected = auto == true, enabled = info != null,
                label = stringResource(R.string.dashboard_auto_brightness), icon = Icons.Rounded.BrightnessAuto,
                onClick = { brightness.toggleAutoMode() })
        }
        Row(Modifier.height(if (compact) 40.dp else 48.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
            val span = (volume.maximum - volume.minimum).coerceAtLeast(1)
            val level = (volume.current - volume.minimum).toFloat() / span
            DashboardSlider(level, volume.available && !volume.fixed, stringResource(R.string.dashboard_media_volume),
                if (!volume.available) "–"
                    else stringResource(R.string.crosshair_value_percent, (level * 100).roundToInt()),
                if (volume.current <= volume.minimum) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp, compact, Modifier.weight(1f)) {
                media.setVolume(volume.minimum + (it * span).roundToInt())
            }
            DashboardAuxButton(compact, secondRow = true, selected = null, enabled = true,
                label = stringResource(R.string.dashboard_media_output), icon = Icons.Rounded.Speaker, onClick = onOutput)
        }
    }
}

@Composable
private fun DashboardSlider(value: Float, enabled: Boolean, label: String, valueText: String,
    icon: ImageVector, compact: Boolean, modifier: Modifier, onValue: (Float) -> Unit) {
    val color = MaterialTheme.colorScheme
    val inner = overlayInnerAlpha()
    val currentValue by rememberUpdatedState(onValue)
    val density = LocalDensity.current
    val leading = with(density) { (if (compact) 34.dp else 40.dp).toPx() }
    val end = with(density) { 8.dp.toPx() }
    val knobGap = with(density) { 6.dp.toPx() }
    fun knobAt(total: Float) = leading + value * (total - leading - end).coerceAtLeast(0f)
    var width by remember { mutableFloatStateOf(1f) }
    fun updateValue(x: Float) {
        if (enabled) currentValue(((x - leading) / (width - leading - end).coerceAtLeast(1f)).coerceIn(0f, 1f))
    }
    Box(modifier.height(if (compact) 40.dp else 48.dp).onSizeChanged { width = it.width.toFloat() }
        .semantics {
            contentDescription = label
            stateDescription = valueText
            progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
            if (!enabled) disabled()
            setProgress { if (enabled) currentValue(it.coerceIn(0f, 1f)); enabled }
        }
        .focusable(enabled).onKeyEvent {
            if (enabled && it.type == KeyEventType.KeyDown && it.key in listOf(Key.DirectionLeft, Key.DirectionRight)) {
                currentValue((value + if (it.key == Key.DirectionRight) 0.05f else -0.05f).coerceIn(0f, 1f)); true
            } else false
        }
        .pointerInput(enabled, leading) { detectTapGestures { updateValue(it.x) } }
        .pointerInput(enabled, leading) { detectHorizontalDragGestures { event, _ -> event.consume(); updateValue(event.position.x) } }) {
        Canvas(Modifier.fillMaxSize()) {
            val knob = knobAt(size.width)
            val track = (if (compact) 28.dp else 40.dp).toPx()
            val top = (size.height - track) / 2
            val active = if (enabled) color.primary else color.onSurface.copy(alpha = 0.38f)
            drawRoundRect(color.surfaceContainerHighest.copy(alpha = inner), Offset(0f, top), Size(size.width, track), CornerRadius(track / 2))
            drawRoundRect(active, Offset(0f, top), Size((knob - knobGap).coerceAtLeast(0f), track), CornerRadius(track / 2))
            drawRoundRect(active, Offset(knob - 2.dp.toPx(), 0f), Size(4.dp.toPx(), size.height), CornerRadius(2.dp.toPx()))
        }
        Icon(icon, null, Modifier.align(Alignment.CenterStart).padding(start = if (compact) 8.dp else 11.dp)
            .size(if (compact) 18.dp else 20.dp), tint = color.onPrimary.copy(alpha = if (enabled) 1f else 0.6f))
        // Drawn once for each side of the fill's edge, so the value stays readable while it passes under it.
        listOf(true, false).forEach { overFill ->
            Box(Modifier.fillMaxSize().clearAndSetSemantics { }.drawWithContent {
                val edge = (knobAt(size.width) - knobGap).coerceIn(0f, size.width)
                clipRect(left = if (overFill) 0f else edge, right = if (overFill) edge else size.width) {
                    this@drawWithContent.drawContent()
                }
            }, contentAlignment = Alignment.CenterEnd) {
                Text(valueText, Modifier.padding(end = 12.dp), fontSize = 12.sp, lineHeight = 16.sp,
                    color = if (overFill && enabled) color.onPrimary else color.onSurface, maxLines = 1,
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
            }
        }
    }
}

@Composable
private fun DashboardGrid(tiles: List<TileAction>, columns: Int, tablet: Boolean, compact: Boolean,
    height: Dp, recording: RecordingState, mirrored: Boolean, onTile: (TileAction) -> Unit, onDefault: () -> Unit,
    onDetail: (TileAction) -> Unit) {
    Column(if (mirrored) Modifier.semantics { isTraversalGroup = true } else Modifier,
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
        TileLayout.rows(tiles, columns, mirrored).forEachIndexed { rowIndex, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
                row.forEachIndexed { cell, tile -> if (tile == null) Spacer(Modifier.weight(1f)) else key(tile.id) {
                    // Mirrored tiles are still read from the first one on, each with its own arrow.
                    val order = if (mirrored) Modifier.semantics {
                        isTraversalGroup = true
                        traversalIndex = (rowIndex * columns + columns - 1 - cell).toFloat()
                    } else Modifier
                    TileButton(tile, Modifier.weight(1f).then(order), tablet, compact, height, recording,
                        onClick = { onTile(tile) }, onDefault = onDefault,
                        onDetail = if (tile.id == "fps_info" || tile.id == "crosshair" || tile.togglesLastChoice) ({ onDetail(tile) })
                            else null)
                } }
            }
        }
    }
}

@Composable
fun TileButton(tile: TileAction, modifier: Modifier = Modifier, tablet: Boolean = false,
    compact: Boolean = false, height: Dp = 72.dp, recording: RecordingState = RecordingState(),
    onClick: () -> Unit = { tile.toggle() }, onDefault: () -> Unit = {},
    onDetail: (() -> Unit)? = null) {
    val enabled by tile.observeEnabled()
    val changed = tile.differsFromSaved
    val notice = tile.notice
    // Toggles, a set aspect ratio and a ringer that can make sound read as on.
    val active = enabled
    val record = tile.id == "screen_record" && recording.phase == RecordingPhase.ACTIVE
    // A set control that cannot take effect warns instead of reading as normally enabled.
    val alert = record || notice != null
    val color = MaterialTheme.colorScheme
    val inner = overlayInnerAlpha()
    // A tile that is set but has no effect now takes the tertiary colour and shows the reason.
    val limitReason = if (alert) null else tile.limitReason
    val limited = limitReason != null
    // A one-shot action keeps no state, so it is outlined instead of filled.
    val action = tile.kind == TileKind.ACTION
    val background by animateColorAsState(if (alert) color.errorContainer
        else if (limited) color.tertiaryContainer else if (active) color.primaryContainer
        else if (action) Color.Transparent else color.surfaceContainerHighest.copy(alpha = inner))
    val foreground = if (alert) color.onErrorContainer else if (limited) color.onTertiaryContainer
        else if (active) color.onPrimaryContainer else color.onSurfaceVariant
    val radius by animateDpAsState(if (active || record) 22.dp else 16.dp)
    val value = if (tile.id == "screen_record") when (recording.phase) {
        RecordingPhase.ACTIVE -> recording.elapsedMillis?.let { "%d:%02d".format(Locale.getDefault(), it / 60000, it / 1000 % 60) }
            ?: stringResource(R.string.dashboard_elapsed_unknown)
        RecordingPhase.STARTING -> stringResource(R.string.dashboard_record_starting)
        else -> null
    } else if (tile.kind == TileKind.CYCLE || tile.kind == TileKind.DIALOG) tile.valueLine else null
    val allGames = if (tile.sessionOption?.globalOnly == true) stringResource(R.string.tile_all_games) else null
    val stateLine = when {
        tile.id == "screen_record" && value != null -> value
        limitReason != null -> limitReason
        allGames != null && value != null -> stringResource(R.string.tile_value_all_games, value)
        tile.kind == TileKind.TOGGLE -> allGames
            ?: stringResource(if (enabled) R.string.dashboard_on else R.string.dashboard_off)
        else -> value
    }
    // Without room for a state under a two-line name, the colour alone shows it; a recording still shows its time.
    val textHeight = with(LocalDensity.current) {
        (if (compact) 13.sp else if (tablet) 16.sp else 14.sp).toDp() * 2 +
            (if (compact || !tablet) 12.sp else 14.sp).toDp()
    }
    val showStateLine = tile.kind != TileKind.TOGGLE || value != null ||
        height >= textHeight + if (tablet) 0.dp else 26.dp
    val label = if (record) stringResource(R.string.dashboard_recording)
        else tile.label
    val shortLabel = if (record) null else tile.shortLabel
    val actionLabel = if (record) stringResource(R.string.dashboard_stop_recording) else null
    val context = LocalContext.current
    val defaultLabel = stringResource(R.string.dashboard_game_default)
    val detailLabel = if (onDetail == null) null
        else if (tile.id == "fps_info") stringResource(R.string.perf_overlay_items_title) else label
    Box(modifier.height(height).clip(RoundedCornerShape(radius)).background(background)
        .then(if (action && !alert) Modifier.border(1.dp, color.outlineVariant, RoundedCornerShape(radius)) else Modifier)
        .combinedClickable(onClick = onClick, onClickLabel = actionLabel, onLongClickLabel = defaultLabel,
            // The in-game options have no row for an option of all games.
            onLongClick = if (tile.isSessionTile && allGames == null) onDefault else null)
        .semantics(mergeDescendants = true) {
            contentDescription = listOfNotNull(label, value).joinToString(", ")
            if (tile.kind == TileKind.TOGGLE) toggleableState = if (enabled) androidx.compose.ui.state.ToggleableState.On else androidx.compose.ui.state.ToggleableState.Off
            role = if (tile.kind == TileKind.TOGGLE) Role.Switch else Role.Button
            stateDescription = listOfNotNull(
                if (tile.kind == TileKind.TOGGLE) context.getString(if (enabled) R.string.dashboard_on else R.string.dashboard_off) else null,
                limitReason,
                allGames,
                if (changed) context.getString(R.string.dashboard_session_changed) else null).joinToString(", ")
        }, contentAlignment = Alignment.Center) {
        val text: @Composable () -> Unit = {
            Column(horizontalAlignment = if (tablet) Alignment.Start else Alignment.CenterHorizontally) {
                // The name leads and the state line stays a step smaller and lighter.
                FitLabel(label, shortLabel, fontSize = if (compact) 11.sp else if (tablet) 13.sp else 12.sp,
                    lineHeight = if (compact) 13.sp else if (tablet) 16.sp else 14.sp,
                    color = foreground, fontWeight = if (active || record) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 2,
                    textAlign = if (tablet) TextAlign.Start else TextAlign.Center)
                if (showStateLine && !stateLine.isNullOrBlank()) Text(stateLine, fontSize = if (compact && height < 55.dp) 9.sp
                    else if (compact || !tablet) 10.sp else 11.sp, fontWeight = FontWeight.Normal,
                    lineHeight = if (compact && height < 55.dp) 11.sp else if (compact || !tablet) 12.sp else 14.sp,
                    // A recording or held-back tile keeps its value readable on the tinted background.
                    color = if (record || limited || alert) foreground else color.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = if (record) "tnum" else null),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (tablet) Row(Modifier.fillMaxSize().padding(start = 10.dp,
            end = if (tile.kind == TileKind.DIALOG || onDetail != null) 22.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (record) Icon(Icons.Rounded.Stop, null, Modifier.size(24.dp), foreground)
            else Icon(painterResource(tile.icon), null, Modifier.size(24.dp), foreground)
            Box(Modifier.weight(1f)) { text() }
        } else Column(Modifier.padding(horizontal = 3.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (record) Icon(Icons.Rounded.Stop, null, Modifier.size(if (compact && height < 55.dp) 20.dp else 24.dp), foreground)
            else Icon(painterResource(tile.icon), null, Modifier.size(if (compact && height < 55.dp) 20.dp else 24.dp), foreground)
            text()
        }
        // A tile that toggles with its own detail page: the arrow opens the page, the rest toggles.
        if (onDetail != null) Box(Modifier.align(if (tablet) Alignment.CenterEnd else Alignment.TopEnd)
            .size(if (tablet) 40.dp else 32.dp).clip(CircleShape)
            .clickable(onClickLabel = detailLabel, role = Role.Button, onClick = onDetail),
            contentAlignment = if (tablet) Alignment.CenterEnd else Alignment.TopEnd) {
            Icon(Icons.Rounded.ChevronRight, detailLabel, Modifier.padding(2.dp).size(16.dp), foreground)
        } else if (tile.kind == TileKind.DIALOG) Icon(Icons.Rounded.ChevronRight, null,
            Modifier.align(if (tablet) Alignment.CenterEnd else Alignment.TopEnd).padding(2.dp).size(16.dp), foreground)
        if (changed) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(8.dp).background(color.tertiary, CircleShape))
    }
}

@Composable
private fun BoxScope.DashboardOptionSheet(tile: TileAction, onDismiss: () -> Unit) {
    DashboardDetailSheet(tile.label, onBack = onDismiss, contentModifier = Modifier.selectableGroup()) {
        tile.detailNote?.let { note ->
            Text(note, Modifier.padding(top = 4.dp, bottom = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium)
        }
        tile.notice?.let { reason ->
            Text(reason, Modifier.padding(top = 4.dp, bottom = 12.dp),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
        tile.options.forEach { option ->
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(option.selected, role = Role.RadioButton,
                onClick = { tile.selectOption(option); onDismiss() }), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(option.selected, onClick = null)
                Text(option.label, Modifier.padding(start = 8.dp))
            }
        }
        tile.detailChoiceLabel?.let { label ->
            DetailChoiceRow(label, tile.detailChoices, tile::selectDetailChoice)
        }
        tile.detailFooter?.let { note ->
            Text(note, Modifier.padding(top = 12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** A labelled value that opens a menu of [choices], like the library's sort menu. */
@Composable
private fun DetailChoiceRow(label: String, choices: List<TileOption>, onSelect: (TileOption) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val current = choices.firstOrNull { it.selected }
    Box(Modifier.padding(top = 8.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(role = Role.DropdownList) { expanded = true },
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Text(current?.label.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(Icons.Rounded.ArrowDropDown, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            choices.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) },
                    leadingIcon = { if (option.selected) Icon(Icons.Rounded.Check, null) },
                    enabled = option.enabled,
                    onClick = { onSelect(option); expanded = false })
            }
        }
    }
}

@Composable
fun FpsGraph(modifier: Modifier = Modifier, interactor: FpsInteractor) {
    val history by interactor.fpsHistory.collectAsState()
    val peak = history.maxOfOrNull { it.fps }
    // Rounded like the maximum shown, so a reading of 60.2 keeps the axis at 60.
    val top = FpsGraphScale.top(peak?.let { FpsInteractor.roundFps(it).toFloat() })
    val color = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = overlayInnerAlpha()),
        RoundedCornerShape(20.dp)).padding(12.dp)) {
        val stats = listOf(R.string.dashboard_min to (history.minOfOrNull { it.fps }?.let { FpsInteractor.roundFps(it).toString() } ?: "–"),
            R.string.dashboard_average to (if (history.isEmpty()) "–" else FpsInteractor.roundFps(history.map { it.fps }.average().toFloat()).toString()),
            R.string.dashboard_max to (peak?.let { FpsInteractor.roundFps(it).toString() } ?: "–"))
        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            stats.forEach { (label, value) ->
                Column {
                    Text(stringResource(label), fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, fontSize = 18.sp, lineHeight = 22.sp,
                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
                }
            }
        }
        val span = if (history.size > 1) history.last().time - history.first().time else 0L
        val tickHeight = with(LocalDensity.current) { 14.sp.toDp() }
        // Time runs from left to right in every language.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(Modifier.fillMaxWidth().padding(top = 6.dp).height(maxOf(46.dp + tickHeight, tickHeight * 3))) {
                Column(Modifier.width(30.dp).fillMaxHeight().clearAndSetSemantics { },
                    verticalArrangement = Arrangement.SpaceBetween) {
                    FpsGraphScale.ticks(top).forEach { tick ->
                        Box(Modifier.fillMaxWidth().height(tickHeight), contentAlignment = Alignment.CenterEnd) {
                            Text(tick.toString(), fontSize = 10.sp, lineHeight = 14.sp, color = labelColor,
                                maxLines = 1, softWrap = false,
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"))
                        }
                    }
                }
                // Half a label above and below keeps each line level with its number.
                Canvas(Modifier.weight(1f).fillMaxHeight()
                    .padding(start = 4.dp, top = tickHeight / 2, bottom = tickHeight / 2)) {
                    fun level(fps: Float) = size.height * (1f - (fps / top).coerceIn(0f, 1f))
                    FpsGraphScale.ticks(top).forEach { tick ->
                        val y = level(tick.toFloat())
                        drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    }
                    if (span > 0) {
                        val path = Path()
                        history.forEachIndexed { i, sample ->
                            val x = (sample.time - history.first().time).toFloat() / span * size.width
                            val y = level(sample.fps)
                            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        val fill = Path().apply {
                            addPath(path)
                            lineTo(size.width, size.height)
                            lineTo(0f, size.height)
                            close()
                        }
                        drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.34f), Color.Transparent)))
                        drawPath(path, color, style = Stroke(2.5.dp.toPx()))
                    }
                }
            }
            if (span > 0) Row(Modifier.fillMaxWidth().padding(start = 34.dp),
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.graph_seconds_ago, (span / 1000f).roundToInt()),
                    fontSize = 11.sp, lineHeight = 14.sp, color = labelColor)
                Text(stringResource(R.string.graph_now), fontSize = 11.sp, lineHeight = 14.sp, color = labelColor)
            }
        }
    }
}

@Composable
fun QuickStartAppSidebar(apps: List<AppInfo>, compact: Boolean = false,
    onMessage: (String) -> Unit = {}, onLaunched: () -> Unit = {}) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().padding(top = 6.dp).height(56.dp)
        .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = overlayInnerAlpha()), RoundedCornerShape(28.dp))
        .horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!compact) Text(stringResource(R.string.dashboard_apps), Modifier.padding(horizontal = 8.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        apps.forEach { app ->
            Box(Modifier.size(52.dp).clip(CircleShape).clickable {
                launchAppInFreeformMode(context, app.packageName,
                    onFailure = { onMessage(context.getString(R.string.floating_window_unavailable)) }, onLaunched = onLaunched)
            }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(40.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    Image(rememberDrawablePainter(app.icon), app.name, Modifier.size(30.dp).clip(CircleShape))
                }
            }
        }
    }
}

@Composable
fun TileEditPanel(repository: TileRepository, apps: List<AppInfo>, mainCount: Int, columns: Int,
    tablet: Boolean, compact: Boolean, onClose: () -> Unit, onMessage: (String) -> Unit, onUndoable: (String, () -> Unit) -> Unit, onEditApps: () -> Unit) {
    val context = LocalContext.current
    val drag = remember(repository, columns) { TileDragDropState(repository.tiles.toList(), columns) }
    var gridOrigin by remember { mutableStateOf(Offset.Zero) }
    var viewport by remember { mutableStateOf(Rect.Zero) }
    val editorScroll = rememberScrollState()
    val scrolled by remember { derivedStateOf { editorScroll.value > 0 } }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val edge = with(density) { 32.dp.toPx() }
    val step = with(density) { 12.dp.toPx() }
    LaunchedEffect(repository.tiles.toList(), drag.dragInProgress) {
        if (!drag.dragInProgress && drag.tileIds() != repository.tiles.map { it.id }) {
            drag.replaceTiles(repository.tiles.toList())
        }
    }
    fun save() = repository.updateTileSelection(drag.tileIds())
    val px = if (compact) 12.dp else 16.dp
    val viewConfiguration = LocalViewConfiguration.current
    val removeConfiguration = remember(viewConfiguration) {
        object : ViewConfiguration by viewConfiguration {
            override val minimumTouchTargetSize = DpSize(32.dp, 32.dp)
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (!tablet && !compact) SheetGrip()
        Row(Modifier.fillMaxWidth().height(if (compact) 48.dp else 56.dp)
            .padding(horizontal = px).padding(top = if (compact) 6.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.dashboard_edit), Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            TextButton(modifier = Modifier.semantics { contentDescription = context.getString(R.string.tile_reset_to_default) }, onClick = {
                val previous = drag.tileIds()
                val previousShortcuts = repository.miniTileIds
                repository.resetToDefault()
                repository.miniTileIds = emptyList()
                drag.replaceTiles(repository.tiles.toList())
                onUndoable(context.getString(R.string.dashboard_reset)) {
                    repository.updateTileSelection(previous)
                    repository.miniTileIds = previousShortcuts
                    drag.replaceTiles(repository.tiles.toList())
                }
            }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text(stringResource(R.string.dashboard_reset_short), fontSize = 12.sp) }
            Button(onClick = { save(); onClose() }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                Text(stringResource(R.string.dashboard_done), fontSize = 12.sp)
            }
        }
        ScrollEdge(scrolled)
        Column(Modifier.weight(1f).fillMaxWidth().clipToBounds().onGloballyPositioned { viewport = it.boundsInRoot() }
            .verticalScroll(editorScroll).padding(horizontal = px).padding(top = 8.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.dashboard_in_dashboard), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(drag.tiles.size.toString(), Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall)
                }
            }
            Text(stringResource(R.string.dashboard_drag), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.fillMaxWidth().padding(top = 8.dp).onGloballyPositioned { gridOrigin = it.positionInRoot() }
                .dragAndDropActiveGrid(contentOffset = { gridOrigin }, dragDropState = drag,
                    onPointerMoved = { position ->
                        val delta = when {
                            !drag.dragInProgress -> 0f
                            position.y < viewport.top + edge -> -step
                            position.y > viewport.bottom - edge -> step
                            else -> 0f
                        }
                        if (delta != 0f) scope.launch { editorScroll.scrollBy(delta) }
                    }, onDrop = { repository.updateTileSelection(it) })) {
                drag.tiles.chunked(columns).forEachIndexed { rowIndex, row ->
                    if (rowIndex * columns == mainCount) MoreDivider()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEachIndexed { colIndex, tile -> key(tile.id) {
                            val index = rowIndex * columns + colIndex
                            val title = if (tile.id == "screen_aspect_ratio") stringResource(R.string.tile_aspect_ratio) else tile.label
                            val removeLabel = stringResource(R.string.dashboard_remove, title)
                            Box(Modifier.weight(1f).height(if (tablet) 72.dp else 80.dp)
                                .onGloballyPositioned { coords ->
                                    val offset = coords.positionInRoot() - gridOrigin
                                    drag.updateItemPosition(tile.id, index, IntOffset(offset.x.roundToInt(), offset.y.roundToInt()), coords.size)
                                }.semantics { customActions = buildList {
                                    if (index > 0) add(CustomAccessibilityAction(context.getString(R.string.dashboard_move_earlier)) {
                                        drag.onStarted(tile); drag.onTargeting(index - 1); repository.updateTileSelection(drag.onDrop()); true
                                    })
                                    if (index < drag.tiles.lastIndex) add(CustomAccessibilityAction(context.getString(R.string.dashboard_move_later)) {
                                        drag.onStarted(tile); drag.onTargeting(index + 1); repository.updateTileSelection(drag.onDrop()); true
                                    })
                                    add(CustomAccessibilityAction(removeLabel) { drag.removeTile(tile.id); save(); true })
                                } }) {
                                Box(Modifier.fillMaxSize().padding(top = 8.dp, end = 8.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = overlayInnerAlpha()))
                                    .dragAndDropTileSource(tile, drag), contentAlignment = Alignment.Center) {
                                    if (tablet) Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Icon(Icons.Rounded.DragIndicator, stringResource(R.string.dashboard_drag), Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Icon(painterResource(tile.icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
                                        FitLabel(title, repository.tiles.firstOrNull { it.id == tile.id }?.shortLabel, Modifier.weight(1f), fontSize = 12.sp,
                                            lineHeight = 14.sp, maxLines = 2)
                                    } else {
                                        Column(Modifier.padding(horizontal = 3.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                            Icon(painterResource(tile.icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurface)
                                            FitLabel(title, repository.tiles.firstOrNull { it.id == tile.id }?.shortLabel, fontSize = 11.sp, lineHeight = 14.sp, maxLines = 2,
                                                textAlign = TextAlign.Center)
                                        }
                                        Icon(Icons.Rounded.DragIndicator, stringResource(R.string.dashboard_drag),
                                            Modifier.align(Alignment.TopStart).padding(3.dp).size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                CompositionLocalProvider(LocalViewConfiguration provides removeConfiguration) {
                                    Box(Modifier.align(Alignment.TopEnd).offset(x = 7.dp, y = (-7).dp).size(32.dp).clip(CircleShape)
                                        .clickable(onClickLabel = removeLabel) { drag.removeTile(tile.id); save() }
                                        .semantics { contentDescription = removeLabel }, contentAlignment = Alignment.Center) {
                                        Box(Modifier.size(22.dp).background(MaterialTheme.colorScheme.inverseSurface, CircleShape), contentAlignment = Alignment.Center) {
                                            Icon(Icons.Rounded.Remove, null, Modifier.size(16.dp), MaterialTheme.colorScheme.inverseOnSurface)
                                        }
                                    }
                                }
                            }
                        } }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                if (drag.tiles.size == mainCount) MoreDivider()
                if (drag.tiles.isEmpty()) Text(stringResource(R.string.dashboard_empty), Modifier.padding(vertical = 16.dp))
            }
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.dashboard_quick_apps), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.dashboard_floating), style = MaterialTheme.typography.bodySmall)
                }
                FilledTonalButton(onClick = onEditApps) { Text(stringResource(R.string.dashboard_edit_apps)) }
            }
            if (apps.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                apps.forEach { app -> Image(rememberDrawablePainter(app.icon), app.name, Modifier.padding(end = 6.dp).size(32.dp).clip(CircleShape)) }
            }
            Text(stringResource(R.string.dashboard_add), Modifier.padding(top = 20.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall)
            TileCategory.entries.forEach { category ->
                val added = drag.tileIds().toSet()
                val available = repository.addableTiles.filter { it.category == category && it.id !in added }
                if (available.isNotEmpty()) {
                    Text(stringResource(category.labelRes), Modifier.padding(top = 12.dp, bottom = 4.dp),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        available.forEach { tile ->
                            val title = if (tile.id == "screen_aspect_ratio") stringResource(R.string.tile_aspect_ratio) else tile.label
                            InputChip(selected = false, onClick = {
                                drag.addTile(DragTileData(tile.id, title, tile.icon)); save()
                                onMessage(context.getString(if (drag.tiles.size <= mainCount) R.string.dashboard_added_main
                                    else R.string.dashboard_added_more, title))
                            }, label = { FitLabel(title, tile.shortLabel) },
                                leadingIcon = { Icon(Icons.Rounded.Add, null, Modifier.size(16.dp)) })
                        }
                    }
                }
            }
            Text(stringResource(R.string.mini_tiles_title), Modifier.padding(top = 20.dp), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.mini_tiles_summary), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 48.dp) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repository.miniTileChoices.forEach { tile -> key(tile.id) {
                        val chosen = tile.id in repository.miniTileIds
                        FilterChip(selected = chosen, onClick = { repository.setMiniTile(tile.id, !chosen) },
                            enabled = chosen || !repository.miniTilesFull,
                            label = { FitLabel(tile.label, tile.shortLabel) },
                            leadingIcon = if (chosen) ({ Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }) else null)
                    } }
                }
            }
        }
    }
}

@Composable
private fun SheetGrip() {
    Box(Modifier.fillMaxWidth().height(12.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.width(32.dp).height(4.dp).background(MaterialTheme.colorScheme.outlineVariant, CircleShape))
    }
}

@Composable
private fun MoreDivider() {
    Row(Modifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.dashboard_more_starts), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
    }
}

/** Keeps a gap under the pinned header and shows a line once the content scrolls beneath it. */
@Composable
private fun ScrollEdge(scrolled: Boolean, gap: Dp = 8.dp) {
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(gap))
        Box(Modifier.fillMaxWidth().height(1.dp).background(
            if (scrolled) MaterialTheme.colorScheme.outlineVariant else Color.Transparent))
    }
}

@Composable
fun rememberCurrentTime(): String {
    val context = LocalContext.current
    val is24Hour = android.text.format.DateFormat.is24HourFormat(context)
    val timeFormat = remember(is24Hour) { SimpleDateFormat(if (is24Hour) "HH:mm" else "h:mm", Locale.getDefault()) }
    val timeState = remember { mutableStateOf(timeFormat.format(Date())) }

    DisposableEffect(timeFormat) {
        val job = Job()
        val scope = CoroutineScope(Dispatchers.Main.immediate + job)

        scope.launch {
            while (isActive) {
                val now = Date()
                val newTime = timeFormat.format(now)
                if (newTime != timeState.value) {
                    timeState.value = newTime
                }
                val millisUntilNextMinute = 60000L - (now.time % 60000L)
                delay(millisUntilNextMinute)
            }
        }

        onDispose {
            job.cancel()
        }
    }

    return timeState.value
}

private val drawablePainterCache = LruCache<Int, Painter>(100)

@Composable
fun rememberDrawablePainter(drawable: Drawable?): Painter {
    return remember(drawable?.hashCode()) {
        drawable?.let {
            val key = it.hashCode()
            drawablePainterCache.get(key) ?: run {
                val painter = it.toPainter()
                drawablePainterCache.put(key, painter)
                painter
            }
        } ?: ColorPainter(Color.Gray)
    }
}

fun Drawable.toPainter(): Painter {
    return BitmapPainter(this.toBitmap().asImageBitmap())
}

@Composable
fun QuickStartAppIcon(
    appInfo: AppInfo,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val painter = rememberDrawablePainter(appInfo.icon)
    Box(
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable {
                launchAppInFreeformMode(context, appInfo.packageName)
            },
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painter,
            contentDescription = appInfo.name,
            modifier = Modifier.size(40.dp)
        )
    }
}

fun launchAppInFreeformMode(context: Context, packageName: String,
    onFailure: (() -> Unit)? = null, onLaunched: (() -> Unit)? = null) {
    fun failed() {
        if (onFailure != null) onFailure()
        else Toast.makeText(context, R.string.floating_window_unavailable, Toast.LENGTH_SHORT).show()
    }
    try {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) { onFailure?.invoke(); return }
        val component = intent.component
        val userId = UserHandle.myUserId()
        if (component == null || !context.canLaunchInFloatingWindow(component, userId)) { failed(); return }
        val options = ActivityOptions.makeBasic().apply { setLaunchFloatingWindow(true) }
        context.startActivityAsUser(intent, options.toBundle(), UserHandle.of(userId))
        onLaunched?.invoke()
    } catch (e: Exception) {
        Log.e(TAG, "Failed to launch in freeform", e)
        onFailure?.invoke()
    }
}

internal fun Context.canLaunchInFloatingWindow(packageName: String): Boolean =
    packageManager.getLaunchIntentForPackage(packageName)?.component
        ?.let { canLaunchInFloatingWindow(it, UserHandle.myUserId()) } == true

private fun Context.canLaunchInFloatingWindow(component: ComponentName, userId: Int): Boolean =
    runCatching {
        val userContext = createContextAsUser(UserHandle.of(userId), 0)
        val info = userContext.packageManager.getActivityInfo(component, 0)
        val nonResizablePolicy = userContext.resources.getInteger(
            com.android.internal.R.integer.config_supportsNonResizableMultiWindow
        )
        val supportsNonResizable = nonResizablePolicy == 1 ||
            (nonResizablePolicy == 0 &&
                userContext.resources.configuration.smallestScreenWidthDp >= 600)
        if (!userContext.isActivityResizeable(info) && !supportsNonResizable) {
            return@runCatching false
        }

        val resources = userContext.packageManager.getResourcesForApplication(info.applicationInfo)
        val theme = resources.newTheme().apply {
            val themeId = info.themeResource.takeIf { it != 0 }
                ?: if (info.applicationInfo.targetSdkVersion < android.os.Build.VERSION_CODES.HONEYCOMB) {
                    android.R.style.Theme
                } else {
                    android.R.style.Theme_Holo
                }
            applyStyle(themeId, true)
        }
        val attributes = theme.obtainStyledAttributes(com.android.internal.R.styleable.Window)
        val noDisplay: Boolean
        val transparent: Boolean
        try {
            noDisplay = attributes.getBoolean(
                com.android.internal.R.styleable.Window_windowNoDisplay, false
            )
            transparent = ActivityInfo.isTranslucentOrFloating(attributes) &&
                !attributes.getBoolean(
                    com.android.internal.R.styleable.Window_windowShowWallpaper, false
                )
        } finally {
            attributes.recycle()
        }
        val policyComponent = info.targetActivity?.let { ComponentName(info.packageName, it) }
            ?: component
        val policy = DesktopModeCompatPolicy(userContext)
        val exemptions = WindowingExemptionsInfo.Builder()
            .setBaseActivity(policyComponent)
            .setTopActivity(policyComponent)
            .setTopActivityNoDisplay(noDisplay)
            .setActivityStackTransparent(transparent)
            .setNumActivities(1)
            .setUserId(userId)
            .setTopActivityInfo(info)
            .setTopActivityType(WindowConfiguration.ACTIVITY_TYPE_STANDARD)
            .build()
        !noDisplay && !policy.isTopActivityExemptFromDesktopWindowing(exemptions) &&
            !policy.isPackageLaunchInFullscreen(info)
    }.getOrDefault(false)

private fun Context.isActivityResizeable(info: ActivityInfo): Boolean =
    Settings.Global.getInt(
        contentResolver, Settings.Global.DEVELOPMENT_FORCE_RESIZABLE_ACTIVITIES, 0
    ) != 0 || ActivityInfo.isResizeableMode(info.resizeMode) || info.supportsPictureInPicture()

@Composable
fun rememberBatteryInfo(): BatteryInfo {
    val context = LocalContext.current
    val batteryInfo = remember { mutableStateOf(BatteryInfo()) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let {
                    val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    val percentage = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
                    
                    val tempTenths = it.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
                    val tempCelsius = tempTenths / 10f
                    
                    batteryInfo.value = BatteryInfo(
                        level = percentage,
                        temperatureC = tempCelsius,
                        charging = it.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
                    )
                }
            }
        }
        
        val intentFilter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
        }
        
        context.registerReceiver(receiver, intentFilter)
        
        val batteryStatus: Intent? = context.registerReceiver(null, intentFilter)
        batteryStatus?.let { intent ->
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percentage = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            val tempCelsius = tempTenths / 10f
            
            batteryInfo.value = BatteryInfo(
                level = percentage,
                temperatureC = tempCelsius,
                charging = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
            )
        }
        
        onDispose {
            context.unregisterReceiver(receiver)
        }
    }
    
    return batteryInfo.value
}

@Composable
fun rememberThermalSevere(): Boolean {
    val context = LocalContext.current
    val severe = remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val power = context.getSystemService(PowerManager::class.java)
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            severe.value = status >= PowerManager.THERMAL_STATUS_SEVERE
        }
        severe.value = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        power.addThermalStatusListener(context.mainExecutor, listener)

        onDispose {
            power.removeThermalStatusListener(listener)
        }
    }

    return severe.value
}

private fun getPercentage(value: Double, min: Float, max: Float): Double {
    return ((value - min) / (max - min)).coerceIn(0.0, 1.0)
}

enum class GameMode(@StringRes val displayNameRes: Int, val icon: ImageVector, @StringRes val shortNameRes: Int = 0) {
    None(R.string.game_mode_none, Icons.Filled.Block),
    Balanced(R.string.game_mode_balanced, Icons.Filled.SportsEsports, R.string.game_mode_balanced_short),
    PowerSave(R.string.game_mode_battery, Icons.Filled.EnergySavingsLeaf, R.string.game_mode_battery_short),
    Performance(R.string.game_mode_performance, Icons.Filled.ElectricBolt, R.string.game_mode_performance_short)
}

fun GameMode.toSystemGameMode(): Int = when (this) {
    GameMode.None -> GameManager.GAME_MODE_UNSUPPORTED
    GameMode.Balanced -> GameManager.GAME_MODE_STANDARD
    GameMode.PowerSave -> GameManager.GAME_MODE_BATTERY
    GameMode.Performance -> GameManager.GAME_MODE_PERFORMANCE
}

fun fromSystemGameMode(value: Int): GameMode = when (value) {
    GameManager.GAME_MODE_UNSUPPORTED -> GameMode.None
    GameManager.GAME_MODE_PERFORMANCE -> GameMode.Performance
    GameManager.GAME_MODE_BATTERY -> GameMode.PowerSave
    else -> GameMode.Balanced
}

data class AppInfo(
    val name: String,
    val icon: Drawable,
    val packageName: String
)

data class BatteryInfo(
    val level: Int = -1,
    val temperatureC: Float = 0f,
    val charging: Boolean = false
)

