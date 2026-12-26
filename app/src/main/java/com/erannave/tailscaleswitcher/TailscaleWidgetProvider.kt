package com.erannave.tailscaleswitcher

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.content.ContextCompat

class TailscaleWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        for (appWidgetId in appWidgetIds) {
            appWidgetManager.updateAppWidget(appWidgetId, buildRemoteViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_SWITCH_ACCOUNT -> {
                val slot = intent.getIntExtra(EXTRA_SLOT, 1).let { if (it == 2) 2 else 1 }
                handleSwitchTap(context, slot)
            }
            ACTION_TURN_OFF -> handleTurnOffTap(context)
        }
    }

    private fun handleTurnOffTap(context: Context) {
        if (!TailscaleVpnController.isTailscaleInstalled(context)) {
            Toast.makeText(
                context,
                context.getString(R.string.tailscale_not_installed),
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        // Stop any in-progress accessibility switch and disconnect silently in the background.
        SwitchState.clear()
        TailscaleVpnController.disconnect(context)
        SwitcherPrefs.setVpnOn(context, false)
        updateAllWidgets(context)
        Toast.makeText(
            context,
            context.getString(R.string.tailscale_turned_off),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun handleSwitchTap(context: Context, slot: Int) {
        val account = SwitcherPrefs.getSlot(context, slot)
        if (account.matchText.isBlank()) {
            Toast.makeText(
                context,
                context.getString(R.string.configure_account_first, account.label),
                Toast.LENGTH_LONG,
            ).show()
            val configIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(configIntent)
            return
        }

        if (!TailscaleVpnController.isTailscaleInstalled(context)) {
            Toast.makeText(
                context,
                context.getString(R.string.tailscale_not_installed),
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        // Fast silent path: if Tailscale is currently OFF and the user taps the last-active
        // account pill, reconnect directly in the background without opening any UI.
        val wasVpnOn = SwitcherPrefs.isVpnOn(context)
        val currentSlot = SwitcherPrefs.getActiveSlot(context)
        if (!wasVpnOn && slot == currentSlot) {
            TailscaleVpnController.connect(context)
            SwitcherPrefs.setVpnOn(context, true)
            updateAllWidgets(context)
            Toast.makeText(
                context,
                context.getString(R.string.turning_on, account.label),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        if (!SwitcherPrefs.isAccessibilityServiceEnabled(context)) {
            Toast.makeText(
                context,
                context.getString(R.string.enable_accessibility_first),
                Toast.LENGTH_LONG,
            ).show()
            val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return
        }

        val launchIntent = buildTailscaleLaunchIntent(context) ?: return

        // Start switch state machine & 8-second fail-safe timer before bringing Tailscale to front.
        TailscaleAccessibilityService.requestSwitch(context, slot, account.matchText)

        launchIntent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        context.startActivity(launchIntent)
        Toast.makeText(
            context,
            context.getString(R.string.switching_to, account.label),
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun buildTailscaleLaunchIntent(context: Context): Intent? {
        val pm = context.packageManager
        // Jump directly to Tailscale's Settings screen via its official deep link to skip 1 screen hop.
        val settingsDeepLink = Intent(Intent.ACTION_VIEW, Uri.parse("tailscale://navigate/settings")).apply {
            setPackage(SwitcherPrefs.TAILSCALE_PACKAGE)
        }
        if (settingsDeepLink.resolveActivity(pm) != null) {
            return settingsDeepLink
        }
        return pm.getLaunchIntentForPackage(SwitcherPrefs.TAILSCALE_PACKAGE)
    }

    companion object {
        const val ACTION_SWITCH_ACCOUNT = "com.erannave.tailscaleswitcher.ACTION_SWITCH_ACCOUNT"
        const val ACTION_TURN_OFF = "com.erannave.tailscaleswitcher.ACTION_TURN_OFF"
        const val EXTRA_SLOT = "extra_slot"
        private const val REQUEST_CODE_OFF = 99

        fun updateAllWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, TailscaleWidgetProvider::class.java),
            )
            if (ids.isEmpty()) return
            val views = buildRemoteViews(context)
            for (id in ids) {
                manager.updateAppWidget(id, views)
            }
        }

        private fun buildRemoteViews(context: Context): RemoteViews {
            val slot1 = SwitcherPrefs.getSlot(context, 1)
            val slot2 = SwitcherPrefs.getSlot(context, 2)
            val activeSlot = SwitcherPrefs.getActiveSlot(context)
            val isVpnOn = SwitcherPrefs.isVpnOn(context)

            val activeTextColor = ContextCompat.getColor(context, R.color.widget_text_active)
            val inactiveTextColor = ContextCompat.getColor(context, R.color.widget_text_inactive)
            val offIconActive = ContextCompat.getColor(context, R.color.widget_off_icon_active)
            val offIconInactive = ContextCompat.getColor(context, R.color.widget_off_icon_inactive)

            return RemoteViews(context.packageName, R.layout.widget_tailscale_switcher).apply {
                setTextViewText(R.id.pillAccount1, slot1.label)
                setTextViewText(R.id.pillAccount2, slot2.label)

                val slot1Active = isVpnOn && activeSlot == 1
                setInt(
                    R.id.pillAccount1,
                    "setBackgroundResource",
                    if (slot1Active) R.drawable.widget_pill_active else R.drawable.widget_pill_inactive,
                )
                setTextColor(
                    R.id.pillAccount1,
                    if (slot1Active) activeTextColor else inactiveTextColor,
                )

                val slot2Active = isVpnOn && activeSlot == 2
                setInt(
                    R.id.pillAccount2,
                    "setBackgroundResource",
                    if (slot2Active) R.drawable.widget_pill_active else R.drawable.widget_pill_inactive,
                )
                setTextColor(
                    R.id.pillAccount2,
                    if (slot2Active) activeTextColor else inactiveTextColor,
                )

                val offActive = !isVpnOn
                setInt(
                    R.id.btnPowerOff,
                    "setBackgroundResource",
                    if (offActive) R.drawable.widget_pill_off_active else R.drawable.widget_pill_off_inactive,
                )
                setInt(
                    R.id.btnPowerOff,
                    "setColorFilter",
                    if (offActive) offIconActive else offIconInactive,
                )

                setOnClickPendingIntent(R.id.pillAccount1, buildSwitchPendingIntent(context, 1))
                setOnClickPendingIntent(R.id.pillAccount2, buildSwitchPendingIntent(context, 2))
                setOnClickPendingIntent(R.id.btnPowerOff, buildTurnOffPendingIntent(context))
            }
        }

        private fun buildSwitchPendingIntent(context: Context, slot: Int): PendingIntent {
            val intent = Intent(context, TailscaleWidgetProvider::class.java).apply {
                action = ACTION_SWITCH_ACCOUNT
                putExtra(EXTRA_SLOT, slot)
            }
            return PendingIntent.getBroadcast(
                context,
                slot,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildTurnOffPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, TailscaleWidgetProvider::class.java).apply {
                action = ACTION_TURN_OFF
            }
            return PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_OFF,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
