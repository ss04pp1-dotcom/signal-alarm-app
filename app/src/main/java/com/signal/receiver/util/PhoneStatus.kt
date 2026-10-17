package com.signal.receiver.util

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build

/**
 * v1.9.0 — quick phone-status snapshot (battery + network) merged into the
 * device doc with EVERY heartbeat (~15 min), so the owner's phone sees the
 * protected phone's charge level and connectivity from a distance:
 *
 *   batt = 78          battery percent (Int)
 *   chg  = true        plugged in / charging (Boolean)
 *   net  = wifi|mobile|none
 *   wifi = "HomeNet"   current WiFi SSID ("" when not readable — reading it
 *                      needs Location permission + location services ON,
 *                      both already part of the kid-phone setup)
 *
 * All readers are wrapped: a ROM that hides the SSID (or location services
 * off) simply yields "" — status reporting never crashes the heartbeat.
 */
object PhoneStatus {

    data class Snapshot(
        val batteryPct: Int,
        val charging: Boolean,
        val net: String,          // wifi | mobile | none
        val wifiSsid: String,     // "" when unknown
    )

    fun read(context: Context): Snapshot {
        val (pct, charging) = readBattery(context)
        val (net, ssid) = readNetwork(context)
        return Snapshot(pct, charging, net, ssid)
    }

    // ------------------------------------------------------------- battery

    private fun readBattery(context: Context): Pair<Int, Boolean> = runCatching {
        // Sticky ACTION_BATTERY_CHANGED intent — the zero-cost standard way
        // (no BatteryManager polling, no registration). registerReceiver
        // takes an IntentFilter, not the Intent itself.
        val filter = android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val intent: Intent? = context.registerReceiver(null, filter)
        val level = intent?.getIntExtra("level", -1) ?: -1
        val scale = intent?.getIntExtra("scale", 100) ?: 100
        val status = intent?.getIntExtra("status", -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else -1
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL
        pct to charging
    }.getOrDefault(-1 to false)

    // ------------------------------------------------------------- network

    private fun readNetwork(context: Context): Pair<String, String> = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return "none" to ""
        val caps: NetworkCapabilities? =
            cm.getNetworkCapabilities(cm.activeNetwork)
        return when {
            caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ->
                "none" to ""
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                "wifi" to readWifiSsid(context, cm, caps)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                "mobile" to ""
            else -> "none" to ""
        }
    }.getOrDefault("none" to "")

    /**
     * WiFi name. On API 29+ this needs Location permission AND location
     * services ON — both are part of the kid-phone setup ("Allow all the
     * time"). Any failure returns "" (never throws into the heartbeat).
     */
    private fun readWifiSsid(
        context: Context,
        cm: ConnectivityManager,
        caps: NetworkCapabilities,
    ): String = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val info = caps.transportInfo as? WifiInfo ?: return ""
            sanitizeSsid(info.ssid)
        } else {
            @Suppress("DEPRECATION")
            val wm = context.getSystemService(Context.WIFI_SERVICE)
                as? android.net.wifi.WifiManager ?: return ""
            @Suppress("DEPRECATION")
            sanitizeSsid(wm.connectionInfo.ssid)
        }
    }.getOrDefault("")

    private fun sanitizeSsid(ssid: String?): String {
        val s = ssid?.trim() ?: return ""
        if (s.isBlank() || s == "<unknown ssid>") return ""
        // Routers broadcast quoted SSIDs here; strip the quotes for display.
        return s.removePrefix("\"").removeSuffix("\"")
    }
}
