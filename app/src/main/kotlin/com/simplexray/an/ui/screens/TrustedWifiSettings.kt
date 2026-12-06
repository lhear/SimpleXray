package com.simplexray.an.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.simplexray.an.R
import com.simplexray.an.prefs.WifiVpnSettings
import com.simplexray.an.service.WifiVpnMonitorService

@Composable
internal fun TrustedWifiSettings(vpnDisabled: Boolean) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(WifiVpnSettings.isEnabled(context)) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var draftEnabled by rememberSaveable { mutableStateOf(false) }
    var draftRules by rememberSaveable { mutableStateOf("") }
    var error by rememberSaveable { mutableStateOf<Int?>(null) }

    fun hasPreciseLocation(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(): Boolean =
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    fun commit() {
        val newlyEnabled = draftEnabled && !enabled
        val savedRules = WifiVpnSettings.rulesText(context)
        WifiVpnSettings.save(context, draftEnabled, draftRules)
        if (!WifiVpnMonitorService.sync(context) && draftEnabled) {
            WifiVpnSettings.save(context, enabled, savedRules)
            error = R.string.wifi_vpn_monitor_failed
            return
        }
        enabled = draftEnabled
        editing = false
        if (newlyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val vpnPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (VpnService.prepare(context) == null) {
            commit()
        } else {
            error = R.string.wifi_vpn_vpn_permission
        }
    }

    fun saveWithVpnPermission() {
        val request = VpnService.prepare(context)
        if (request == null) commit() else vpnPermission.launch(request)
    }

    val locationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        when {
            !hasPreciseLocation() -> error = R.string.wifi_vpn_location_permission
            !isLocationEnabled() -> error = R.string.wifi_vpn_location_disabled
            else -> saveWithVpnPermission()
        }
    }

    fun save() {
        val rules = try {
            WifiVpnSettings.parseRules(draftRules)
        } catch (_: IllegalArgumentException) {
            error = R.string.wifi_vpn_rules_invalid
            return
        }

        when {
            !draftEnabled -> commit()
            vpnDisabled -> error = R.string.wifi_vpn_core_only
            rules.isEmpty() -> error = R.string.wifi_vpn_rules_empty
            !hasPreciseLocation() -> locationPermission.launch(arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            ))
            !isLocationEnabled() -> error = R.string.wifi_vpn_location_disabled
            else -> saveWithVpnPermission()
        }
    }

    ListItem(
        modifier = Modifier.clickable {
            draftEnabled = enabled
            draftRules = WifiVpnSettings.rulesText(context)
            error = null
            editing = true
        },
        headlineContent = { Text(stringResource(R.string.wifi_vpn_title)) },
        supportingContent = {
            Text(stringResource(when {
                enabled && vpnDisabled -> R.string.wifi_vpn_core_only
                enabled && !hasPreciseLocation() -> R.string.wifi_vpn_location_permission
                enabled && !isLocationEnabled() -> R.string.wifi_vpn_location_disabled
                enabled -> R.string.wifi_vpn_summary_enabled
                else -> R.string.wifi_vpn_summary_disabled
            }))
        },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }
    )

    if (!editing) return

    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text(stringResource(R.string.wifi_vpn_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(draftEnabled, role = Role.Switch) {
                            draftEnabled = it
                            error = null
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(stringResource(R.string.wifi_vpn_toggle), Modifier.weight(1f))
                    Switch(checked = draftEnabled, onCheckedChange = null)
                }
                OutlinedTextField(
                    value = draftRules,
                    onValueChange = {
                        draftRules = it
                        error = null
                    },
                    label = { Text(stringResource(R.string.wifi_vpn_rules_label)) },
                    supportingText = { Text(stringResource(R.string.wifi_vpn_rules_format)) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 7,
                    isError = error == R.string.wifi_vpn_rules_invalid ||
                        error == R.string.wifi_vpn_rules_empty
                )
                Text(stringResource(R.string.wifi_vpn_requirements))
                error?.let { message ->
                    Text(stringResource(message), color = MaterialTheme.colorScheme.error)
                }
                if (error == R.string.wifi_vpn_location_disabled) {
                    TextButton(onClick = {
                        context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                    }) { Text(stringResource(R.string.wifi_vpn_open_location_settings)) }
                } else if (error == R.string.wifi_vpn_location_permission) {
                    TextButton(onClick = {
                        val appUri = Uri.fromParts("package", context.packageName, null)
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appUri))
                    }) { Text(stringResource(R.string.wifi_vpn_open_app_permissions)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = ::save) { Text(stringResource(R.string.save)) } },
        dismissButton = {
            TextButton(onClick = { editing = false }) { Text(stringResource(R.string.cancel)) }
        }
    )
}
