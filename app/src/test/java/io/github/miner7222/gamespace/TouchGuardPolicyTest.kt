// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import io.github.miner7222.gamespace.TouchGuardPolicy.Input
import io.github.miner7222.gamespace.TouchGuardPolicy.ManualRequest
import io.github.miner7222.gamespace.TouchGuardPolicy.Phase
import io.github.miner7222.gamespace.TouchGuardPolicy.State
import io.github.miner7222.gamespace.TouchGuardPolicy.Step

private const val T = 1_000_000L
private const val MIN = 60_000L
private val policy = TouchGuardPolicy()

private fun input(now: Long, minutes: Int = 1, activity: LastActivity? = LastActivity(T, true),
    fingers: Fingers = Fingers(), blocked: Boolean = false, manual: ManualRequest? = null,
    active: Boolean = true) = Input(now, active, minutes, activity, fingers, blocked, manual)

private fun Step.expect(phase: Phase, checkAt: Long?, keepManual: Boolean = false) {
    check(state.phase == phase) { "phase ${state.phase}, expected $phase" }
    check(this.checkAt == checkAt) { "checkAt ${this.checkAt}, expected $checkAt" }
    check(this.keepManual == keepManual) { "keepManual ${this.keepManual}" }
    // Off means nothing runs: no timer and no monitor.
    check((phase == Phase.OFF) == (this.checkAt == null) && monitor == (phase != Phase.OFF))
}

