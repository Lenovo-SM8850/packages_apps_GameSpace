// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace.backup

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.preference.PreferenceManager
import io.chaldeaprjkt.gamespace.data.AppSettings
import io.chaldeaprjkt.gamespace.gamebar.CrosshairController
import io.chaldeaprjkt.gamespace.gamebar.tiles.TileRepository
import io.chaldeaprjkt.gamespace.utils.GameStateOwner
import io.chaldeaprjkt.gamespace.utils.di.ServiceViewEntryPoint
import io.chaldeaprjkt.gamespace.utils.entryPointOf
import io.github.miner7222.gamespace.GameAspectRatioTile
import io.github.miner7222.gamespace.GameGppChoices
import io.github.miner7222.gamespace.GppModeRules
import io.github.miner7222.gamespace.TouchSensitivitySettings
import io.github.miner7222.gamespace.gamebar.PerfItem
import io.github.miner7222.gamespace.gamebar.PerfOverlayItems
import io.github.miner7222.gamespace.library.GameOption
import io.github.miner7222.gamespace.library.InGameOptions
import io.github.miner7222.gamespace.library.LauncherVisibility
import io.github.miner7222.gamespace.library.LibraryKeys
import io.github.miner7222.gamespace.library.ModePreferences
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/**
 * Saves and replaces everything the user can set in this app. Presets, with their FPS limits, belong
 * to Game Tuner, which backs them up itself; neither restore depends on the other one's order.
 */
object SettingsBackup {
    private const val TAG = "SettingsBackup"
    private const val JOURNAL = "settings_restore.json"
    private const val MAX_TRANSFER = 64L shl 20
    /** Thousands of games fit; larger files are not read into memory. */
    private const val MAX_BACKUP = 4L shl 20

    private const val HALO = "halo_reactive_enabled"
    private const val HALO_AVAILABLE = "halo_ring_available"

    private const val HANDLE_SIDE = "offset_x"
    private const val HANDLE_TOP = "offset_y"
    private val overlayPositions = listOf("perf_overlay_landscape_x", "perf_overlay_landscape_y",
        "perf_overlay_portrait_x", "perf_overlay_portrait_y")
    /** Pixels of the screen the user placed the overlays on. */
    private val screenKeys = overlayPositions + HANDLE_TOP
    /** Older forms of a setting; one left behind would come back in place of a default. */
    private val legacyKeys = listOf("stats_overlay_landscape_x", "stats_overlay_landscape_y",
        "stats_overlay_portrait_x", "stats_overlay_portrait_y")

