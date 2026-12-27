// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

/** The last user activity known to the framework. */
data class LastActivity(val uptimeMillis: Long, val touch: Boolean)

/** What the input monitor has seen since it started; the defaults stand for a missing monitor. */
data class Fingers(
    val down: Boolean = false,
    val lastEventAt: Long? = null,
    /** When the last finger was lifted. A cancelled gesture is no lift. */
    val lastReleaseAt: Long? = null,
)

/** Follows fingers per device and pointer, because two devices can use the same pointer id. */
class FingerTracker {
    private val pressed = mutableMapOf<Int, MutableSet<Int>>()
    private var lastEventAt: Long? = null
    private var lastReleaseAt: Long? = null

    /** [first] is the start of a gesture: whatever the device had down before is gone. */
    fun press(deviceId: Int, pointerId: Int, first: Boolean, at: Long) {
        lastEventAt = at
        val pointers = pressed.getOrPut(deviceId) { mutableSetOf() }
        if (first) pointers.clear()
        pointers.add(pointerId)
    }

    fun move(at: Long) {
        lastEventAt = at
    }

    /** Fingers an event reports as down. One that went down before the monitor started is new here. */
    fun hold(deviceId: Int, pointerIds: Collection<Int>, at: Long) {
        lastEventAt = at
        pressed.getOrPut(deviceId) { mutableSetOf() }.addAll(pointerIds)
    }

    /** [last] is the end of a gesture, [cancelled] a pointer taken away from the apps. */
    fun release(deviceId: Int, pointerId: Int, last: Boolean, cancelled: Boolean, at: Long) {
        lastEventAt = at
        val pointers = pressed[deviceId] ?: return
        val known = pointers.remove(pointerId)
        if (last || pointers.isEmpty()) pressed.remove(deviceId)
        if (known && !cancelled && pressed.isEmpty()) lastReleaseAt = at
    }

    fun cancel(deviceId: Int, at: Long) {
        lastEventAt = at
        pressed.remove(deviceId)
    }

    fun clear() {
        pressed.clear()
        lastEventAt = null
        lastReleaseAt = null
    }

    fun fingers() = Fingers(pressed.isNotEmpty(), lastEventAt, lastReleaseAt)
}

/**
 * Decides when touch locks. It keeps nothing itself: the caller stores the returned state and runs
 * the next step at [Step.checkAt], or earlier when an input changes. All times are uptime
 * milliseconds, the clock of the framework's user activity.
 */
class TouchGuardPolicy(private val warningMillis: Long = 5_000L) {
    init {
        require(warningMillis in 1 until MINUTE)
    }

    enum class Phase { OFF, BLOCKED, WAITING, WARNING, LOCKED }

    data class State(
        val phase: Phase = Phase.OFF,
        /** The idle time starts here when the last activity is older. */
        val restartedAt: Long = 0L,
        val warnedAt: Long = 0L,
        val warnedFor: LastActivity? = null,
    )

    /** A lock asked for by the user. [uiGoneAt] is null until the dashboard's windows are removed. */
    data class ManualRequest(val requestedAt: Long, val uiGoneAt: Long? = null)

    data class Input(
        val now: Long,
        /** The session runs and its game is visible. */
        val active: Boolean,
        /** The option's value; 0 also when the automatic lock cannot work. */
        val minutes: Int,
        /** Null when it could not be read. */
        val activity: LastActivity?,
        val fingers: Fingers,
        val blocked: Boolean,
        val manual: ManualRequest? = null,
    )

    data class Step(
        val state: State,
        /** When to run the next step; null when only a changed input matters. */
        val checkAt: Long?,
        /** Whether the input monitor has to run. */
        val monitor: Boolean,
        /** False when the manual request is used up or dropped. */
        val keepManual: Boolean = false,
    )

