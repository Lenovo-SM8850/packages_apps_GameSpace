// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.library

import android.content.Context
import android.provider.Settings

/** Saved mode choices shared with GameTuning and the framework. */
object ModePreferences {
    const val DEFAULT = "gamespace_default_game_mode"

    fun defaultMode(context: Context): Int = Settings.Secure.getIntForUser(
        context.contentResolver, DEFAULT, 1, context.userId).takeIf { it in 0..3 } ?: 1

    fun rawMode(context: Context, packageName: String): Int? = Settings.System.getStringForUser(
        context.contentResolver, LibraryKeys.GAMES, context.userId).orEmpty().split(';')
        .firstOrNull { it.substringBefore('=') == packageName }?.substringAfter('=')?.toIntOrNull()

    /** Called with the legacy owner's per-user lock held. Null removes the registration. */
    internal fun writeLegacy(context: Context, packageName: String, mode: Int?, addOnly: Boolean = false): Boolean {
        require(mode == null || mode in 0..3)
        val raw = Settings.System.getStringForUser(context.contentResolver, LibraryKeys.GAMES, context.userId).orEmpty()
        val entries = raw.split(';').filter { it.isNotEmpty() }
        val others = entries.filterNot { it.substringBefore('=') == packageName }
        if (addOnly && others.size != entries.size) return true
        val next = (if (mode == null) others else others + "$packageName=$mode").joinToString(";")
        return next == raw || Settings.System.putStringForUser(
            context.contentResolver, LibraryKeys.GAMES, next, context.userId)
    }

    fun recoverIfIdle(context: Context) = SessionRecovery.recoverIfIdle(context)
}
