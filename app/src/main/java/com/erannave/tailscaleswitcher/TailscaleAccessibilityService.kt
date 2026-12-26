package com.erannave.tailscaleswitcher

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference

class TailscaleAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    private val timeoutRunnable = Runnable {
        if (SwitchState.isActive()) {
            cancelScheduledWork()
            SwitchState.clear()
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!SwitchState.isActive()) return
            if (SwitchState.isExpired()) {
                cancelScheduledWork()
                SwitchState.clear()
                return
            }
            if (SwitchState.phase == SwitchState.Phase.NAVIGATING) {
                attemptNavigationStep()
                if (SwitchState.phase == SwitchState.Phase.NAVIGATING) {
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
        }
    }

    private val goHomeRunnable = Runnable {
        if (SwitchState.phase == SwitchState.Phase.RETURNING_HOME) {
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
        cancelScheduledWork()
        SwitchState.clear()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        if (SwitchState.isActive()) {
            scheduleWatchdogAndPolling()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!SwitchState.isActive()) return

        if (SwitchState.isExpired()) {
            cancelScheduledWork()
            SwitchState.clear()
            return
        }

        val eventPkg = event.packageName?.toString()
        if (eventPkg != null && eventPkg != SwitcherPrefs.TAILSCALE_PACKAGE) return

        if (SwitchState.phase == SwitchState.Phase.NAVIGATING) {
            attemptNavigationStep()
        }
    }

    override fun onInterrupt() {
        cancelScheduledWork()
        SwitchState.clear()
    }

    override fun onDestroy() {
        cancelScheduledWork()
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        super.onDestroy()
    }

    private fun onSwitchRequested() {
        cancelScheduledWork()
        scheduleWatchdogAndPolling()
    }

    private fun scheduleWatchdogAndPolling() {
        val remainingMs = (SwitchState.deadlineElapsedMs - SystemClock.elapsedRealtime())
            .coerceAtLeast(100L)
        handler.postDelayed(timeoutRunnable, remainingMs)
        handler.postDelayed(pollRunnable, INITIAL_DELAY_MS)
    }

    private fun cancelScheduledWork() {
        handler.removeCallbacks(timeoutRunnable)
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(goHomeRunnable)
    }

    private fun attemptNavigationStep() {
        val now = SystemClock.elapsedRealtime()
        if (now - SwitchState.lastActionElapsedMs < ACTION_COOLDOWN_MS) return

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != SwitcherPrefs.TAILSCALE_PACKAGE) return

        val targetMatch = SwitchState.targetMatchText
        if (targetMatch.isBlank()) {
            cancelScheduledWork()
            SwitchState.clear()
            return
        }

        val nodes = collectNodes(root)
        if (nodes.isEmpty()) return

        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels

        when (detectScreen(nodes, screenHeight)) {
            Screen.ACCOUNTS -> handleAccountsScreen(nodes, targetMatch, screenHeight)
            Screen.SETTINGS -> handleSettingsScreen(nodes, screenWidth, screenHeight)
            Screen.MAIN -> handleMainScreen(nodes, screenWidth, screenHeight)
        }
    }

    private enum class Screen {
        MAIN,
        SETTINGS,
        ACCOUNTS,
    }

    private fun detectScreen(nodes: List<AccessibilityNodeInfo>, screenHeight: Int): Screen {
        val topBandBottom = (screenHeight * 0.18f).toInt()
        val hasAccountsHeader = nodes.any { node ->
            equalsIgnoreCase(node.text, "Accounts") && boundsOf(node).top < topBandBottom
        }
        val hasSettingsHeader = nodes.any { node ->
            equalsIgnoreCase(node.text, "Settings") && boundsOf(node).top < topBandBottom
        }
        val hasAccountsFooterItem = nodes.any { node ->
            equalsIgnoreCase(node.text, "Add account") ||
                equalsIgnoreCase(node.text, "Reauthenticate")
        }
        val hasSettingsBodyItem = nodes.any { node ->
            equalsIgnoreCase(node.text, "DNS settings") ||
                equalsIgnoreCase(node.text, "Split tunneling") ||
                equalsIgnoreCase(node.text, "Permissions")
        }

        return when {
            hasAccountsHeader && !hasSettingsBodyItem -> Screen.ACCOUNTS
            hasAccountsFooterItem -> Screen.ACCOUNTS
            hasSettingsHeader || hasSettingsBodyItem -> Screen.SETTINGS
            else -> Screen.MAIN
        }
    }

