package com.armsx2.ui.common

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * Reading and writing the whole of shared storage with plain File calls, on the github build.
 *
 * From Android 11 that is All files access (MANAGE_EXTERNAL_STORAGE), granted on a settings screen.
 * On Android 10 it is the storage permission, granted in a dialog: the github manifest asks for
 * legacy external storage, which Android 10 honours, so the permission gives the same reach.
 * Every check and request goes through here so the two stay in step.
 */
object AllFilesAccess {
    fun granted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
}

/**
 * Asks for [AllFilesAccess]: the settings screen from Android 11, the permission dialog on
 * Android 10. The returned action takes what to run once the user has answered, with whether
 * access is now granted. If Android 11's screen cannot be opened at all, that runs with false.
 */
@Composable
fun rememberAllFilesRequest(): ((Boolean) -> Unit) -> Unit {
    val context = LocalContext.current
    val pending = remember { arrayOfNulls<(Boolean) -> Unit>(1) }
    val answered: () -> Unit = {
        val done = pending[0]
        pending[0] = null
        done?.invoke(AllFilesAccess.granted(context))
    }
    val onAnswer by rememberUpdatedState(answered)
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onAnswer()
    }
    val dialog = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        onAnswer()
    }
    return remember(context) {
        { done ->
            pending[0] = done
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                SystemPickers.launchWithFallback(
                    settings,
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    ),
                ) {
                    // Some ROMs have only the general screen. If that is missing as well, the
                    // activity's catch tells the user, and nothing was granted.
                    SystemPickers.launchWithFallback(
                        settings,
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                    ) { onAnswer() }
                }
            } else {
                dialog.launch(
                    arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                )
            }
        }
    }
}

/**
 * A storage volume's folder. StorageVolume.getDirectory is Android 11+; on Android 10 internal
 * storage is the external storage directory and every other volume is mounted under its UUID.
 */
fun android.os.storage.StorageVolume.directoryCompat(): java.io.File? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        directory
    } else if (isPrimary) {
        Environment.getExternalStorageDirectory()
    } else {
        uuid?.let { java.io.File("/storage/$it") }
    }
