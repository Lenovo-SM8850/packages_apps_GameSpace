// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.library

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.UserHandle
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import io.chaldeaprjkt.gamespace.data.GameConfig
import io.chaldeaprjkt.gamespace.data.SystemSettings
import io.chaldeaprjkt.gamespace.data.UserGame
import io.chaldeaprjkt.gamespace.utils.GameModeUtils
import io.chaldeaprjkt.gamespace.utils.GameStateOwner
import io.chaldeaprjkt.gamespace.utils.GameStateOwner.Result
import javax.inject.Inject

/** Library registration mirrors the legacy preference rules. */
class LibraryRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SystemSettings,
    private val modes: GameModeUtils,
) {
    private fun readDenied() = Settings.System.getStringForUser(
        context.contentResolver, DENIED_LIST, UserHandle.USER_CURRENT
    ).orEmpty().split(';').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()

    private fun writeDenied(packages: Set<String>) {
        Settings.System.putStringForUser(context.contentResolver, DENIED_LIST,
            packages.joinToString(";"), UserHandle.USER_CURRENT)
    }

    suspend fun register(packageName: String): Boolean {
        if (settings.addGame(packageName) != Result.OK) return false
        val denied = readDenied()
        if (denied.remove(packageName)) writeDenied(denied)
        val applied = SessionOptions.packageName(context) == packageName && !SessionOptions.isActive(context) ||
            modes.updateRuntimeMode(packageName, resume = true) == Result.OK
        LauncherVisibility.sync(context, context.userId)
        InGameOptions(context).syncSplitAspectRatio()
        return applied
    }

    suspend fun unregister(packageName: String): RemovedGame? {
        val game = settings.userGames.firstOrNull { it.packageName == packageName } ?: return null
        val denied = readDenied()
        val removed = RemovedGame(game, InGameOptions(context).overrides(packageName)[GameOption.SPLIT_RATIO],
            packageName in settings.libraryHomeExceptions, packageName in denied)
        val isGame = try {
            context.packageManager.getApplicationInfo(packageName,
                PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
                .category == ApplicationInfo.CATEGORY_GAME
        } catch (_: PackageManager.NameNotFoundException) { false }
        if (settings.removeGame(packageName) != Result.OK) return null
        if (isGame && denied.add(packageName)) writeDenied(denied)
        InGameOptions(context).clearSplitAspectRatio(packageName)
        if (modes.resetRemovedGame(packageName) != Result.OK) GameStateOwner.showFailure(context)
        settings.libraryHomeExceptions = settings.libraryHomeExceptions - packageName
        LauncherVisibility.sync(context, context.userId)
        return removed
    }

    suspend fun restore(removed: RemovedGame): Boolean {
        val pkg = removed.game.packageName
        if (settings.addGame(pkg, removed.game.mode) != Result.OK) return false
        val denied = readDenied()
        val deniedChanged = if (removed.wasDenied) denied.add(pkg) else denied.remove(pkg)
        if (deniedChanged) writeDenied(denied)
        if (removed.showOnHome) settings.libraryHomeExceptions = settings.libraryHomeExceptions + pkg
        val result = modes.setGameModeFor(pkg, removed.game.mode)
        removed.keepAspectRatio?.let { InGameOptions(context).set(pkg, GameOption.SPLIT_RATIO, it) }
        LauncherVisibility.sync(context, context.userId)
        InGameOptions(context).syncSplitAspectRatio()
        return result == Result.OK
    }

    fun launch(packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try { context.startActivity(intent) } catch (_: Exception) { }
    }

    data class RemovedGame(val game: UserGame, val keepAspectRatio: Int?,
        val showOnHome: Boolean, val wasDenied: Boolean)

    companion object { private const val DENIED_LIST = "gamespace_denied_list" }
}
