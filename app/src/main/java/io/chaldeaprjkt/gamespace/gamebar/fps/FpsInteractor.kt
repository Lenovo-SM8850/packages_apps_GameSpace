/*
 * Copyright (C) 2025 AxionOS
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
package io.chaldeaprjkt.gamespace.gamebar.fps

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.SystemProperties
import android.util.Log
import android.view.WindowManager
import android.window.TaskFpsCallback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** A frame rate and the uptime in milliseconds it was reported at. */
data class FpsSample(val time: Long, val fps: Float)

@Singleton
class FpsInteractor @Inject constructor(context: Context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val _fpsHistory = MutableStateFlow<List<FpsSample>>(emptyList())
    val fpsHistory: StateFlow<List<FpsSample>> get() = _fpsHistory
    val maxRefreshRate: Float get() = wm.defaultDisplay?.mode?.refreshRate ?: 60f
    private val _currentFps = MutableStateFlow<Float?>(null)
    /**
     * The latest report, or null without a reading and while the game draws nothing: a report
     * under [IDLE_FPS] or none for [IDLE_TIMEOUT_MS].
     */
    val currentFps: StateFlow<Float?> get() = _currentFps

    var onFpsChanged: ((Float) -> Unit)? = null
    // SurfaceFlinger stops reporting once nothing is drawn
    private val idleRunnable = Runnable {
        _currentFps.value = null
        onFpsChanged?.invoke(0f)
    }
    private val buffer = ArrayDeque<FpsSample>(100)
    private var callback: TaskFpsCallback? = null
    private var taskId = -1
    private var generation = 0
    private var lastSample = 0L

    // SurfaceFlinger dispatches to one listener per task. Share that listener between
    // the panel and overlay, and keep it registered when the panel opens or closes.
    fun start(gameTaskId: Int) {
        if (taskId == gameTaskId && callback != null) return
        dispose()
        taskId = gameTaskId
        buffer.clear()
        _fpsHistory.value = emptyList()
        _currentFps.value = null
        lastSample = 0L
        // A new task has no reading yet; drop the previous task's number
        onFpsChanged?.invoke(0f)
        val epoch = generation
        val listener = object : TaskFpsCallback() {
            override fun onFpsReported(fps: Float) {
                handler.post {
                    if (epoch != generation || taskId != gameTaskId || !fps.isFinite()) return@post
                    _currentFps.value = fps.takeIf { it >= IDLE_FPS }
                    handler.removeCallbacks(idleRunnable)
                    handler.postDelayed(idleRunnable, IDLE_TIMEOUT_MS)
                    onFpsChanged?.invoke(fps)
                    val now = SystemClock.uptimeMillis()
                    if (now - lastSample < 1000) return@post
                    lastSample = now
                    if (buffer.size == 100) buffer.removeFirst()
                    buffer.addLast(FpsSample(now, fps))
                    _fpsHistory.value = buffer.toList()
                    if (SystemProperties.get("vendor.gpp.log.msg") == "0x21") {
                        Log.d("GameSpaceFps", "task=$gameTaskId output=$fps")
                    }
                }
            }
        }
        try {
            wm.registerTaskFpsCallback(gameTaskId, Runnable::run, listener)
            callback = listener
            handler.postDelayed(idleRunnable, IDLE_TIMEOUT_MS)
        } catch (e: Exception) {
            taskId = -1
            Log.w("GameSpaceFps", "Cannot track task $gameTaskId", e)
        }
    }

    fun dispose() {
        generation++
        handler.removeCallbacks(idleRunnable)
        _currentFps.value = null
        callback?.let { runCatching { wm.unregisterTaskFpsCallback(it) } }
        callback = null
        taskId = -1
    }

    companion object {
        const val IDLE_FPS = 0.5f
        private const val IDLE_TIMEOUT_MS = 1500L

        /** The whole number every readout shows for [fps]; a half goes to the even neighbour. */
        fun roundFps(fps: Float): Int = Math.rint(fps.toDouble()).toInt()
    }
}
