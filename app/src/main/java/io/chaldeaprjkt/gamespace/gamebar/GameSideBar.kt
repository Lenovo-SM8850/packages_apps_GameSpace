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

@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.chaldeaprjkt.gamespace.gamebar

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ActivityTaskManager
import android.app.TaskStackListener
import android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM
import android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
import android.content.*
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.os.Handler
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import android.view.*
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import android.window.OnBackInvokedCallback
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import io.github.miner7222.gamespace.gamebar.EdgeSwipeMonitor
import io.github.miner7222.gamespace.gamebar.MediaVolumeController
import io.github.miner7222.gamespace.gamebar.OverlayTheme
import io.github.miner7222.gamespace.gamebar.RecordingPhase
import io.github.miner7222.gamespace.gamebar.StatsOverlay
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import com.android.axion.compose.lifecycle.repeatWhenAttached
import io.chaldeaprjkt.gamespace.BuildFlags
import io.chaldeaprjkt.gamespace.R
import io.github.miner7222.gamespace.library.GameOption
import io.chaldeaprjkt.gamespace.data.AppSettings
import io.chaldeaprjkt.gamespace.data.SystemSettings
import io.chaldeaprjkt.gamespace.gamebar.brightness.*
import io.chaldeaprjkt.gamespace.gamebar.fps.*
import io.chaldeaprjkt.gamespace.gamebar.mapper.MapperController
import io.chaldeaprjkt.gamespace.gamebar.tiles.*
import io.chaldeaprjkt.gamespace.utils.*
import java.text.DecimalFormat