    private fun handleAccountsScreen(
        nodes: List<AccessibilityNodeInfo>,
        targetMatch: String,
        screenHeight: Int,
    ) {
        val headerBottom = (screenHeight * 0.15f).toInt()
        val matchLower = targetMatch.lowercase()

        // Prefer exact match on text or contentDescription, then fall back to substring match.
        val exactMatch = nodes.firstOrNull { node ->
            val bounds = boundsOf(node)
            bounds.top >= headerBottom &&
                !isReservedAccountAction(node.text) &&
                (equalsIgnoreCase(node.text, targetMatch) ||
                    equalsIgnoreCase(node.contentDescription, targetMatch))
        }

        val partialMatch = exactMatch ?: nodes.firstOrNull { node ->
            val bounds = boundsOf(node)
            bounds.top >= headerBottom &&
                !isReservedAccountAction(node.text) &&
                (node.text?.toString()?.lowercase()?.contains(matchLower) == true ||
                    node.contentDescription?.toString()?.lowercase()?.contains(matchLower) == true)
        }

        val matchedNode = partialMatch ?: return
        val clickable = findClickableAncestorOrSelf(matchedNode)

        // If already active/selected in Tailscale's UserSwitcherView, finish and go home cleanly.
        if (matchedNode.isSelected || clickable?.isSelected == true) {
            completeSwitchAndGoHome()
            return
        }

        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            completeSwitchAndGoHome()
        }
    }

    private fun handleSettingsScreen(
        nodes: List<AccessibilityNodeInfo>,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        val topBandBottom = (screenHeight * 0.14f).toInt()
        val upperBodyBottom = (screenHeight * 0.45f).toInt()

        // 1. Literal "Accounts" row (when logged out or on Tailscale builds that label it explicitly).
        val accountsRow = nodes.firstOrNull { node ->
            equalsIgnoreCase(node.text, "Accounts") ||
                equalsIgnoreCase(node.contentDescription, "Accounts")
        }
        if (accountsRow != null && clickNodeOrAncestor(accountsRow)) {
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
            return
        }

        // 2. Current Play Store Tailscale shows the logged-in account row (email/tailnet) at the top of Settings.
        val slot1Match = SwitcherPrefs.getSlot(this, 1).matchText
        val slot2Match = SwitcherPrefs.getSlot(this, 2).matchText
        val configuredMatches = listOf(slot1Match, slot2Match).filter { it.isNotBlank() }

        val userRowByText = nodes.firstOrNull { node ->
            val bounds = boundsOf(node)
            if (bounds.top < topBandBottom || bounds.top > upperBodyBottom) return@firstOrNull false
            val text = node.text?.toString()?.lowercase().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            configuredMatches.any { match ->
                val m = match.lowercase()
                text.contains(m) || desc.contains(m)
            }
        }
        if (userRowByText != null && clickNodeOrAncestor(userRowByText)) {
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
            return
        }

        // 3. Fallback: first wide clickable row directly below the Settings header.
        val fallbackRow = nodes
            .filter { node ->
                val bounds = boundsOf(node)
                isActionClickable(node) &&
                    bounds.top >= topBandBottom &&
                    bounds.bottom <= upperBodyBottom &&
                    bounds.width() >= (screenWidth * 0.5f).toInt()
            }
            .minByOrNull { boundsOf(it).top }

        if (fallbackRow != null && fallbackRow.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    private fun handleMainScreen(
        nodes: List<AccessibilityNodeInfo>,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        val headerBottom = (screenHeight * 0.25f).toInt()

        // 1. Explicit Settings / Account icon contentDescription or label in the top header.
        val settingsNode = nodes.firstOrNull { node ->
            val bounds = boundsOf(node)
            if (bounds.top > headerBottom) return@firstOrNull false
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            isSettingsLabel(desc) || isSettingsLabel(text)
        }
        if (settingsNode != null && clickNodeOrAncestor(settingsNode)) {
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
            return
        }

        // 2. Fallback for Tailscale's Compose Avatar: when a profile picture loads,
        // AsyncImage has contentDescription = null, leaving an unlabeled clickable node
        // in the top-right corner of the MainView header.
        val rightEdgeMinX = (screenWidth * 0.65f).toInt()
        val avatarNode = nodes
            .filter { node ->
                val bounds = boundsOf(node)
                val className = node.className?.toString().orEmpty()
                val isSwitch = className.contains("Switch", ignoreCase = true) ||
                    className.contains("CompoundButton", ignoreCase = true)
                !isSwitch &&
                    isActionClickable(node) &&
                    bounds.top >= 0 &&
                    bounds.bottom <= headerBottom &&
                    bounds.centerX() >= rightEdgeMinX &&
                    bounds.width() in 1..(screenWidth / 3) &&
                    bounds.height() in 1..(screenHeight / 5)
            }
            .maxByOrNull { boundsOf(it).right }

        if (avatarNode != null && avatarNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    private fun completeSwitchAndGoHome() {
        SwitcherPrefs.setActiveSlot(this, SwitchState.targetSlot)
        TailscaleWidgetProvider.updateAllWidgets(this)
        SwitchState.markReturningHome()
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(goHomeRunnable, HOME_DELAY_MS)
    }

    private fun clickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        val target = findClickableAncestorOrSelf(node) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findClickableAncestorOrSelf(
        startNode: AccessibilityNodeInfo,
        maxDepth: Int = 8,
    ): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = startNode
        var depth = 0
        while (current != null && depth <= maxDepth) {
            if (isActionClickable(current)) {
                return current
            }
            current = current.parent
            depth++
        }
        return null
    }

    private fun isActionClickable(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return true
        return node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
    }

    private fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(64)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty() && result.size < MAX_NODES) {
            val node = stack.removeLast()
            result.add(node)
            val childCount = node.childCount
            for (i in childCount - 1 downTo 0) {
                val child = node.getChild(i) ?: continue
                stack.add(child)
            }
        }
        return result
    }

    private fun boundsOf(node: AccessibilityNodeInfo): Rect {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return rect
    }

    private fun equalsIgnoreCase(value: CharSequence?, target: String): Boolean {
        return value?.toString()?.trim()?.equals(target, ignoreCase = true) == true
    }

    private fun isSettingsLabel(label: String): Boolean {
        if (label.isEmpty()) return false
        return label.equals("Settings", ignoreCase = true) ||
            label.equals("Account", ignoreCase = true) ||
            label.equals("Accounts", ignoreCase = true) ||
            label.equals("Open settings", ignoreCase = true)
    }

    private fun isReservedAccountAction(label: CharSequence?): Boolean {
        val text = label?.toString()?.trim().orEmpty()
        return text.equals("Accounts", ignoreCase = true) ||
            text.equals("Add account", ignoreCase = true) ||
            text.equals("Reauthenticate", ignoreCase = true) ||
            text.equals("Log out", ignoreCase = true) ||
            text.equals("Remove account", ignoreCase = true)
    }

    companion object {
        private const val INITIAL_DELAY_MS = 200L
        private const val POLL_INTERVAL_MS = 250L
        private const val ACTION_COOLDOWN_MS = 350L
        private const val HOME_DELAY_MS = 450L
        private const val MAX_NODES = 300

        @Volatile
        private var instanceRef: WeakReference<TailscaleAccessibilityService>? = null

        fun requestSwitch(context: Context, slot: Int, matchText: String) {
            SwitchState.start(slot, matchText)
            val service = instanceRef?.get()
            if (service != null) {
                service.onSwitchRequested()
            } else {
                // Keep a hard 8-second reset timer even if the service hasn't bound yet.
                Handler(Looper.getMainLooper()).postDelayed({
                    if (SwitchState.isExpired()) {
                        SwitchState.clear()
                    }
                }, SwitchState.TIMEOUT_MS)
            }
        }
    }
}
