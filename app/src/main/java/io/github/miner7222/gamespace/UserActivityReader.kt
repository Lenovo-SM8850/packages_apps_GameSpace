// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace

import android.app.IGameManagerService
import android.content.Context
import android.os.PowerManager
import android.os.ServiceManager
import android.util.Log
import java.lang.reflect.Method

/** Reads the framework's last user activity; a framework without that call is not supported. */
object UserActivityReader {
    private const val TAG = "UserActivityReader"

    // Looked up by name, because not every framework this app runs on has the method.
    private val method: Method? by lazy {
        IGameManagerService::class.java.methods.firstOrNull {
            it.name == "getLastUserActivity" && it.parameterCount == 0
        }
    }

    @Volatile
    private var failureLogged = false

    val supported: Boolean get() = method != null

    /** Null when it is not supported or the call failed. */
    fun read(): LastActivity? {
        val method = method ?: return null
        return try {
            val service = checkNotNull(IGameManagerService.Stub.asInterface(
                ServiceManager.getService(Context.GAME_SERVICE))) { "No game service" }
            val values = method.invoke(service) as? LongArray
            check(values != null && values.size >= 2) { "Unexpected answer" }
            LastActivity(values[0], values[1] == PowerManager.USER_ACTIVITY_EVENT_TOUCH.toLong())
        } catch (e: Exception) {
            if (!failureLogged) {
                failureLogged = true
                Log.w(TAG, "Unable to read the last user activity", e)
            }
            null
        }
    }
}
