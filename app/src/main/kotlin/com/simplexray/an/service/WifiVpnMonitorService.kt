package com.simplexray.an.service

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.simplexray.an.R
import com.simplexray.an.activity.MainActivity
import com.simplexray.an.prefs.Preferences
import com.simplexray.an.prefs.TrustedWifiRule
import com.simplexray.an.prefs.WifiVpnSettings
import java.io.File

class WifiVpnMonitorService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val connectivity by lazy { requireNotNull(getSystemService(ConnectivityManager::class.java)) }
    private val prefs by lazy { Preferences(this) }
    private val networks = mutableMapOf<Network, WifiIdentity?>()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var receiverRegistered = false
    private var rules = emptyList<TrustedWifiRule>()
    private var lastHandledState: Boolean? = null
    private var transition: Transition? = null

    private val reconcile = Runnable { reconcileVpn() }

    private val locationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (canReadWifi(this@WifiVpnMonitorService)) {
                try {
                    unregisterWifiCallback()
                    registerWifiCallback()
                    scheduleReconcile()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Could not refresh Wi-Fi monitoring", e)
                    stopSelf()
                }
            } else {
                handler.removeCallbacks(reconcile)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!WifiVpnSettings.isEnabled(this) || prefs.disableVpn || !canReadWifi(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            if (networkCallback == null) {
                showForegroundNotification()
                registerWifiCallback()
                ContextCompat.registerReceiver(
                    this,
                    locationReceiver,
                    IntentFilter(LocationManager.MODE_CHANGED_ACTION),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not start Wi-Fi monitoring", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val savedRules = WifiVpnSettings.rules(this)
        if (savedRules != rules) {
            rules = savedRules
            lastHandledState = null
        }
        scheduleReconcile()
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        unregisterWifiCallback()
        if (receiverRegistered) unregisterReceiver(locationReceiver)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun showForegroundNotification() {
        val title = getString(R.string.wifi_vpn_monitor_title)
        val notifications = requireNotNull(getSystemService(NotificationManager::class.java))
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, title, NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, NOTIFICATION_ID, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle(title)
            .setContentText(getString(R.string.wifi_vpn_monitor_text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
    }

    private fun registerWifiCallback() {
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            wifiCallbackWithLocation()
        } else {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = addNetwork(network)
                override fun onLost(network: Network) = removeNetwork(network)
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    updateNetwork(network, legacyWifiIdentity())
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        connectivity.registerNetworkCallback(request, callback, handler)
        networkCallback = callback
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun wifiCallbackWithLocation() =
        object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            override fun onAvailable(network: Network) = addNetwork(network)
            override fun onLost(network: Network) = removeNetwork(network)
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                updateNetwork(network, (capabilities.transportInfo as? WifiInfo)?.identity())
            }
        }

    private fun unregisterWifiCallback() {
        networkCallback?.let(connectivity::unregisterNetworkCallback)
        networkCallback = null
        networks.clear()
    }

    private fun addNetwork(network: Network) {
        networks[network] = null
        scheduleReconcile()
    }

    private fun removeNetwork(network: Network) {
        networks.remove(network)
        scheduleReconcile()
    }

    private fun updateNetwork(network: Network, identity: WifiIdentity?) {
        if (networks.put(network, identity) != identity) scheduleReconcile()
    }

    @Suppress("DEPRECATION")
    private fun legacyWifiIdentity(): WifiIdentity? =
        applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.identity()

    private fun WifiInfo.identity(): WifiIdentity? {
        val rawSsid = ssid?.takeUnless { it.isEmpty() || it == WifiManager.UNKNOWN_SSID } ?: return null
        val accessPoint = bssid?.takeUnless { it == "02:00:00:00:00:00" }
        return WifiIdentity(rawSsid.removeSurrounding("\""), accessPoint)
    }

    private fun scheduleReconcile(delay: Long = WIFI_SETTLE_MS) {
        handler.removeCallbacks(reconcile)
        handler.postDelayed(reconcile, delay)
    }

    private fun desiredVpnState(): Boolean? {
        if (rules.isEmpty() || !canReadWifi(this) || prefs.disableVpn) return null
        if (networks.isEmpty()) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return shouldConnect(legacyWifiIdentity())

        val activeNetwork = connectivity.activeNetwork
        if (activeNetwork != null && activeNetwork in networks) return shouldConnect(networks[activeNetwork])

        // The active network can be the VPN. If several Wi-Fi links disagree, wait for a clear result.
        return networks.values.map(::shouldConnect).distinct().singleOrNull()
    }

    private fun shouldConnect(identity: WifiIdentity?): Boolean? {
        if (identity == null) return null
        if (rules.any { it.matches(identity.ssid, identity.bssid) }) return false
        if (identity.bssid == null && rules.any { it.ssid == identity.ssid && it.bssid != null }) return null
        return true
    }

    private fun reconcileVpn() {
        if (!WifiVpnSettings.isEnabled(this)) return
        val desired = desiredVpnState() ?: return
        val running = isVpnRunning()
        val now = SystemClock.elapsedRealtime()
        val pending = transition
        var retryingTransition = false
        if (pending != null) {
            val elapsed = now - pending.requestedAt
            val reachedTarget = running == pending.connect
            if ((!reachedTarget && elapsed < TRANSITION_TIMEOUT_MS) ||
                (pending.connect && elapsed < START_SETTLE_MS)) {
                scheduleReconcile(TRANSITION_CHECK_MS)
                return
            }
            transition = null
            if (!pending.connect && !running && desired) {
                // stopSelf() unregisters the service before its native process finishes tearing down.
                scheduleReconcile(TRANSITION_CHECK_MS)
                return
            }
            retryingTransition = pending.connect == desired && running != desired && !pending.retry
        }
        if (desired == lastHandledState && !retryingTransition) return
        if (running == desired) {
            lastHandledState = desired
            return
        }
        val action = if (desired) TProxyService.ACTION_CONNECT_FROM_WIFI else TProxyService.ACTION_DISCONNECT_FROM_WIFI
        val command = Intent(this, TProxyService::class.java).setAction(action)
        try {
            if (desired && (prefs.selectedConfigPath?.let { File(it).isFile } != true || VpnService.prepare(this) != null)) {
                Log.w(TAG, "Cannot connect: VPN permission or the selected configuration is missing")
                return
            }
            if (desired) ContextCompat.startForegroundService(this, command) else startService(command)
            lastHandledState = desired
            transition = Transition(desired, now, retryingTransition)
            scheduleReconcile(TRANSITION_CHECK_MS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not change VPN state", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun isVpnRunning(): Boolean = getSystemService(ActivityManager::class.java)
        ?.getRunningServices(Int.MAX_VALUE)?.any { it.service.className == TProxyService::class.java.name } == true

    private data class WifiIdentity(val ssid: String, val bssid: String?)
    private data class Transition(val connect: Boolean, val requestedAt: Long, val retry: Boolean)

    companion object {
        private const val TAG = "WifiVpnMonitor"
        private const val CHANNEL_ID = "wifi_vpn_monitor"
        private const val NOTIFICATION_ID = 2
        private const val WIFI_SETTLE_MS = 2_000L
        private const val TRANSITION_CHECK_MS = 400L
        private const val START_SETTLE_MS = 1_000L
        private const val TRANSITION_TIMEOUT_MS = 5_000L

        fun sync(context: Context): Boolean {
            val service = Intent(context, WifiVpnMonitorService::class.java)
            if (!WifiVpnSettings.isEnabled(context) || Preferences(context).disableVpn) {
                context.stopService(service)
                return true
            }
            if (!canReadWifi(context)) {
                context.stopService(service)
                return false
            }
            return try {
                // UI callers start the monitor while visible. It promotes itself after rechecking permissions.
                context.startService(service) != null
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not request Wi-Fi monitor start", e)
                false
            }
        }

        private fun canReadWifi(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED &&
                context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true
    }
}
