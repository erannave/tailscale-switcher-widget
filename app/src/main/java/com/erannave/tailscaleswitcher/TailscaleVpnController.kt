package com.erannave.tailscaleswitcher

import android.content.ComponentName
import android.content.Context
import android.content.Intent

object TailscaleVpnController {
    private const val ACTION_CONNECT_VPN = "com.tailscale.ipn.CONNECT_VPN"
    private const val ACTION_DISCONNECT_VPN = "com.tailscale.ipn.DISCONNECT_VPN"
    private const val IPN_RECEIVER_CLASS = "com.tailscale.ipn.IPNReceiver"

    fun connect(context: Context): Boolean = sendVpnAction(context, ACTION_CONNECT_VPN)

    fun disconnect(context: Context): Boolean = sendVpnAction(context, ACTION_DISCONNECT_VPN)

    fun isTailscaleInstalled(context: Context): Boolean {
        return context.packageManager.getLaunchIntentForPackage(SwitcherPrefs.TAILSCALE_PACKAGE) != null
    }

    private fun sendVpnAction(context: Context, action: String): Boolean {
        if (!isTailscaleInstalled(context)) return false

        // Prefer Tailscale's transparent Theme.NoDisplay AutomationActivity (wakes stopped app on Android 12+).
        val activityIntent = Intent(action).apply {
            setPackage(SwitcherPrefs.TAILSCALE_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (activityIntent.resolveActivity(context.packageManager) != null) {
            return try {
                context.startActivity(activityIntent)
                true
            } catch (_: Exception) {
                sendReceiverBroadcast(context, action)
            }
        }

        // Fallback for older Play Store Tailscale builds that only expose IPNReceiver.
        return sendReceiverBroadcast(context, action)
    }

    private fun sendReceiverBroadcast(context: Context, action: String): Boolean {
        return try {
            val broadcastIntent = Intent(action).apply {
                component = ComponentName(SwitcherPrefs.TAILSCALE_PACKAGE, IPN_RECEIVER_CLASS)
            }
            context.sendBroadcast(broadcastIntent)
            true
        } catch (_: Exception) {
            false
        }
    }
}
