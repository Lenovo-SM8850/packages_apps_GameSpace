/*
 * Copyright (C) 2026 The Evolution X Project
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
package io.chaldeaprjkt.gamespace.gamebar

import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import dagger.hilt.android.AndroidEntryPoint
import io.chaldeaprjkt.gamespace.data.AppSettings
import javax.inject.Inject

internal enum class InGameCallRoute { UNDECIDED, KEEP, SPEAKER }

/**
 * Set by the call listener just before it auto-answers a ringing call, and read once by the
 * route service when that call connects. Cleared when the phone goes idle, when the session
 * ends and when the answer throws, so a failed answer cannot leave it behind for a later call.
 */
internal object AutoAnsweredCall {
    @Volatile private var marked = false

    fun mark() { marked = true }
    fun isMarked(): Boolean = marked
    fun clear() { marked = false }
}

/**
 * The route for a call is chosen once, when it connects. Telecom delivers the
 * first audio state only after the first call, so either may still be unknown.
 */
internal fun inGameCallRoute(callState: Int, route: Int?, autoAnswerInGame: Boolean) =
    when {
        callState != Call.STATE_DIALING && callState != Call.STATE_ACTIVE ->
            InGameCallRoute.UNDECIDED
        route == null -> InGameCallRoute.UNDECIDED
        autoAnswerInGame && route == CallAudioState.ROUTE_EARPIECE -> InGameCallRoute.SPEAKER
        else -> InGameCallRoute.KEEP
    }

/**
 * Puts a call that connects during a game session with auto-answer on the
 * speaker. Telecom binds this non-UI InCallService for every call and routes
 * back to the baseline itself when the call ends, so nothing is left to undo.
 */
@AndroidEntryPoint(InCallService::class)
class InGameCallRouteService : Hilt_InGameCallRouteService() {
    @Inject lateinit var appSettings: AppSettings

    private val undecidedCalls = mutableSetOf<Call>()

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) = decide(call)
    }

    override fun onCallAdded(call: Call) {
        undecidedCalls += call
        call.registerCallback(callCallback)
        decide(call)
    }

    override fun onCallRemoved(call: Call) = forget(call)

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        undecidedCalls.toList().forEach(::decide)
    }

    @Suppress("DEPRECATION")
    private fun decide(call: Call) {
        if (call !in undecidedCalls) return
        val autoAnswerInGame = SessionService.gamePackage != null && AutoAnsweredCall.isMarked()
        when (inGameCallRoute(call.details.state, callAudioState?.route, autoAnswerInGame)) {
            InGameCallRoute.UNDECIDED -> return
            InGameCallRoute.KEEP -> AutoAnsweredCall.clear()
            InGameCallRoute.SPEAKER -> {
                AutoAnsweredCall.clear()
                setAudioRoute(CallAudioState.ROUTE_SPEAKER)
            }
        }
        forget(call)
    }

    private fun forget(call: Call) {
        undecidedCalls -= call
        call.unregisterCallback(callCallback)
    }
}
