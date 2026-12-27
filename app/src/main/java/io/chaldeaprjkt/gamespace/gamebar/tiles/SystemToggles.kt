/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */
package io.chaldeaprjkt.gamespace.gamebar.tiles

import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.SensorPrivacyManager
import android.hardware.display.ColorDisplayManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.UserHandle
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import com.android.internal.net.VpnConfig
import com.android.internal.view.RotationPolicy

object Feature {
    const val WIFI = "wifi"
    const val MOBILE_DATA = "mobile_data"
    const val BLUETOOTH = "bluetooth"
    const val ROTATION = "rotation"
    const val ZEN = "zen"
    const val AIRPLANE_MODE = "airplane_mode"
    const val NIGHT_LIGHT = "night_light"
    const val HEADS_UP = "heads_up"
    const val CAMERA_PRIVACY = "camera_privacy"
    const val MIC_PRIVACY = "mic_privacy"
    const val CAFFEINE = "caffeine"
    const val VPN = "vpn"
    const val SCREEN_RECORD = "screen_record"
    const val SCREENSHOT = "screenshot"
}

/** Reads and toggles the system features behind the panel tiles. */
class SystemToggles(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = context.mainExecutor
    private val resolver = context.contentResolver

    private val wifi = context.getSystemService(WifiManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val colorDisplay = context.getSystemService(ColorDisplayManager::class.java)
    private val sensorPrivacy = context.getSystemService(SensorPrivacyManager::class.java)
    private val vpn = context.getSystemService(VpnManager::class.java)

    private var onChange: (() -> Unit)? = null
    private val notifyChange = Runnable { onChange?.invoke() }
    private var onRecording: ((Bundle) -> Unit)? = null
    private val vpnNetworks = mutableSetOf<Network>()
    private var dataManager: TelephonyManager? = null

    private val currentUser get() = ActivityManager.getCurrentUser()

    fun hasDataSubscription() =
        SubscriptionManager.isValidSubscriptionId(SubscriptionManager.getDefaultDataSubscriptionId())

    fun isActive(feature: String): Boolean = runCatching {
        when (feature) {
            Feature.WIFI -> wifi.isWifiEnabled
            Feature.MOBILE_DATA -> dataTelephony()
                ?.isDataEnabledForReason(TelephonyManager.DATA_ENABLED_REASON_USER) == true
            Feature.BLUETOOTH -> bluetooth?.isEnabled == true
            Feature.ROTATION -> !RotationPolicy.isRotationLocked(context)
            Feature.ZEN -> globalBool(Settings.Global.ZEN_MODE)
            Feature.AIRPLANE_MODE -> globalBool(Settings.Global.AIRPLANE_MODE_ON)
            Feature.NIGHT_LIGHT -> colorDisplay.isNightDisplayActivated
            Feature.HEADS_UP -> globalBool(Settings.Global.HEADS_UP_NOTIFICATIONS_ENABLED)
            Feature.CAMERA_PRIVACY -> sensorBlocked(SensorPrivacyManager.Sensors.CAMERA)
            Feature.MIC_PRIVACY -> sensorBlocked(SensorPrivacyManager.Sensors.MICROPHONE)
            // Count only a VPN this user can turn off, as the tile toggles the current user's
            Feature.VPN -> vpnNetworks.isNotEmpty() && vpn.getVpnConfig(currentUser) != null
            else -> false
        }
    }.getOrDefault(false)

    fun toggle(feature: String) {
        val active = isActive(feature)
        runCatching {
            when (feature) {
                Feature.WIFI -> @Suppress("DEPRECATION") wifi.setWifiEnabled(!active)
                Feature.MOBILE_DATA -> dataTelephony()
                    ?.setDataEnabledForReason(TelephonyManager.DATA_ENABLED_REASON_USER, !active)
                Feature.BLUETOOTH -> @Suppress("DEPRECATION") bluetooth?.let {
                    if (active) it.disable() else it.enable()
                }
                Feature.ROTATION -> RotationPolicy.setRotationLock(context, active, TAG)
                Feature.NIGHT_LIGHT -> colorDisplay.setNightDisplayActivated(!active)
                Feature.HEADS_UP -> Settings.Global.putInt(
                    resolver, Settings.Global.HEADS_UP_NOTIFICATIONS_ENABLED, if (active) 0 else 1
                )
                Feature.CAMERA_PRIVACY ->
                    setSensorBlocked(SensorPrivacyManager.Sensors.CAMERA, !active)
                Feature.MIC_PRIVACY ->
                    setSensorBlocked(SensorPrivacyManager.Sensors.MICROPHONE, !active)
                Feature.VPN -> if (active) disconnectVpn()
                Feature.SCREEN_RECORD -> sendScreenRecord(ACTION_RECORD_TOGGLE)
            }
            Unit
        }.onFailure { Log.w(TAG, "Toggle $feature failed", it) }
        scheduleChange()
    }

    fun stopScreenRecord() = sendScreenRecord(ACTION_RECORD_STOP)

    fun register(onChange: () -> Unit, onRecording: (Bundle) -> Unit) {
        this.onRecording = onRecording
        this.onChange = onChange
        settingsUris.forEach { resolver.registerContentObserver(it, false, settingsObserver, UserHandle.USER_ALL) }
        context.registerReceiver(receiver, receiverFilter, Context.RECEIVER_EXPORTED)
        context.registerReceiver(
            recordReceiver, IntentFilter(ACTION_RECORD_STATE),
            SYSTEMUI_PERMISSION, handler, Context.RECEIVER_EXPORTED
        )
        sendScreenRecord(ACTION_RECORD_QUERY)
        runCatching { sensorPrivacy.addSensorPrivacyListener(executor, sensorListener) }
        runCatching {
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .setIncludeOtherUidNetworks(true)
                    .build(),
                vpnCallback, handler
            )
        }
        registerDataCallback()
    }

    fun unregister() {
        onChange = null
        onRecording = null
        handler.removeCallbacks(notifyChange)
        runCatching { resolver.unregisterContentObserver(settingsObserver) }
        runCatching { context.unregisterReceiver(receiver) }
        runCatching { context.unregisterReceiver(recordReceiver) }
        runCatching { sensorPrivacy.removeSensorPrivacyListener(sensorListener) }
        runCatching { connectivity.unregisterNetworkCallback(vpnCallback) }
        vpnNetworks.clear()
        runCatching { dataManager?.unregisterTelephonyCallback(dataCallback) }
        dataManager = null
    }

    private fun scheduleChange() {
        handler.removeCallbacks(notifyChange)
        handler.postDelayed(notifyChange, CHANGE_DELAY_MS)
    }

    private fun globalBool(key: String) = Settings.Global.getInt(resolver, key, 0) != 0

    private fun dataTelephony(): TelephonyManager? {
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (!SubscriptionManager.isValidSubscriptionId(subId)) return null
        return telephony?.createForSubscriptionId(subId)
    }

    private fun registerDataCallback() {
        runCatching { dataManager?.unregisterTelephonyCallback(dataCallback) }
        dataManager = dataTelephony()
        runCatching { dataManager?.registerTelephonyCallback(executor, dataCallback) }
    }

    private fun sensorBlocked(sensor: Int) = sensorPrivacy.isSensorPrivacyEnabled(
        SensorPrivacyManager.TOGGLE_TYPE_SOFTWARE, sensor
    )

    private fun setSensorBlocked(sensor: Int, blocked: Boolean) =
        sensorPrivacy.setSensorPrivacy(SensorPrivacyManager.Sources.QS_TILE, sensor, blocked)

    private fun disconnectVpn() {
        val userId = currentUser
        val config = vpn.getVpnConfig(userId) ?: return
        vpn.prepareVpn(
            if (config.legacy) VpnConfig.LEGACY_VPN else config.user, VpnConfig.LEGACY_VPN, userId
        )
    }

    private fun sendScreenRecord(action: String) {
        context.sendBroadcast(Intent(action).setPackage(SYSTEMUI_PACKAGE))
    }

    private val settingsUris = listOf(
        Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION),
        Settings.Global.getUriFor(Settings.Global.ZEN_MODE),
        Settings.Global.getUriFor(Settings.Global.AIRPLANE_MODE_ON),
        Settings.Global.getUriFor(Settings.Global.HEADS_UP_NOTIFICATIONS_ENABLED),
        Settings.Secure.getUriFor(Settings.Secure.NIGHT_DISPLAY_ACTIVATED),
    )

    private val settingsObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = scheduleChange()
    }

    private val receiverFilter = IntentFilter().apply {
        addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        addAction(Intent.ACTION_CONFIGURATION_CHANGED)
        addAction(Intent.ACTION_POWER_CONNECTED)
        addAction(Intent.ACTION_POWER_DISCONNECTED)
        addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        addAction(TelephonyManager.ACTION_SIM_CARD_STATE_CHANGED)
        addAction(TelephonyManager.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                TelephonyManager.ACTION_SIM_CARD_STATE_CHANGED,
                TelephonyManager.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED -> registerDataCallback()
            }
            scheduleChange()
        }
    }

    private val recordReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            onRecording?.invoke(Bundle().apply {
                putBoolean("complete", intent.hasExtra(EXTRA_RECORDING))
                putBoolean("active", intent.getBooleanExtra(EXTRA_RECORDING, false))
                putBoolean("starting", intent.getBooleanExtra(EXTRA_STARTING, false))
            })
        }
    }

    private val sensorListener =
        SensorPrivacyManager.OnSensorPrivacyChangedListener { _, _ -> scheduleChange() }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            vpnNetworks += network
            scheduleChange()
        }

        override fun onLost(network: Network) {
            vpnNetworks -= network
            scheduleChange()
        }
    }

    private val dataCallback = object : TelephonyCallback(),
        TelephonyCallback.UserMobileDataStateListener {
        override fun onUserMobileDataStateChanged(enabled: Boolean) = scheduleChange()
    }

    private companion object {
        const val TAG = "GameSpaceToggles"
        const val SYSTEMUI_PACKAGE = "com.android.systemui"
        const val SYSTEMUI_PERMISSION = "com.android.systemui.permission.SELF"
        const val ACTION_RECORD_TOGGLE = "com.android.systemui.screenrecord.action.TOGGLE"
        const val ACTION_RECORD_STOP = "com.android.systemui.screenrecord.action.STOP"
        const val ACTION_RECORD_QUERY = "com.android.systemui.screenrecord.action.QUERY"
        const val ACTION_RECORD_STATE = "com.android.systemui.screenrecord.action.STATE"
        const val EXTRA_RECORDING = "recording"
        const val CHANGE_DELAY_MS = 150L
        const val EXTRA_STARTING = "starting"
    }
}
