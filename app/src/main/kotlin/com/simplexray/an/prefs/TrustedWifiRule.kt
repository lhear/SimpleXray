package com.simplexray.an.prefs

data class TrustedWifiRule(val ssid: String, val bssid: String? = null) {
    fun matches(ssid: String, bssid: String?): Boolean =
        this.ssid == ssid && (this.bssid == null || this.bssid.equals(bssid, ignoreCase = true))

    companion object {
        private const val BSSID_SEPARATOR = " | "
        private val BSSID_PATTERN = Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")

        fun parseList(text: String): List<TrustedWifiRule> = text.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { line ->
                if (BSSID_SEPARATOR in line) {
                    val ssid = line.substringBeforeLast(BSSID_SEPARATOR).trim()
                    val bssid = line.substringAfterLast(BSSID_SEPARATOR).trim()
                    require(ssid.isNotEmpty() && BSSID_PATTERN.matches(bssid))
                    TrustedWifiRule(ssid, bssid.lowercase())
                } else {
                    TrustedWifiRule(line)
                }
            }
            .distinct()
            .toList()
    }
}
