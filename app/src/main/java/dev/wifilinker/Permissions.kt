package dev.wifilinker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/** Permissions needed to host or join, for this phone's Android version. */
fun wifiPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(
        Manifest.permission.NEARBY_WIFI_DEVICES,
        Manifest.permission.POST_NOTIFICATIONS
    ) else arrayOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

private fun granted(context: Context, permission: String) =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/** Notifications are optional; the Wi-Fi permissions are not. */
fun canUseWifi(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= 33)
        granted(context, Manifest.permission.NEARBY_WIFI_DEVICES)
    else
        granted(context, Manifest.permission.ACCESS_FINE_LOCATION)

/** Android 12 and below also need the Location switch on to start a hotspot. */
fun locationSwitchOk(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 33) return true
    val lm = context.getSystemService(LocationManager::class.java)
    return if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
    else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
        lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
}

@Composable
fun PermissionButton(label: String, onReady: () -> Unit, onProblem: (String) -> Unit) {
    val context = LocalContext.current

    fun proceed() = when {
        !canUseWifi(context) -> onProblem("Permission denied. Allow it in app settings.")
        !locationSwitchOk(context) -> onProblem("Turn on Location, then try again.")
        else -> onReady()
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { proceed() }

    Button(onClick = {
        if (canUseWifi(context)) proceed() else launcher.launch(wifiPermissions())
    }) { Text(label) }
}