class GameSidebar(
    private val context: Context,
    private val wm: WindowManager,
    private val handler: Handler,
    private val appSettings: AppSettings,
    private val screenUtils: ScreenUtils,
    private val danmakuService: DanmakuService,
    private val brightnessInteractor: BrightnessInteractor,
    private val fpsInteractor: FpsInteractor,
    private val gameModeUtils: GameModeUtils,
    private val settings: SystemSettings,
    private val tileRepository: TileRepository,
    private val mapperController: MapperController,
    private val mediaVolume: MediaVolumeController,
    private val music: MusicController,
) {
    /** Called when the pill, the panel or the mapper editor starts or stops covering the game. */
    var onUiBlockingChanged: ((Boolean) -> Unit)? = null

    var onGameTaskVisibilityChanged: (() -> Unit)? = null
    var gameTaskFullscreenVisible = false
        private set
    /** The game task is visible in fullscreen windowing mode, not in split screen or a window. */
    var gameTaskFullscreen = false
        private set
    private val removingTaskIds = mutableSetOf<Int>()

    private fun updateFullscreenVisibility(visible: Boolean, fullscreen: Boolean = visible) {
        if (gameTaskFullscreenVisible == visible && gameTaskFullscreen == fullscreen) return
        gameTaskFullscreenVisible = visible
        gameTaskFullscreen = fullscreen
        onGameTaskVisibilityChanged?.invoke()
    }

    private val gameBarLayoutParam = createGameBarLayoutParam()
    private val panelLayoutParam = createPanelLayoutParam()

    private var halfWidth = 0
    private var safeHeight = 0
    private var safeArea = 0
    private var safeLeft = 0
    private var safeRight = 0
    private var shouldClose = false
    private var panelShowing = false
    private var barReady = false
    private var screenshotInProgress = false
    private var mapperEditing = false
    // The touch lock covers the game; nothing of the sidebar may open or show above it.
    private var touchGuardLocked = false
    private var gameTaskHidden = false
    private var gameVisible = false
    // Set by the auto-hide timer; only an edge swipe, the panel or a new session ends it.
    private var handleHidden = false
    private var gamePackage: String? = null
    /** The task that [gameTaskFullscreen] describes. */
    var gameTaskId = ActivityTaskManager.INVALID_TASK_ID
        private set
    // The task the framework named for this session; other tasks of the game are not used.
    var sessionTaskId = ActivityTaskManager.INVALID_TASK_ID
        private set
    private var taskListenerRegistered = false

    private lateinit var gameBarView: ComposeView
    private var panelView: View? = null

    private var sessionActive = false
    private val firstPaint = Runnable { initActions() }
    private var attachFailures = 0
    private val attachGameBar = Runnable {
        if (sessionActive && !shouldClose && gamePackage != null && ::gameBarView.isInitialized) {
            runCatching {
                if (!gameBarView.isAttachedToWindow) {
                    dockGameBar()
                    wm.addView(gameBarView, gameBarLayoutParam)
                    gameBarView.visibility = View.INVISIBLE
                    gameBarView.alpha = 0f
                }
                handler.removeCallbacks(firstPaint)
                handler.postDelayed(firstPaint, 500)
            }.onSuccess { attachFailures = 0 }.onFailure {
                attachFailures++
                scheduleAttachRetry()
            }
        }
    }

    private fun scheduleAttachRetry() {
        if (sessionActive && !shouldClose && gamePackage != null && attachFailures < 10) {
            handler.removeCallbacks(attachGameBar)
            handler.postDelayed(attachGameBar, TASK_RECHECK_DELAY_MS)
        }
    }

    private var circleOnLeft = false
    private val dockedOnLeftState = mutableStateOf(false)

    private val noOpBackDispatcherOwner = object : OnBackPressedDispatcherOwner {
        override val onBackPressedDispatcher = OnBackPressedDispatcher()
        private val reg = LifecycleRegistry(this).apply {
            currentState = Lifecycle.State.RESUMED
        }
        override val lifecycle: Lifecycle get() = reg
    }

    private val panelBackOwner = object : OnBackPressedDispatcherOwner {
        override val onBackPressedDispatcher = OnBackPressedDispatcher { requestDismissPanel() }
        override val lifecycle: Lifecycle get() = noOpBackDispatcherOwner.lifecycle
    }

    private val panelDismissing = mutableStateOf(false)

    private val showFpsState = tileRepository.isFpsInfoVisible
    private val fpsTextState = mutableStateOf("")
    private val statsOverlay by lazy {
        StatsOverlay(context, wm, handler, appSettings, fpsTextState)
    }
    private val crosshair = CrosshairController(context, wm, appSettings)
    // Held strongly because the preference store keeps its listeners weakly.
    private val crosshairListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key?.startsWith(AppSettings.KEY_CROSSHAIR_PREFIX) == true) updateCrosshairVisibility()
    }
    private val edgeSwipeMonitor = EdgeSwipeMonitor(context) { revealHandle() }
    // Held strongly because the preference store keeps its listeners weakly.
    private val autoHideListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_HANDLE_AUTO_HIDE) onAutoHideChanged()
    }
    private val isLockedState = mutableStateOf(false)
    private val isIdleState = mutableStateOf(true)
    private var pillExpanded = false
    private val pillSnapState = mutableStateOf(false)
    private val pillExpandedState = mutableStateOf(false)
    private val barAnchorState = mutableIntStateOf(0)
    private val barTouchBounds = Rect()
    // The column beside the open mini bar; empty while there is none.
    private val shortcutTouchBounds = Rect()
    private var shortcutTileId: String? = null
    private val syncBarTouchRegion = Runnable {
        if (::gameBarView.isInitialized && gameBarView.isAttachedToWindow) {
            // Compose can place scenes during drawing, after ViewRoot computed internal insets.
            // Publish on the next traversal without changing the native surface bounds.
            val region = Region(barTouchBounds)
            if (!shortcutTouchBounds.isEmpty) region.op(shortcutTouchBounds, Region.Op.UNION)
            gameBarView.viewRootImpl?.setTouchableRegion(region)
        }
    }
    private var handleCenterY = 0
    private val taskManager by lazy { ActivityTaskManager.getService() }

    private val refreshGameTask = Runnable { updateGameTaskVisibility() }

    private val taskListener = object : TaskStackListener() {
        override fun onTaskRemovalStarted(taskInfo: ActivityManager.RunningTaskInfo) {
            handler.post {
                removingTaskIds.add(taskInfo.taskId)
                updateGameTaskVisibility()
            }
        }

        override fun onTaskRemoved(taskId: Int) {
            handler.post {
                removingTaskIds.add(taskId)
                updateGameTaskVisibility()
            }
        }

        override fun onTaskDisplayChanged(taskId: Int, newDisplayId: Int) {
            scheduleGameTaskRefresh()
        }

        override fun onTaskFocusChanged(taskId: Int, focused: Boolean) {
            scheduleGameTaskRefresh()
        }

        override fun onTaskStackChanged() {
            scheduleGameTaskRefresh()
        }

        override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo) {
            scheduleGameTaskRefresh()
        }
    }

    private fun scheduleGameTaskRefresh() {
        handler.post {
            handler.removeCallbacks(refreshGameTask)
            if (gamePackage != null) {
                updateGameTaskVisibility()
                handler.postDelayed(refreshGameTask, TASK_RECHECK_DELAY_MS)
            }
        }
    }

    private fun updateGameTaskVisibility() {
        val packageName = gamePackage ?: return
        val tasks = try {
            val matchesGame = { task: ActivityManager.RunningTaskInfo ->
                task.taskId !in removingTaskIds && task.userId == UserHandle.myUserId() &&
                    (task.baseActivity?.packageName == packageName ||
                        task.topActivity?.packageName == packageName)
            }
            val activityTaskManager = ActivityTaskManager.getInstance()
            val wantedTaskId = if (sessionTaskId != ActivityTaskManager.INVALID_TASK_ID) sessionTaskId else gameTaskId
            val nearbyTasks = activityTaskManager.getTasks(TASK_QUERY_LIMIT).filter(matchesGame)
            if (nearbyTasks.isEmpty() || (wantedTaskId != ActivityTaskManager.INVALID_TASK_ID &&
                    nearbyTasks.none { it.taskId == wantedTaskId })) {
                activityTaskManager.getTasks(Int.MAX_VALUE).filter(matchesGame)
            } else {
                nearbyTasks
            }
        } catch (e: Exception) {
            Log.w("GameSidebar", "Unable to query the game task", e)
            updateFullscreenVisibility(false)
            updateStatsOverlayVisibility()
            return
        }
        val task = if (sessionTaskId != ActivityTaskManager.INVALID_TASK_ID) {
            tasks.firstOrNull { it.taskId == sessionTaskId }
        } else {
            tasks.firstOrNull { it.taskId == gameTaskId }
                ?: tasks.firstOrNull { it.isFocused }
                ?: tasks.firstOrNull { it.isVisible }
                ?: tasks.firstOrNull()
        }
        val previousTaskId = gameTaskId
        gameTaskId = task?.taskId ?: ActivityTaskManager.INVALID_TASK_ID
        // The frame rate follows the game's own task, which can appear after the session started.
        if (gameTaskId != previousTaskId) updateFpsTracking()
        val gameTaskFloating = task != null &&
            (task.isFloatingWindow || task.windowingMode == WINDOWING_MODE_FREEFORM)
        val visible = task != null && task.isVisible && !gameTaskFloating
        val fullscreen = visible && task?.windowingMode == WINDOWING_MODE_FULLSCREEN
        updateFullscreenVisibility(visible, fullscreen)
        updateStatsOverlayVisibility()
        val hidden = gameTaskFloating && task?.isFocused != true
        if (gameTaskHidden == hidden) return
        gameTaskHidden = hidden
        if (hidden) {
            forceRemovePanel()
            collapseVerticalPill()
            setPillExpanded(false)
        }
        updateGameBarVisibility()
    }

    private fun canShowHandle() = sessionActive && gameVisible && barReady && !shouldClose && !gameTaskHidden &&
        !panelShowing && !screenshotInProgress && !mapperEditing && !touchGuardLocked

    fun setTouchGuardLocked(locked: Boolean) {
        if (touchGuardLocked == locked) return
        touchGuardLocked = locked
        updateGameBarVisibility()
    }

    private fun notifyUiBlocking() {
        onUiBlockingChanged?.invoke(panelShowing || pillExpanded || mapperEditing)
    }

    private fun updateGameBarVisibility() {
        // A handle that cannot be brought back must not stay hidden.
        if (!syncEdgeSwipeMonitor()) handleHidden = false
        val wasVisible = gameBarView.visibility == View.VISIBLE
        val show = canShowHandle() && !handleHidden
        if (show && !wasVisible) syncBarWindow()
        gameBarView.visibility = if (show) View.VISIBLE else View.INVISIBLE
        // Any path that shows the handle again leaves it with a running hide timer.
        if (show && !wasVisible && appSettings.handleAutoHide) scheduleIdle()
        updateStatsOverlayVisibility()
    }

    /** The monitor exists only while the handle is hidden in a live, visible game. */
    private fun syncEdgeSwipeMonitor(): Boolean {
        val wanted = handleHidden && sessionActive && gameVisible && !gameTaskHidden && !shouldClose &&
            !touchGuardLocked
        if (!wanted) {
            edgeSwipeMonitor.stop()
            return true
        }
        return edgeSwipeMonitor.start()
    }

    private fun hideHandle() {
        if (handleHidden) return
        handleHidden = true
        updateGestureExclusions()
        updateGameBarVisibility()
    }

    private fun clearHandleHidden() {
        if (!handleHidden) return
        handleHidden = false
        updateGestureExclusions()
        updateGameBarVisibility()
    }

    private fun revealHandle() {
        if (!handleHidden) return
        clearHandleHidden()
        scheduleIdle()
    }

    private fun onAutoHideChanged() {
        if (appSettings.handleAutoHide) {
            if (canShowHandle()) scheduleIdle()
        } else {
            clearHandleHidden()
        }
    }

    private fun updateStatsOverlayVisibility() {
        statsOverlay.setVisible(showFpsState.value && sessionActive && gameVisible && gameTaskFullscreenVisible && barReady &&
            !shouldClose && !gameTaskHidden && !screenshotInProgress && !mapperEditing && !panelShowing &&
            !touchGuardLocked)
        updateCrosshairVisibility()
    }

    // The crosshair stays up with the panel open; the screenshot and the mapper editor hide it.
    private fun updateCrosshairVisibility() {
        val allowed = sessionActive && gameVisible && gameTaskFullscreen && !shouldClose &&
            !gameTaskHidden && !screenshotInProgress && !mapperEditing && !touchGuardLocked
        val wanted = appSettings.isCrosshairEnabled(gamePackage) || appSettings.crosshairEditing
        crosshair.update(allowed && wanted)
    }

    private fun updateFpsText(fps: Float) {
        if (sessionActive && !shouldClose && ::gameBarView.isInitialized &&
            gameBarView.isAttachedToWindow) {
            // An idle game shows the same dash as no reading yet
            fpsTextState.value = if (fps < FpsInteractor.IDLE_FPS) ""
                else DecimalFormat("#").format(FpsInteractor.roundFps(fps).toLong())
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun onCreate() {
        tileRepository.onSettingsReplaced = { if (barReady) dockAtSavedPosition() }
        tileRepository.onBeforePlatformAction = beforeAction@{ feature ->
            if (!sessionActive) return@beforeAction
            when (feature) {
                Feature.SCREENSHOT -> {
                    screenshotInProgress = true
                    // Keep the panel composition and its result collector attached during capture.
                    panelView?.let { view ->
                        view.alpha = 0f
                        panelLayoutParam.alpha = 0f
                        panelLayoutParam.flags = panelLayoutParam.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        runCatching { wm.updateViewLayout(view, panelLayoutParam) }
                    }
                    updateGameBarVisibility()
                }
                Feature.SCREEN_RECORD -> {
                    if (tileRepository.recordingState.value.phase == RecordingPhase.IDLE) forceRemovePanel()
                }
            }
        }
        tileRepository.onScreenshotComplete = screenshotComplete@{
            if (!sessionActive) return@screenshotComplete
            screenshotInProgress = false
            panelView?.let { view ->
                panelLayoutParam.flags = panelLayoutParam.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                view.alpha = 1f
                panelLayoutParam.alpha = 1f
                runCatching { wm.updateViewLayout(view, panelLayoutParam) }
            }
            updateGameBarVisibility()
        }
        gameBarView = ComposeView(context).apply {
            repeatWhenAttached {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                    setContent {
                        val recording by tileRepository.recordingState.collectAsState()
                        val idleOpacity by produceState(appSettings.menuOpacity, appSettings) {
                            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                                if (key == AppSettings.KEY_MENU_OPACITY)
                                    value = appSettings.menuOpacity
                            }
                            appSettings.registerPreferenceListener(listener)
                            awaitDispose { appSettings.unregisterPreferenceListener(listener) }
                        }
                        val shortcuts = tileRepository.miniTiles
                        LaunchedEffect(shortcuts.isNotEmpty()) { syncBarWindow() }
                        LaunchedEffect(tileRepository) {
                            tileRepository.actionResults.collect { showShortcutResult(it) }
                        }
                        LaunchedEffect(showFpsState.value, recording.phase, shortcuts.isNotEmpty()) {
                            if (miniDashboardOnly(showFpsState.value, recording.phase == RecordingPhase.ACTIVE,
                                    shortcuts.isNotEmpty())) {
                                setPillExpanded(false)
                            }
                        }
                        LaunchedEffect(showFpsState.value) {
                            if (!sessionActive) return@LaunchedEffect
                            updateFpsTracking()
                            updateStatsOverlayVisibility()
                        }
                        CompositionLocalProvider(
                            LocalOnBackPressedDispatcherOwner provides noOpBackDispatcherOwner,
                            LocalLayoutDirection provides LayoutDirection.Ltr,
                        ) {
                            OverlayTheme(context) {
                            GameBarView(
                                showFps = showFpsState.value,
                                fpsText = fpsTextState.value,
                                isLocked = isLockedState.value,
                                isIdle = isIdleState.value,
                                idleAlpha = (idleOpacity / 100f).coerceIn(0.2f, 1f),
                                dockedOnLeft = dockedOnLeftState.value,
                                recording = recording,
                                shortcuts = shortcuts,
                                onShortcut = { tile -> handler.post { activateShortcut(tile) } },
                                onShowPanel = { expandFps -> handler.post { showPanel(expandFps) } },
                                onStopRecording = { if (sessionActive) tileRepository.stopRecording() },
                                pillExpanded = pillExpandedState.value,
                                collapseInstantly = pillSnapState.value,
                                anchorY = barAnchorState.intValue,
                                onExpanded = { handler.post { setPillExpanded(true) } },
                                onCollapsed = { handler.post { setPillExpanded(false) } },
                                onInteraction = { pressed ->
                                    handler.removeCallbacks(miniCollapseRunnable)
                                    handler.removeCallbacks(idleRunnable)
                                    isIdleState.value = false
                                    if (!pressed) {
                                        if (pillExpanded) scheduleMiniCollapse() else scheduleIdle()
                                    }
                                },
                                onDragStart = dragStart@{
                                    if (!sessionActive) return@dragStart Pair(0, 0)
                                    val loc = IntArray(2)
                                    gameBarView.getLocationOnScreen(loc)
                                    gameBarLayoutParam.gravity = Gravity.TOP or Gravity.LEFT
                                    // Coordinates are absolute because this window does not fit system insets.
                                    gameBarLayoutParam.x = loc[0]
                                    gameBarLayoutParam.y = loc[1]
                                    runCatching { wm.updateViewLayout(gameBarView, gameBarLayoutParam) }
                                    Pair(loc[0] + if (circleOnLeft) 0 else gameBarLayoutParam.width - px(HANDLE_WIDTH_DP),
                                        handleCenterY - px(HANDLE_HEIGHT_DP) / 2)
                                },
                                onDragUpdate = dragUpdate@{ x, y ->
                                    if (!sessionActive) return@dragUpdate
                                    gameBarLayoutParam.x = x -
                                        if (circleOnLeft) 0 else gameBarLayoutParam.width - px(HANDLE_WIDTH_DP)
                                    positionGameBar(y)
                                    runCatching { wm.updateViewLayout(gameBarView, gameBarLayoutParam) }
                                },
                                onDragEnd = dragEnd@{ x, y ->
                                    if (!sessionActive) return@dragEnd
                                    circleOnLeft = x < halfWidth
                                    dockedOnLeftState.value = circleOnLeft
                                    appSettings.x = if (circleOnLeft) -1 else 1
                                    dockGameBar(y)
                                    appSettings.y = handleCenterY - px(HANDLE_HEIGHT_DP) / 2
                                    runCatching { wm.updateViewLayout(gameBarView, gameBarLayoutParam) }
                                    scheduleIdle()
                                },
                                onContentBoundsChanged = { bar, column ->
                                    if (barTouchBounds != bar || shortcutTouchBounds != column) {
                                        barTouchBounds.set(bar)
                                        shortcutTouchBounds.set(column)
                                        publishBarBounds()
                                    }
                                },
                            )
                        }
                        }
                    }
                }
            }
            // Reapply the content-only region when a session attaches a new ViewRoot.
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    view.post(syncBarTouchRegion)
                }

                override fun onViewDetachedFromWindow(view: View) {
                    view.removeCallbacks(syncBarTouchRegion)
                    shortcutTouchBounds.setEmpty()
                }
            })
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && pillExpanded &&
                    !barTouchBounds.contains(event.x.toInt(), event.y.toInt()) &&
                    !shortcutTouchBounds.contains(event.x.toInt(), event.y.toInt())) {
                    setPillExpanded(false)
                    true
                } else false
            }
        }

        updateScreenMetrics()
        danmakuService.init()
    }

    fun setGameVisible(visible: Boolean) {
        updateGameTaskVisibility()
        if (gameVisible == visible) return
        gameVisible = visible
        if (!visible) {
            forceRemovePanel()
            collapseVerticalPill()
            setPillExpanded(false)
            handleHidden = false
            updateGestureExclusions()
        }
        updateGameBarVisibility()
        mapperController.setGameVisible(visible && sessionActive)
    }

    private var sessionUserId = context.userId

    fun onGameStart(packageName: String, active: Boolean = true,
            taskId: Int = ActivityTaskManager.INVALID_TASK_ID) {
        handler.removeCallbacks(attachGameBar)
        handler.removeCallbacks(firstPaint)
        sessionActive = active
        attachFailures = 0
        sessionUserId = context.userId
        shouldClose = false
        barReady = false
        screenshotInProgress = false
        mapperEditing = false
        notifyUiBlocking()
        gameTaskHidden = false
        removingTaskIds.clear()
        updateFullscreenVisibility(false)
        handleHidden = false
        appSettings.registerPreferenceListener(autoHideListener)
        appSettings.registerPreferenceListener(crosshairListener)
        appSettings.crosshairEditingListener = { updateCrosshairVisibility() }
        gamePackage = packageName
        fpsTextState.value = ""
        sessionTaskId = taskId
        gameTaskId = taskId
        if (!taskListenerRegistered) {
            try {
                taskManager.registerTaskStackListener(taskListener)
                taskListenerRegistered = true
            } catch (e: Exception) {
                Log.w("GameSidebar", "Unable to observe the game task", e)
            }
        }
        updateGameTaskVisibility()
        scheduleGameTaskRefresh()
        if (active) {
            if (BuildFlags.MAPPER_ENABLED) mapperController.onGameStart(packageName)
            handler.post(attachGameBar)
        }
    }

    fun setSessionTask(taskId: Int) {
        if (gamePackage == null || sessionTaskId == taskId) return
        sessionTaskId = taskId
        updateGameTaskVisibility()
    }

    fun onGameLeave() {
        sessionActive = false
        updateFullscreenVisibility(false)
        handleHidden = false
        edgeSwipeMonitor.stop()
        appSettings.unregisterPreferenceListener(autoHideListener)
        appSettings.unregisterPreferenceListener(crosshairListener)
        appSettings.crosshairEditingListener = null
        appSettings.crosshairEditing = false
        crosshair.hide()
        statsOverlay.setVisible(false)
        handler.removeCallbacks(attachGameBar)
        handler.removeCallbacks(firstPaint)
        gameBarView.animate().cancel()
        updateGestureExclusions()
        gamePackage = null
        handler.removeCallbacks(refreshGameTask)
        if (taskListenerRegistered) {
            runCatching { taskManager.unregisterTaskStackListener(taskListener) }
            taskListenerRegistered = false
        }
        mapperController.onGameLeave()
        stopFpsTracking()
        shouldClose = true
        setPillExpanded(false)
        setGestureLock(false)
        handler.removeCallbacksAndMessages(null)
        forceRemovePanel()
        runCatching { wm.removeViewImmediate(gameBarView) }
    }

    fun setSessionActive(active: Boolean) {
        if (sessionActive == active) {
            if (active && !gameBarView.isAttachedToWindow) scheduleAttachRetry()
            return
        }
        sessionActive = active
        handler.removeCallbacks(attachGameBar)
        handler.removeCallbacks(firstPaint)
        if (!active) {
            barReady = false
            handleHidden = false
            gameBarView.animate().cancel()
            stopFpsTracking()
            updateGestureExclusions()
            setGestureLock(false)
            if (BuildFlags.MAPPER_ENABLED) mapperController.onGameLeave()
        } else {
            if (BuildFlags.MAPPER_ENABLED) gamePackage?.let { mapperController.onGameStart(it) }
            refreshInGameOptions()
            handler.post(attachGameBar)
        }
        updateGameBarVisibility()
    }

    fun collapseForScreenOff() {
        forceRemovePanel()
        collapseVerticalPill()
    }

    fun refreshInGameOptions() {
        if (sessionActive && gamePackage != null) setGestureLock(appSettings.inGameOptions.current(GameOption.GESTURES) == 1)
    }

    fun setGestureLock(value: Boolean) {
        val enabled = value && sessionActive && !shouldClose && gamePackage != null
        isLockedState.value = enabled
        Settings.Secure.putIntForUser(
            context.contentResolver,
            "ax_gaming_gesture_lock",
            if (enabled) 1 else 0,
            sessionUserId
        )
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        scheduleGameTaskRefresh()
        mapperController.onConfigurationChanged(newConfig)
        updateScreenMetrics()
        statsOverlay.onConfigurationChanged(newConfig)
        forceRemovePanel()
        setPillExpanded(false)
        if (!sessionActive) return
        if (gameBarView.visibility != View.VISIBLE) {
            handler.removeCallbacks(firstPaint)
            handler.postDelayed(firstPaint, 100)
        } else {
            dockGameBar()
            runCatching { wm.updateViewLayout(gameBarView, gameBarLayoutParam) }
        }
        danmakuService.updateConfiguration(newConfig)
    }

    fun openDashboard() { showPanel() }

    /**
     * Closes the dashboard and the mini bar, then runs [onClosed]. Unlike [onUiBlockingChanged] it
     * comes after the window is gone, and not at all when the window could not be removed.
     */
    fun closeForTouchGuard(onClosed: () -> Unit) {
        val panel = panelView
        forceRemovePanel()
        setPillExpanded(false)
        handler.post {
            if (panel?.isAttachedToWindow != true && !panelShowing && !pillExpanded) onClosed()
        }
    }

    private fun showPanel(initialGraphExpanded: Boolean = false) {
        updateGameTaskVisibility()
        if (!sessionActive || !gameVisible || shouldClose || gameTaskHidden || panelShowing || screenshotInProgress ||
            touchGuardLocked) return
        panelShowing = true
        clearHandleHidden()
        pillSnapState.value = true
        setPillExpanded(false)
        notifyUiBlocking()
        panelDismissing.value = false
        handler.removeCallbacks(idleRunnable)
        isIdleState.value = false

        tileRepository.refreshPlatformStates()
        updateFpsTracking()
        brightnessInteractor.start()

        panelLayoutParam.flags = panelLayoutParam.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        panelLayoutParam.alpha = 1f
        // The window opens at its final place; moving it afterwards shows as a resize from the left.
        val density = Density(context)
        updatePanelWindow(density, panelGeometry(density, context.resources.configuration, false,
            getQuickStartApps(context).isNotEmpty()))
        val pv = createPanelView(initialGraphExpanded)
        panelView = pv

        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            Process.setThreadGroupAndCpuset(Process.myTid(), Process.THREAD_GROUP_SYSTEM)
            Process.setProcessGroup(Process.myPid(), Process.THREAD_GROUP_SYSTEM)
            wm.addView(pv, panelLayoutParam)
            gameBarView.visibility = View.GONE
            updateStatsOverlayVisibility()
        } catch (_: Exception) {
            brightnessInteractor.dispose()
            panelShowing = false
            updateFpsTracking()
            notifyUiBlocking()
            updateGameBarVisibility()
            scheduleIdle()
        }
    }

    private fun requestDismissPanel() {
        panelDismissing.value = true
    }

    private fun removePanelAndRestoreCircle() {
        if (!panelShowing) return
        panelShowing = false
        appSettings.crosshairEditing = false
        notifyUiBlocking()

        brightnessInteractor.dispose()
        updateFpsTracking()

        panelView?.let { pv ->
            runCatching { wm.removeViewImmediate(pv) }
            panelView = null
        }
        runCatching {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            Process.setThreadGroupAndCpuset(Process.myTid(), Process.THREAD_GROUP_BACKGROUND)
            Process.setProcessGroup(Process.myPid(), Process.THREAD_GROUP_BACKGROUND)
        }

        if (!shouldClose) {
            updateGameBarVisibility()
            scheduleIdle()
        }
    }

    private fun forceRemovePanel() {
        if (!panelShowing) return
        panelShowing = false
        appSettings.crosshairEditing = false
        notifyUiBlocking()
        panelDismissing.value = true

        brightnessInteractor.dispose()
        updateFpsTracking()

        panelView?.let { pv ->
            runCatching { wm.removeViewImmediate(pv) }
            panelView = null
        }
        if (::gameBarView.isInitialized) {
            updateGameBarVisibility()
            if (appSettings.handleAutoHide) scheduleIdle()
        }
    }

    private fun createPanelView(initialGraphExpanded: Boolean): ComposeView {
        return ComposeView(context).apply {
            defaultFocusHighlightEnabled = false
            isFocusableInTouchMode = true
            val back = OnBackInvokedCallback { panelBackOwner.onBackPressedDispatcher.onBackPressed() }
            var backDispatcher: OnBackInvokedDispatcher? = null
            setOnKeyListener { _, keyCode, event ->
                if (keyCode != android.view.KeyEvent.KEYCODE_BACK) false
                else {
                    if (event.action == android.view.KeyEvent.ACTION_UP && !event.isCanceled)
                        panelBackOwner.onBackPressedDispatcher.onBackPressed()
                    true
                }
            }
            val touchRegion = ViewTreeObserver.OnComputeInternalInsetsListener { info ->
                // Capture outside taps without allocating a full-display surface.
                val location = IntArray(2)
                getLocationOnScreen(location)
                val bounds = wm.maximumWindowMetrics.bounds
                info.setTouchableInsets(ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION)
                info.touchableRegion.set(-location[0], -location[1],
                    bounds.width() - location[0], bounds.height() - location[1])
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    view.viewTreeObserver.addOnComputeInternalInsetsListener(touchRegion)
                    backDispatcher = view.findOnBackInvokedDispatcher()
                    backDispatcher?.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, back)
                    view.requestFocus()
                }
                override fun onViewDetachedFromWindow(view: View) {
                    backDispatcher?.unregisterOnBackInvokedCallback(back)
                    backDispatcher = null
                    view.viewTreeObserver.takeIf { it.isAlive }?.removeOnComputeInternalInsetsListener(touchRegion)
                }
            })
            var outsideGesture = false
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    outsideGesture = event.x < 0 || event.y < 0 || event.x >= width || event.y >= height
                    if (outsideGesture) requestDismissPanel()
                }
                val consumed = outsideGesture
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    outsideGesture = false
                }
                consumed
            }
            repeatWhenAttached {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                    setContent {
                        CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides panelBackOwner) {
                            OverlayTheme(context) {
                                PanelContent(initialGraphExpanded)
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PanelContent(initialGraphExpanded: Boolean) {
        val apps = remember { getQuickStartApps(context) }
        val dismissing by panelDismissing

        var entered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { entered = true }

        val show = entered && !dismissing
        val slideSign = if (circleOnLeft) -1f else 1f

        val slideOffset by animateFloatAsState(
            targetValue = if (show) 0f else slideSign * PANEL_SLIDE_PX,
            animationSpec = tween(
                durationMillis = if (show) 350 else 250,
                easing = if (show) FastOutSlowInEasing else FastOutLinearInEasing,
            ),
            label = "panel_slide",
            finishedListener = {
                if (dismissing) handler.post { removePanelAndRestoreCircle() }
            },
        )

        val panelAlpha by animateFloatAsState(
            targetValue = if (show) 1f else 0f,
            animationSpec = tween(if (show) 280 else 180),
            label = "panel_alpha",
        )

        val panelScale by animateFloatAsState(
            targetValue = if (show) 1f else 0.88f,
            animationSpec = tween(
                durationMillis = if (show) 350 else 220,
                easing = if (show) FastOutSlowInEasing else FastOutLinearInEasing,
            ),
            label = "panel_scale",
        )

        val density = LocalDensity.current
        val configuration = LocalConfiguration.current
        var editingPanel by remember { mutableStateOf(false) }
        val geometry = panelGeometry(density, configuration, editingPanel, apps.isNotEmpty())
        val (left, top, width, height, anchor) = geometry
        val transformOriginX = if (circleOnLeft) 0f else 1f
        val transformOriginY = if (height > 0.dp) ((anchor - top) / height).coerceIn(0f, 1f) else 0.5f
        var swipe by remember { mutableFloatStateOf(0f) }
        val threshold = with(density) { 48.dp.toPx() }
        val packageName = gamePackage ?: return
        val panelLeft = with(density) { left.coerceAtLeast(0.dp).roundToPx() }
        val windowLeft = panelWindowLeft(panelLeft)
        SideEffect {
            if (updatePanelWindow(density, geometry)) {
                panelView?.takeIf { it.isAttachedToWindow }?.let { wm.updateViewLayout(it, panelLayoutParam) }
            }
        }
        Box(Modifier.fillMaxSize().clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null,
        ) { if (!dismissing) requestDismissPanel() }) {
            Box(Modifier.offset { IntOffset(panelLeft - windowLeft, 0) }.width(width).height(height)
                .graphicsLayer {
                    translationX = slideOffset
                    alpha = panelAlpha
                    scaleX = panelScale
                    scaleY = panelScale
                    transformOrigin = TransformOrigin(transformOriginX, transformOriginY)
                }
                .pointerInput(circleOnLeft) {
                    detectHorizontalDragGestures(onDragStart = { swipe = 0f }, onDragEnd = {
                        if ((circleOnLeft && swipe < -threshold) || (!circleOnLeft && swipe > threshold)) requestDismissPanel()
                    }, onHorizontalDrag = { change, amount -> swipe += amount; change.consume() })
                }
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}) {
                GamePanelCard(interactor = brightnessInteractor, fpsInteractor = fpsInteractor, apps = apps,
                    gameModeUtils = gameModeUtils, systemSettings = settings, tileRepository = tileRepository,
                    mediaVolume = mediaVolume, music = music, gamePackage = packageName,
                    onDismiss = { forceRemovePanel() }, panelWidth = width, maxHeight = height,
                    handleOnLeft = dockedOnLeftState.value,
                    onEditingChanged = { editingPanel = it }, initialGraphExpanded = initialGraphExpanded)
            }
        }
    }

    private fun activateShortcut(tile: TileAction) {
        if (!sessionActive || shouldClose || touchGuardLocked) return
        // A click from a screen reader sends no touch that would restart the timer.
        scheduleMiniCollapse()
        shortcutTileId = tile.id
        if (tileRepository.activate(tile)) showPanel()
    }

    /** The open dashboard shows results itself; without it only a shortcut's own result needs a message. */
    private fun showShortcutResult(completion: TileActionCompletion) {
        if (completion.tileId != shortcutTileId) return
        shortcutTileId = null
        if (panelShowing || !sessionActive) return
        if (!completion.result.successful || completion.tileId == "boost_memory" ||
            completion.result.message == context.getString(R.string.tile_full_screen_only)) {
            Toast.makeText(context, completion.result.message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun setPillExpanded(expanded: Boolean) {
        if (expanded && (!sessionActive || !gameVisible || !barReady || shouldClose || panelShowing || gameTaskHidden ||
            touchGuardLocked)) return
        // Shortcuts show their state at once, like the tiles of an opening dashboard.
        if (expanded && tileRepository.miniTileIds.isNotEmpty()) tileRepository.refreshPlatformStates()
        if (expanded && miniDashboardOnly(showFpsState.value,
                tileRepository.recordingState.value.phase == RecordingPhase.ACTIVE,
                tileRepository.miniTiles.isNotEmpty())) {
            showPanel()
            return
        }
        if (pillExpanded == expanded) return
        if (expanded) clearHandleHidden()
        handler.removeCallbacks(miniCollapseRunnable)
        handler.removeCallbacks(idleRunnable)
        pillExpanded = expanded
        if (expanded) pillSnapState.value = false
        pillExpandedState.value = expanded
        if (!expanded && !shortcutTouchBounds.isEmpty) {
            shortcutTouchBounds.setEmpty()
            publishBarBounds()
        }
        notifyUiBlocking()
        isIdleState.value = false
        if (expanded) scheduleMiniCollapse() else scheduleIdle()
        updateFpsTracking()
    }

    private fun publishBarBounds() {
        updateGestureExclusions()
        gameBarView.removeCallbacks(syncBarTouchRegion)
        gameBarView.post(syncBarTouchRegion)
    }

    private fun updateGestureExclusions() {
        if (!::gameBarView.isInitialized) return
        val bounds = Rect(barTouchBounds)
        // Beside shortcuts the bar is already reported without its space at the screen edge.
        if (pillExpanded && shortcutTouchBounds.isEmpty) {
            if (circleOnLeft) bounds.left += px(8) else bounds.right -= px(8)
        }
        gameBarView.systemGestureExclusionRects =
            if (sessionActive && !handleHidden && !bounds.isEmpty)
                listOf(bounds, Rect(shortcutTouchBounds)).filterNot { it.isEmpty }
            else emptyList()
    }

    private fun collapseVerticalPill() {
        setPillExpanded(false)
    }

    private val miniCollapseRunnable = Runnable { setPillExpanded(false) }

    private fun scheduleMiniCollapse() {
        handler.removeCallbacks(miniCollapseRunnable)
        if (pillExpanded && !shouldClose) handler.postDelayed(miniCollapseRunnable, MINI_TIMEOUT_MS)
    }

    private fun px(dp: Int) = (dp * context.resources.displayMetrics.density).toInt()

    private fun updateFpsTracking() {
        if (sessionActive && gamePackage != null && !shouldClose &&
            (showFpsState.value || pillExpanded || panelShowing) &&
            gameTaskId != ActivityTaskManager.INVALID_TASK_ID) {
            fpsInteractor.onFpsChanged = ::updateFpsText
            fpsInteractor.start(gameTaskId)
        } else {
            stopFpsTracking()
        }
    }

    private fun stopFpsTracking() {
        fpsInteractor.onFpsChanged = null
        fpsInteractor.dispose()
        fpsTextState.value = ""
    }

    private fun updateScreenMetrics() {
        val metrics = wm.maximumWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        halfWidth = bounds.width() / 2
        safeArea = insets.top + px(4)
        safeHeight = (bounds.height() - insets.bottom - px(4)).coerceAtLeast(safeArea)
        safeLeft = insets.left
        safeRight = insets.right
    }

    private fun dockAtSavedPosition() {
        circleOnLeft = appSettings.x < 0
        dockedOnLeftState.value = circleOnLeft
        dockGameBar(appSettings.y)
        runCatching { wm.updateViewLayout(gameBarView, gameBarLayoutParam) }
    }

    private fun initActions() {
        if (!sessionActive || shouldClose || gamePackage == null) return
        updateGameTaskVisibility()
        barReady = true
        updateGameBarVisibility()
        gameBarView.animate().alpha(1f).setDuration(300).start()
        dockAtSavedPosition()
        tileRepository.setFpsInfoEnabled(appSettings.showFps)
        updateFpsTracking()
        setGestureLock(appSettings.inGameOptions.current(GameOption.GESTURES) == 1)
        scheduleIdle()
    }

    private fun dockedGravity() = Gravity.TOP or (if (circleOnLeft) Gravity.LEFT else Gravity.RIGHT)

    /** Resizes the window when shortcuts appear or disappear. */
    private fun syncBarWindow() {
        val shortcuts = tileRepository.miniTiles.isNotEmpty()
        if (!gameBarView.isAttachedToWindow || (gameBarLayoutParam.width == px(miniWindowWidthDp(shortcuts)) &&
                gameBarLayoutParam.height == px(miniWindowHeightDp(shortcuts)))) return
        // Another gravity means a drag, and its end docks the bar.
        if (gameBarLayoutParam.gravity != dockedGravity()) return
        dockGameBar()
        runCatching { wm.updateViewLayout(gameBarView, gameBarLayoutParam) }
    }

    private fun dockGameBar(handleTop: Int = handleCenterY - px(HANDLE_HEIGHT_DP) / 2) {
        val shortcuts = tileRepository.miniTiles.isNotEmpty()
        gameBarLayoutParam.width = px(miniWindowWidthDp(shortcuts))
        gameBarLayoutParam.height = px(miniWindowHeightDp(shortcuts))
        gameBarLayoutParam.gravity = dockedGravity()
        gameBarLayoutParam.x = if (circleOnLeft) safeLeft else safeRight
        positionGameBar(handleTop)
    }

    private fun positionGameBar(handleTop: Int) {
        val top = handleTop.coerceIn(safeArea,
            (safeHeight - px(HANDLE_HEIGHT_DP)).coerceAtLeast(safeArea))
        handleCenterY = top + px(HANDLE_HEIGHT_DP) / 2
        // Keep the native surface stable; only the scene inside it changes size.
        gameBarLayoutParam.y = (handleCenterY - gameBarLayoutParam.height / 2).coerceIn(safeArea,
            (safeHeight - gameBarLayoutParam.height).coerceAtLeast(safeArea))
        barAnchorState.intValue = handleCenterY - gameBarLayoutParam.y
    }

    private val idleRunnable = Runnable {
        isIdleState.value = true
        if (appSettings.handleAutoHide && !pillExpanded && canShowHandle()) hideHandle()
    }

    private fun enterMapperEdit() {
        updateGameTaskVisibility()
        if (!sessionActive || !gameVisible || shouldClose || gameTaskHidden) return
        mapperEditing = true
        updateStatsOverlayVisibility()
        notifyUiBlocking()
        forceRemovePanel()
        gameBarView.animate().alpha(0f).setDuration(150).withEndAction {
            gameBarView.visibility = View.GONE
        }.start()
        mapperController.onEditStarted = null
        mapperController.onEditFinished = {
            handler.post {
                if (!sessionActive) return@post
                mapperEditing = false
                notifyUiBlocking()
                updateGameBarVisibility()
                gameBarView.animate().alpha(1f).setDuration(200).start()
                scheduleIdle()
            }
        }
        mapperController.enterEditMode()
    }

    private fun scheduleIdle() {
        handler.removeCallbacks(idleRunnable)
        isIdleState.value = false
        if (!shouldClose && !pillExpanded && !panelShowing) handler.postDelayed(idleRunnable, IDLE_TIMEOUT_MS)
    }

    private fun getQuickStartApps(context: Context): List<AppInfo> {
        val appList = mutableListOf<AppInfo>()
        val packageManager = context.packageManager
        if (appSettings.quickStartApps.isNullOrEmpty() == false) {
            val packages = appSettings.quickStartApps.split(",")
            for (pkg in packages) {
                try {
                    val appInfo = packageManager.getApplicationInfo(pkg, 0)
                    val appName = packageManager.getApplicationLabel(appInfo).toString()
                    val icon = packageManager.getApplicationIcon(appInfo)
                    appList.add(AppInfo(name = appName, icon = icon, packageName = pkg))
                } catch (_: Exception) {}
            }
        }
        return appList
    }

    private fun createGameBarLayoutParam() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        setFitInsetsTypes(0)
        width = px(MINI_WIDTH_DP)
        height = px(MINI_RECORDING_HEIGHT_DP)
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        preferMinimalPostProcessing = true
        gravity = Gravity.TOP or Gravity.END
    }

    private data class PanelGeometry(val left: Dp, val top: Dp, val width: Dp, val height: Dp,
        val anchor: Dp)

    private fun panelGeometry(density: Density, configuration: Configuration, editing: Boolean,
        hasApps: Boolean): PanelGeometry {
        val metrics = wm.maximumWindowMetrics
        val tablet = configuration.smallestScreenWidthDp >= 600
        val insets = if (tablet) {
            android.graphics.Insets.max(
                metrics.windowInsets.getInsets(android.view.WindowInsets.Type.systemBars()),
                metrics.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.displayCutout()))
        } else {
            metrics.windowInsets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        }
        val safeLeft = with(density) { insets.left.toDp() }
        val safeTop = with(density) { insets.top.toDp() }
        val safeWidth = with(density) { (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(0).toDp() }
        val safeHeightDp = with(density) { (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(0).toDp() }
        val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val phonePortrait = !tablet && !landscape
        val width = minOf(if (tablet) { if (landscape) 420.dp else 400.dp }
            else if (landscape) 340.dp else safeWidth, (safeWidth - 24.dp).coerceAtLeast(0.dp))
        val primaryRows = (minOf(8, tileRepository.tiles.size) + 3) / 4
        val portraitContentHeight = 249.dp + 72.dp * primaryRows + 8.dp * (primaryRows - 1).coerceAtLeast(0) +
            (if (tileRepository.tiles.size > 8) 55.dp else 0.dp) + (if (hasApps) 62.dp else 0.dp) + 12.dp
        val height = when {
            phonePortrait && editing -> (safeHeightDp - 72.dp).coerceAtLeast(0.dp)
            phonePortrait -> minOf(portraitContentHeight, (safeHeightDp - 24.dp).coerceAtLeast(0.dp))
            !tablet -> (safeHeightDp - 24.dp).coerceAtLeast(0.dp)
            else -> minOf(640.dp, (safeHeightDp - 32.dp).coerceAtLeast(0.dp))
        }
        // Full-height phone landscapes leave 12dp above/below; other edge panels use 16dp.
        val margin = minOf(16.dp, ((safeHeightDp - height) / 2).coerceAtLeast(0.dp))
        val anchor = with(density) { handleCenterY.toDp() }
        val top = if (phonePortrait) safeTop + safeHeightDp - height - 12.dp
            else (anchor - height / 2).coerceIn(safeTop + margin,
                (safeTop + safeHeightDp - height - margin).coerceAtLeast(safeTop + margin))
        val left = if (phonePortrait || circleOnLeft) safeLeft + 12.dp
            else safeLeft + safeWidth - width - 12.dp
        return PanelGeometry(left, top, width, height, anchor)
    }

    private fun panelWindowLeft(panelLeft: Int): Int =
        if (circleOnLeft) (panelLeft - PANEL_SLIDE_PX).coerceAtLeast(0) else panelLeft

    /** Includes only the slide's visible sweep, keeping the panel at its screen position. */
    private fun updatePanelWindow(density: Density, geometry: PanelGeometry): Boolean {
        val panelLeft = with(density) { geometry.left.coerceAtLeast(0.dp).roundToPx() }
        val panelTop = with(density) { geometry.top.coerceAtLeast(0.dp).roundToPx() }
        val panelWidth = with(density) { geometry.width.roundToPx().coerceAtLeast(1) }
        val panelHeight = with(density) { geometry.height.roundToPx().coerceAtLeast(1) }
        val windowLeft = panelWindowLeft(panelLeft)
        val windowRight = if (circleOnLeft) panelLeft + panelWidth else
            (panelLeft + panelWidth + PANEL_SLIDE_PX).coerceAtMost(wm.maximumWindowMetrics.bounds.width())
        val windowWidth = (windowRight - windowLeft).coerceAtLeast(1)
        if (panelLayoutParam.x == windowLeft && panelLayoutParam.y == panelTop &&
            panelLayoutParam.width == windowWidth && panelLayoutParam.height == panelHeight) return false
        panelLayoutParam.x = windowLeft
        panelLayoutParam.y = panelTop
        panelLayoutParam.width = windowWidth
        panelLayoutParam.height = panelHeight
        return true
    }

    private fun createPanelLayoutParam() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        setFitInsetsTypes(0)
        width = 1
        height = 1
        gravity = Gravity.TOP or Gravity.LEFT
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        preferMinimalPostProcessing = true
    }

    companion object {
        private const val PANEL_SLIDE_PX = 400
        private const val IDLE_TIMEOUT_MS = 3000L
        private const val MINI_TIMEOUT_MS = 4000L
        private const val TASK_RECHECK_DELAY_MS = 500L
        private const val TASK_QUERY_LIMIT = 16
    }
}
