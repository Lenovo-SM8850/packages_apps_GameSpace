// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import java.io.File
import kotlinx.coroutines.runBlocking

/** Hands all settings of this user to the system's app data backup and takes them back. */
class DataBackupProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (UserHandle.getAppId(Binder.getCallingUid()) != Process.SYSTEM_UID) {
            throw SecurityException("Only the system can back up Game Space")
        }
        val identity = Binder.clearCallingIdentity()
        try {
            val context = requireContext()
            return when (method) {
                "status" -> Bundle().apply {
                    putBoolean("authenticate", false)
                    putBoolean("available", context.getSystemService(UserManager::class.java).isUserUnlocked)
                }
                "backup" -> Bundle().apply { putParcelable("file", backup(context)) }
                "restore" -> {
                    restore(context, extras)
                    Bundle().apply { putInt("failed", 0) }
                }
                else -> error("Unknown method")
            }
        } catch (e: Exception) {
            Log.w(TAG, "$method failed", e)
            return error((e as? BackupException)?.message ?: "Unexpected failure")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun backup(context: Context): ParcelFileDescriptor {
        val file = File.createTempFile("backup", null, context.cacheDir)
        try {
            file.writeBytes(SettingsBackup.create(context))
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            // The open descriptor keeps the contents.
            file.delete()
        }
    }

    private fun restore(context: Context, extras: Bundle?) {
        val pipe = extras?.getParcelable("file", ParcelFileDescriptor::class.java)
            ?: throw BackupException(BackupException.Reason.FAILED, "No file")
        val bytes = ParcelFileDescriptor.AutoCloseInputStream(pipe).use { SettingsBackup.receive(context, it) }
        runBlocking { SettingsBackup.restore(context, bytes) }
    }

    private fun error(message: String) = Bundle().apply { putString("error", message) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val TAG = "DataBackupProvider"
    }
}
