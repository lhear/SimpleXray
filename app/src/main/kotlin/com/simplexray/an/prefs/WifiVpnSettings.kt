package com.simplexray.an.prefs

import android.content.Context

object WifiVpnSettings {
    fun isEnabled(context: Context): Boolean = Preferences(context).wifiVpnPolicy.startsWith("1\n")

    fun rulesText(context: Context): String =
        Preferences(context).wifiVpnPolicy.substringAfter('\n', "")

    fun rules(context: Context): List<TrustedWifiRule> = parseRules(rulesText(context))

    fun parseRules(text: String): List<TrustedWifiRule> = TrustedWifiRule.parseList(text)

    fun save(context: Context, enabled: Boolean, rulesText: String) {
        val rules = parseRules(rulesText)
        require(!enabled || rules.isNotEmpty())
        // Keep the switch and rules in one provider write, visible to the VPN process together.
        val marker = if (enabled) "1" else "0"
        Preferences(context).wifiVpnPolicy = "$marker\n${rulesText.trim()}"
    }
}
