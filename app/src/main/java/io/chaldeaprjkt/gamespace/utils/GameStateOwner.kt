// SPDX-License-Identifier: Apache-2.0
package io.chaldeaprjkt.gamespace.utils

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import android.widget.Toast
import io.chaldeaprjkt.gamespace.R
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object GameStateOwner {
    const val AUTHORITY = "io.github.miner7222.gametuning.presets"
    private const val PACKAGE = "io.github.miner7222.gametuning"
    private const val VERSION_CACHE_MS = 30_000L
    private const val TAG = "GameStateOwner"

    enum class Result { OK, REJECTED, UNAVAILABLE, FAILED_ROLLED_BACK, FAILED_UNKNOWN }
    data class Command(val method: String, val arguments: Bundle)
    class LegacyServiceUnavailable(cause: RemoteException? = null) : Exception(cause)

    private val locks = ConcurrentHashMap<Int, Any>()
    private val versionExpiresAt = ConcurrentHashMap<Int, Long>()
    private val writeOrder = ConcurrentHashMap<Int, Mutex>()

    suspend fun <T> ordered(userId: Int, action: suspend () -> T): T =
        writeOrder.computeIfAbsent(userId) { Mutex() }.withLock { action() }

    fun <T> withUserLock(userId: Int, action: () -> T): T =
        synchronized(locks.computeIfAbsent(userId) { Any() }, action)

    fun execute(
        context: Context,
        userId: Int,
        packageName: String,
        method: String,
        arguments: Bundle = Bundle(),
        legacy: () -> Boolean,
    ): Result = execute(context, userId, packageName, listOf(Command(method, arguments)), legacy)

    @Suppress("DEPRECATION") // Bundle.get distinguishes an int version from a malformed reply.
    fun execute(
        context: Context,
        userId: Int,
        packageName: String,
        commands: List<Command>,
        legacy: () -> Boolean,
    ): Result {
        check(Looper.myLooper() != Looper.getMainLooper())
        return withUserLock(userId) {
            var attempted = false
            try {
                val user = UserHandle.of(userId)
                if (!context.getSystemService(UserManager::class.java).isUserUnlocked(user)) {
                    return@withUserLock Result.UNAVAILABLE
                }
                val localUser = userId == context.userId
                val userContext = if (localUser) context else context.createContextAsUser(user, 0)
                if (!isOwnerEnabled(userContext)) {
                    versionExpiresAt.remove(userId)
                    return@withUserLock runLegacy(legacy)
                }
                val cached = (versionExpiresAt[userId] ?: 0L) > SystemClock.elapsedRealtime()
                val authority = if (localUser) AUTHORITY else "$userId@$AUTHORITY"
                val client = context.contentResolver.acquireUnstableContentProviderClient(
                    Uri.Builder().scheme("content").encodedAuthority(authority).build()
                )
                if (client == null) {
                    versionExpiresAt.remove(userId)
                    return@withUserLock if (isOwnerEnabled(userContext)) Result.UNAVAILABLE else runLegacy(legacy)
                }
                client.use {
                    if (!cached) {
                        val version = it.call("gpp_contract_version", null, null)
                        val number = version?.get("version")
                        if (version == null || (number is Int && number < 1)) {
                            return@withUserLock runLegacy(legacy)
                        }
                        if (number !is Int) return@withUserLock Result.UNAVAILABLE
                        versionExpiresAt[userId] = SystemClock.elapsedRealtime() + VERSION_CACHE_MS
                    }
                    for ((method, arguments) in commands) {
                        arguments.putString("package", packageName)
                        arguments.putInt("userId", userId)
                        attempted = true
                        val reply = it.call(method, null, arguments)?.getString("result")
                        val code = Result.entries.firstOrNull { entry -> entry.name == reply }
                        if (code == null) versionExpiresAt.remove(userId)
                        if (code != Result.OK) {
                            Log.w(TAG, "$method for $packageName (user $userId): ${code ?: Result.FAILED_UNKNOWN}")
                            return@withUserLock code ?: Result.FAILED_UNKNOWN
                        }
                    }
                    Result.OK
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RemoteException) {
                versionExpiresAt.remove(userId)
                Log.w(TAG, "Game state provider unavailable for $packageName (user $userId)", e)
                if (attempted) Result.FAILED_UNKNOWN else Result.UNAVAILABLE
            } catch (e: Exception) {
                versionExpiresAt.remove(userId)
                Log.w(TAG, "Game state request failed for $packageName (user $userId)", e)
                Result.FAILED_UNKNOWN
            }
        }
    }

    private fun isOwnerEnabled(userContext: Context): Boolean = try {
        userContext.packageManager.getApplicationInfo(PACKAGE, PackageManager.ApplicationInfoFlags.of(0)).enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun runLegacy(write: () -> Boolean): Result = writeResult {
        try {
            if (write()) Result.OK else Result.FAILED_UNKNOWN
        } catch (_: LegacyServiceUnavailable) {
            Result.UNAVAILABLE
        }
    }

    fun writeResult(write: () -> Result): Result = try {
        write()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Game state write failed", e)
        Result.FAILED_UNKNOWN
    }

    suspend fun attemptWrite(write: () -> Result): Result =
        withContext(Dispatchers.IO) { writeResult(write) }

    suspend fun awaitWrite(write: () -> Result): Result =
        retryUnavailable({ true }, 250L, SystemClock.elapsedRealtime() + 5_000) { attemptWrite(write) }

    /** A terminal result may already have changed game state. */
    suspend fun retryUnavailable(
        stillCurrent: () -> Boolean,
        delayMillis: Long,
        deadline: Long = Long.MAX_VALUE,
        attempt: suspend () -> Result,
    ): Result {
        while (stillCurrent()) {
            val result = attempt()
            if (result != Result.UNAVAILABLE || SystemClock.elapsedRealtime() >= deadline) return result
            delay(delayMillis)
        }
        return Result.REJECTED
    }

    fun showFailure(context: Context) =
        Toast.makeText(context, R.string.game_mode_change_failed, Toast.LENGTH_SHORT).show()
}
