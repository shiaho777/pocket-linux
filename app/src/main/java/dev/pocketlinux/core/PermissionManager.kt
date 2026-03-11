package dev.pocketlinux.core

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages runtime permissions for the app
 */
class PermissionManager(private val context: Context) {

    private val _permissionState = MutableStateFlow(PermissionState())
    val permissionState: StateFlow<PermissionState> = _permissionState.asStateFlow()

    /**
     * Check all required permissions
     */
    fun checkPermissions(): PermissionState {
        val state = PermissionState(
            hasStoragePermission = checkStoragePermission(),
            hasNotificationPermission = checkNotificationPermission(),
            hasBatteryOptimizationExemption = checkBatteryOptimization()
        )
        _permissionState.value = state
        return state
    }

    /**
     * Check storage permission
     */
    private fun checkStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Check notification permission (Android 13+)
     */
    private fun checkNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * Check battery optimization exemption
     */
    private fun checkBatteryOptimization(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * Request storage permission
     */
    fun requestStoragePermission(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
                activity.startActivity(intent)
            } catch (e: Exception) {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                activity.startActivity(intent)
            }
        } else {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                REQUEST_CODE_STORAGE
            )
        }
    }

    /**
     * Request notification permission (Android 13+)
     */
    fun requestNotificationPermission(
        activity: Activity,
        launcher: ActivityResultLauncher<String>? = null
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (launcher != null) {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_CODE_NOTIFICATION
                )
            }
        }
    }

    /**
     * Request battery optimization exemption
     */
    fun requestBatteryOptimizationExemption(activity: Activity) {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (intent.resolveActivity(activity.packageManager) != null) {
            activity.startActivity(intent)
        } else {
            openAppSettings(activity)
        }
    }

    /**
     * Open app settings
     */
    fun openAppSettings(activity: Activity) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        activity.startActivity(intent)
    }

    /**
     * Handle permission result
     */
    fun onPermissionResult(requestCode: Int, grantResults: IntArray) {
        when (requestCode) {
            REQUEST_CODE_STORAGE -> {
                val granted = grantResults.isNotEmpty() && 
                    grantResults[0] == PackageManager.PERMISSION_GRANTED
                _permissionState.value = _permissionState.value.copy(
                    hasStoragePermission = granted
                )
            }
            REQUEST_CODE_NOTIFICATION -> {
                val granted = grantResults.isNotEmpty() && 
                    grantResults[0] == PackageManager.PERMISSION_GRANTED
                _permissionState.value = _permissionState.value.copy(
                    hasNotificationPermission = granted
                )
            }
        }
    }

    /**
     * Get list of missing permissions
     */
    fun getMissingPermissions(): List<Permission> {
        val state = checkPermissions()
        return buildList {
            if (!state.hasStoragePermission) {
                add(Permission.STORAGE)
            }
            if (!state.hasNotificationPermission) {
                add(Permission.NOTIFICATION)
            }
            if (!state.hasBatteryOptimizationExemption) {
                add(Permission.BATTERY_OPTIMIZATION)
            }
        }
    }

    /**
     * Check if all critical permissions are granted
     */
    fun hasAllCriticalPermissions(): Boolean {
        val state = checkPermissions()
        return state.hasStoragePermission
    }

    companion object {
        const val REQUEST_CODE_STORAGE = 1001
        const val REQUEST_CODE_NOTIFICATION = 1002
    }
}

/**
 * Permission state
 */
data class PermissionState(
    val hasStoragePermission: Boolean = false,
    val hasNotificationPermission: Boolean = false,
    val hasBatteryOptimizationExemption: Boolean = false
) {
    val allGranted: Boolean
        get() = hasStoragePermission && hasNotificationPermission && hasBatteryOptimizationExemption
    
    val criticalGranted: Boolean
        get() = hasStoragePermission
}

/**
 * Permission types
 */
enum class Permission(
    val title: String,
    val description: String,
    val required: Boolean
) {
    STORAGE(
        title = "存储权限",
        description = "用于存储 Linux 发行版文件",
        required = true
    ),
    NOTIFICATION(
        title = "通知权限",
        description = "用于显示后台运行状态",
        required = false
    ),
    BATTERY_OPTIMIZATION(
        title = "电池优化豁免",
        description = "防止系统杀死后台 Linux 进程",
        required = false
    )
}
