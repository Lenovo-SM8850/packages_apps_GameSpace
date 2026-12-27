// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.gamebar

import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.axion.compose.lifecycle.repeatWhenAttached
import io.chaldeaprjkt.gamespace.R
import io.chaldeaprjkt.gamespace.gamebar.rememberBatteryInfo
import io.chaldeaprjkt.gamespace.gamebar.rememberCurrentTime
import io.github.miner7222.gamespace.TouchGuardPolicy
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** The countdown before touch locks, and the black window that keeps touches away from the game. */
class TouchGuardOverlay(
    private val context: Context,
    private val wm: WindowManager,
    private val onUnlock: () -> Unit,
    /** Receives the uptime at which the lock window was attached. */
    private val onLockAttached: (Long) -> Unit,
) {
    private class Window(val view: FrameLayout, val content: ComposeView,
        val params: WindowManager.LayoutParams)

    // Never cleared: a window that is hard to remove outlives the session that showed it.
    private val handler = Handler(Looper.getMainLooper())
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)!!
    private val displayManager = context.getSystemService(DisplayManager::class.java)!!
    private val secondsLeft = mutableIntStateOf(0)
    private var warning: Window? = null
    private var lock: Window? = null
    private val stuck = mutableSetOf<Window>()

    /** Shows or updates the countdown. Throws when it cannot be shown. */
    fun showWarning(seconds: Int) {
        secondsLeft.intValue = seconds
        if (warning != null) return
        val root = FrameLayout(context)
        // A new pane is announced once; the text that counts down is not.
        root.accessibilityPaneTitle = context.getString(R.string.touch_guard_warning, seconds)
        val params = windowParams(WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            val insets = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
            // Below the place where the performance overlay snaps to.
            y = insets.top + (WARNING_TOP_DP * context.resources.displayMetrics.density).toInt()
        }
        val window = createWindow(root, params) { WarningContent(secondsLeft.intValue) }
        add(window)
        warning = window
    }

    fun hideWarning() {
        val window = warning ?: return
        warning = null
        remove(window)
    }

    /** Covers the game. Throws when the window cannot be shown. */
    fun showLock() {
        check(lock == null && stuck.isEmpty()) { "An earlier window is still there" }
        val controls = LockControls(accessibility.isTouchExplorationEnabled)
        val root = LockRoot(context, controls)
        root.accessibilityPaneTitle = context.getString(R.string.touch_guard_unlock)
        val hideAfter = accessibility.getRecommendedTimeoutMillis(
            CONTROLS_MS, AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong()
        val params = windowParams(WindowManager.LayoutParams.MATCH_PARENT, 0).apply {
            // An attribute of this window: it ends with the window and changes no setting.
            dimmedBrightness()?.let { screenBrightness = it }
        }
        val window = createWindow(root, params) {
            LockContent(controls, accessibility, hideAfter) {
                root.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                handler.post { if (lock?.view === root) onUnlock() }
            }
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                val at = SystemClock.uptimeMillis()
                // Not from here: a window cannot be removed while it is being laid out.
                handler.post { if (lock?.view === root) onLockAttached(at) }
            }

            override fun onViewDetachedFromWindow(view: View) {}
        })
        add(window)
        lock = window
    }

    fun hideLock() {
        val window = lock ?: return
        lock = null
        remove(window)
    }

    private fun windowParams(size: Int, extraFlags: Int) = WindowManager.LayoutParams(
        size,
        size,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        // Without focus the game does not pause, and back, home and the shade work as before.
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or extraFlags,
        // An opaque format would drop the keep-screen-on request of the game below.
        PixelFormat.TRANSLUCENT,
    ).apply {
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        preferMinimalPostProcessing = true
        // Touches that pass through a window reach the game only when the window is trusted.
        privateFlags = privateFlags or WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY
        title = "GameSpaceTouchGuard"
    }

    private fun dimmedBrightness(): Float? = try {
        TouchGuardPolicy.windowBrightness(
            displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.brightnessInfo?.brightness)
    } catch (e: RuntimeException) {
        Log.w(TAG, "Unable to read the brightness", e)
        null
    }

    private fun createWindow(root: FrameLayout, params: WindowManager.LayoutParams,
        body: @Composable () -> Unit): Window {
        val content = ComposeView(context)
        root.apply {
            addView(content, FrameLayout.LayoutParams(params.width, params.height))
            repeatWhenAttached {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    content.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                    content.setContent { OverlayTheme(context) { body() } }
                }
            }
        }
        return Window(root, content, params)
    }

    private fun add(window: Window) {
        try {
            wm.addView(window.view, window.params)
        } catch (e: RuntimeException) {
            remove(window)
            throw e
        }
    }

    /** Never throws. A window that stays attached stops taking touches and is tried again. */
    private fun remove(window: Window) {
        val view = window.view
        // The content goes first and on its own, so an error in it cannot keep the window.
        attempt("dispose the content") { window.content.disposeComposition() }
        attempt("remove the content") { view.removeAllViews() }
        if (view.parent != null) attempt("remove the window") { wm.removeViewImmediate(view) }
        // The window manager takes the parent away from a view it has removed.
        if (view.parent == null) {
            stuck.remove(window)
            return
        }
        stuck.add(window)
        window.params.apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            alpha = 0f
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        view.visibility = View.GONE
        attempt("disarm the window") { wm.updateViewLayout(view, window.params) }
        handler.postDelayed({ remove(window) }, REMOVE_RETRY_MS)
    }

    private inline fun attempt(what: String, action: () -> Unit) {
        try {
            action()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to $what", e)
        }
    }

    private companion object {
        const val TAG = "TouchGuardOverlay"
        const val WARNING_TOP_DP = 56
        const val CONTROLS_MS = 10_000
        const val REMOVE_RETRY_MS = 250L
    }
}

