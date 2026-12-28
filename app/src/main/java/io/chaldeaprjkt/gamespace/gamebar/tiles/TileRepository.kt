/*
 * Copyright (C) 2025-2026 AxionOS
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
package io.chaldeaprjkt.gamespace.gamebar.tiles

import android.Manifest
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.hardware.display.ColorDisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemProperties
import android.os.UserHandle
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.preference.PreferenceManager
import com.android.internal.util.ScreenshotHelper
import io.chaldeaprjkt.gamespace.R
import io.github.miner7222.gamespace.GameAspectRatioTile
import io.github.miner7222.gamespace.GameFrameInterpTile
import io.github.miner7222.gamespace.GameSuperResolutionTile
import io.github.miner7222.gamespace.gamebar.RecordingPhase
import io.github.miner7222.gamespace.gamebar.RecordingStateController
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.miner7222.gamespace.TouchSensitivitySettings
import io.github.miner7222.gamespace.gamebar.TouchSensitivityTile
import io.github.miner7222.gamespace.library.GameOption
import io.github.miner7222.gamespace.library.SessionOptions
import io.github.miner7222.gamespace.shortLabel
import io.chaldeaprjkt.gamespace.data.AppSettings
import io.chaldeaprjkt.gamespace.data.GameSession
import io.chaldeaprjkt.gamespace.data.SystemSettings
import javax.inject.Inject
import javax.inject.Singleton

/** One row of a tile's picker; [id] is only meaningful to the tile that produced it. */
data class TileOption(val id: String, val label: String, val selected: Boolean, val enabled: Boolean = true)

enum class TileKind { TOGGLE, ACTION, CYCLE, DIALOG }

enum class TileCategory(val labelRes: Int) {
    GAME_TOOLS(R.string.tile_category_game_tools),
    SOUND_NOTIFICATIONS(R.string.tile_category_sound_notifications),
    DISPLAY(R.string.tile_category_display),
    CONNECTIVITY(R.string.tile_category_connectivity),
}

/** A completed one-shot action; backends publish confirmed results, not button presses. */
data class TileActionResult(val message: String, val successful: Boolean,
    val cleanup: MemoryCleanupResult? = null)

data class TileActionCompletion(val tileId: String, val result: TileActionResult)

/** Counts kill requests returning without an exception, not processes or bytes reclaimed. */
data class MemoryCleanupResult(val count: Int, val failed: Int) {
    // A failed process-list query counts as one failed operation.
    val ok: Boolean get() = failed == 0
}

interface TileAction {
    val id: String
    val kind: TileKind
    val category: TileCategory
    val label: String
    /** A well-known shorter form of [label], used only where [label] does not fit. */
    val shortLabel: String? get() = null
    val description: String get() = label
    val icon: Int
    val isEnabled: Boolean
    val isAvailable: Boolean get() = true
    /** Current value for cycles/dialogs; toggles expose their state through [isEnabled]. */
    val valueLine: String? get() = null
    val actionResult: TileActionResult? get() = null
    val sessionOption: GameOption? get() = null
    val isSessionTile: Boolean get() = sessionOption != null
    val differsFromSaved: Boolean get() = false
    /** A short description shown at the top of the tile's detail page. */
    val detailNote: String? get() = null
    /** A short note shown below the options on the tile's detail page. */
    val detailFooter: String? get() = null
    /** A reason the tile is set but cannot take effect; the tile then uses the attention colour. */
    val notice: String? get() = null
    /** Non-empty when tapping the tile opens a picker after [toggle] ran. */
    val options: List<TileOption> get() = emptyList()
    /**
     * A one-choice tile with an off choice: a tap on the tile switches between off and the choice
     * used last, and only its arrow opens the picker.
     */
    val togglesLastChoice: Boolean get() = false
    /** The label of a second choice shown as a dropdown under [options], or null when there is none. */
    val detailChoiceLabel: String? get() = null
    val detailChoices: List<TileOption> get() = emptyList()
    fun selectDetailChoice(option: TileOption) {}
    @Composable fun observeEnabled(): State<Boolean>
    fun toggle()
    fun selectOption(option: TileOption) {}
    /**
     * Switches between off and the choice used last; see [togglesLastChoice]. False when nothing
     * was chosen yet, so the caller opens the picker.
     */
    fun toggleLastChoice(): Boolean = false
    /** Why the tile has no effect now although it is set, or null; the tile then uses the tertiary colour. */
    val limitReason: String? get() = null
}

class ToggleableTile(
    override val id: String,
    override var label: String,
    override val icon: Int,
    override val category: TileCategory,
    private val state: MutableState<Boolean>,
    private val setter: (Boolean) -> Unit,
    override val sessionOption: GameOption? = null,
    override val isSessionTile: Boolean = sessionOption != null,
    private val available: () -> Boolean = { true },
    private val readSavedDifference: () -> Boolean = { false },
    private val readValueLine: (() -> String?)? = null,
    override val shortLabel: String? = null,
    private val readLimitReason: () -> String? = { null },
) : TileAction {
    override val differsFromSaved: Boolean get() = readSavedDifference()
    override val kind = TileKind.TOGGLE
    override val isAvailable: Boolean get() = available()
    override val isEnabled: Boolean get() = state.value
    override val valueLine: String? get() = readValueLine?.invoke()
    override val limitReason: String? get() = readLimitReason()
    @Composable override fun observeEnabled(): State<Boolean> = rememberUpdatedState(state.value)
    override fun toggle() {
        if (!isAvailable) return
        state.value = !state.value
        setter(state.value)
    }
}

