/*
 * Copyright (C) 2020 The exTHmUI Open Source Project
 * Copyright (C) 2021 AOSP-Krypton Project
 * Copyright (C) 2022 Nameless-AOSP Project
 * Copyright (C) 2023 the risingOS Android Project
 * Copyright (C) 2025 AxionOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.chaldeaprjkt.gamespace.gamebar

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.axion.compose.lifecycle.repeatWhenAttached
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.scopes.ServiceScoped
import io.chaldeaprjkt.gamespace.R
import io.chaldeaprjkt.gamespace.data.AppSettings
import io.chaldeaprjkt.gamespace.utils.dp as extDp
import io.github.miner7222.gamespace.gamebar.OverlayTheme
import io.github.miner7222.gamespace.gamebar.overlayBorder
import io.github.miner7222.gamespace.library.GameOption
import java.io.IOException
import javax.inject.Inject

/** One automatic accept or reject that is waiting for its delay to pass. */
internal data class CallCountdown(val accept: Boolean, val endAtMs: Long, val totalMs: Long)

internal data class CallOverlayState(
    val displayName: String = "",
    val contactName: String = "",
    val photo: ImageBitmap? = null,
    val countdown: CallCountdown? = null,
)

@ServiceScoped
class CallListener @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
) {
    private val telephonyManager = context.getSystemService(TelephonyManager::class.java)!!
    private val telecomManager = context.getSystemService(TelecomManager::class.java)!!
    private val windowManager = context.getSystemService(WindowManager::class.java)!!
    private val handler = Handler(Looper.getMainLooper())

    private val callsMode get() = appSettings.inGameOptions.current(GameOption.CALLS)
    private val callDelaySeconds get() = appSettings.inGameOptions.current(GameOption.CALL_DELAY)
    private val callOverlayEnabled get() = appSettings.inGameOptions.current(GameOption.CALL_OVERLAY) == 1

    private companion object {
        const val TAG = "CallListener"
    }

    var onIncomingCall: (() -> Unit)? = null
    var onCallActiveChanged: ((Boolean) -> Unit)? = null
    val isCallActive: Boolean get() = activeCall
    private var activeCall = false
    private var listening = false
    private var sessionActive = false

    private var ringerOverlay: ComposeView? = null
    private var gameVisible = false
    private var callState = TelephonyManager.CALL_STATE_IDLE
    private var incomingNumber = ""
    private var appliedCallsMode = 0
    private var appliedCallDelay = 0
    private var appliedOverlay = false

    // The ringing episode: one pending countdown at most, gone when the call stops ringing.
    private var countdown: CallCountdown? = null
    private var countdownCancelled = false
    private var episodeAmbiguous = false
    // The number as the last ringing report gave it (it may be empty), and the one the running
    // countdown was started for.
    private var reportedNumber = ""
    private var countdownNumber = ""
    // Accept or reject was issued for this episode; it is never issued twice.
    private var episodeActed = false
    private var overlayDismissed = false
    private var overlayStateReady = false
    private var overlayState by mutableStateOf(CallOverlayState())

    private val fireCountdown = Runnable {
        val pending = countdown ?: return@Runnable
        countdown = null
        if (!sessionActive || callState != TelephonyManager.CALL_STATE_RINGING || !isPhoneRinging()) {
            endEpisode()
            return@Runnable
        }
        episodeActed = true
        autoHandle(pending.accept, overlayState.displayName)
        dismissRingerOverlay()
    }

    private fun isPhoneRinging(): Boolean = try {
        telecomManager.isRinging
    } catch (e: SecurityException) {
        Log.w(TAG, "Ringing state is not accessible", e)
        false
    }

    @Suppress("DEPRECATION")
    private val phoneStateListener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, incomingNumber: String?) {
            if (!listening) return
            val previousState = callState
            val previousNumber = this@CallListener.incomingNumber
            val sameEpisode = state == TelephonyManager.CALL_STATE_RINGING &&
                previousState == TelephonyManager.CALL_STATE_RINGING
            val reported = incomingNumber.orEmpty()
            var number = reported
            // A later report of the same ringing call may leave the number out; show the earlier one.
            if (sameEpisode && number.isEmpty()) number = previousNumber
            callState = state
            if (state == TelephonyManager.CALL_STATE_OFFHOOK) activeCall = true
            else if (state == TelephonyManager.CALL_STATE_IDLE) {
                activeCall = false
                AutoAnsweredCall.clear()
            }
            this@CallListener.incomingNumber = number
            reportedNumber = if (state == TelephonyManager.CALL_STATE_RINGING) reported else ""
            appliedCallsMode = callsMode
            appliedCallDelay = callDelaySeconds
            appliedOverlay = callOverlayEnabled
            onCallActiveChanged?.invoke(activeCall)
            if (!sessionActive) {
                endEpisode()
                return
            }
            // A report with another number than the countdown was started for, an empty one
            // included: the countdown cannot be tied to one call, so the user decides.
            if (sameEpisode && countdown != null && reported != countdownNumber) {
                episodeAmbiguous = true
                cancelCountdown()
            }
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> handleIncomingCall(number)
                TelephonyManager.CALL_STATE_OFFHOOK,
                TelephonyManager.CALL_STATE_IDLE -> endEpisode()
            }
        }
    }

    fun setGameVisible(visible: Boolean) {
        gameVisible = visible
        ringerOverlay?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        // The game was hidden when the call came in, so there is no overlay yet.
        if (visible && ringerOverlay == null && overlayStateReady && !overlayDismissed &&
            !episodeActed && sessionActive && callOverlayEnabled &&
            callState == TelephonyManager.CALL_STATE_RINGING) {
            showRingerOverlay()
        }
    }

    fun refreshInGameOptions() {
        if (!sessionActive) return
        val mode = callsMode
        val delay = callDelaySeconds
        val overlay = callOverlayEnabled
        if (!overlay) dismissRingerOverlay()
        val choiceChanged = mode != appliedCallsMode || (mode != 0 && delay != appliedCallDelay)
        // With immediate handling there is no overlay, so toggling it changes nothing.
        val overlayChanged = overlay != appliedOverlay && (mode == 0 || delay > 0)
        if (callState == TelephonyManager.CALL_STATE_RINGING && (choiceChanged || overlayChanged)) {
            if (choiceChanged) {
                cancelCountdown()
                countdownCancelled = false
            }
            handleIncomingCall(incomingNumber)
        }
        appliedCallsMode = mode
        appliedCallDelay = delay
        appliedOverlay = overlay
    }

    fun init(active: Boolean = true) {
        if (!listening) {
            @Suppress("DEPRECATION")
            val currentState = telephonyManager.callState
            callState = currentState
            activeCall = currentState == TelephonyManager.CALL_STATE_OFFHOOK
            appliedCallsMode = callsMode
            appliedCallDelay = callDelaySeconds
            appliedOverlay = callOverlayEnabled
            listening = true
            @Suppress("DEPRECATION")
            telephonyManager.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
        }
        setSessionActive(active)
    }

    /** Continue observing idle while game effects are suspended. */
    fun setSessionActive(active: Boolean) {
        val enabled = active && !isCallActive
        if (sessionActive == enabled) return
        sessionActive = enabled
        if (enabled) {
            refreshInGameOptions()
        } else {
            // A call that connects suspends the session; its mark must survive until the route
            // service has read it (cleared when the phone goes idle).
            if (!isCallActive) AutoAnsweredCall.clear()
            endEpisode()
        }
    }

    fun destroy() {
        setSessionActive(false)
        AutoAnsweredCall.clear()
        listening = false
        @Suppress("DEPRECATION")
        telephonyManager.listen(phoneStateListener, PhoneStateListener.LISTEN_NONE)
        endEpisode()
    }

    private fun handleIncomingCall(incomingNumber: String) {
        if (!sessionActive) return
        onIncomingCall?.invoke()
        if (episodeActed) return
        val contactName = lookupContactName(incomingNumber)
        val displayName = contactName.ifEmpty { incomingNumber }
            .ifEmpty { context.getString(R.string.call_unknown_caller) }
        val mode = callsMode
        val delaySeconds = callDelaySeconds
        val autoMode = mode == 1 || mode == 2

        if (autoMode && delaySeconds == 0) {
            // No overlay or countdown for immediate handling; act once per episode.
            cancelCountdown()
            dismissRingerOverlay()
            episodeActed = true
            autoHandle(mode == 1, displayName)
            return
        }

        // Keep a running countdown across ringing updates; start one only for this episode's first.
        val wantAccept = if (autoMode && !countdownCancelled && !episodeAmbiguous) mode == 1 else null
        var active = countdown
        if (wantAccept == null) {
            cancelCountdown()
            active = null
        } else if (active == null || active.accept != wantAccept) {
            handler.removeCallbacks(fireCountdown)
            val totalMs = delaySeconds * 1000L
            active = CallCountdown(wantAccept, SystemClock.elapsedRealtime() + totalMs, totalMs)
            countdown = active
            countdownNumber = reportedNumber
            handler.postDelayed(fireCountdown, totalMs)
        }

        val photo = if (callOverlayEnabled) loadContactPhoto(context, incomingNumber) else null
        overlayState = CallOverlayState(displayName, contactName, photo, active)
        overlayStateReady = true
        if (callOverlayEnabled && !overlayDismissed) {
            showRingerOverlay()
        }
    }

    private fun autoHandle(accept: Boolean, displayName: String) {
        if (accept) {
            // The route service speaks only for calls marked here.
            AutoAnsweredCall.mark()
            try {
                telecomManager.acceptRingingCall()
            } catch (e: Exception) {
                AutoAnsweredCall.clear()
                throw e
            }
            Toast.makeText(
                context,
                context.getString(R.string.in_game_calls_received_number, displayName),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            telecomManager.endCall()
            Toast.makeText(
                context,
                context.getString(R.string.in_game_calls_rejected_number, displayName),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun cancelCountdown() {
        handler.removeCallbacks(fireCountdown)
        countdown = null
        if (overlayState.countdown != null) overlayState = overlayState.copy(countdown = null)
    }

    /** The call stopped ringing, or the session ended: nothing of this episode may stay pending. */
    private fun endEpisode() {
        cancelCountdown()
        countdownCancelled = false
        episodeAmbiguous = false
        episodeActed = false
        overlayDismissed = false
        overlayStateReady = false
        dismissRingerOverlay()
    }

    private fun lookupContactName(phoneNumber: String): String {
        if (phoneNumber.isBlank()) return ""
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(phoneNumber)
        )
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
            } ?: ""
        } catch (_: SecurityException) {
            ""
        }
    }

    private fun showRingerOverlay() {
        if (!gameVisible || ringerOverlay != null) return

        val safeTop = windowManager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            ).top

        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = safeTop + 16.extDp
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val overlay = ComposeView(context).apply {
            repeatWhenAttached {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    setViewCompositionStrategy(
                        ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
                    )
                    setContent {
                        OverlayTheme(context) {
                            CallOverlay(
                                state = overlayState,
                                onAccept = accept@{
                                    if (!sessionActive) return@accept
                                    cancelCountdown()
                                    telecomManager.acceptRingingCall()
                                    dismissRingerOverlay()
                                },
                                onReject = reject@{
                                    if (!sessionActive) return@reject
                                    cancelCountdown()
                                    telecomManager.endCall()
                                    dismissRingerOverlay()
                                },
                                onCancel = {
                                    countdownCancelled = true
                                    cancelCountdown()
                                },
                                onDismiss = {
                                    overlayDismissed = true
                                    dismissRingerOverlay()
                                },
                            )
                        }
                    }
                }
            }
        }
        windowManager.addView(overlay, layoutParams)
        ringerOverlay = overlay
    }

    private fun dismissRingerOverlay() {
        val overlay = ringerOverlay ?: return
        try {
            windowManager.removeView(overlay)
        } catch (_: IllegalArgumentException) {

        }
        ringerOverlay = null
    }

    private fun loadContactPhoto(context: Context, phoneNumber: String): ImageBitmap? {
        if (phoneNumber.isBlank()) return null
        val resolver = context.contentResolver
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(phoneNumber)
        )
        return try {
            resolver.query(uri, arrayOf(ContactsContract.PhoneLookup.PHOTO_URI), null, null, null)
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return null
                    val photoUri = cursor.getString(0) ?: return null
                    resolver.openInputStream(Uri.parse(photoUri))?.use { stream ->
                        BitmapFactory.decodeStream(stream)?.asImageBitmap()
                    }
                }
        } catch (_: SecurityException) {
            null
        } catch (_: IOException) {
            null
        }
    }
}

