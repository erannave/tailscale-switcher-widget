package com.erannave.tailscaleswitcher

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.text.TextUtils

data class AccountSlot(
    val slot: Int,
    val label: String,
    val matchText: String,
)

object SwitcherPrefs {
    private const val PREFS_NAME = "tailscale_switcher_prefs"

    private const val KEY_LABEL_1 = "account_1_label"
    private const val KEY_MATCH_1 = "account_1_match"
    private const val KEY_LABEL_2 = "account_2_label"
    private const val KEY_MATCH_2 = "account_2_match"
    private const val KEY_ACTIVE_SLOT = "active_slot"
    private const val KEY_VPN_ON = "vpn_on"

    const val DEFAULT_LABEL_1 = "Personal"
    const val DEFAULT_LABEL_2 = "Work"
    const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveAccounts(
        context: Context,
        label1: String,
        match1: String,
        label2: String,
        match2: String,
    ) {
        prefs(context).edit()
            .putString(KEY_LABEL_1, label1.trim().ifEmpty { DEFAULT_LABEL_1 })
            .putString(KEY_MATCH_1, match1.trim())
            .putString(KEY_LABEL_2, label2.trim().ifEmpty { DEFAULT_LABEL_2 })
            .putString(KEY_MATCH_2, match2.trim())
            .apply()
    }

    fun getSlot(context: Context, slot: Int): AccountSlot {
        val p = prefs(context)
        return if (slot == 2) {
            AccountSlot(
                slot = 2,
                label = p.getString(KEY_LABEL_2, DEFAULT_LABEL_2)?.ifBlank { DEFAULT_LABEL_2 }
                    ?: DEFAULT_LABEL_2,
                matchText = p.getString(KEY_MATCH_2, "")?.trim().orEmpty(),
            )
        } else {
            AccountSlot(
                slot = 1,
                label = p.getString(KEY_LABEL_1, DEFAULT_LABEL_1)?.ifBlank { DEFAULT_LABEL_1 }
                    ?: DEFAULT_LABEL_1,
                matchText = p.getString(KEY_MATCH_1, "")?.trim().orEmpty(),
            )
        }
    }

    fun getActiveSlot(context: Context): Int {
        val slot = prefs(context).getInt(KEY_ACTIVE_SLOT, 1)
        return if (slot == 2) 2 else 1
    }

    fun setActiveSlot(context: Context, slot: Int) {
        val normalized = if (slot == 2) 2 else 1
        prefs(context).edit().putInt(KEY_ACTIVE_SLOT, normalized).apply()
    }

    fun isVpnOn(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_VPN_ON, true)
    }

    fun setVpnOn(context: Context, isOn: Boolean) {
        prefs(context).edit().putBoolean(KEY_VPN_ON, isOn).apply()
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(context, TailscaleAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val componentName = ComponentName.unflattenFromString(splitter.next())
            if (componentName == expected) {
                return true
            }
        }
        return false
    }
}
