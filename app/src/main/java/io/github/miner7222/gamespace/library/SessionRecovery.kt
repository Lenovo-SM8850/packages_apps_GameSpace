// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.library

import android.content.Context
import android.os.UserManager
import android.util.Log
import io.chaldeaprjkt.gamespace.utils.di.ServiceViewEntryPoint
import io.chaldeaprjkt.gamespace.utils.entryPointOf
import io.github.miner7222.gamespace.TouchPolicySession

/** Uses normal teardown for a dead session, once its user's credential storage is available. */
object SessionRecovery {
    fun recoverIfIdle(context: Context) {
        if (SessionOptions.packageName(context) != null ||
            !context.getSystemService(UserManager::class.java).isUserUnlocked) return
        TouchPolicySession.publish(context, null)
        try {
            context.entryPointOf<ServiceViewEntryPoint>().gameSession().unregister()
        } catch (e: android.os.RemoteException) {
            Log.w("SessionRecovery", "Game service unavailable during recovery", e)
        } catch (e: RuntimeException) {
            // Keep the recovery journal for the next startup or unlock.
            Log.w("SessionRecovery", "Session recovery deferred", e)
        }
    }
}
