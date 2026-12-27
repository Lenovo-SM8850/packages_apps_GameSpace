/*
 * Copyright (C) 2021 Chaldeaprjkt
 * Copyright (C) 2023 risingOS Android Project
 *               2022-2026 crDroid Android Project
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
package io.chaldeaprjkt.gamespace.data

import android.app.Service
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.view.WindowManager
import androidx.preference.PreferenceManager
import io.chaldeaprjkt.gamespace.utils.dp
import io.chaldeaprjkt.gamespace.utils.statusbarHeight
import io.github.miner7222.gamespace.library.InGameOptions
import io.github.miner7222.gamespace.library.GameOption
import javax.inject.Inject

class AppSettings @Inject constructor(private val context: Context) {

    private val db by lazy { PreferenceManager.getDefaultSharedPreferences(context) }
    private val wm by lazy { context.getSystemService(Service.WINDOW_SERVICE) as WindowManager }

    val inGameOptions by lazy { InGameOptions(context) }

    fun isBypassChargeEnabled(packageName: String): Boolean =
        inGameOptions.enabled(packageName, GameOption.BYPASS)

    fun setBypassChargeEnabled(packageName: String, enabled: Boolean) {
        inGameOptions.set(packageName, GameOption.BYPASS, if (enabled) 1 else 0)
    }

    var x
        get() = db.getInt("offset_x", wm.maximumWindowMetrics.bounds.width() / 2)
        set(point) = db.edit().putInt("offset_x", point).apply()

    var y
        get() = db.getInt("offset_y", context.statusbarHeight + 8.dp)
        set(point) = db.edit().putInt("offset_y", point).apply()

    var showFps
        get() = db.getBoolean("show_fps", false)
        set(point) = db.edit().putBoolean("show_fps", point).apply()

    var statsOverlayCompact: Boolean
        get() = db.getBoolean(KEY_STATS_OVERLAY_COMPACT, false)
        set(value) = db.edit().putBoolean(KEY_STATS_OVERLAY_COMPACT, value).apply()

    /** Touches on the overlay go to the game; it cannot be moved then. */
    var statsOverlayTouchThrough: Boolean
        get() = db.getBoolean(KEY_STATS_OVERLAY_TOUCH_THROUGH, false)
        set(value) = db.edit().putBoolean(KEY_STATS_OVERLAY_TOUCH_THROUGH, value).apply()

    /** The overlay's saved centre x and top y. */
    fun statsOverlayPosition(landscape: Boolean): Pair<Int, Int>? {
        val key = if (landscape) "perf_overlay_landscape" else "perf_overlay_portrait"
        if (db.contains("${key}_x") && db.contains("${key}_y")) {
            return db.getInt("${key}_x", 0) to db.getInt("${key}_y", 0)
        }
        // The earlier strip saved its left x and top y; convert the left edge to the centre.
        val legacy = if (landscape) "stats_overlay_landscape" else "stats_overlay_portrait"
        if (!db.contains("${legacy}_x") || !db.contains("${legacy}_y")) return null
        val stripWidth = (if (statsOverlayCompact) 128 else 184).dp
        return (db.getInt("${legacy}_x", 0) + stripWidth / 2) to db.getInt("${legacy}_y", 0)
    }

    fun saveStatsOverlayPosition(landscape: Boolean, x: Int, y: Int) {
        val key = if (landscape) "perf_overlay_landscape" else "perf_overlay_portrait"
        db.edit().putInt("${key}_x", x).putInt("${key}_y", y).apply()
    }

    // The crosshair's look is global; whether it shows is remembered for each game.
    var crosshairStyle: Int
        get() = db.getInt(KEY_CROSSHAIR_STYLE, 0)
        set(value) = db.edit().putInt(KEY_CROSSHAIR_STYLE, value).apply()

    var crosshairSize: Int
        get() = db.getInt(KEY_CROSSHAIR_SIZE, 36)
        set(value) = db.edit().putInt(KEY_CROSSHAIR_SIZE, value).apply()

    var crosshairColor: Int
        get() = db.getInt(KEY_CROSSHAIR_COLOR, 0xFF00FF00.toInt())
        set(value) = db.edit().putInt(KEY_CROSSHAIR_COLOR, value).apply()

    var crosshairOpacity: Float
        get() = db.getFloat(KEY_CROSSHAIR_OPACITY, 1f)
        set(value) = db.edit().putFloat(KEY_CROSSHAIR_OPACITY, value).apply()

    var crosshairOffsetX: Int
        get() = db.getInt(KEY_CROSSHAIR_OFFSET_X, 0)
        set(value) = db.edit().putInt(KEY_CROSSHAIR_OFFSET_X, value).apply()

    var crosshairOffsetY: Int
        get() = db.getInt(KEY_CROSSHAIR_OFFSET_Y, 0)
        set(value) = db.edit().putInt(KEY_CROSSHAIR_OFFSET_Y, value).apply()

    fun isCrosshairEnabled(packageName: String?): Boolean =
        packageName != null && packageName in crosshairGames

    fun setCrosshairEnabled(packageName: String, enabled: Boolean) {
        val games = crosshairGames.toMutableSet()
        if (if (enabled) games.add(packageName) else games.remove(packageName)) {
            db.edit().putStringSet(KEY_CROSSHAIR_GAMES, games).apply()
        }
    }

    // A set returned by the preference store must not be modified, so keep a copy.
    private val crosshairGames: Set<String>
        get() = db.getStringSet(KEY_CROSSHAIR_GAMES, null)?.toSet() ?: emptySet()

    /**
     * Held only while the crosshair page is open, so the crosshair shows on the game while it is
     * adjusted. It is never saved.
     */
    @Volatile
    var crosshairEditing: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            crosshairEditingListener?.invoke()
        }

    var crosshairEditingListener: (() -> Unit)? = null

    var noAutoBrightness
        get() = db.getBoolean(KEY_AUTO_BRIGHTNESS_DISABLE, true)
        set(it) = db.edit().putBoolean(KEY_AUTO_BRIGHTNESS_DISABLE, it).apply()

    // Global default for the cleanup at game start; the per-game value is a GameOption.MEMORY override.
    var autoBoostMemory
        get() = db.getBoolean(KEY_AUTO_BOOST_MEMORY, false)
        set(value) = db.edit().putBoolean(KEY_AUTO_BOOST_MEMORY, value).apply()

    var danmakuNotification
        get() = db.getBoolean(KEY_DANMAKU_NOTIFICATION_MODE, true)
        set(value) = db.edit().putBoolean(KEY_DANMAKU_NOTIFICATION_MODE, value).apply()

    var callsMode: Int
        get() = db.getString(KEY_CALLS_MODE, "0")?.toIntOrNull() ?: 0
        set(value) = db.edit().putString(KEY_CALLS_MODE, value.toString()).apply()

    var ringerMode: Int
        get() = db.getString(KEY_RINGER_MODE, "3")?.toIntOrNull() ?: 3
        set(value) = db.edit().putString(KEY_RINGER_MODE, value.toString()).apply()

    var menuOpacity: Int
        get() = db.getInt(KEY_MENU_OPACITY, 100)
        set(value) = db.edit().putInt(KEY_MENU_OPACITY, value).apply()

    var handleAutoHide: Boolean
        get() = db.getBoolean(KEY_HANDLE_AUTO_HIDE, false)
        set(value) = db.edit().putBoolean(KEY_HANDLE_AUTO_HIDE, value).apply()

    /** The first tile of each dashboard row is the one nearest to the handle. */
    var tilesFromHandle: Boolean
        get() = db.getBoolean(KEY_TILES_FROM_HANDLE, false)
        set(value) = db.edit().putBoolean(KEY_TILES_FROM_HANDLE, value).apply()

    /** Tiles shown beside the mini bar, in the order they were chosen. */
    var miniTiles: List<String>
        get() = db.getString(KEY_MINI_TILES, null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        set(value) = db.edit().putString(KEY_MINI_TILES, value.joinToString(",")).apply()

    var tileOrder: List<String>
        get() = db.getString(KEY_TILE_ORDER, null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        set(value) = db.edit().putString(KEY_TILE_ORDER, value.joinToString(",")).apply()

    // A missing key and an explicitly empty selection have different meanings.
    val savedTileOrder: List<String>?
        get() = db.getString(KEY_TILE_ORDER, null)?.split(",")?.filter { it.isNotBlank() }

    fun saveTileConfiguration(order: List<String>, snapshot: List<String>, version: Int) {
        db.edit()
            .putString(KEY_PREFERRED_TILE_ORDER, order.joinToString(","))
            .putString(KEY_DEFAULT_TILE_SNAPSHOT, snapshot.joinToString(","))
            .putInt(KEY_TILE_ORDER_VERSION, version)
            .apply()
    }

    // Preserve selections while a capability is temporarily absent.
    var preferredTileOrder: List<String>?
        get() = db.getString(KEY_PREFERRED_TILE_ORDER, null)
            ?.split(",")?.filter { it.isNotBlank() }
        set(value) = db.edit().putString(KEY_PREFERRED_TILE_ORDER, value?.joinToString(",")).apply()

    var defaultTileSnapshot: List<String>?
        get() = db.getString(KEY_DEFAULT_TILE_SNAPSHOT, null)
            ?.split(",")?.filter { it.isNotBlank() }
        set(value) = db.edit().putString(KEY_DEFAULT_TILE_SNAPSHOT, value?.joinToString(",")).apply()

    var brightnessEnabled: Boolean
        get() = db.getBoolean(KEY_BRIGHTNESS_ENABLED, true)
        set(value) = db.edit().putBoolean(KEY_BRIGHTNESS_ENABLED, value).apply()

    var fpsGraphEnabled: Boolean
        get() = db.getBoolean(KEY_FPS_GRAPH_ENABLED, true)
        set(value) = db.edit().putBoolean(KEY_FPS_GRAPH_ENABLED, value).apply()
        
    var quickStartApps: String
        get() = db.getString(KEY_QUICK_START_APPS, "") ?: ""
        set(value) = db.edit().putString(KEY_QUICK_START_APPS, value).apply()

    var callOverlayEnabled
        get() = db.getBoolean(KEY_CALL_OVERLAY_ENABLED, true)
        set(point) = db.edit().putBoolean(KEY_CALL_OVERLAY_ENABLED, point).apply()

    var iconIdleAlpha: Int
        get() = menuOpacity
        set(value) { menuOpacity = value }

    val showStatusAtGameStart: Boolean
        get() = inGameOptions.current(GameOption.START_STATUS) == 1

    // The running game's saved choice, or the global default when no session is active.
    val wifiLowLatency: Boolean
        get() = inGameOptions.enabled(
            io.github.miner7222.gamespace.library.SessionOptions.packageName(context),
            GameOption.WIFI_LOW_LATENCY)

    val wifiLowLatencySupported: Boolean get() = inGameOptions.wifiLowLatencySupported()

    fun registerPreferenceListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        db.registerOnSharedPreferenceChangeListener(listener)

    fun unregisterPreferenceListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        db.unregisterOnSharedPreferenceChangeListener(listener)

    var autoDnd: Boolean
        get() = db.getBoolean(KEY_AUTO_DND, false)
        set(value) = db.edit().putBoolean(KEY_AUTO_DND, value).apply()

    var lockGesture
        get() = db.getBoolean(KEY_LOCK_GESTURE, false)
        set(value) = db.edit().putBoolean(KEY_LOCK_GESTURE, value).apply()

    var stayAwake
        get() = db.getBoolean(KEY_STAY_AWAKE, false)
        set(value) = db.edit().putBoolean(KEY_STAY_AWAKE, value).apply()

    var noPulseBassHaptics
        get() = db.getBoolean(KEY_PULSE_BASS_DISABLE, true)
        set(it) = db.edit().putBoolean(KEY_PULSE_BASS_DISABLE, it).apply()

    companion object {
        const val KEY_AUTO_BRIGHTNESS_DISABLE = "gamespace_auto_brightness_disabled"
        const val KEY_STAY_AWAKE = "gamespace_stay_awake"
        const val KEY_DANMAKU_NOTIFICATION_MODE = "gamespace_danmaku_notification_mode"
        const val KEY_AUTO_BOOST_MEMORY = "game_memory_management"
        const val KEY_CALLS_MODE = "gamespace_calls_mode"
        const val KEY_RINGER_MODE = "gamespace_ringer_mode"
        const val KEY_LOCK_GESTURE = "gamespace_lock_gesture"
        const val KEY_MENU_OPACITY = "gamespace_menu_opacity"
        const val KEY_HANDLE_AUTO_HIDE = "gamespace_handle_auto_hide"
        const val KEY_TILES_FROM_HANDLE = "gamespace_tiles_from_handle"
        const val KEY_MINI_TILES = "gamespace_mini_tiles"
        const val KEY_TILE_ORDER_VERSION = "tile_order_version"
        const val KEY_TILE_ORDER = "tile_order"
        const val KEY_PREFERRED_TILE_ORDER = "preferred_tile_order"
        const val KEY_DEFAULT_TILE_SNAPSHOT = "default_tile_snapshot"
        const val KEY_BRIGHTNESS_ENABLED = "brightness_enabled"
        const val KEY_FPS_GRAPH_ENABLED = "fps_graph_enabled"
        const val KEY_QUICK_START_APPS = "quick_start_apps"
        const val KEY_CALL_OVERLAY_ENABLED = "call_overlay_enabled"
        const val KEY_AUTO_DND = "gamespace_auto_dnd"
        const val KEY_WIFI_LOW_LATENCY = "gamespace_wifi_low_latency"
        const val KEY_PULSE_BASS_DISABLE = "gamespace_pulse_bass_haptics_disabled"
        const val KEY_STATS_OVERLAY_COMPACT = "stats_overlay_compact"
        const val KEY_STATS_OVERLAY_TOUCH_THROUGH = "gamespace_stats_overlay_touch_through"
        const val KEY_CROSSHAIR_PREFIX = "crosshair_"
        const val KEY_CROSSHAIR_GAMES = "crosshair_games"
        const val KEY_CROSSHAIR_STYLE = "crosshair_style"
        const val KEY_CROSSHAIR_SIZE = "crosshair_size"
        const val KEY_CROSSHAIR_COLOR = "crosshair_color"
        const val KEY_CROSSHAIR_OPACITY = "crosshair_opacity"
        const val KEY_CROSSHAIR_OFFSET_X = "crosshair_offset_x"
        const val KEY_CROSSHAIR_OFFSET_Y = "crosshair_offset_y"
    }
}