    private val preferenceRules: Map<String, PreferenceRule> = buildMap {
        for (option in GameOption.entries) when {
            option == GameOption.BYPASS -> put(InGameOptions.BYPASS_DEFAULT, BackupRules.flag())
            // The ringer value 2 is an old one that reads as the default.
            option.entries != 0 -> put(option.key, BackupRules.intText {
                option.accepts(it) && !(option == GameOption.RINGER && it == 2)
            })
            else -> put(option.key, BackupRules.flag())
        }
        for (key in listOf("show_fps", AppSettings.KEY_STATS_OVERLAY_COMPACT,
            AppSettings.KEY_STATS_OVERLAY_TOUCH_THROUGH, AppSettings.KEY_BRIGHTNESS_ENABLED,
            AppSettings.KEY_FPS_GRAPH_ENABLED, AppSettings.KEY_HANDLE_AUTO_HIDE,
            AppSettings.KEY_TILES_FROM_HANDLE)) put(key, BackupRules.flag())
        put(AppSettings.KEY_MENU_OPACITY, BackupRules.int { it in 0..100 })
        put(HANDLE_SIDE, BackupRules.int { it == -1 || it == 1 })
        for (key in screenKeys) put(key, BackupRules.int { true })
        put(AppSettings.KEY_CROSSHAIR_STYLE, BackupRules.int { it in CrosshairController.STYLES.indices })
        put(AppSettings.KEY_CROSSHAIR_SIZE, BackupRules.int { it in 1..1000 })
        put(AppSettings.KEY_CROSSHAIR_COLOR, BackupRules.int { true })
        put(AppSettings.KEY_CROSSHAIR_OPACITY, BackupRules.float(0f..1f))
        put(AppSettings.KEY_CROSSHAIR_OFFSET_X, BackupRules.int { it in -10_000..10_000 })
        put(AppSettings.KEY_CROSSHAIR_OFFSET_Y, BackupRules.int { it in -10_000..10_000 })
        put(AppSettings.KEY_CROSSHAIR_GAMES, BackupRules.packageSet())
        put(AppSettings.KEY_QUICK_START_APPS, BackupRules.packages())
        for (key in listOf(AppSettings.KEY_MINI_TILES, AppSettings.KEY_TILE_ORDER,
            AppSettings.KEY_PREFERRED_TILE_ORDER, AppSettings.KEY_DEFAULT_TILE_SNAPSHOT)) {
            put(key, BackupRules.identifiers())
        }
        put(AppSettings.KEY_TILE_ORDER_VERSION, BackupRules.int { it >= 0 })
        val perfItems = PerfItem.entries.map { it.id }.toSet()
        put(PerfOverlayItems.KEY, BackupRules.list {
            it.substringBefore(':') in perfItems && it.substringAfter(':', "") in listOf("0", "1")
        })
        put(GameAspectRatioTile.LAST_KEY, BackupRules.text { it in GameAspectRatioTile.MODES })
        for (key in listOf(GameGppChoices.FRAME_INTERP, GameGppChoices.SUPER_RESOLUTION)) {
            put("${key}_last", BackupRules.int { it in 0..2 })
        }
    }

    private val touchRules: Map<String, (Int) -> Boolean> = mapOf(
        TouchSensitivitySettings.KEY_HIGH_POLLING to { it in 0..1 },
        TouchSensitivitySettings.KEY_TAP to { it in 1..21 },
        TouchSensitivitySettings.KEY_MOVE to { it in 2..6 },
        TouchSensitivitySettings.KEY_EDGE to { it in 0..3 },
        TouchSensitivitySettings.KEY_PEN_INPUT to { it in 0..1 },
    )

    private val systemRules = mapOf(
        LibraryKeys.DENIED to BackupRules.packageList(';'),
        LibraryKeys.GAMES to BackupRules.games(),
        LibraryKeys.AUTO_DETECT to BackupRules.number { it in 0..1 },
    )

    private val secureRules = buildMap {
        put(ModePreferences.DEFAULT, BackupRules.number { it in 0..3 })
        put(LibraryKeys.HIDE, BackupRules.number { it in 0..1 })
        put(LibraryKeys.EXCEPTIONS, BackupRules.packageList(','))
        put(LibraryKeys.SORT, BackupRules.number { it in 0..1 })
        put(InGameOptions.OVERRIDES, BackupRules.gameOptions(
            GameOption.entries.filterNot { it.globalOnly }.associate { it.key to it::accepts }))
        put(GameAspectRatioTile.SETTING, BackupRules.gameTexts { it in GameAspectRatioTile.MODES })
        // The app reads a choice from an earlier set as the nearest current one.
        put(GameGppChoices.FRAME_INTERP, BackupRules.gameNumbers { it in 0..2 })
        put(GameGppChoices.SUPER_RESOLUTION, BackupRules.gameNumbers { it in 0..2 })
        put(GameGppChoices.FRAME_INTERP_TARGET, BackupRules.gameNumbers {
            it in GppModeRules.targetChoices(1) || it in GppModeRules.targetChoices(2)
        })
    }

    private val touchSettingRules = touchRules.mapValues { BackupRules.number(it.value) } +
        (TouchSensitivitySettings.OVERRIDES to BackupRules.gameOptions(touchRules))