class FixedActionTile(
    override val id: String,
    override val label: String,
    override val icon: Int,
    override val category: TileCategory,
    private val action: () -> Unit,
    override val description: String = label,
    private val available: () -> Boolean = { true },
    private val readResult: () -> TileActionResult? = { null },
    override val shortLabel: String? = null,
) : TileAction {
    override val actionResult: TileActionResult? get() = readResult()
    override val kind = TileKind.ACTION
    override val isAvailable: Boolean get() = available()
    override val isEnabled: Boolean = false
    @Composable override fun observeEnabled(): State<Boolean> = rememberUpdatedState(false)
    override fun toggle() { if (isAvailable) action() }
}

class CycleTile(
    override val id: String,
    override val label: String,
    private val defaultIcon: Int,
    override val category: TileCategory,
    override val sessionOption: GameOption,
    private val readValue: () -> String,
    private val cycle: () -> Unit,
    private val readSavedDifference: () -> Boolean = { false },
    private val readIcon: () -> Int = { defaultIcon },
    /** Whether the tile reads as on; a cycle with no off position leaves it false. */
    private val readEnabled: () -> Boolean = { false },
    override val shortLabel: String? = null,
) : TileAction {
    override val icon: Int get() = readIcon()
    override val differsFromSaved: Boolean get() = readSavedDifference()
    override val kind = TileKind.CYCLE
    override val isEnabled: Boolean get() = readEnabled()
    override val valueLine: String get() = readValue()
    @Composable override fun observeEnabled(): State<Boolean> = rememberUpdatedState(readEnabled())
    override fun toggle() = cycle()
}

class PlatformTile(
    override val id: String,
    override val icon: Int,
    override val kind: TileKind,
    override val category: TileCategory,
    override val label: String,
    override val sessionOption: GameOption? = null,
    private val toggleAction: () -> Unit,
    private val readSavedDifference: () -> Boolean = { false },
    private val readResult: () -> TileActionResult? = { null },
    override val shortLabel: String? = null,
    private val readLimitReason: () -> String? = { null },
) : TileAction {
    override val differsFromSaved: Boolean get() = readSavedDifference()
    override val actionResult: TileActionResult? get() = readResult()
    override val limitReason: String? get() = readLimitReason()
    val activeState = mutableStateOf(false)
    val availableState = mutableStateOf(false)
    val secondaryLabelState = mutableStateOf<String?>(null)

    override val isEnabled: Boolean get() = kind == TileKind.TOGGLE && activeState.value
    override val isAvailable: Boolean get() = availableState.value
    override val valueLine: String? get() = secondaryLabelState.value
    @Composable override fun observeEnabled(): State<Boolean> = rememberUpdatedState(isEnabled)

    override fun toggle() {
        if (!isAvailable) return
        toggleAction()
    }
}