    fun step(state: State, input: Input): Step {
        val now = input.now
        val off = Step(State(), checkAt = null, monitor = false)
        if (!input.active) return off
        val manual = input.manual?.takeIf { now - it.requestedAt < MANUAL_TIMEOUT }

        if (input.blocked) {
            // The dashboard blocks too, and it is still closing when the user asks for the lock.
            val closing = state.phase != Phase.LOCKED && manual != null && manual.uiGoneAt == null
            if (input.minutes == 0 && !closing) return off
            return Step(State(Phase.BLOCKED), now + if (closing) POLL else RETRY,
                monitor = true, keepManual = closing)
        }
        if (state.phase == Phase.LOCKED) return Step(state, now + LOCKED_CHECK, monitor = true)

        val restartedAt = if (state.phase == Phase.OFF || state.phase == Phase.BLOCKED) now
            else state.restartedAt
        fun waiting(checkAt: Long, from: Long = restartedAt, keepManual: Boolean = false) =
            Step(State(Phase.WAITING, from), checkAt, monitor = true, keepManual = keepManual)
        val locked = Step(State(Phase.LOCKED, restartedAt), now + LOCKED_CHECK, monitor = true)

        if (manual != null) {
            return if (manualReady(manual, input.fingers, now)) locked
                else waiting(now + POLL, keepManual = true)
        }
        if (input.minutes == 0) return off

        val duration = input.minutes * MINUTE
        val activity = input.activity ?: return waiting(now + RETRY)
        // A touch from now on cannot run out before this, so nothing has to be checked earlier.
        val earliest = now + duration - warningMillis
        if (input.fingers.down) return waiting(earliest, from = now)
        // A held key or stick reports nothing, so only a touch starts the idle time.
        if (!activity.touch) return waiting(earliest)

        val warnFrom = maxOf(activity.uptimeMillis, restartedAt) + duration - warningMillis
        if (now < warnFrom) return waiting(warnFrom)
        // The warning always runs in full, also when this step came late.
        val warning = if (state.phase == Phase.WARNING && state.warnedFor == activity) state
            else State(Phase.WARNING, restartedAt, now, activity)
        val lockAt = warning.warnedAt + warningMillis
        if (now >= lockAt) return locked
        return Step(warning, minOf(now + POLL, lockAt), monitor = true)
    }

    /** After an unlock, an interruption or a lock window that failed; also ends a lock or warning. */
    fun restart(now: Long) = State(Phase.WAITING, now)

    /** The fingers of a cancelled gesture may still be down unseen. A lock stays as it is. */
    fun touchCancelled(state: State, now: Long): State =
        if (state.phase == Phase.LOCKED) state else state.copy(restartedAt = now)

    /** Seconds to show in the warning, from the full time down to 1. */
    fun secondsLeft(state: State, now: Long): Int =
        ((state.warnedAt + warningMillis - now + 999) / 1000).toInt().coerceAtLeast(1)

    private fun manualReady(request: ManualRequest, fingers: Fingers, now: Long): Boolean {
        val uiGoneAt = request.uiGoneAt ?: return false
        if (fingers.down) return false
        if (fingers.lastReleaseAt != null && fingers.lastReleaseAt >= request.requestedAt) return true
        return now - maxOf(uiGoneAt, fingers.lastEventAt ?: uiGoneAt) >= QUIET
    }

    companion object {
        /** The choices of the option; 0 is off. */
        val MINUTES = listOf(0, 1, 3, 5, 10)

        private const val MINUTE = 60_000L
        private const val POLL = 250L
        private const val LOCKED_CHECK = 1_000L
        private const val RETRY = 5_000L
        private const val QUIET = 500L
        private const val MANUAL_TIMEOUT = 3_000L

        /** The dimmed level, or null to leave a brightness alone that is unknown or already darker. */
        fun windowBrightness(current: Float?, dimmed: Float = 0.01f): Float? =
            if (current != null && current > dimmed) dimmed else null

        /** Whether the screen turns off before touch locks; false when the timeout is unknown. */
        fun screenTurnsOffFirst(minutes: Int, screenTimeoutMillis: Long?, stayAwake: Boolean): Boolean =
            minutes > 0 && !stayAwake && screenTimeoutMillis != null &&
                screenTimeoutMillis <= minutes * MINUTE
    }
}
