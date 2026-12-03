// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.RemoteException
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import io.github.miner7222.gamespace.library.InGameOptions
import io.chaldeaprjkt.gamespace.data.GameConfig
import io.chaldeaprjkt.gamespace.utils.GameModeUtils
import io.chaldeaprjkt.gamespace.utils.GameStateOwner
import io.chaldeaprjkt.gamespace.utils.GameStateOwner.Result

/** Applies versioned interventions to registrations from both GameSpace and the framework. */
internal class GameInterventionUpdater(
    private val context: Context,
    private val gameModeUtils: GameModeUtils
) {
    private val handler = Handler(HandlerThread(TAG).apply { start() }.looper)
    private val update = Runnable { updateUsers() }
    private val appliedModes = mutableMapOf<Pair<Int, String>, Int>()
    private val failedAttempts = mutableMapOf<Pair<Int, String>, Pair<String, Int>>()

    fun start() {
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) = scheduleUpdate()
        }
        listOf(Settings.System.getUriFor(GAME_LIST), Settings.Secure.getUriFor(InGameOptions.OVERRIDES)).forEach {
            context.contentResolver.registerContentObserver(it, false, observer, UserHandle.USER_ALL)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = scheduleUpdate()
        }
        context.registerReceiverAsUser(receiver, UserHandle.ALL, IntentFilter().apply {
            addAction(Intent.ACTION_USER_STARTED)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(Intent.ACTION_USER_SWITCHED)
        }, null, handler)
        context.registerReceiverAsUser(receiver, UserHandle.ALL, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }, null, handler)
        handler.post(update)
    }

    private fun scheduleUpdate() {
        handler.removeCallbacks(update)
        handler.post(update)
    }

    private fun updateUsers() {
        val users = context.getSystemService(UserManager::class.java)
        var retry = false
        for (user in users.aliveUsers) {
            // The owner becomes available on unlock, which also schedules this pass.
            if (!users.isUserUnlocked(UserHandle.of(user.id))) continue
            try {
                if (!InGameOptions(context.createContextAsUser(UserHandle.of(user.id), 0)).syncSplitAspectRatio()) retry = true
                if (!GameStateOwner.withUserLock(user.id) { updateUser(user.id) }) retry = true
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Game settings not ready for user ${user.id}", e)
                retry = true
            } catch (e: IllegalStateException) {
                Log.w(TAG, "User ${user.id} is not ready", e)
                retry = true
            } catch (e: RemoteException) {
                Log.w(TAG, "Game service unavailable for user ${user.id}", e)
                retry = true
            }
        }
        if (retry) handler.postDelayed(update, RETRY_DELAY_MS)
    }

    private fun updateUser(userId: Int): Boolean {
        val userContext = context.createContextAsUser(UserHandle.of(userId), 0)
        // Only the system-user process owns these files; namespace markers by target user.
        val prefs = context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val versionKey = "u$userId:$VERSION_KEY"
        val packagePrefix = "u$userId:$PACKAGE_PREFIX"
        val modes = Settings.System.getStringForUser(
            context.contentResolver, GAME_LIST, userId
        ).orEmpty().split(';').filter { it.isNotEmpty() }
            .associate { it.substringBefore('=') to (it.substringAfter('=', "1").toIntOrNull() ?: 1) }
        val packages = modes.keys
        val versionChanged = prefs.getInt(versionKey, 0) != CONFIG_VERSION
        val editor = prefs.edit()
        var complete = true
        for (packageName in packages) {
            val info = try {
                userContext.packageManager.getPackageInfo(packageName, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                // A stale registration will be retried when its package is installed again.
                editor.remove(packagePrefix + packageName)
                failedAttempts.remove(userId to packageName)
                continue
            }
            // A reinstall can clear GameManager's overrides without changing the game list.
            val stamp = "${info.firstInstallTime}:${info.lastUpdateTime}"
            val mode = modes.getValue(packageName)
            val key = userId to packageName
            if (failedAttempts[key] == (stamp to mode)) continue
            if (!versionChanged && prefs.getString(packagePrefix + packageName, null) == stamp &&
                appliedModes[key] == mode) {
                continue
            }
            when (gameModeUtils.setInterventionForUser(
                packageName, if (mode == 0) null else GameConfig.ModeBuilder.build(), userId
            )) {
                Result.OK -> {
                    failedAttempts.remove(key)
                    appliedModes[key] = mode
                    editor.putString(packagePrefix + packageName, stamp)
                }
                Result.UNAVAILABLE -> complete = false
                else -> failedAttempts[key] = stamp to mode
            }
        }
        appliedModes.keys.removeAll { it.first == userId && it.second !in packages }
        failedAttempts.keys.removeAll { it.first == userId && it.second !in packages }
        // Forget removed registrations so adding the same installed package applies defaults again.
        prefs.all.keys.filter { it.startsWith(packagePrefix) }
            .filter { it.removePrefix(packagePrefix) !in packages }
            .forEach { editor.remove(it) }
        if (complete) editor.putInt(versionKey, CONFIG_VERSION)
        return editor.commit() && complete
    }

    companion object {
        private const val TAG = "GameInterventionUpdater"
        private const val GAME_LIST = "gamespace_game_list"
        private const val PREFS = "game_interventions"
        private const val VERSION_KEY = "config_version"
        private const val CONFIG_VERSION = 2
        private const val PACKAGE_PREFIX = "package:"
        private const val RETRY_DELAY_MS = 30_000L
    }
}