@Singleton
class TileRepository @Inject constructor(
    private val context: Context,
    private val appSettings: AppSettings,
    private val systemSettings: SystemSettings,
    private val gameSession: GameSession,
    private val aspectRatioTile: GameAspectRatioTile,
    private val frameInterpTile: GameFrameInterpTile,
    private val superResolutionTile: GameSuperResolutionTile,
) {
    private val recording = RecordingStateController()
    private val toggles = SystemToggles(context)
    private var listening = false

    private lateinit var defaultTiles: List<TileAction>
    private val platformTiles = mutableListOf<PlatformTile>()
    var onBeforePlatformAction: ((String) -> Unit)? = null
    /** A backup replaced the saved settings, including the ones only read at the session start. */
    var onSettingsReplaced: (() -> Unit)? = null
    var onScreenshotComplete: (() -> Unit)? = null
    var onScreenOff: (() -> Unit)? = null
    var onTouchGuard: (() -> Unit)? = null
    private class ScreenshotCapture(val restoreOverlays: (() -> Unit)?)

    private var screenshotSessionVisible = false
    private var screenshotCapture: ScreenshotCapture? = null
    private val latestResults = mutableStateMapOf<String, TileActionResult>()
    private val mutableActionResults = MutableSharedFlow<TileActionCompletion>(extraBufferCapacity = 16)
    val actionResults = mutableActionResults.asSharedFlow()
    private val mutableScreenshotSuccess = MutableStateFlow<Boolean?>(null)
    val screenshotSuccess = mutableScreenshotSuccess.asStateFlow()
    private val mutableStartupCleanup = MutableStateFlow<MemoryCleanupResult?>(null)
    val startupMemoryCleanup = mutableStartupCleanup.asStateFlow()
    private val mutableWifiLowLatencyActive = MutableStateFlow(false)
    val wifiLowLatencyActive = mutableWifiLowLatencyActive.asStateFlow()
    val recordingState = recording.state
    val isRecordingStateKnown: Boolean get() = recording.isKnown

    fun setWifiLowLatencyActive(active: Boolean) { mutableWifiLowLatencyActive.value = active }

    fun stopRecording() {
        if (listening && recordingState.value.phase == RecordingPhase.ACTIVE) toggles.stopScreenRecord()
    }

    private val gameFullscreen = mutableStateOf(true)

    /** Split screen and windows hide the overlays that cross the whole display. */
    fun setGameFullscreen(fullscreen: Boolean) { gameFullscreen.value = fullscreen }

    private fun fullscreenReason(on: Boolean): String? =
        if (on && !gameFullscreen.value) context.getString(R.string.tile_reason_full_screen) else null

    private fun reportFullscreenOnly(id: String, on: Boolean) {
        if (on && !gameFullscreen.value) reportActionMessage(id, context.getString(R.string.tile_full_screen_only))
    }

    /** Runs a tap on [tile]. True when the caller must open its detail page. */
    fun activate(tile: TileAction): Boolean {
        if (tile.togglesLastChoice) return !tile.toggleLastChoice()
        if (tile.id == Feature.SCREEN_RECORD && recordingState.value.phase == RecordingPhase.ACTIVE) stopRecording()
        else tile.toggle()
        return tile.id == "touch_sensitivity" || tile.options.isNotEmpty()
    }

    fun reportActionMessage(id: String, message: String) {
        publishResult(id, TileActionResult(message, successful = true))
    }

    private fun publishResult(id: String, result: TileActionResult) {
        latestResults[id] = result
        mutableActionResults.tryEmit(TileActionCompletion(id, result))
    }

    internal fun setScreenshotSessionVisible(visible: Boolean) {
        if (screenshotSessionVisible == visible) return
        screenshotSessionVisible = visible
        if (!visible) {
            // Release the old overlay state before a replacement game can use it.
            val capture = screenshotCapture
            screenshotCapture = null
            capture?.restoreOverlays?.invoke()
            latestResults.remove(Feature.SCREENSHOT)
            mutableScreenshotSuccess.value = null
        }
    }

    private fun takeScreenshot() {
        if (!listening || !screenshotSessionVisible || screenshotCapture != null) return
        val capture = ScreenshotCapture(onScreenshotComplete)
        screenshotCapture = capture
        onBeforePlatformAction?.invoke(Feature.SCREENSHOT)
        mutableScreenshotSuccess.value = null
        stateHandler.postDelayed({
            if (screenshotCapture !== capture) return@postDelayed
            try {
                screenshotHelper.takeScreenshot(
                    WindowManager.TAKE_SCREENSHOT_FULLSCREEN,
                    WindowManager.ScreenshotSource.SCREENSHOT_OTHER,
                    stateHandler
                ) { uri -> finishScreenshot(capture, uri != null) }
            } catch (_: RuntimeException) {
                finishScreenshot(capture, false)
            }
        }, 500)
    }

    private fun finishScreenshot(capture: ScreenshotCapture, successful: Boolean) {
        if (screenshotCapture !== capture) return
        screenshotCapture = null
        capture.restoreOverlays?.invoke()
        mutableScreenshotSuccess.value = successful
        publishResult(Feature.SCREENSHOT, TileActionResult(
            context.getString(if (successful) R.string.game_screenshot_saved
                else R.string.game_screenshot_failed), successful))
    }

    private val sessionRevision = mutableIntStateOf(0)
    private var optionsObservation: AutoCloseable? = null

    private fun differsFromSaved(option: GameOption): Boolean {
        // Reading the revision makes this getter observable to every Compose consumer.
        sessionRevision.intValue
        return SessionOptions.differsFromSaved(context, option)
    }

    private val _tileOrder = mutableStateListOf<String>()
    private val preferredTileOrder = mutableListOf<String>()
    private val _availableTiles = mutableStateListOf<TileAction>()
    private val haloState = mutableStateOf(false)
    private val haloEnabledSetting = "halo_reactive_enabled"
    private val haloAvailableSetting = "halo_ring_available"
    private val notificationState = mutableStateOf((appSettings.inGameOptions.current(GameOption.DANMAKU) == 1))
    private val gestureState = mutableStateOf(false)
    private val penInputState = mutableStateOf(false)
    private val touchSensitivityRevision = mutableIntStateOf(0)
    private var crosshairGame: String? = null
    private val crosshairState = mutableStateOf(false)
    private val wifiLowLatencyState = mutableStateOf(false)
    private val ringerState = mutableStateOf(AudioManager.RINGER_MODE_NORMAL)
    private val bypassChargeState = mutableStateOf(systemSettings.bypassChargeEnabled)
    private val audioManager by lazy { context.getSystemService(AudioManager::class.java) }
    private val ringerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Read AudioManager rather than trusting broadcast extras.
            ringerState.value = audioManager.ringerModeInternal
            sessionRevision.intValue++
        }
    }
    private val preferences by lazy { PreferenceManager.getDefaultSharedPreferences(context) }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            AppSettings.KEY_DANMAKU_NOTIFICATION_MODE ->
                notificationState.value = (appSettings.inGameOptions.current(GameOption.DANMAKU) == 1)
            "show_fps" -> isFpsInfoVisible.value = appSettings.showFps
            AppSettings.KEY_CROSSHAIR_GAMES ->
                crosshairState.value = appSettings.isCrosshairEnabled(crosshairGame)
        }
    }
    private val stateHandler = Handler(Looper.getMainLooper())
    private val screenshotHelper by lazy { ScreenshotHelper(context) }

    private val settingsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (listening) refreshPlatformStates()
        }
    }

    /** Complete catalogue, including temporarily unavailable selected controls. */
    val catalogue: List<TileAction> get() = defaultTiles
    val defaultMainTileCount: Int
        get() = if (context.resources.configuration.smallestScreenWidthDp >= 600) 12 else 8

    val allAvailableTiles: List<TileAction>
        get() = _availableTiles

    /** Controls the editor offers; the timed screen-on control repeats the game-long one. */
    val addableTiles: List<TileAction>
        get() = _availableTiles.filter { it.id != Feature.CAFFEINE }

    private val _tiles = mutableStateListOf<TileAction>()
    val tiles: SnapshotStateList<TileAction> get() = _tiles

    private val miniTileState = mutableStateOf(appSettings.miniTiles)

    /** The saved mini bar shortcuts, including ids that cannot be shown now. */
    var miniTileIds: List<String>
        get() = miniTileState.value
        set(value) {
            miniTileState.value = value
            appSettings.miniTiles = value
        }

    /** The shortcuts the mini bar can show now. */
    val miniTiles: List<TileAction>
        get() = miniTileIds.mapNotNull { id -> _availableTiles.find { it.id == id && canBeMiniTile(it) } }

    /** Tiles offered as shortcuts; a chosen one stays listed while it is unavailable. */
    val miniTileChoices: List<TileAction>
        get() {
            val addable = addableTiles.map { it.id }
            return catalogue.filter { canBeMiniTile(it) && (it.id in addable || it.id in miniTileIds) }
        }

    val miniTilesFull: Boolean get() = knownMiniTileIds().size >= MAX_MINI_TILES

    fun setMiniTile(id: String, chosen: Boolean) {
        val ids = miniTileIds
        miniTileIds = when {
            !chosen -> ids - id
            id in ids || miniTilesFull -> return
            // An id without a tile is kept until its place is needed.
            ids.size < MAX_MINI_TILES -> ids + id
            else -> knownMiniTileIds() + id
        }
    }

    private fun knownMiniTileIds() = miniTileIds.filter { id -> catalogue.any { it.id == id } }

    // A dialog needs the dashboard, and only the dashboard explains how the screen turns on again.
    private fun canBeMiniTile(tile: TileAction) = tile.kind != TileKind.DIALOG && tile.id != "screen_off"

    val isBrightnessVisible: MutableState<Boolean> = mutableStateOf(appSettings.brightnessEnabled)
    val isFpsGraphVisible: MutableState<Boolean> = mutableStateOf(appSettings.fpsGraphEnabled)
    val isFpsInfoVisible: MutableState<Boolean> = mutableStateOf(appSettings.showFps)

    fun setFpsInfoEnabled(enabled: Boolean) {
        isFpsInfoVisible.value = enabled
        appSettings.showFps = enabled
    }

    /** The settings instance the crosshair page edits, so it shares the editing flag with the session. */
    val crosshairSettings: AppSettings get() = appSettings

    fun init() {
        listening = true
        recording.start()
        latestResults.clear()
        mutableScreenshotSuccess.value = null
        mutableStartupCleanup.value = null
        mutableWifiLowLatencyActive.value = false
        context.registerReceiver(ringerReceiver,
            IntentFilter(AudioManager.INTERNAL_RINGER_MODE_CHANGED_ACTION).apply {
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            }, null, stateHandler, Context.RECEIVER_EXPORTED)

        defaultTiles = buildDefaultTiles()
        platformTiles.forEach(::updatePlatformTile)
        optionsObservation?.close()
        optionsObservation = appSettings.inGameOptions.observe { sessionRevision.intValue++ }
        sessionRevision.intValue++

        preferredTileOrder.clear()
        preferredTileOrder.addAll(loadTileOrder())
        isFpsInfoVisible.value = appSettings.showFps
        notificationState.value = (appSettings.inGameOptions.current(GameOption.DANMAKU) == 1)
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        toggles.register(::refreshPlatformStates) { state ->
            recording.update(state)
            platformTiles.find { it.id == Feature.SCREEN_RECORD }?.let(::updatePlatformTile)
        }
        listOf(
            haloEnabledSetting, haloAvailableSetting,
            "ax_gaming_gesture_lock",
            TouchSensitivitySettings.KEY_HIGH_POLLING, TouchSensitivitySettings.KEY_TAP,
            TouchSensitivitySettings.KEY_MOVE, TouchSensitivitySettings.KEY_EDGE,
            TouchSensitivitySettings.KEY_PEN_INPUT
        ).forEach { key ->
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(key), false, settingsObserver, UserHandle.USER_ALL
            )
        }
        context.contentResolver.registerContentObserver(
            Settings.System.getUriFor("bypass_charge_enabled"), false,
            settingsObserver, UserHandle.USER_ALL
        )
        refreshPlatformStates()
    }

    fun onGameStart(packageName: String) {
        crosshairGame = packageName
        crosshairState.value = appSettings.isCrosshairEnabled(packageName)
        aspectRatioTile.onGameStart(packageName)
        frameInterpTile.onGameStart(packageName)
        superResolutionTile.onGameStart(packageName)
        mutableStartupCleanup.value = null
        if (appSettings.inGameOptions.enabled(packageName, GameOption.MEMORY)) {
            val result = clearBackgroundProcesses()
            mutableStartupCleanup.value = result
        }
        refreshPlatformStates()
    }

    fun onGameStop() {
        crosshairGame = null
        crosshairState.value = false
        aspectRatioTile.onGameStop()
        frameInterpTile.onGameStop()
        superResolutionTile.onGameStop()
        mutableStartupCleanup.value = null
    }

    /** Reads everything kept here again; otherwise the next refresh would save the old order. */
    fun reloadSettings() {
        miniTileState.value = appSettings.miniTiles
        isBrightnessVisible.value = appSettings.brightnessEnabled
        isFpsGraphVisible.value = appSettings.fpsGraphEnabled
        isFpsInfoVisible.value = appSettings.showFps
        if (!listening || !::defaultTiles.isInitialized) return
        preferredTileOrder.clear()
        preferredTileOrder.addAll(loadTileOrder())
        refreshPlatformStates()
        onSettingsReplaced?.invoke()
    }

    fun refreshPlatformStates() {
        if (!listening || !::defaultTiles.isInitialized) return
        aspectRatioTile.refresh()
        frameInterpTile.refresh()
        superResolutionTile.refresh()
        platformTiles.forEach(::updatePlatformTile)
        notificationState.value = (appSettings.inGameOptions.current(GameOption.DANMAKU) == 1)
        haloState.value = Settings.Secure.getIntForUser(
            context.contentResolver, haloEnabledSetting, 0, UserHandle.USER_SYSTEM
        ) == 1
        bypassChargeState.value = systemSettings.bypassChargeEnabled
        isFpsInfoVisible.value = appSettings.showFps
        crosshairState.value = appSettings.isCrosshairEnabled(crosshairGame)
        gestureState.value = systemSettings.gestureLock
        penInputState.value = TouchSensitivitySettings.penInput(context)
        touchSensitivityRevision.intValue++
        wifiLowLatencyState.value = appSettings.wifiLowLatency
        ringerState.value = audioManager.ringerModeInternal
        rebuildAvailableTiles()
    }

    private fun updatePlatformTile(tile: PlatformTile) {
        tile.availableState.value = hasDeviceCapability(tile.id)
        val phase = recordingState.value.phase
        tile.activeState.value = when (tile.id) {
            Feature.CAMERA_PRIVACY, Feature.MIC_PRIVACY -> !toggles.isActive(tile.id)
            Feature.SCREEN_RECORD -> phase == RecordingPhase.ACTIVE
            else -> toggles.isActive(tile.id)
        }
        tile.secondaryLabelState.value = when (tile.id) {
            Feature.SCREEN_RECORD -> when (phase) {
                RecordingPhase.STARTING -> context.getString(R.string.dashboard_record_starting)
                RecordingPhase.ACTIVE -> context.getString(R.string.dashboard_stop_recording)
                RecordingPhase.IDLE -> null
            }
            else -> null
        }
    }

    private fun rebuildAvailableTiles() {
        val available = defaultTiles.filter { it.isAvailable }
        if (_availableTiles.toList() != available) {
            _availableTiles.clear()
            _availableTiles.addAll(available)
        }
        val order = preferredTileOrder.filter { id -> available.any { it.id == id } }
        _tileOrder.clear()
        _tileOrder.addAll(order)
        val selected = order.mapNotNull { id -> available.find { it.id == id } }
        if (_tiles.toList() != selected) {
            _tiles.clear()
            _tiles.addAll(selected)
        }
        saveTileOrder()
    }

    private fun hasDeviceCapability(id: String): Boolean {
        val pm = context.packageManager
        return when (id) {
            Feature.WIFI -> pm.hasSystemFeature(PackageManager.FEATURE_WIFI)
            Feature.BLUETOOTH ->
                pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
            Feature.MOBILE_DATA ->
                pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_DATA) &&
                    !toggles.isActive(Feature.AIRPLANE_MODE) && toggles.hasDataSubscription()
            Feature.CAFFEINE -> false
            Feature.NIGHT_LIGHT ->
                ColorDisplayManager.isNightDisplayAvailable(context)
            "halo" -> UserHandle.myUserId() == UserHandle.USER_SYSTEM &&
                ActivityManager.getCurrentUser() == UserHandle.USER_SYSTEM &&
                Settings.Secure.getIntForUser(context.contentResolver,
                    haloAvailableSetting, 0, UserHandle.USER_SYSTEM) == 1
            "fps_info" -> context.checkSelfPermission(Manifest.permission.ACCESS_FPS_COUNTER) ==
                PackageManager.PERMISSION_GRANTED
            "stay_awake" -> context.checkSelfPermission(Manifest.permission.WAKE_LOCK) ==
                PackageManager.PERMISSION_GRANTED
            "bypass_charge_enabled" -> Build.MANUFACTURER.equals("Google", ignoreCase = true) ||
                SystemProperties.getBoolean("persist.sys.ax_chg_bypass", false) ||
                SystemProperties.getBoolean("persist.sys.battery_bypass_supported", false)
            "screen_aspect_ratio" -> aspectRatioTile.isAvailable
            "touch_sensitivity", "pen_input" -> true
            "frame_interpolation" -> frameInterpTile.isAvailable
            "super_resolution" -> superResolutionTile.isAvailable
            "wifi_low_latency" -> appSettings.wifiLowLatencySupported
            "boost_memory" ->
                context.checkSelfPermission(Manifest.permission.KILL_BACKGROUND_PROCESSES) ==
                    PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.KILL_ALL_BACKGROUND_PROCESSES) ==
                    PackageManager.PERMISSION_GRANTED
            else -> true
        }
    }

    fun dispose() {
        setScreenshotSessionVisible(false)
        listening = false
        recording.dispose()
        context.unregisterReceiver(ringerReceiver)
        mutableStartupCleanup.value = null
        mutableWifiLowLatencyActive.value = false
        toggles.unregister()
        context.contentResolver.unregisterContentObserver(settingsObserver)
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        optionsObservation?.close()
        optionsObservation = null
        onBeforePlatformAction = null
        onSettingsReplaced = null
        onScreenshotComplete = null
    }

    fun setBrightnessEnabled(enabled: Boolean) {
        isBrightnessVisible.value = enabled
        appSettings.brightnessEnabled = enabled
    }

    fun setFpsGraphEnabled(enabled: Boolean) {
        isFpsGraphVisible.value = enabled
        appSettings.fpsGraphEnabled = enabled
    }

    private fun saveTileOrder() {
        if (appSettings.tileOrder != _tileOrder.toList()) appSettings.tileOrder = _tileOrder.toList()
        if (appSettings.preferredTileOrder != preferredTileOrder) {
            appSettings.preferredTileOrder = preferredTileOrder.toList()
        }
    }

    private fun defaultTileOrder(): List<String> {
        val availableIds = defaultTiles.filter { it.isAvailable }.map { it.id }.toSet()
        return DEFAULT_MAIN_ORDER.filter { it in availableIds }.take(defaultMainTileCount) + DEFAULT_MORE_ORDER
    }

    private fun loadTileOrder(): List<String> {
        val currentDefault = defaultTileOrder()
        val savedOrder = appSettings.preferredTileOrder ?: appSettings.savedTileOrder
        val snapshot = appSettings.defaultTileSnapshot
        val useDefault = savedOrder == null
        val selection = if (useDefault) currentDefault else savedOrder.orEmpty()
        // Filter the catalogue, not availability: unplugging a device or hiding a
        // capability must never remove a user's selection from its saved position.
        val catalogIds = defaultTiles.map { it.id }.toSet()
        val order = selection.filter { it in catalogIds }.distinct()
        val newSnapshot = if (useDefault) currentDefault
            else (snapshot ?: currentDefault).filter { it in catalogIds }.distinct()
        appSettings.saveTileConfiguration(order, newSnapshot, TILE_ORDER_VERSION)
        return order
    }

    fun resetToDefault() {
        val order = defaultTileOrder()
        appSettings.saveTileConfiguration(order, order, TILE_ORDER_VERSION)
        preferredTileOrder.clear()
        preferredTileOrder.addAll(order)
        rebuildAvailableTiles()
    }

    companion object {
        const val MAX_MINI_TILES = 4
        const val TILE_ORDER_VERSION = 3
        private const val RINGER_NO_CHANGE = 3
        private val DEFAULT_MAIN_ORDER = listOf(
            Feature.SCREENSHOT, Feature.SCREEN_RECORD,
            "fps_info", Feature.ZEN, "gesture_lock", "bypass_charge_enabled",
            "touch_sensitivity", "screen_off", "ringer", "notification", "screen_aspect_ratio",
            "boost_memory",
        )
        private val DEFAULT_MORE_ORDER = listOf(
            "pen_input", Feature.WIFI, Feature.BLUETOOTH,
            "frame_interpolation", "super_resolution", "crosshair",
        )
    }

    private fun clearBackgroundProcesses(): MemoryCleanupResult {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val runningApps = try {
            activityManager.runningAppProcesses ?: return MemoryCleanupResult(0, 1)
        } catch (_: RuntimeException) {
            return MemoryCleanupResult(0, 1)
        }
        // A process may host multiple packages; protect foreground packages and the game
        // even when a system dialog has temporarily moved that game to the background.
        val protectedPackages = runningApps
            .filter { it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
            .flatMap { it.pkgList?.toList().orEmpty() }
            .toSet() + context.packageName + listOfNotNull(SessionOptions.packageName(context))
        var count = 0
        var failed = 0
        runningApps
            .filter { it.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
            .flatMap { it.pkgList?.toList().orEmpty() }
            .distinct()
            .filterNot { it in protectedPackages }
            .forEach { packageName ->
                try {
                    activityManager.killBackgroundProcesses(packageName)
                    count++
                } catch (_: RuntimeException) {
                    failed++
                }
            }
        return MemoryCleanupResult(count, failed)
    }

    private fun memoryCleanupMessage(result: MemoryCleanupResult): String = context.getString(when {
        !result.ok -> R.string.game_memory_cleanup_failed
        result.count > 0 -> R.string.game_memory_cleanup_ran
        else -> R.string.game_memory_nothing_to_boost
    })

    fun updateTileSelection(selectedIds: List<String>) {
        val selected = selectedIds.filter { id -> _availableTiles.any { it.id == id } }
            .distinct().toMutableList()
        // Keep absent selections in their former slots, even when the visible order is edited.
        val order = buildList {
            preferredTileOrder.forEach { id ->
                if (_availableTiles.none { it.id == id }) add(id)
                else if (selected.isNotEmpty()) add(selected.removeAt(0))
            }
            addAll(selected)
        }
        preferredTileOrder.clear()
        preferredTileOrder.addAll(order)
        rebuildAvailableTiles()
    }

    private fun openSettings(action: String) {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) != null) context.startActivity(intent)
    }

    private fun platformTile(feature: String, iconRes: Int, fallbackLabel: String,
        shortLabel: String? = null): PlatformTile {
        val tile = PlatformTile(
            label = fallbackLabel,
            id = feature,
            icon = iconRes,
            shortLabel = shortLabel,
            readResult = { latestResults[feature] },
            // Bullet notifications replace pop-ups over a full screen game.
            readLimitReason = {
                if (feature == Feature.HEADS_UP && toggles.isActive(feature) &&
                    notificationState.value && gameFullscreen.value) {
                    context.getString(R.string.tile_reason_danmaku)
                } else null
            },
            kind = if (feature == Feature.SCREENSHOT) TileKind.ACTION else TileKind.TOGGLE,
            category = when (feature) {
                Feature.ZEN, Feature.HEADS_UP ->
                    TileCategory.SOUND_NOTIFICATIONS
                Feature.ROTATION, Feature.NIGHT_LIGHT ->
                    TileCategory.DISPLAY
                Feature.CAFFEINE, Feature.SCREENSHOT,
                Feature.SCREEN_RECORD -> TileCategory.GAME_TOOLS
                else -> TileCategory.CONNECTIVITY
            },
            sessionOption = if (feature == Feature.ZEN) GameOption.DND else null,
            toggleAction = {
                if (feature != Feature.SCREENSHOT) {
                    onBeforePlatformAction?.invoke(feature)
                }
                when (feature) {
                    Feature.ZEN -> {
                        val enabled = toggles.isActive(feature)
                        gameSession.saveGlobalOption(GameOption.DND, if (enabled) 0 else 1)
                    }
                    Feature.VPN -> {
                        if (toggles.isActive(feature)) {
                            toggles.toggle(feature)
                        } else {
                            openSettings(Settings.ACTION_VPN_SETTINGS)
                        }
                    }
                    Feature.SCREENSHOT -> takeScreenshot()
                    else -> toggles.toggle(feature)
                }
            },
        )
        platformTiles.add(tile)
        return tile
    }

    private fun buildDefaultTiles(): List<TileAction> = buildList {
        platformTiles.clear()

        add(ToggleableTile(
            id = "halo",
            category = TileCategory.GAME_TOOLS,
            available = { hasDeviceCapability("halo") },
            label = context.getString(R.string.tile_halo),
            icon = R.drawable.materialsymbols_ic_palette_rounded_filled,
            state = haloState,
            setter = { enabled ->
                if (hasDeviceCapability("halo")) {
                    Settings.Secure.putIntForUser(context.contentResolver, haloEnabledSetting,
                        if (enabled) 1 else 0, UserHandle.USER_SYSTEM)
                }
                haloState.value = Settings.Secure.getIntForUser(context.contentResolver,
                    haloEnabledSetting, 0, UserHandle.USER_SYSTEM) == 1
            },
        ))

        add(platformTile(
            Feature.WIFI,
            R.drawable.materialsymbols_ic_wifi_rounded_filled,
            context.getString(R.string.tile_wifi),
        ))
        add(platformTile(
            Feature.BLUETOOTH,
            R.drawable.materialsymbols_ic_bluetooth_rounded_filled,
            context.getString(R.string.tile_bluetooth),
        ))
        add(platformTile(
            Feature.ZEN,
            R.drawable.materialsymbols_ic_do_not_disturb_on_rounded_filled,
            context.getString(R.string.tile_dnd),
        ))
        add(platformTile(
            Feature.ROTATION,
            R.drawable.materialsymbols_ic_screen_rotation_up_rounded_filled,
            context.getString(R.string.tile_auto_rotate),
        ))
        add(platformTile(
            Feature.MOBILE_DATA,
            R.drawable.materialsymbols_ic_android_cell_4_bar_rounded_filled,
            context.getString(R.string.tile_mobile_data),
        ))
        add(platformTile(
            Feature.NIGHT_LIGHT,
            R.drawable.materialsymbols_ic_nights_stay_rounded_filled,
            context.getString(R.string.tile_night_light),
        ))
        add(platformTile(
            Feature.HEADS_UP,
            R.drawable.materialsymbols_ic_notifications_active_rounded_filled,
            context.getString(R.string.tile_heads_up),
            context.shortLabel(R.string.tile_heads_up_short),
        ))
        add(platformTile(
            Feature.CAFFEINE,
            R.drawable.materialsymbols_ic_local_cafe_rounded_filled,
            context.getString(R.string.tile_caffeine),
            context.shortLabel(R.string.tile_caffeine_short),
        ))
        add(platformTile(
            Feature.VPN,
            R.drawable.materialsymbols_ic_vpn_key_rounded_filled,
            context.getString(R.string.tile_vpn),
        ))
        add(platformTile(
            Feature.SCREEN_RECORD,
            R.drawable.materialsymbols_ic_videocam_rounded_filled,
            context.getString(R.string.tile_screen_record),
        ))
        add(platformTile(
            Feature.SCREENSHOT,
            R.drawable.materialsymbols_ic_screenshot_rounded_filled,
            context.getString(R.string.tile_screenshot),
        ))

        add(
            ToggleableTile(
                id = "notification",
                category = TileCategory.SOUND_NOTIFICATIONS,
                available = { hasDeviceCapability("notification") },
                sessionOption = GameOption.DANMAKU,
                readSavedDifference = { differsFromSaved(GameOption.DANMAKU) },
                label = context.getString(R.string.tile_danmaku),
                shortLabel = context.shortLabel(R.string.tile_danmaku_short),
                icon = R.drawable.materialsymbols_ic_forum_rounded_filled,
                state = notificationState,
                readLimitReason = { fullscreenReason(notificationState.value) },
                setter = {
                    gameSession.saveOption(GameOption.DANMAKU, if (it) 1 else 0)
                    reportFullscreenOnly("notification", it)
                }
            )
        )

        add(
            ToggleableTile(
                id = "bypass_charge_enabled",
                category = TileCategory.GAME_TOOLS,
                available = { hasDeviceCapability("bypass_charge_enabled") },
                sessionOption = GameOption.BYPASS,
                readSavedDifference = { differsFromSaved(GameOption.BYPASS) },
                label = context.getString(R.string.bypass_charge_enabled_title),
                shortLabel = context.shortLabel(R.string.bypass_charge_enabled_title_short),
                icon = R.drawable.materialsymbols_ic_battery_charging_full_rounded_filled,
                state = bypassChargeState,
                setter = { gameSession.saveOption(GameOption.BYPASS, if (it) 1 else 0) }
            )
        )

        add(ToggleableTile(
            id = "gesture_lock",
            label = context.getString(R.string.tile_gesture_lock),
            shortLabel = context.shortLabel(R.string.tile_gesture_lock_short),
            icon = R.drawable.materialsymbols_ic_lock_rounded_filled,
            category = TileCategory.GAME_TOOLS,
            sessionOption = GameOption.GESTURES,
            readSavedDifference = { differsFromSaved(GameOption.GESTURES) },
            state = gestureState,
            setter = { gameSession.saveOption(GameOption.GESTURES, if (it) 1 else 0) },
        ))
        add(TouchSensitivityTile(context) { touchSensitivityRevision.intValue })
        add(ToggleableTile(
            id = "pen_input",
            label = context.getString(R.string.tile_pen_input),
            shortLabel = context.shortLabel(R.string.tile_pen_input_short),
            icon = R.drawable.materialsymbols_ic_stylus_rounded_filled,
            category = TileCategory.GAME_TOOLS,
            state = penInputState,
            available = { hasDeviceCapability("pen_input") },
            setter = {
                TouchSensitivitySettings.setValue(context, SessionOptions.packageName(context),
                    TouchSensitivitySettings.KEY_PEN_INPUT, if (it) 1 else 0)
                penInputState.value = it
            },
        ))
        add(CycleTile(
            id = "ringer",
            label = context.getString(R.string.tile_ringer),
            defaultIcon = R.drawable.materialsymbols_ic_volume_up_rounded_filled,
            category = TileCategory.SOUND_NOTIFICATIONS,
            sessionOption = GameOption.RINGER,
            // Vibrate also silences the ringer, so only sound reads as on.
            readEnabled = { ringerState.value == AudioManager.RINGER_MODE_NORMAL },
            readIcon = {
                when (ringerState.value) {
                    AudioManager.RINGER_MODE_SILENT -> R.drawable.materialsymbols_ic_volume_off_rounded_filled
                    AudioManager.RINGER_MODE_VIBRATE -> R.drawable.materialsymbols_ic_vibration_rounded_filled
                    else -> R.drawable.materialsymbols_ic_volume_up_rounded_filled
                }
            },
            readValue = {
                context.getString(when (ringerState.value) {
                    AudioManager.RINGER_MODE_SILENT -> R.string.tile_ringer_mute
                    AudioManager.RINGER_MODE_VIBRATE -> R.string.tile_ringer_vibrate
                    else -> R.string.tile_ringer_sound
                })
            },
            cycle = {
                val current = audioManager.ringerModeInternal
                val next = when (current) {
                    AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_VIBRATE
                    AudioManager.RINGER_MODE_VIBRATE -> AudioManager.RINGER_MODE_SILENT
                    else -> AudioManager.RINGER_MODE_NORMAL
                }
                // Only vibrate and mute carry over to later games; sound lasts until this one ends.
                gameSession.saveGlobalOption(GameOption.RINGER,
                    if (next == AudioManager.RINGER_MODE_NORMAL) RINGER_NO_CHANGE else next)
                if (audioManager.ringerModeInternal != next) audioManager.ringerModeInternal = next
                ringerState.value = audioManager.ringerModeInternal
            },
        ))
        add(ToggleableTile(
            id = "wifi_low_latency",
            label = context.getString(R.string.wifi_low_latency_title),
            shortLabel = context.shortLabel(R.string.wifi_low_latency_title_short),
            icon = R.drawable.materialsymbols_ic_wifi_rounded_filled,
            category = TileCategory.CONNECTIVITY,
            state = wifiLowLatencyState,
            available = { hasDeviceCapability("wifi_low_latency") },
            setter = {
                gameSession.saveOption(GameOption.WIFI_LOW_LATENCY, if (it) 1 else 0)
                refreshPlatformStates()
            },
        ))

        add(aspectRatioTile)
        add(frameInterpTile)
        add(superResolutionTile)

        add(
            ToggleableTile(
                id = "stay_awake",
                category = TileCategory.GAME_TOOLS,
                available = { hasDeviceCapability("stay_awake") },
                sessionOption = GameOption.AWAKE,
                label = context.getString(R.string.tile_stay_awake),
                shortLabel = context.shortLabel(R.string.tile_stay_awake_short),
                icon = R.drawable.materialsymbols_ic_bedtime_rounded_filled,
                state = systemSettings.stayAwakeState,
                setter = {
                    gameSession.saveGlobalOption(GameOption.AWAKE, if (it) 1 else 0)
                }
            )
        )

        add(
            ToggleableTile(
                id = "fps_info",
                category = TileCategory.GAME_TOOLS,
                available = { hasDeviceCapability("fps_info") },
                label = context.getString(R.string.tile_fps_info),
                shortLabel = context.shortLabel(R.string.tile_fps_info_short),
                icon = R.drawable.materialsymbols_ic_bar_chart_rounded_filled,
                state = isFpsInfoVisible,
                setter = { setFpsInfoEnabled(it) }
            )
        )

        add(
            ToggleableTile(
                id = "crosshair",
                category = TileCategory.GAME_TOOLS,
                label = context.getString(R.string.tile_crosshair),
                icon = R.drawable.materialsymbols_ic_point_scan_rounded_filled,
                state = crosshairState,
                readLimitReason = { fullscreenReason(crosshairState.value) },
                setter = { enabled ->
                    // Remembered for the running game only; another game keeps its own choice.
                    crosshairGame?.let { appSettings.setCrosshairEnabled(it, enabled) }
                    crosshairState.value = appSettings.isCrosshairEnabled(crosshairGame)
                    reportFullscreenOnly("crosshair", crosshairState.value)
                }
            )
        )

        add(
            FixedActionTile(
                id = "screen_off",
                category = TileCategory.GAME_TOOLS,
                available = { hasDeviceCapability("screen_off") },
                label = context.getString(R.string.tile_screen_off),
                icon = R.drawable.materialsymbols_ic_screen_off_rounded_filled,
                description = context.getString(R.string.tile_screen_off_description),
                readResult = { latestResults["screen_off"] },
                action = { onScreenOff?.invoke() },
            )
        )

        add(
            FixedActionTile(
                id = "touch_guard",
                category = TileCategory.GAME_TOOLS,
                label = context.getString(R.string.tile_touch_guard),
                icon = R.drawable.ic_touch_lock,
                action = { onTouchGuard?.invoke() },
            )
        )

        add(
            FixedActionTile(
                id = "boost_memory",
                category = TileCategory.GAME_TOOLS,
                available = { hasDeviceCapability("boost_memory") },
                label = context.getString(R.string.tile_boost_memory),
                shortLabel = context.shortLabel(R.string.tile_boost_memory_short),
                icon = R.drawable.materialsymbols_ic_memory_rounded_filled,
                readResult = { latestResults["boost_memory"] },
                action = {
                    val result = clearBackgroundProcesses()
                    publishResult("boost_memory", TileActionResult(memoryCleanupMessage(result), result.ok, result))
                }
            )
        )
    }
}
