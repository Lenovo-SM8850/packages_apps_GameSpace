// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.library

import android.content.Context
import io.chaldeaprjkt.gamespace.utils.GameModeUtils
import io.chaldeaprjkt.gamespace.utils.GameStateOwner.Result
import io.github.miner7222.gamespace.GameGppChoices

/** Panel choices live only between a service's game start and full session end. */
object SessionOptions {
    private class State(val packageName: String) {
        val choices = mutableMapOf<GameOption, Int>()
        var autoBrightness: Boolean? = null
        var brightness: Float? = null
        var suspended = false
    }
    private val states = mutableMapOf<Int, State>()
    private val listeners = mutableMapOf<Int, MutableSet<() -> Unit>>()

    fun start(context: Context, packageName: String) {
        if (states[context.userId]?.packageName == packageName) return
        states[context.userId] = State(packageName)
        notify(context)
    }

    fun end(context: Context) {
        if (states.remove(context.userId) == null) return
        notify(context)
    }

    fun isActive(context: Context): Boolean = states[context.userId]?.suspended == false

    fun setSuspended(context: Context, suspended: Boolean) {
        val state = states[context.userId] ?: return
        state.suspended = suspended
        notify(context)
    }

    fun brightness(context: Context): Float? = states[context.userId]?.brightness
    fun chooseBrightness(context: Context, percent: Float) {
        states[context.userId]?.brightness = percent
    }

    fun packageName(context: Context): String? = states[context.userId]?.packageName

    fun value(context: Context, option: GameOption): Int {
        val state = states[context.userId]
        // Global-only options never take a session value; the global choice is authoritative.
        if (option.globalOnly) return InGameOptions(context).global(option)
        return state?.choices?.get(option) ?: InGameOptions(context).effective(state?.packageName, option)
    }

    fun choose(context: Context, option: GameOption, value: Int): Boolean {
        require(option.accepts(value))
        val state = states[context.userId] ?: return false
        state.choices[option] = value
        if (option == GameOption.BRIGHTNESS) state.autoBrightness = null
        notify(context)
        return true
    }

    /** Drops the panel's choices for [options], so the saved values apply again. */
    fun release(context: Context, options: Collection<GameOption>) {
        val state = states[context.userId] ?: return
        var changed = state.choices.keys.removeAll(options.toSet())
        // The brightness slider and its automatic mode are kept beside the option's value.
        if (GameOption.BRIGHTNESS in options && (state.autoBrightness != null || state.brightness != null)) {
            state.autoBrightness = null
            state.brightness = null
            changed = true
        }
        if (!changed) return
        notify(context)
    }

    fun hasChoice(context: Context, option: GameOption): Boolean =
        states[context.userId]?.choices?.containsKey(option) == true

    /** Compare values, not whether the panel has ever made a choice. */
    fun differsFromSaved(context: Context, option: GameOption): Boolean {
        val state = states[context.userId] ?: return false
        val saved = InGameOptions(context).effective(state.packageName, option)
        return (state.choices[option] ?: saved) != saved
    }

    fun autoBrightness(context: Context): Boolean? = states[context.userId]?.autoBrightness
    fun chooseAutoBrightness(context: Context, enabled: Boolean): Boolean {
        val state = states[context.userId] ?: return false
        state.autoBrightness = enabled
        state.choices[GameOption.BRIGHTNESS] = if (enabled) 0 else 1
        notify(context)
        return true
    }

    fun savedMode(context: Context, packageName: String): Int? =
        if (this.packageName(context) == packageName) ModePreferences.rawMode(context, packageName)
            ?: ModePreferences.defaultMode(context) else null

    internal fun modeChanged(context: Context, packageName: String) {
        if (this.packageName(context) == packageName) notify(context)
    }

    fun mode(context: Context): Int? = packageName(context)?.let { savedMode(context, it) }

    internal suspend fun chooseMode(context: Context, mode: Int): Result {
        val packageName = packageName(context) ?: return Result.REJECTED
        val userId = GameGppChoices.userId(context, packageName)
        return GameModeUtils(context).setGameModeFor(packageName, mode, userId)
    }

    fun observe(context: Context, onChange: () -> Unit): AutoCloseable {
        val callbacks = listeners.getOrPut(context.userId) { mutableSetOf() }
        callbacks.add(onChange)
        return AutoCloseable { callbacks.remove(onChange) }
    }

    private fun notify(context: Context) {
        listeners[context.userId]?.toList()?.forEach { it() }
    }
}