/** Standalone JVM checks of the touch lock's timing. */
fun main() {
    val waiting = policy.restart(T)
    val warned = policy.step(waiting, input(T + 55_000)).state

    // Off, or no session: nothing runs, whatever was there before.
    for (state in listOf(State(), waiting, warned, State(Phase.BLOCKED))) {
        policy.step(state, input(T + 90_000, minutes = 0)).expect(Phase.OFF, null)
        policy.step(state, input(T + 90_000, minutes = 0, blocked = true)).expect(Phase.OFF, null)
        policy.step(state, input(T + 90_000, active = false)).expect(Phase.OFF, null)
    }
    policy.step(State(Phase.LOCKED), input(T, active = false)).expect(Phase.OFF, null)

    // Touch, idle, warning, lock.
    for (minutes in TouchGuardPolicy.MINUTES.drop(1)) {
        val end = T + minutes * MIN
        policy.step(waiting, input(T, minutes)).expect(Phase.WAITING, end - 5_000)
        policy.step(waiting, input(end - 5_001, minutes)).expect(Phase.WAITING, end - 5_000)
        val warning = policy.step(waiting, input(end - 5_000, minutes))
        warning.expect(Phase.WARNING, end - 4_750)
        policy.step(warning.state, input(end - 100, minutes)).expect(Phase.WARNING, end)
        policy.step(warning.state, input(end, minutes)).expect(Phase.LOCKED, end + 1_000)
    }

    // Activity after the timer's restart counts from the activity.
    policy.step(waiting, input(T + 55_000, activity = LastActivity(T + 20_000, true)))
        .expect(Phase.WAITING, T + 75_000)

    // A key or controller as last activity never locks; the next touch starts the time.
    val key = LastActivity(T, false)
    policy.step(waiting, input(T + 10 * MIN, activity = key)).expect(Phase.WAITING, T + 10 * MIN + 55_000)
    policy.step(warned, input(T + 58_000, activity = LastActivity(T + 57_900, false)))
        .expect(Phase.WAITING, T + 58_000 + 55_000)

    // A finger held past the deadline, and its release without a newer activity.
    val held = policy.step(waiting, input(T + 5 * MIN, fingers = Fingers(down = true)))
    held.expect(Phase.WAITING, T + 5 * MIN + 55_000)
    policy.step(held.state, input(T + 5 * MIN + 1_000)).expect(Phase.WAITING, T + 5 * MIN + 55_000)
    policy.step(warned, input(T + 56_000, fingers = Fingers(down = true)))
        .expect(Phase.WAITING, T + 56_000 + 55_000)

    // Any activity cancels the warning.
    policy.step(warned, input(T + 57_000, activity = LastActivity(T + 56_990, true)))
        .expect(Phase.WAITING, T + 56_990 + 55_000)

    // A late check still warns for the full time.
    val late = policy.step(waiting, input(T + 3 * MIN))
    late.expect(Phase.WARNING, T + 3 * MIN + 250)
    policy.step(late.state, input(T + 3 * MIN + 4_999)).expect(Phase.WARNING, T + 3 * MIN + 5_000)
    policy.step(late.state, input(T + 3 * MIN + 5_000)).expect(Phase.LOCKED, T + 3 * MIN + 6_000)

    // Seconds count down from the full time and never reach 0.
    check(policy.secondsLeft(warned, T + 55_000) == 5)
    check(policy.secondsLeft(warned, T + 55_001) == 5)
    check(policy.secondsLeft(warned, T + 56_000) == 4)
    check(policy.secondsLeft(warned, T + 59_999) == 1)
    check(policy.secondsLeft(warned, T + 61_000) == 1)

    // A longer warning for accessibility.
    val slow = TouchGuardPolicy(20_000)
    slow.step(waiting, input(T)).expect(Phase.WAITING, T + 40_000)
    val slowWarning = slow.step(waiting, input(T + 40_000)).state
    slow.step(slowWarning, input(T + 59_999)).expect(Phase.WARNING, T + MIN)
    slow.step(slowWarning, input(T + MIN)).expect(Phase.LOCKED, T + MIN + 1_000)

    // The option changes while waiting or warning.
    policy.step(warned, input(T + 56_000, minutes = 3)).expect(Phase.WAITING, T + 175_000)
    policy.step(policy.step(waiting, input(T, 10)).state, input(T + 2 * MIN, minutes = 1))
        .expect(Phase.WARNING, T + 2 * MIN + 250)

    // A failed read hides the warning and tries again; it never locks or unlocks.
    val unread = policy.step(warned, input(T + 60_000, activity = null))
    unread.expect(Phase.WAITING, T + 65_000)
    policy.step(unread.state, input(T + 65_000)).expect(Phase.WARNING, T + 65_250)
    policy.step(State(Phase.LOCKED), input(T, activity = null)).expect(Phase.LOCKED, T + 1_000)

    // A resumed session starts from the beginning, however old the last touch is.
    policy.step(State(), input(T + 8 * MIN)).expect(Phase.WAITING, T + 8 * MIN + 55_000)

    // A blocker ends the warning and the lock; the time starts again when it is over.
    val blocked = policy.step(warned, input(T + 59_000, blocked = true))
    blocked.expect(Phase.BLOCKED, T + 64_000)
    policy.step(blocked.state, input(T + 64_000)).expect(Phase.WAITING, T + 64_000 + 55_000)
    val locked = policy.step(warned, input(T + 60_000)).state
    policy.step(locked, input(T + 70_000, blocked = true)).expect(Phase.BLOCKED, T + 75_000)
    policy.step(locked, input(T + 70_000, minutes = 0, blocked = true)).expect(Phase.OFF, null)

    // A lock stays through activity, touches on its own window and an option set to off.
    policy.step(locked, input(T + 70_000, activity = LastActivity(T + 69_000, true),
        fingers = Fingers(down = true))).expect(Phase.LOCKED, T + 71_000)
    policy.step(locked, input(T + 70_000, minutes = 0)).expect(Phase.LOCKED, T + 71_000)
    check(policy.touchCancelled(locked, T + 70_000) == locked)

    // Unlock, interruption and a failed window restart the whole time.
    policy.step(policy.restart(T + 60_000), input(T + 60_000)).expect(Phase.WAITING, T + 115_000)
    policy.step(policy.restart(T + 60_000), input(T + 60_000, minutes = 0)).expect(Phase.OFF, null)
    policy.step(policy.touchCancelled(warned, T + 57_000), input(T + 57_000))
        .expect(Phase.WAITING, T + 57_000 + 55_000)

    // Manual: the closing dashboard blocks but does not drop the request, also with the option off.
    val asked = ManualRequest(T)
    for (minutes in listOf(0, 1)) {
        val closing = policy.step(State(), input(T, minutes, blocked = true, manual = asked))
        closing.expect(Phase.BLOCKED, T + 250, keepManual = true)
        policy.step(State(), input(T, minutes, manual = asked)).expect(Phase.WAITING, T + 250, keepManual = true)
        val gone = asked.copy(uiGoneAt = T + 300)
        // Without any pointer event: after half a second.
        policy.step(closing.state, input(T + 799, minutes, manual = gone))
            .expect(Phase.WAITING, T + 1_049, keepManual = true)
        policy.step(closing.state, input(T + 800, minutes, manual = gone)).expect(Phase.LOCKED, T + 1_800)
        // An unreadable activity does not matter.
        policy.step(closing.state, input(T + 800, minutes, activity = null, manual = gone))
            .expect(Phase.LOCKED, T + 1_800)
        // A finger down waits; its release is enough.
        policy.step(closing.state, input(T + 900, minutes, manual = gone,
            fingers = Fingers(true, T + 200, null))).expect(Phase.WAITING, T + 1_150, keepManual = true)
        policy.step(closing.state, input(T + 310, minutes, manual = gone,
            fingers = Fingers(false, T + 305, T + 305))).expect(Phase.LOCKED, T + 1_310)
        // A release from before the request does not count, a cancelled gesture waits.
        policy.step(closing.state, input(T + 400, minutes, manual = gone,
            fingers = Fingers(false, T - 10, T - 10))).expect(Phase.WAITING, T + 650, keepManual = true)
        policy.step(closing.state, input(T + 900, minutes, manual = gone,
            fingers = Fingers(false, T + 700, null))).expect(Phase.WAITING, T + 1_150, keepManual = true)
        // Another blocker drops it once the dashboard is gone.
        check(!policy.step(closing.state, input(T + 800, minutes, blocked = true, manual = gone)).keepManual)
    }
    // Too old: dropped, and only the automatic lock goes on.
    policy.step(waiting, input(T + 3_000, minutes = 0, manual = asked)).expect(Phase.OFF, null)
    policy.step(waiting, input(T + 3_000, manual = asked)).expect(Phase.WAITING, T + 55_000)
    policy.step(State(Phase.BLOCKED), input(T + 3_000, minutes = 0, blocked = true, manual = asked))
        .expect(Phase.OFF, null)
    // A request while locked is used up.
    policy.step(locked, input(T + 100, manual = asked)).expect(Phase.LOCKED, T + 1_100)

    // Fingers of two devices with the same pointer id.
    val tracker = FingerTracker()
    check(tracker.fingers() == Fingers())
    tracker.press(1, 0, first = true, at = 10)
    tracker.press(1, 1, first = false, at = 11)
    tracker.press(2, 0, first = true, at = 12)
    tracker.release(1, 0, last = false, cancelled = false, at = 13)
    tracker.release(1, 1, last = true, cancelled = false, at = 14)
    check(tracker.fingers() == Fingers(true, 14, null))
    tracker.move(15)
    tracker.release(2, 0, last = true, cancelled = false, at = 16)
    check(tracker.fingers() == Fingers(false, 16, 16))
    // A cancel removes only its own device and is no release.
    tracker.press(1, 0, first = true, at = 20)
    tracker.press(2, 0, first = true, at = 21)
    tracker.cancel(1, 22)
    check(tracker.fingers() == Fingers(true, 22, 16))
    tracker.release(2, 0, last = true, cancelled = true, at = 23)
    check(tracker.fingers() == Fingers(false, 23, 16))
    // A new gesture replaces a lost one, and an unknown release changes nothing.
    tracker.press(1, 3, first = true, at = 30)
    tracker.press(1, 0, first = true, at = 31)
    tracker.release(1, 0, last = false, cancelled = false, at = 32)
    check(tracker.fingers() == Fingers(false, 32, 32))
    tracker.release(1, 0, last = true, cancelled = false, at = 33)
    check(tracker.fingers() == Fingers(false, 33, 32))
    // A finger that was down before the monitor started counts from its first event to its release.
    tracker.clear()
    tracker.hold(1, listOf(0), 40)
    check(tracker.fingers() == Fingers(true, 40, null))
    tracker.release(1, 0, last = true, cancelled = false, at = 41)
    check(tracker.fingers() == Fingers(false, 41, 41))
    // It is also known from the events of another finger, and stays down when that one is lifted.
    tracker.clear()
    tracker.press(1, 1, first = false, at = 50)
    tracker.hold(1, listOf(0, 1), 50)
    tracker.hold(1, listOf(0, 1), 51)
    tracker.release(1, 1, last = false, cancelled = false, at = 51)
    check(tracker.fingers() == Fingers(true, 51, null))
    tracker.cancel(1, 52)
    check(tracker.fingers() == Fingers(false, 52, null))
    tracker.clear()
    check(tracker.fingers() == Fingers())

    // Brightness: only ever darker.
    check(TouchGuardPolicy.windowBrightness(null) == null)
    check(TouchGuardPolicy.windowBrightness(Float.NaN) == null)
    check(TouchGuardPolicy.windowBrightness(0.005f) == null)
    check(TouchGuardPolicy.windowBrightness(0.01f) == null)
    check(TouchGuardPolicy.windowBrightness(0.5f) == 0.01f)

    // The screen timeout against the lock.
    check(TouchGuardPolicy.screenTurnsOffFirst(1, 30_000, stayAwake = false))
    check(TouchGuardPolicy.screenTurnsOffFirst(1, 60_000, stayAwake = false))
    check(!TouchGuardPolicy.screenTurnsOffFirst(1, 120_000, stayAwake = false))
    check(!TouchGuardPolicy.screenTurnsOffFirst(1, 30_000, stayAwake = true))
    check(!TouchGuardPolicy.screenTurnsOffFirst(0, 30_000, stayAwake = false))
    check(!TouchGuardPolicy.screenTurnsOffFirst(1, null, stayAwake = false))
    println("TOUCH_GUARD_POLICY_OK")
}