    private val format = BackupFormat(preferenceRules, systemRules + secureRules + touchSettingRules +
        (HALO to BackupRules.number { it in 0..1 }))

    private val lock = ReentrantLock()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val restoredEvents = MutableSharedFlow<Unit>()
    /** An open screen that keeps copies of its settings has to read them again. */
    val restored: SharedFlow<Unit> = restoredEvents

    /** The finished file. */
    fun create(context: Context): ByteArray = failing("Cannot read the settings") {
        requireUnlocked(context)
        lock.withLock {
            undoPending(context)
            val bytes = format.encode(read(context))
            // Never hand out a file that a restore would refuse.
            format.decode(bytes)
            check(bytes.size <= MAX_BACKUP) { "Backup too large" }
            bytes
        }
    }

    /** Throws when [bytes] cannot be restored. */
    fun check(bytes: ByteArray) {
        format.decode(bytes)
    }

    /** Replaces all settings, or none when it throws. */
    suspend fun restore(context: Context, bytes: ByteArray) {
        val values = format.decode(bytes)
        failing("Cannot write the settings") {
            requireUnlocked(context)
            val before = GameStateOwner.ordered(context.userId) {
                lock.withLock {
                    GameStateOwner.withUserLock(context.userId) {
                        undoPending(context)
                        games(context).also { replaceAll(context, values) }
                    }
                }
            }
            background.launch {
                try {
                    followUp(context, before)
                } catch (e: Exception) {
                    // The settings are in place; each game applies its mode again when it starts.
                    Log.w(TAG, "Cannot apply the restored modes", e)
                }
            }
        }
    }

