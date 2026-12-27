/*
 * Copyright (C) 2021 Chaldeaprjkt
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
package io.chaldeaprjkt.gamespace.utils

import android.app.IGameManagerService
import android.app.GameManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IDeviceIdleController
import android.os.Bundle
import android.os.RemoteException
import android.os.ServiceManager
import android.os.UserHandle
import android.provider.Settings
import io.chaldeaprjkt.gamespace.R
import io.chaldeaprjkt.gamespace.data.GameConfig
import io.chaldeaprjkt.gamespace.data.UserGame
import io.chaldeaprjkt.gamespace.utils.GameStateOwner.Command
import io.chaldeaprjkt.gamespace.utils.GameStateOwner.LegacyServiceUnavailable
import io.chaldeaprjkt.gamespace.utils.GameStateOwner.Result
import io.github.miner7222.gamespace.GameGppChoices
import io.github.miner7222.gamespace.GppModeRules
import io.github.miner7222.gamespace.library.ModePreferences
import io.github.miner7222.gamespace.library.SessionOptions
import javax.inject.Inject
import kotlin.math.abs

class GameModeUtils @Inject constructor(private val context: Context) {

    var activeGame: UserGame? = null

    internal suspend fun setIntervention(packageName: String, modeData: List<GameConfig>): Result =
        GameStateOwner.ordered(context.userId) {
            GameStateOwner.awaitWrite { setInterventionForUser(packageName, modeData, context.userId) }
        }

    internal fun setInterventionForUser(
        packageName: String, modeData: List<GameConfig>?, userId: Int
    ): Result = GameStateOwner.writeResult {
        val commands = when {
            modeData != null -> modeData.map { interventionCommand(it.mode, it.downscaleFactor) }
            managedModes(packageName, userId).isEmpty() -> listOf(interventionCommand(-1, null))
            else -> (1..3).map { interventionCommand(it, null) }
        }
        val result = GameStateOwner.execute(context, userId, packageName, commands) {
            setInterventionLegacy(packageName, modeData, userId)
        }
        if (result == Result.OK && modeData == null) setAngleDriverChoice(packageName, DRIVER_CHOICE_DEFAULT)
        result
    }

    private fun defaultInterventions(): List<Command> =
        GameConfig.ModeBuilder.build().map { interventionCommand(it.mode, it.downscaleFactor) }

    private fun interventionCommand(mode: Int, scale: Float?) =
        Command("gpp_set_intervention", Bundle().apply {
            putInt("mode", mode)
            if (scale != null) putFloat("scale", scale)
        })

    private fun setInterventionLegacy(packageName: String, modeData: List<GameConfig>?, userId: Int): Boolean = try {
        val service = IGameManagerService.Stub.asInterface(
            ServiceManager.getService(Context.GAME_SERVICE)
        ) ?: throw LegacyServiceUnavailable()
        if (modeData == null) {
            val managed = managedModes(packageName, userId)
            if (managed.isEmpty()) {
                service.resetGameModeConfigOverride(packageName, userId, -1)
            } else {
                for (mode in service.getAvailableGameModes(packageName, userId)) {
                    if (mode !in managed) {
                        service.resetGameModeConfigOverride(packageName, userId, mode)
                    }
                }
            }
            if (service.getGameMode(packageName, userId) != GameManager.GAME_MODE_STANDARD) {
                service.setGameMode(packageName, GameManager.GAME_MODE_STANDARD, userId)
            }
        } else {
            // GameTuning owns the display values of the profiles it has tuned; writing the
            // built-in defaults over them would drop a preset at every session start.
            val managed = managedModes(packageName, userId)
            val previousMode = service.getGameMode(packageName, userId)
            var updated = false
            try {
                modeData.forEach { config ->
                    if (config.mode in managed) return@forEach
                    val currentFactor = service.getResolutionScalingFactor(
                        packageName, config.mode, userId)
                    if (abs(currentFactor - config.downscaleFactor) > 0.0001f) {
                        service.updateResolutionScalingFactor(packageName, config.mode,
                            config.downscaleFactor, userId)
                        updated = true
                    }
                }
            } finally {
                if (updated && service.getGameMode(packageName, userId) != previousMode) {
                    service.setGameMode(packageName,
                        previousMode.takeIf { it in 1..3 } ?: GameManager.GAME_MODE_STANDARD, userId)
                }
            }
        }
        true
    } catch (e: RemoteException) {
        throw LegacyServiceUnavailable(e)
    }

    /** Profiles the tuning app has a preset for; empty when it is absent or cannot answer. */
    private fun managedModes(packageName: String, userId: Int): Set<Int> = try {
        val uri = Uri.Builder().scheme("content").authority(GameStateOwner.AUTHORITY)
            .appendPath(TUNING_MANAGED)
            .appendQueryParameter("package", packageName)
            .appendQueryParameter("user", userId.toString())
            .build()
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getString(cursor.getColumnIndexOrThrow(TUNING_MODES))
                    .orEmpty().split(',').mapNotNull { it.toIntOrNull() }.toSet()
            } else emptySet()
        } ?: emptySet()
    } catch (e: Exception) {
        emptySet()
    }

    internal suspend fun setGameModeFor(packageName: String, mode: Int, userId: Int = context.userId): Result =
        GameStateOwner.ordered(userId) {
            require(mode in 0..3)
            val applyRuntime = SessionOptions.packageName(context) != packageName || SessionOptions.isActive(context)
            val result = GameStateOwner.awaitWrite {
                val saved = GameStateOwner.execute(context, userId, packageName, "gpp_set_mode", Bundle().apply {
                    putString("operation", "save")
                    putInt("mode", mode)
                    putBoolean("applyRuntime", applyRuntime)
                }) {
                    val userContext = if (userId == context.userId) context
                        else context.createContextAsUser(UserHandle.of(userId), 0)
                    (GppModeRules.keepFeatures(mode) || GameGppChoices.clearLegacy(context, packageName, userId)) &&
                        ModePreferences.writeLegacy(userContext, packageName, mode) &&
                        (!applyRuntime || applyRuntimeLegacy(packageName, mode, userId))
                }
                if (saved == Result.OK && applyRuntime && mode == 0) {
                    setAngleDriverChoice(packageName, DRIVER_CHOICE_DEFAULT)
                }
                saved
            }
            SessionOptions.modeChanged(context, packageName)
            result
        }

    internal fun setChoice(
        packageName: String, userId: Int, key: String, value: Int, effectiveMode: Int,
        applyRuntime: Boolean, hasSession: Boolean,
    ): Result {
        val method = if (key == GameGppChoices.SUPER_RESOLUTION) "gpp_set_sr" else "gpp_set_fi"
        return GameStateOwner.execute(context, userId, packageName, method, Bundle().apply {
            putInt("value", value)
            putInt("effectiveMode", effectiveMode)
            putBoolean("applyRuntime", applyRuntime)
        }) {
            val userContext = if (userId == context.userId) context
                else context.createContextAsUser(UserHandle.of(userId), 0)
            val promoted = GppModeRules.modeForChoice(effectiveMode, value)
            (promoted == effectiveMode || (hasSession &&
                ModePreferences.writeLegacy(userContext, packageName, promoted) &&
                (!applyRuntime || applyRuntimeLegacy(packageName, promoted, userId)))) &&
                GameGppChoices.writeLegacy(context, userId, packageName, key, value) &&
                GameGppChoices.resetTargetLegacy(context, userId, packageName)
        }
    }

    internal fun setTarget(packageName: String, userId: Int, target: Int): Result =
        GameStateOwner.execute(context, userId, packageName, "gpp_set_fi_target",
            Bundle().apply { putInt("target", target) }) {
            GameGppChoices.writeLegacy(context, userId, packageName, GameGppChoices.FRAME_INTERP_TARGET, target)
        }

    internal fun setRuntimeMode(packageName: String, userId: Int, resume: Boolean): Result {
        val userContext = if (userId == context.userId) context
            else context.createContextAsUser(UserHandle.of(userId), 0)
        val operation = Command("gpp_set_mode", Bundle().apply {
            putString("operation", if (resume) "resume" else "suspend")
        })
        val configs = if (resume && ModePreferences.rawMode(userContext, packageName) != 0)
            defaultInterventions() else emptyList()
        val result = GameStateOwner.execute(context, userId, packageName, configs + operation) {
            val mode = if (resume) ModePreferences.rawMode(userContext, packageName)
                ?: ModePreferences.defaultMode(userContext) else 0
            applyRuntimeLegacy(packageName, mode, userId)
        }
        if (result == Result.OK && (!resume || ModePreferences.rawMode(userContext, packageName) == 0)) {
            setAngleDriverChoice(packageName, DRIVER_CHOICE_DEFAULT)
        }
        return result
    }

    internal suspend fun updateRuntimeMode(packageName: String, resume: Boolean): Result =
        GameStateOwner.ordered(context.userId) { applyRuntimeMode(packageName, resume) }

    internal suspend fun resetRemovedGame(packageName: String): Result =
        GameStateOwner.ordered(context.userId) { clearRemovedGame(packageName) }

    /** Follows the game list as it is when the turn of this change comes. */
    internal suspend fun followGameList(packageName: String): Result =
        GameStateOwner.ordered(context.userId) {
            if (ModePreferences.rawMode(context, packageName) != null) applyRuntimeMode(packageName, resume = true)
            else clearRemovedGame(packageName)
        }

    private suspend fun applyRuntimeMode(packageName: String, resume: Boolean): Result =
        if (resume && SessionOptions.packageName(context) == packageName && !SessionOptions.isActive(context)) {
            Result.OK
        } else GameStateOwner.awaitWrite { setRuntimeMode(packageName, context.userId, resume) }

    private suspend fun clearRemovedGame(packageName: String): Result = GameStateOwner.awaitWrite {
        val userId = context.userId
        val service = IGameManagerService.Stub.asInterface(ServiceManager.getService(Context.GAME_SERVICE))
            ?: return@awaitWrite Result.UNAVAILABLE
        val mode = try {
            service.getGameMode(packageName, userId)
        } catch (_: RemoteException) {
            return@awaitWrite Result.UNAVAILABLE
        }
        // A manually added app can lose game status when its library entry is removed.
        // Its overrides still need clearing even though suspend would reject its mode.
        if (mode == GameManager.GAME_MODE_UNSUPPORTED) setInterventionForUser(packageName, null, userId)
        else setRuntimeMode(packageName, userId, resume = false)
    }

    private fun applyRuntimeLegacy(packageName: String, mode: Int, userId: Int): Boolean {
        require(mode in 0..3)
        if (!setInterventionLegacy(packageName,
                if (mode == 0) null else GameConfig.ModeBuilder.build(), userId)) return false
        val service = IGameManagerService.Stub.asInterface(
            ServiceManager.getService(Context.GAME_SERVICE)
        ) ?: return false
        val systemMode = if (mode == 0) GameManager.GAME_MODE_STANDARD else mode
        if (service.getGameMode(packageName, userId) != systemMode) {
            service.setGameMode(packageName, systemMode, userId)
        }
        return true
    }

    fun setupBatteryMode(enable: Boolean) {
        val svc = IDeviceIdleController.Stub.asInterface(
            ServiceManager.getService(Context.DEVICE_IDLE_CONTROLLER)
        )
        try {
            val isListed = svc?.isPowerSaveWhitelistApp(context.packageName) ?: false
            if (enable && !isListed) {
                svc?.addPowerSaveWhitelistApp(context.packageName)
            } else if (!enable && isListed) {
                svc?.removePowerSaveWhitelistApp(context.packageName)
            }
        } catch (e: RemoteException) {
            e.printStackTrace()
        }
    }


    fun findAnglePackage(): ActivityInfo? {
        val intent = Intent(ACTION_ANGLE_FOR_ANDROID)
        val flags = PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY.toLong())
        val info = context.packageManager.queryIntentActivities(intent, flags)
        return info.firstOrNull()?.activityInfo
    }

    fun getAngleDriverChoice(packageName: String): String {
        val resolver = context.contentResolver
        val pkgsStr = Settings.Global.getString(resolver, DRIVER_SELECTION_PACKAGES)
            ?: return DRIVER_CHOICE_DEFAULT
        val valsStr = Settings.Global.getString(resolver, DRIVER_SELECTION_VALUES)
            ?: return DRIVER_CHOICE_DEFAULT
        val pkgs = pkgsStr.split(",")
        val vals = valsStr.split(",")
        val index = pkgs.indexOf(packageName)
        if (index < 0 || index >= vals.size) return DRIVER_CHOICE_DEFAULT
        return vals[index]
    }

    fun setAngleDriverChoice(packageName: String, choice: String) {
        val resolver = context.contentResolver
        val pkgsStr = Settings.Global.getString(resolver, DRIVER_SELECTION_PACKAGES) ?: ""
        val valsStr = Settings.Global.getString(resolver, DRIVER_SELECTION_VALUES) ?: ""
        val pkgs = if (pkgsStr.isEmpty()) mutableListOf()
            else pkgsStr.split(",").toMutableList()
        val vals = if (valsStr.isEmpty()) mutableListOf()
            else valsStr.split(",").toMutableList()

        val index = pkgs.indexOf(packageName)
        if (choice == DRIVER_CHOICE_DEFAULT) {
            if (index >= 0) {
                pkgs.removeAt(index)
                vals.removeAt(index)
            }
        } else {
            if (index >= 0) {
                vals[index] = choice
            } else {
                pkgs.add(packageName)
                vals.add(choice)
            }
        }

        Settings.Global.putString(
            resolver, DRIVER_SELECTION_PACKAGES, pkgs.joinToString(",")
        )
        Settings.Global.putString(
            resolver, DRIVER_SELECTION_VALUES, vals.joinToString(",")
        )
    }

    fun isVulkanSupported(): Boolean =
        context.packageManager.hasSystemFeature(
            PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_0
        )

    companion object {
        const val defaultPreferredMode = GameManager.GAME_MODE_STANDARD
        const val ACTION_ANGLE_FOR_ANDROID = "android.app.action.ANGLE_FOR_ANDROID"
        private const val DRIVER_SELECTION_PACKAGES = "angle_gl_driver_selection_pkgs"
        private const val DRIVER_SELECTION_VALUES = "angle_gl_driver_selection_values"
        const val DRIVER_CHOICE_DEFAULT = "default"
        const val DRIVER_CHOICE_ANGLE = "angle"
        const val DRIVER_CHOICE_NATIVE = "native"
        private const val VULKAN_1_0 = 0x00400000
        private const val TUNING_MANAGED = "managed"
        private const val TUNING_MODES = "modes"

        fun Context.describeGameMode(mode: Int) =
            resources.getStringArray(R.array.game_mode_names).getOrNull(mode)
                ?: resources.getString(R.string.game_mode_unsupported)
    }
}
