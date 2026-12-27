// SPDX-License-Identifier: Apache-2.0
package io.github.miner7222.gamespace.backup

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import android.view.ContextThemeWrapper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.chaldeaprjkt.gamespace.R
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saves all settings to a document and takes them back. Create it with the activity, since the
 * document pickers have to be registered before it starts.
 */
class BackupController(private val activity: ComponentActivity) {
    /** The picked file until the user has answered; a recreated activity asks again. */
    private var pending: Uri? = null
    private var confirmation: Dialog? = null

    private val createDocument = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { it?.let(::write) }
    private val openDocument = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pending = uri
            confirm()
        }
    }

    fun onCreate(savedInstanceState: Bundle?) {
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                confirmation?.dismiss()
            }
        })
        pending = savedInstanceState?.getParcelable(KEY_PENDING, Uri::class.java)
        confirm()
    }

    fun onSaveInstanceState(outState: Bundle) = outState.putParcelable(KEY_PENDING, pending)

    fun save() {
        val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.ROOT))
        launch(createDocument, "GameSpace-$time.json")
    }

    /** Offers every file: some document apps do not know the type of a JSON file. */
    fun pick() = launch(openDocument, arrayOf("*/*"))

    private fun <T> launch(picker: ActivityResultLauncher<T>, input: T) {
        try {
            picker.launch(input)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No document picker", e)
        }
    }

    private fun write(uri: Uri) {
        val context = activity.applicationContext
        work.launch {
            val saved = try {
                val bytes = SettingsBackup.create(context)
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                    ?: throw IOException("No stream")
                true
            } catch (e: Exception) {
                Log.w(TAG, "Cannot save the backup", e)
                // The picker has already made the document.
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                false
            }
            show(context, if (saved) R.string.settings_backup_done else R.string.settings_backup_failed)
        }
    }

    /** Asks only after the file proved to be usable. */
    private fun confirm() {
        val uri = pending ?: return
        val context = activity.applicationContext
        activity.lifecycleScope.launch {
            var message = R.string.settings_restore_failed
            val bytes = withContext(Dispatchers.IO) {
                try {
                    val input = context.contentResolver.openInputStream(uri) ?: throw IOException("No stream")
                    input.use { SettingsBackup.receive(context, it) }.also(SettingsBackup::check)
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot use the backup", e)
                    if (e is BackupException) message = messageOf(e)
                    null
                }
            }
            if (bytes == null) {
                pending = null
                show(context, message)
                return@launch
            }
            confirmation?.dismiss()
            confirmation = MaterialAlertDialogBuilder(ContextThemeWrapper(activity, R.style.LibraryTheme))
                .setTitle(R.string.settings_restore_confirm_title)
                .setMessage(R.string.settings_restore_confirm_body)
                .setNegativeButton(android.R.string.cancel) { _, _ -> pending = null }
                .setPositiveButton(R.string.settings_restore_action) { _, _ ->
                    pending = null
                    restore(context, bytes)
                }
                .setOnCancelListener { pending = null }
                .show()
        }
    }

    private fun restore(context: Context, bytes: ByteArray) {
        work.launch {
            val message = try {
                SettingsBackup.restore(context, bytes)
                R.string.settings_restore_done
            } catch (e: BackupException) {
                messageOf(e)
            }
            show(context, message)
        }
    }

    private fun messageOf(e: BackupException) = when (e.reason) {
        BackupException.Reason.DAMAGED -> R.string.settings_restore_damaged
        BackupException.Reason.NEWER -> R.string.settings_restore_newer
        BackupException.Reason.FAILED -> R.string.settings_restore_failed
    }

    private suspend fun show(context: Context, message: Int) = withContext(Dispatchers.Main) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val TAG = "BackupController"
        const val KEY_PENDING = "restore_document"
        /** Not tied to the screen: a started backup or restore finishes when the user leaves it. */
        val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
