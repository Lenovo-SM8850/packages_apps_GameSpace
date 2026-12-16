/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package io.chaldeaprjkt.gamespace.gamebar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Follows the media session of another app while the panel is open. The game's own session is
 * ignored. Without an eligible session [hasMedia] is false and nothing is controlled.
 */
@Singleton
class MusicController @Inject constructor(@ApplicationContext private val context: Context) {

    private val sessionManager = context.getSystemService(MediaSessionManager::class.java)!!
    private val handler = Handler(Looper.getMainLooper())

    val hasMedia = mutableStateOf(false)
    val title = mutableStateOf("")
    val artist = mutableStateOf("")
    val appLabel = mutableStateOf("")
    val albumArt = mutableStateOf<Bitmap?>(null)
    val appIcon = mutableStateOf<Drawable?>(null)
    val isPlaying = mutableStateOf(false)
    val canSkipPrevious = mutableStateOf(false)
    val canSkipNext = mutableStateOf(false)

    private var excludedPackage = ""
    private var registered = false
    private var activeController: MediaController? = null
    private val tracked = LinkedHashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { track(it) }

    fun register(excludedPackage: String) {
        this.excludedPackage = excludedPackage
        try {
            if (!registered) {
                sessionManager.addOnActiveSessionsChangedListener(sessionsListener, null, handler)
                registered = true
            }
            track(sessionManager.getActiveSessions(null))
        } catch (e: SecurityException) {
            Log.w(TAG, "Media sessions are not accessible", e)
            track(null)
        }
    }

    fun unregister() {
        if (registered) {
            sessionManager.removeOnActiveSessionsChangedListener(sessionsListener)
            registered = false
        }
        track(null)
    }

    fun togglePlayPause() {
        val controls = activeController?.transportControls ?: return
        if (isPlaying.value) controls.pause() else controls.play()
    }

    fun skipToPrevious() {
        activeController?.transportControls?.skipToPrevious()
    }

    fun skipToNext() {
        activeController?.transportControls?.skipToNext()
    }

    private fun track(sessions: List<MediaController>?) {
        val wanted = sessions.orEmpty().filter { it.packageName != excludedPackage }
        val wantedTokens = wanted.map { it.sessionToken }.toSet()
        tracked.keys.filter { it !in wantedTokens }.forEach { token ->
            tracked.remove(token)?.let { (controller, callback) -> controller.unregisterCallback(callback) }
        }
        for (controller in wanted) {
            if (controller.sessionToken in tracked) continue
            val callback = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    if (controller.sessionToken == activeController?.sessionToken) updateMetadata(controller, metadata)
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) = select()

                override fun onSessionDestroyed() {
                    try {
                        track(sessionManager.getActiveSessions(null))
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Media sessions are not accessible", e)
                        track(null)
                    }
                }
            }
            controller.registerCallback(callback, handler)
            tracked[controller.sessionToken] = controller to callback
        }
        select()
    }

    // Prefer what is playing, otherwise the first paused or buffering session
    private fun select() {
        val eligible = tracked.values.map { it.first }.filter { it.playbackState?.state in SHOWN_STATES }
        val chosen = eligible.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: eligible.firstOrNull()
        if (chosen?.sessionToken != activeController?.sessionToken) {
            activeController = chosen
            if (chosen == null) {
                hasMedia.value = false
                isPlaying.value = false
                title.value = ""
                artist.value = ""
                appLabel.value = ""
                albumArt.value = null
                appIcon.value = null
                canSkipPrevious.value = false
                canSkipNext.value = false
                return
            }
            val info = runCatching { context.packageManager.getApplicationInfo(chosen.packageName, 0) }.getOrNull()
            appIcon.value = info?.let { context.packageManager.getApplicationIcon(it) }
            appLabel.value = info?.let { context.packageManager.getApplicationLabel(it).toString() }
                ?: chosen.packageName
            updateMetadata(chosen, chosen.metadata)
        }
        val controller = activeController ?: return
        val state = controller.playbackState
        isPlaying.value = state?.state == PlaybackState.STATE_PLAYING
        val actions = state?.actions ?: 0L
        canSkipPrevious.value = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L
        canSkipNext.value = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L
        hasMedia.value = true
    }

    private fun updateMetadata(controller: MediaController, metadata: MediaMetadata?) {
        title.value = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: appLabel.value.ifEmpty { controller.packageName }
        artist.value = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        albumArt.value = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
    }

    private companion object {
        const val TAG = "MusicController"
        val SHOWN_STATES = setOf(
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING)
    }
}
