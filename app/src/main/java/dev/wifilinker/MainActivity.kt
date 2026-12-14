package dev.wifilinker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.wifilinker.ui.theme.WifiLinkerTheme
import dev.wifilinker.vpn.LinkerVpnService

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            WifiLinkerTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    WifiLinkerScreen(modifier = Modifier.padding(innerPadding))
                }
            }
        }
    }
}

@Composable
private fun WifiLinkerScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val vpnState by LinkerVpnService.state.collectAsState()

    var isHost by remember { mutableStateOf(true) }
    var useCurrentWifi by remember { mutableStateOf(false) }
    var roomCode by remember { mutableStateOf("LINK1234") }
    var ssid by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var manualHostIp by remember { mutableStateOf("") }
    var localError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences("wifilinker_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("asked_battery_opt", false)) {
            prefs.edit().putBoolean("asked_battery_opt", true).apply()
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(context.packageName)) {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}")
                )
                runCatching { context.startActivity(intent) }
            }
        }
    }

    fun startVpnService() {
        val intent = Intent(context, LinkerVpnService::class.java).apply {
            action = LinkerVpnService.ACTION_START
            putExtra(LinkerVpnService.EXTRA_IS_HOST, isHost)
            putExtra(LinkerVpnService.EXTRA_USE_CURRENT_WIFI, useCurrentWifi)
            putExtra(LinkerVpnService.EXTRA_ROOM_CODE, roomCode.trim())
            putExtra(LinkerVpnService.EXTRA_SSID, ssid.trim())
            putExtra(LinkerVpnService.EXTRA_PASSPHRASE, passphrase)
            putExtra(LinkerVpnService.EXTRA_HOST_IP, manualHostIp.trim())
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stopVpnService() {
        val intent = Intent(context, LinkerVpnService::class.java).apply {
            action = LinkerVpnService.ACTION_STOP
        }
        context.startService(intent)
    }

    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService()
        } else {
            localError = "VPN permission denied"
        }
    }

    fun prepareAndStart() {
        localError = null
        if (roomCode.trim().length != 8) {
            localError = "Room code must be 8 characters"
            return
        }
        if (!isHost) {
            val needsManualIp = useCurrentWifi || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
            if (needsManualIp && manualHostIp.isBlank()) {
                localError = "Enter host IP"
                return
            }
            if (!needsManualIp && (ssid.isBlank() || passphrase.isBlank())) {
                localError = "Enter SSID and passphrase"
                return
            }
        }
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPrepareLauncher.launch(prepareIntent)
        } else {
            startVpnService()
        }
    }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            prepareAndStart()
        } else {
            localError = "Wi-Fi permission denied"
        }
    }

    val isRunning = vpnState.running
    val displayedSsid = if (isHost && isRunning) vpnState.ssid else ssid
    val displayedPassphrase = if (isHost && isRunning) vpnState.passphrase else passphrase
    val myVirtualIp = vpnState.selfOctet?.let { "10.77.0.$it" } ?: "--"

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = isHost,
                onClick = { if (!isRunning) isHost = true },
                label = { Text("Host") }
            )
            FilterChip(
                selected = !isHost,
                onClick = { if (!isRunning) isHost = false },
                label = { Text("Join") }
            )
        }

        OutlinedTextField(
            value = roomCode,
            onValueChange = { if (it.length <= 8) roomCode = it },
            label = { Text("8-char Room Code") },
            singleLine = true,
            enabled = !isRunning,
            modifier = Modifier.fillMaxWidth()
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = useCurrentWifi,
                onCheckedChange = { if (!isRunning) useCurrentWifi = it }
            )
            Text("Use current Wi-Fi")
        }

        if (isHost && !useCurrentWifi) {
            Text("SSID: ${displayedSsid.ifEmpty { "--" }}", style = MaterialTheme.typography.bodyMedium)
            Text("Passphrase: ${displayedPassphrase.ifEmpty { "--" }}", style = MaterialTheme.typography.bodyMedium)
        } else if (isHost && useCurrentWifi) {
            Text("Host IP: ${vpnState.hostIp.ifEmpty { "--" }}", style = MaterialTheme.typography.bodyMedium)
        } else if (!isHost && !useCurrentWifi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            OutlinedTextField(
                value = ssid,
                onValueChange = { ssid = it },
                label = { Text("Hotspot SSID") },
                singleLine = true,
                enabled = !isRunning,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = { Text("Hotspot Passphrase") },
                singleLine = true,
                enabled = !isRunning,
                modifier = Modifier.fillMaxWidth()
            )
        } else if (!isHost) {
            OutlinedTextField(
                value = manualHostIp,
                onValueChange = { manualHostIp = it },
                label = { Text("Host IP") },
                singleLine = true,
                enabled = !isRunning,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Text(
            text = localError ?: vpnState.status,
            style = MaterialTheme.typography.bodySmall
        )

        Button(
            onClick = {
                if (isRunning) {
                    stopVpnService()
                } else {
                    val needsWifiPerm = !useCurrentWifi && (isHost || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    val allGranted = requiredPermissions.all {
                        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
                    }
                    if (needsWifiPerm && !allGranted) {
                        permissionLauncher.launch(requiredPermissions)
                    } else {
                        prepareAndStart()
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (isRunning) "Stop" else if (isHost) "Start Host" else "Join")
        }

        Text("My Virtual IP: $myVirtualIp", style = MaterialTheme.typography.bodyMedium)

        HorizontalDivider()
        Text("Peers (${vpnState.peers.size})", style = MaterialTheme.typography.titleSmall)

        vpnState.peers.forEach { peer ->
            val rttText = peer.rttMs?.let { "$it ms" } ?: "--"
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("10.77.0.${peer.octet} (id ${peer.nodeId})")
                Text(rttText)
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
    }
}