/** What decides whether the clock and the lock control show on the black screen. */
private class LockControls(touchExploration: Boolean) {
    var awake by mutableStateOf(true)
    var touched by mutableStateOf(false)
    var accessibilityFocused by mutableStateOf(false)
    var touchExploration by mutableStateOf(touchExploration)

    val shown: Boolean get() = awake || touchExploration
    val inUse: Boolean get() = touched || accessibilityFocused || touchExploration
}

/** Takes every touch; the gesture that brings the controls back does nothing else. */
private class LockRoot(context: Context, private val controls: LockControls) : FrameLayout(context) {
    private var onlyWakes = false

    init {
        setBackgroundColor(AndroidColor.BLACK)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                onlyWakes = !controls.shown
                controls.awake = true
                controls.touched = true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> controls.touched = false
        }
        if (!onlyWakes) super.dispatchTouchEvent(event)
        return true
    }

    override fun onRequestSendAccessibilityEvent(child: View, event: AccessibilityEvent): Boolean {
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED -> controls.accessibilityFocused = true
            AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED -> controls.accessibilityFocused = false
        }
        return super.onRequestSendAccessibilityEvent(child, event)
    }
}

@Composable
private fun WarningContent(seconds: Int) {
    Surface(shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = overlayPanelAlpha()),
        border = overlayBorder()) {
        Text(stringResource(R.string.touch_guard_warning, seconds),
            Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun LockContent(controls: LockControls, accessibility: AccessibilityManager, hideAfter: Long,
    onUnlock: () -> Unit) {
    DisposableEffect(accessibility) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener {
            controls.touchExploration = it
        }
        accessibility.addTouchExplorationStateChangeListener(listener)
        controls.touchExploration = accessibility.isTouchExplorationEnabled
        onDispose { accessibility.removeTouchExplorationStateChangeListener(listener) }
    }
    LaunchedEffect(controls.awake, controls.inUse) {
        if (!controls.awake || controls.inUse) return@LaunchedEffect
        delay(hideAfter)
        controls.awake = false
    }
    if (controls.shown) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(32.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                val battery = rememberBatteryInfo()
                Text(rememberCurrentTime(), color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.displayMedium, textAlign = TextAlign.Center)
                if (battery.level >= 0) Text("${battery.level}%",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.titleMedium)
                UnlockControl(onUnlock)
                Text(stringResource(R.string.touch_guard_unlock_hint),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            }
        }
    } else {
        // Switches and voice control cannot touch the black screen first; they unlock directly.
        Box(Modifier.fillMaxSize().unlockAction(onUnlock))
    }
}

@Composable
private fun Modifier.unlockAction(onUnlock: () -> Unit): Modifier {
    val label = stringResource(R.string.touch_guard_unlock)
    return semantics {
        role = Role.Button
        contentDescription = label
        onClick(label = label) { onUnlock(); true }
    }
}

/** Unlocks after a slide in any direction or a hold; a tap does nothing. */
@Composable
private fun UnlockControl(onUnlock: () -> Unit) {
    val unlock by rememberUpdatedState(onUnlock)
    // The gesture that is down, written by the pointer code; null without one.
    var press by remember { mutableStateOf<Any?>(null) }
    var held by remember { mutableFloatStateOf(0f) }
    var slide by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(press) {
        held = 0f
        val current = press ?: return@LaunchedEffect
        // Counted by the clock: an animation ends at once when animations are turned off.
        val start = SystemClock.uptimeMillis()
        while (held < 1f) {
            delay(16)
            // A release cancels this effect only with the next frame.
            if (press !== current) return@LaunchedEffect
            held = ((SystemClock.uptimeMillis() - start) / HOLD_MS).coerceIn(0f, 1f)
        }
        unlock()
    }
    val track = MaterialTheme.colorScheme.outlineVariant
    val ring = MaterialTheme.colorScheme.primary
    Box(Modifier.size(96.dp).unlockAction(onUnlock)
        .pointerInput(Unit) {
            val distance = SLIDE_DISTANCE.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                press = Any()
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        // Consumed, so the column does not scroll away with the finger.
                        change.consume()
                        slide = change.position - down.position
                        if (slide.getDistance() >= distance) {
                            unlock()
                            break
                        }
                    }
                } finally {
                    press = null
                    slide = Offset.Zero
                }
            }
        }
        .drawBehind {
            val progress = maxOf(held, slide.getDistance() / SLIDE_DISTANCE.toPx()).coerceIn(0f, 1f)
            val stroke = 4.dp.toPx()
            val topLeft = Offset(stroke / 2, stroke / 2)
            val arcSize = Size(size.width - stroke, size.height - stroke)
            drawArc(track, startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = topLeft, size = arcSize, style = Stroke(stroke))
            drawArc(ring, startAngle = -90f, sweepAngle = 360f * progress, useCenter = false,
                topLeft = topLeft, size = arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.offset { IntOffset(slide.x.roundToInt(), slide.y.roundToInt()) }.size(72.dp)
            .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.materialsymbols_ic_lock_rounded_filled), null,
                Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

private val SLIDE_DISTANCE = 96.dp
private const val HOLD_MS = 1_000f