    /** Copies [input] to a temporary file first, so a broken transfer is noticed before anything changes. */
    fun receive(context: Context, input: InputStream): ByteArray {
        val file = File.createTempFile("restore", null, context.cacheDir)
        try {
            file.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_TRANSFER) throw tooLarge()
                    output.write(buffer, 0, count)
                }
            }
            if (file.length() > MAX_BACKUP) throw tooLarge()
            return file.readBytes()
        } finally {
            file.delete()
        }
    }

    /** Finishes the way back of a restore that this process did not survive. */
    fun recover(context: Context) {
        if (!context.getSystemService(UserManager::class.java).isUserUnlocked) return
        if (!journal(context).exists() || !lock.tryLock()) return
        try {
            undoPending(context)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot undo an interrupted restore", e)
        } finally {
            lock.unlock()
        }
    }

    /** Throws while an earlier restore cannot be undone: its journal has the last complete state. */
    private fun undoPending(context: Context) {
        val file = journal(context)
        if (!file.exists()) return
        putBack(context, RestoreJournal.decode(file.readBytes()))
        remove(file)
        Log.w(TAG, "Undid an interrupted restore")
    }

    private fun read(context: Context): BackupValues {
        val app = AppSettings(context)
        val stored = PreferenceManager.getDefaultSharedPreferences(context).all
        val preferences = buildMap<String, Any> {
            for (key in preferenceRules.keys) stored[key]?.let { put(key, it) }
            // Only the side of the handle is used; older versions stored its distance in pixels.
            (stored[HANDLE_SIDE] as? Int)?.let { put(HANDLE_SIDE, if (it < 0) -1 else 1) }
            // This also reads the position an older version saved.
            for (landscape in listOf(true, false)) {
                val prefix = if (landscape) "perf_overlay_landscape" else "perf_overlay_portrait"
                app.statsOverlayPosition(landscape)?.let { (x, y) ->
                    put("${prefix}_x", x)
                    put("${prefix}_y", y)
                }
            }
        }
        val settings = buildMap<String, String> {
            for (key in systemRules.keys + secureRules.keys) readSetting(context, key)?.let { put(key, it) }
            // A running game covers the live values with its own.
            for (key in touchRules.keys) {
                put(key, TouchSensitivitySettings.defaultValue(context, key).toString())
            }
            val overrides = TouchSensitivitySettings.OVERRIDES
            readSetting(context, overrides)?.let { put(overrides, it) }
            if (ownsHalo(context)) readSetting(context, HALO)?.let { put(HALO, it) }
        }
        return BackupValues(preferences, settings, screen(context))
    }

    private fun replaceAll(context: Context, values: BackupValues) {
        val file = journal(context)
        val previous = snapshot(context)
        save(file, previous.encode())
        try {
            for (key in secureRules.keys) writeSetting(context, key, values.settings[key])
            writeTouch(context, values.settings)
            if (ownsHalo(context)) writeSetting(context, HALO, values.settings[HALO])
            for (key in systemRules.keys) writeSetting(context, key, values.settings[key])
            writePreferences(context, buildMap {
                putAll(values.preferences)
                if (values.screen != screen(context)) keys.removeAll(screenKeys.toSet())
                // Tiles that came after this version join once it knows them.
                (get(AppSettings.KEY_TILE_ORDER_VERSION) as? Int)?.let {
                    put(AppSettings.KEY_TILE_ORDER_VERSION, minOf(it, TileRepository.TILE_ORDER_VERSION))
                }
            })
            syncDerived(context)
            remove(file)
        } catch (e: Exception) {
            try {
                putBack(context, previous)
                remove(file)
            } catch (undo: Exception) {
                // The journal stays for the next start.
                Log.e(TAG, "Cannot undo a failed restore", undo)
            }
            throw e
        }
    }

    private fun snapshot(context: Context) = RestoreJournal(
        PreferenceManager.getDefaultSharedPreferences(context).all
            .filterKeys { it in ownedPreferences }.mapNotNull { (key, value) -> value?.let { key to it } }.toMap(),
        buildMap {
            for (key in secureRules.keys + TouchSensitivitySettings.OVERRIDES +
                systemRules.keys) put(key, readSetting(context, key))
            // Not the live values: the running game may have ended by the time they are put back.
            for (key in touchRules.keys) put(key, TouchSensitivitySettings.defaultValue(context, key).toString())
            if (ownsHalo(context)) put(HALO, readSetting(context, HALO))
        })

    /** Puts back as much as possible, and throws when something is still missing. */
    private fun putBack(context: Context, journal: RestoreJournal) {
        val steps = (journal.settings - touchSettingRules.keys).map { (key, value) ->
            { writeSetting(context, key, value) }
        } + listOf(
            { writeTouch(context, journal.settings) },
            { writePreferences(context, journal.preferences) },
            { syncDerived(context) },
        )
        steps.mapNotNull { runCatching(it).exceptionOrNull() }.firstOrNull()?.let { throw it }
    }

    private fun writeTouch(context: Context, settings: Map<String, String?>) =
        TouchSensitivitySettings.replace(context,
            touchRules.keys.mapNotNull { key -> settings[key]?.toInt()?.let { key to it } }.toMap(),
            settings[TouchSensitivitySettings.OVERRIDES])

    /** The lists other components read, which follow from the settings. */
    private fun syncDerived(context: Context) {
        check(LauncherVisibility.sync(context, context.userId)) { "Cannot publish the hidden games" }
        check(InGameOptions(context).syncSplitAspectRatio()) { "Cannot publish the split screen games" }
    }

    private val ownedPreferences =
        preferenceRules.keys + legacyKeys

    /**
     * One commit, on the main thread together with the dashboard's reload: the dashboard saves the
     * tile order it holds whenever a setting it follows changes.
     */
    private fun writePreferences(context: Context, values: Map<String, Any>) = onMain {
        val editor = PreferenceManager.getDefaultSharedPreferences(context).edit()
        ownedPreferences.forEach(editor::remove)
        for ((key, value) in values) editor.putValue(key, value)
        check(editor.commit()) { "Cannot save the preferences" }
        PerfOverlayItems.reload(context)
        context.entryPointOf<ServiceViewEntryPoint>().tileRepository().reloadSettings()
    }

    private fun SharedPreferences.Editor.putValue(key: String, value: Any) {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Float -> putFloat(key, value)
            is String -> putString(key, value)
            is Set<*> -> putStringSet(key, value.mapTo(mutableSetOf()) { it.toString() })
        }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val task = FutureTask(action, Unit)
        check(Handler(Looper.getMainLooper()).post(task))
        task.get()
    }

    private suspend fun followUp(context: Context, before: Map<String, Int>) {
        val services = context.entryPointOf<ServiceViewEntryPoint>()
        // Detection adds the installed games this backup does not know, as it does when it is turned on.
        if (services.systemSettings().autoGameDetect) {
            context.contentResolver.notifyChange(Settings.System.getUriFor(LibraryKeys.AUTO_DETECT), null)
        }
        restoredEvents.emit(Unit)
        val modes = services.gameModeUtils()
        val after = games(context)
        modes.setupBatteryMode(after.isNotEmpty())
        for (name in before.keys + after.keys) {
            if (before[name] == after[name] || !isInstalled(context, name)) continue
            val result = modes.followGameList(name)
            if (result == GameStateOwner.Result.OK) continue
            Log.w(TAG, "Mode of $name not applied: $result")
            if (result == GameStateOwner.Result.UNAVAILABLE) break
        }
    }

    private fun games(context: Context): Map<String, Int> =
        context.entryPointOf<ServiceViewEntryPoint>().systemSettings().userGames
            .associate { it.packageName to it.mode }

    private fun isInstalled(context: Context, packageName: String): Boolean = try {
        context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** The ring belongs to the device: only the main user's backup has it. */
    private fun ownsHalo(context: Context) = context.userId == UserHandle.USER_SYSTEM &&
        Settings.Secure.getIntForUser(context.contentResolver, HALO_AVAILABLE, 0, UserHandle.USER_SYSTEM) == 1

    private fun readSetting(context: Context, key: String): String? =
        if (key in systemRules) Settings.System.getStringForUser(context.contentResolver, key, context.userId)
        else Settings.Secure.getStringForUser(context.contentResolver, key, context.userId)

    private fun writeSetting(context: Context, key: String, value: String?) {
        if (readSetting(context, key) == value) return
        val written = if (key in systemRules)
            Settings.System.putStringForUser(context.contentResolver, key, value, context.userId)
        else Settings.Secure.putStringForUser(context.contentResolver, key, value, context.userId)
        check(written && readSetting(context, key) == value) { "Cannot write $key" }
    }

    private fun screen(context: Context): BackupScreen {
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return BackupScreen(minOf(bounds.width(), bounds.height()), maxOf(bounds.width(), bounds.height()))
    }

    private fun journal(context: Context) = File(context.filesDir, JOURNAL)

    /** The journal has to be on the disk before the first change. */
    private fun save(file: File, bytes: ByteArray) {
        val draft = File(file.path + ".new")
        FileOutputStream(draft).use {
            it.write(bytes)
            it.fd.sync()
        }
        check(draft.renameTo(file) && file.readBytes().contentEquals(bytes)) { "Cannot save the journal" }
    }

    private fun remove(file: File) = check(file.delete() || !file.exists()) { "Cannot remove the journal" }

    private fun requireUnlocked(context: Context) =
        check(context.getSystemService(UserManager::class.java).isUserUnlocked) { "User is locked" }

    private fun tooLarge() = BackupException(BackupException.Reason.DAMAGED, "File too large")

    private inline fun <T> failing(message: String, action: () -> T): T = try {
        action()
    } catch (e: BackupException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, message, e)
        throw BackupException(BackupException.Reason.FAILED, message)
    }
}