@Composable
internal fun CallOverlay(
    state: CallOverlayState,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val countdown = state.countdown
    var now by remember(countdown) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(countdown) {
        if (countdown == null) return@LaunchedEffect
        while (true) {
            withFrameMillis { now = SystemClock.elapsedRealtime() }
            if (now >= countdown.endAtMs) break
        }
    }
    val remainingMs = if (countdown == null) 0L
        else (countdown.endAtMs - now).coerceIn(0L, countdown.totalMs)
    val fraction = if (countdown == null || countdown.totalMs == 0L) 0f
        else remainingMs.toFloat() / countdown.totalMs
    val seconds = ((remainingMs + 999) / 1000).toInt()

    val subtitle = when {
        countdown == null -> stringResource(R.string.call_incoming)
        countdown.accept -> stringResource(R.string.call_answering_in, seconds)
        else -> stringResource(R.string.call_declining_in, seconds)
    }

    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = overlayBorder(),
        shadowElevation = 8.dp,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CallAvatar(state)
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .widthIn(min = 96.dp, max = 200.dp)
            ) {
                Text(
                    text = state.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (countdown != null) {
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.height(48.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
            CallButton(
                color = Color(0xFFEF5350),
                icon = Icons.Filled.Close,
                description = stringResource(R.string.cd_reject),
                ringFraction = fraction.takeIf { countdown != null && !countdown.accept },
                onClick = onReject,
            )
            CallButton(
                color = Color(0xFF4CAF50),
                icon = Icons.Filled.Call,
                description = stringResource(R.string.cd_accept),
                ringFraction = fraction.takeIf { countdown != null && countdown.accept },
                onClick = onAccept,
            )
            IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowUp,
                    contentDescription = stringResource(R.string.cd_dismiss),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

/** The photo; otherwise the contact name's initial; otherwise a person icon. */
@Composable
private fun CallAvatar(state: CallOverlayState) {
    val initial = state.contactName.trim().takeIf { it.isNotEmpty() }
        ?.let { String(Character.toChars(it.codePointAt(0))).uppercase() }
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        when {
            state.photo != null -> Image(
                bitmap = state.photo,
                contentDescription = stringResource(R.string.cd_caller_photo),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            initial != null -> Text(
                text = initial,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            else -> Icon(
                imageVector = Icons.Filled.Person,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

/** A 48 dp circle inside a 56 dp box; [ringFraction] drains an arc around it when set. */
@Composable
private fun CallButton(
    color: Color,
    icon: ImageVector,
    description: String,
    ringFraction: Float?,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(56.dp)
            .drawBehind {
                if (ringFraction == null) return@drawBehind
                val stroke = 3.dp.toPx()
                val topLeft = Offset(stroke / 2, stroke / 2)
                val arcSize = Size(size.width - stroke, size.height - stroke)
                drawArc(
                    color = color.copy(alpha = 0.25f),
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(stroke),
                )
                drawArc(
                    color = color,
                    startAngle = -90f,
                    sweepAngle = 360f * ringFraction,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        IconButton(
            onClick = onClick,
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(color)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = Color.White,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
