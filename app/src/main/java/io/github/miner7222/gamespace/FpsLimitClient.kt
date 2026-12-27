// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.chaldeaprjkt.gamespace.utils.GameStateOwner
import io.github.miner7222.gamespace.library.queryActivePreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The preset in use as Game Tuner reports it. [limit] is 0 when off and can be missing in [options]. */
internal data class FpsLimitState(
    val presetId: String,
    val preset: String,
    val limit: Int,
    val options: List<Int>,
    val refreshRate: Int,
    val editable: Boolean,
)

/**
 * Reads and changes the FPS limit through Game Tuner, which owns the presets. Nothing here writes
 * the limit in another way, whatever the result of a change is.
 */
internal object FpsLimitClient {
    private const val TAG = "FpsLimitClient"

    /**
     * Null when Game Tuner is missing, too old or cannot tell now, and for a game that runs as
     * another user. Blocks: call it off the main thread.
     */
    fun query(context: Context, packageName: String, mode: Int): FpsLimitState? = try {
        val state = if (GameGppChoices.userId(context, packageName) != context.userId) null
            else read(context, packageName, mode)
        if (state == null) Log.w(TAG, "No FPS limit state for $packageName, mode $mode")
        state
    } catch (e: Exception) {
        Log.w(TAG, "Unable to read the FPS limit for $packageName, mode $mode", e)
        null
    }

    private fun read(context: Context, packageName: String, mode: Int): FpsLimitState? {
        val uri = Uri.Builder().scheme("content").authority(GameStateOwner.AUTHORITY)
            .appendPath("fps_limit").appendQueryParameter("package", packageName)
            .appendQueryParameter("mode", mode.toString()).build()
        return context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            FpsLimitState(
                presetId = cursor.getString(cursor.getColumnIndexOrThrow("preset_id")).orEmpty(),
                preset = cursor.getString(cursor.getColumnIndexOrThrow("preset_label")).orEmpty(),
                limit = cursor.getInt(cursor.getColumnIndexOrThrow("fps_limit")),
                options = cursor.getString(cursor.getColumnIndexOrThrow("options")).orEmpty()
                    .split(',').mapNotNull { it.toIntOrNull() },
                refreshRate = cursor.getInt(cursor.getColumnIndexOrThrow("refresh_rate")),
                editable = cursor.getInt(cursor.getColumnIndexOrThrow("editable")) == 1,
            )
        }
    }

    /** Saves [limit] in the preset that [shown] describes; Game Tuner refuses when that is outdated. */
    suspend fun set(
        context: Context, packageName: String, mode: Int, limit: Int, shown: FpsLimitState,
    ): GameStateOwner.Result = GameStateOwner.ordered(context.userId) {
        GameStateOwner.attemptWrite {
            if (GameGppChoices.userId(context, packageName) != context.userId) GameStateOwner.Result.REJECTED
            else GameStateOwner.execute(context, context.userId, packageName, "gpp_set_fps_limit", Bundle().apply {
                putInt("mode", mode)
                putInt("limit", limit)
                putString("expected_preset_id", shown.presetId)
                putInt("expected_limit", shown.limit)
            }) { false }
        }
    }
}

/**
 * The preset of one game and mode as the open dashboard shows it. Another context, game or mode needs
 * a new instance, so an answer for the earlier one cannot reach the screen. Main thread only.
 */
internal class FpsLimitModel(
    private val context: Context, private val packageName: String, private val mode: Int,
) {
    /** Name of the preset in use, null until the first answer. */
    var preset by mutableStateOf<String?>(null)
        private set

    /** Null while only the name is known. */
    var state by mutableStateOf<FpsLimitState?>(null)
        private set

    var changing by mutableStateOf(false)
        private set

    // Counts reads and changes: the answer to an earlier one is dropped.
    private var request = 0

    suspend fun refresh() {
        // A change reads again when it ends.
        if (changing) return
        val current = ++request
        val answer = query()
        val name = answer?.preset ?: queryName()
        if (current != request) return
        if (name != null) preset = name
        // Game Tuner may only be busy, so the last answer stays while its preset is in use.
        if (answer != null || (name != null && name != state?.preset)) state = answer
    }

    suspend fun change(limit: Int, onFailure: () -> Unit) {
        val shown = state
        if (changing || shown == null || !shown.editable || limit == shown.limit) return
        changing = true
        request++
        try {
            if (FpsLimitClient.set(context, packageName, mode, limit, shown) != GameStateOwner.Result.OK) onFailure()
            // An open Game Tuner reloads after a change and can miss the first read.
            val answer = query() ?: run {
                delay(REREAD_DELAY_MS)
                query()
            }
            val name = answer?.preset ?: queryName()
            if (name != null) preset = name
            // The limit from before the change must not stay without an answer.
            state = answer
        } finally {
            changing = false
        }
    }

    private suspend fun query(): FpsLimitState? = withContext(Dispatchers.IO) {
        FpsLimitClient.query(context, packageName, mode)
    }

    private suspend fun queryName(): String? = withContext(Dispatchers.IO) {
        queryActivePreset(context, packageName, mode, includeMode = false)
    }

    private companion object {
        const val REREAD_DELAY_MS = 1_000L
    }
}
