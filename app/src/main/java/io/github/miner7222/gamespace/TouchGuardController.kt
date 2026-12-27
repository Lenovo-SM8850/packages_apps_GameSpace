// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.IDisplayManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.ServiceManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Display
import android.view.InputEvent
import android.view.InputEventReceiver
import android.view.InputMonitor
import android.view.InsetsSource
import android.view.InsetsState
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManagerGlobal
import android.view.accessibility.AccessibilityManager
import io.github.miner7222.gamespace.TouchGuardPolicy.Phase
import io.github.miner7222.gamespace.gamebar.TouchGuardOverlay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/**
 * Runs [TouchGuardPolicy] for the running session and makes the screen match its state.
 *
 * Main thread only, apart from the queries while the lock window is up: this thread has to stay free
 * to end the lock. Every way out of a lock removes the window before anything is queried, and any
 * error ends without a window.
 */
class TouchGuardController(
    private val context: Context,
    wm: WindowManager,
    private val host: Host,
) {
    /** The parts of the session this controller depends on. */
    interface Host {
        /** The option of the running game. */
        fun minutes(): Int
        /** Whether the session's own state rules a lock out, without asking another process. */
        fun isBlocked(): Boolean
        /** The query for whether the game has the focus; it may run on any thread. */
        fun focusQuery(): () -> Boolean
        /** Puts the session's own windows away for the lock, or back to what the session needs now. */
        fun setLocked(locked: Boolean)
        /** The user asked for a lock that is not possible now. */
        fun onManualRefused()
    }

    private data class Screens(val rotation: Int, val external: Set<Int>)

    private class LockQuery(val startedAt: Long) {
        /** Null until the answer is there. */
        var blocked: Boolean? = null
    }

    // Not shared: other owners clear all callbacks of their handlers.
    private val handler = Handler(Looper.getMainLooper())
    private val inputManager = context.getSystemService(InputManager::class.java)!!
    private val displayManager = context.getSystemService(DisplayManager::class.java)!!
    // DisplayManager waits for its answers with a lock held that removing any window needs too.
    private val displayService = IDisplayManager.Stub.asInterface(
        ServiceManager.getService(Context.DISPLAY_SERVICE))
    private val powerManager = context.getSystemService(PowerManager::class.java)!!
    private val keyguardManager = context.getSystemService(KeyguardManager::class.java)!!
    private val telephonyManager = context.getSystemService(TelephonyManager::class.java)!!
    private val telecomManager = context.getSystemService(TelecomManager::class.java)!!
    private val accessibilityManager = context.getSystemService(AccessibilityManager::class.java)!!
    private val overlay = TouchGuardOverlay(context, wm,
        onUnlock = { onUserUnlock() }, onLockAttached = { at -> onLockAttached(at) })

    private var policy = TouchGuardPolicy()
    private var state = TouchGuardPolicy.State()
    private var manual: TouchGuardPolicy.ManualRequest? = null
    private var minutes = 0
    private var active = false
    // Raised with every start and end of a session, so a late check of an old one does nothing.
    private var generation = 0
    private var pendingCheck: Runnable? = null

    private var lockShown = false
    private var lockedByUser = false
    // Null until the lock window is attached.
    private var lockAttachedAt: Long? = null
    // Set while the lock is being entered or left; the callbacks this causes are no new events.
    private var switching = false
    private var interrupted = false
    private val queryExecutor = Dispatchers.IO.asExecutor()
    // Dropped with the lock it was started for, so a late answer does nothing.
    private var lockQuery: LockQuery? = null

    private val tracker = FingerTracker()
    private var monitor: InputMonitor? = null
    private var receiver: InputEventReceiver? = null
    private var monitorFailed = false

    private var screens: Screens? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = onScreensChanged()
        override fun onDisplayRemoved(displayId: Int) = onScreensChanged()
        override fun onDisplayChanged(displayId: Int) = onScreensChanged()
    }

    /** Called with every change of whether the session runs and its game is visible. */
    fun onSessionActive(active: Boolean) {
        if (this.active == active) return
        this.active = active
        generation++
        manual = null
        if (active) {
            // The recommended time is longer for users who need more time to read.
            policy = TouchGuardPolicy(accessibilityManager.getRecommendedTimeoutMillis(
                WARNING_MS, AccessibilityManager.FLAG_CONTENT_TEXT)
                .coerceIn(WARNING_MS, MAX_WARNING_MS).toLong())
            state = TouchGuardPolicy.State()
            monitorFailed = false
            minutes = readMinutes()
            screens = readScreens()
            displayManager.registerDisplayListener(displayListener, handler)
        } else {
            release()
            displayManager.unregisterDisplayListener(displayListener)
        }
        evaluate()
    }

    /** The option changed. */
    fun refreshMinutes() {
        if (!active) return
        minutes = readMinutes()
        evaluate()
    }

    /** Asks for a lock while the dashboard is still open; [onManualUiGone] has to follow. */
    fun requestManual() {
        if (lockShown) return
        if (!active) {
            host.onManualRefused()
            return
        }
        manual = TouchGuardPolicy.ManualRequest(SystemClock.uptimeMillis())
        evaluate()
    }

    /** The windows the user asked from are removed. */
    fun onManualUiGone() {
        val request = manual ?: return
        manual = request.copy(uiGoneAt = SystemClock.uptimeMillis())
        evaluate()
    }

    /** Ends a lock, a warning and a request, and starts the idle time again. */
    fun onInterrupted() {
        if (switching) {
            interrupted = true
            return
        }
        release()
        evaluate()
    }

    /** Runs the next step now, because something it depends on changed. */
    fun evaluate() {
        if (switching) return
        try {
            step()
        } catch (e: Exception) {
            Log.w(TAG, "Touch lock ended by an error", e)
            release()
            schedule(if (active) SystemClock.uptimeMillis() + RETRY_MS else null)
        }
    }

    /** Ends everything. A window that cannot be removed is still retried after this. */
    fun stop() = onSessionActive(false)

    private fun step() {
        val limit = if (monitorFailed || !UserActivityReader.supported) 0 else minutes
        val locked = state.phase == Phase.LOCKED
        // Without a use for the answers nothing is queried.
        val wanted = active && (limit != 0 || manual != null || locked)
        val blocked = wanted && (if (locked) isLockBlocked() else isBlocked())
        val activity = if (wanted && !blocked && !locked && limit != 0) UserActivityReader.read() else null
        val request = manual
        val step = policy.step(state, TouchGuardPolicy.Input(
            now = SystemClock.uptimeMillis(), active = active, minutes = limit, activity = activity,
            fingers = tracker.fingers(), blocked = blocked, manual = request))
        state = step.state
        if (!step.keepManual) manual = null
        if (request != null && manual == null && state.phase != Phase.LOCKED) host.onManualRefused()

        if (!step.monitor) stopMonitor()
        else if (!monitorFailed && !startMonitor()) {
            // Without the monitor only the manual lock is left for this session.
            monitorFailed = true
            if (state.phase != Phase.LOCKED) {
                step()
                return
            }
        }
        schedule(step.checkAt)
        when (state.phase) {
            Phase.WARNING -> overlay.showWarning(policy.secondsLeft(state, SystemClock.uptimeMillis()))
            Phase.LOCKED -> if (!lockShown) enter(byUser = request != null)
            else -> if (lockShown) leave() else overlay.hideWarning()
        }
    }

    private fun schedule(at: Long?) {
        pendingCheck?.let { handler.removeCallbacks(it) }
        pendingCheck = null
        if (at == null) return
        val session = generation
        val check = Runnable { if (session == generation) evaluate() }
        pendingCheck = check
        handler.postAtTime(check, at)
    }

    private fun enter(byUser: Boolean) {
        switching = true
        interrupted = false
        lockShown = true
        lockedByUser = byUser
        lockAttachedAt = null
        val entered = try {
            if (isBlocked() || tracker.fingers().down) false else {
                host.setLocked(true)
                overlay.hideWarning()
                overlay.showLock()
                active && !interrupted
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to lock touch", e)
            false
        }
        switching = false
        if (!entered) giveUpLock()
    }

    /** The lock did not come about: the finger that is down belongs to the game, or a step failed. */
    private fun giveUpLock() {
        val byUser = lockedByUser
        leave()
        state = policy.restart(SystemClock.uptimeMillis())
        if (byUser && active) host.onManualRefused()
        evaluate()
    }

    private fun leave() {
        switching = true
        lockShown = false
        lockQuery = null
        overlay.hideLock()
        overlay.hideWarning()
        try {
            host.setLocked(false)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to bring back the session's windows", e)
        }
        switching = false
    }

    /** Leaves no window behind; the state is that of a fresh start. */
    private fun release() {
        val request = manual
        manual = null
        if (lockShown) leave() else overlay.hideWarning()
        state = policy.restart(SystemClock.uptimeMillis())
        if (request != null && active) host.onManualRefused()
    }

    private fun onUserUnlock() {
        if (lockShown) onInterrupted()
    }

    private fun onLockAttached(at: Long) {
        if (!lockShown) return
        lockAttachedAt = at
        if (tracker.fingers().down) giveUpLock()
    }

    private fun readMinutes(): Int = try {
        host.minutes()
    } catch (e: Exception) {
        Log.w(TAG, "Unable to read the option", e)
        0
    }

    private fun isBlocked(): Boolean = try {
        host.isBlocked() || isBlockedBySystem(host.focusQuery())
    } catch (e: Exception) {
        Log.w(TAG, "Unable to tell whether touch may lock", e)
        true
    }

    /** Goes by the last answer and asks again. No answer in time ends the lock like a blocker. */
    private fun isLockBlocked(): Boolean {
        if (host.isBlocked()) return true
        val now = SystemClock.uptimeMillis()
        val last = lockQuery
        if (last != null && last.blocked == null) {
            val late = now - last.startedAt >= QUERY_LIMIT_MS
            if (late) Log.w(TAG, "No answer on whether touch may stay locked")
            return late
        }
        if (last?.blocked == true) return true
        val query = LockQuery(now)
        val focused = host.focusQuery()
        lockQuery = query
        queryExecutor.execute {
            val blocked = isBlockedBySystem(focused)
            val current = readScreens()
            handler.post { onLockAnswer(query, blocked, current) }
        }
        return false
    }

    private fun onLockAnswer(query: LockQuery, blocked: Boolean, current: Screens?) {
        if (lockQuery !== query) return
        query.blocked = blocked
        if (current != screens) {
            screens = current
            onInterrupted()
        } else if (blocked) evaluate()
    }

    /** Waits for other processes. */
    private fun isBlockedBySystem(focused: () -> Boolean): Boolean = try {
        !focused() || !powerManager.isInteractive || keyguardManager.isKeyguardLocked ||
            inCall() || externalScreens().isNotEmpty() || keyboardShown()
    } catch (e: Exception) {
        Log.w(TAG, "Unable to tell whether touch may lock", e)
        true
    }

    @Suppress("DEPRECATION")
    private fun inCall() = telephonyManager.callState != TelephonyManager.CALL_STATE_IDLE ||
        telecomManager.isInCall

    private fun keyboardShown(): Boolean {
        val insets = InsetsState()
        checkNotNull(WindowManagerGlobal.getWindowManagerService())
            .getWindowInsets(Display.DEFAULT_DISPLAY, null, insets)
        return insets.isSourceOrDefaultVisible(InsetsSource.ID_IME, WindowInsets.Type.ime())
    }

    private fun externalScreens(): Set<Int> = displayService.getDisplayIds(false).filter { id ->
        val info = displayService.getDisplayInfo(id)
        info != null && (info.type == Display.TYPE_EXTERNAL || info.type == Display.TYPE_WIFI) &&
            info.state != Display.STATE_OFF
    }.toSet()

    private fun readScreens(): Screens? = try {
        displayService.getDisplayInfo(Display.DEFAULT_DISPLAY)?.let { Screens(it.rotation, externalScreens()) }
    } catch (e: Exception) {
        Log.w(TAG, "Unable to read the displays", e)
        null
    }

    /** Displays also report brightness and refresh rate changes; those interrupt nothing. */
    private fun onScreensChanged() {
        if (!active) return
        if (lockShown) {
            // The query reads the displays too.
            evaluate()
            return
        }
        val current = readScreens()
        if (current == screens) return
        screens = current
        onInterrupted()
    }

    /** Watches like [io.github.miner7222.gamespace.gamebar.EdgeSwipeMonitor]: it never takes part. */
    private fun startMonitor(): Boolean {
        if (receiver != null) return true
        tracker.clear()
        return try {
            val created = inputManager.monitorGestureInput(MONITOR_NAME, Display.DEFAULT_DISPLAY)
            monitor = created
            receiver = object : InputEventReceiver(created.inputChannel, Looper.getMainLooper()) {
                override fun onInputEvent(event: InputEvent) {
                    var action = MotionEvent.ACTION_MOVE
                    val at = event.eventTime
                    try {
                        if (event is MotionEvent) {
                            action = event.actionMasked
                            track(event)
                        }
                    } finally {
                        finishInputEvent(event, false)
                    }
                    if (monitor === created) onFingers(action, at)
                }
            }
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unable to monitor touch", e)
            stopMonitor()
            false
        }
    }

    private fun stopMonitor() {
        receiver?.dispose()
        receiver = null
        monitor?.dispose()
        monitor = null
        tracker.clear()
    }

    private fun track(event: MotionEvent) {
        val device = event.deviceId
        val pointer = event.getPointerId(event.actionIndex)
        val at = event.eventTime
        when (event.actionMasked) {
            // Only these report fingers that stay down; a hovering pointer never sends an UP.
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP ->
                tracker.hold(device, (0 until event.pointerCount).map { event.getPointerId(it) }, at)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> tracker.press(device, pointer, first = true, at = at)
            MotionEvent.ACTION_POINTER_DOWN -> tracker.press(device, pointer, first = false, at = at)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> tracker.release(device, pointer,
                last = event.actionMasked == MotionEvent.ACTION_UP,
                cancelled = event.flags and MotionEvent.FLAG_CANCELED != 0, at = at)
            MotionEvent.ACTION_CANCEL -> tracker.cancel(device, at)
            else -> tracker.move(at)
        }
    }

    private fun onFingers(action: Int, at: Long) {
        val pressed = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        when {
            action == MotionEvent.ACTION_CANCEL -> {
                // Opening the notification shade cancels a gesture, so this is no interruption.
                state = policy.touchCancelled(state, SystemClock.uptimeMillis())
                evaluate()
            }
            // Reported late: the finger went down before the window could take it.
            lockShown -> if (pressed && at <= (lockAttachedAt ?: Long.MAX_VALUE)) giveUpLock()
            // The policy's own checks are frequent enough for a finger that only moves.
            manual != null -> if (pressed || action == MotionEvent.ACTION_UP) evaluate()
            pressed && state.phase == Phase.WARNING -> evaluate()
        }
    }

    private companion object {
        const val TAG = "TouchGuard"
        const val MONITOR_NAME = "GameSpaceTouchGuard"
        const val WARNING_MS = 5_000
        const val MAX_WARNING_MS = 20_000
        const val RETRY_MS = 5_000L
        const val QUERY_LIMIT_MS = 3_000L
    }
}
