package com.erannave.tailscaleswitcher

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference

class TailscaleAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    private val timeoutRunnable = Runnable {
        if (SwitchState.isActive()) {
            Log.d(TAG, "Fail-safe 8s timeout reached; resetting state")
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
            TailscaleVpnController.connect(this)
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

        val screen = detectScreen(nodes, screenHeight)
        Log.d(TAG, "Screen=$screen, nodes=${nodes.size}, target='$targetMatch'")

        when (screen) {
            Screen.ACCOUNTS -> handleAccountsScreen(nodes, targetMatch, screenHeight)
            Screen.SETTINGS -> handleSettingsScreen(nodes, screenWidth, screenHeight)
            Screen.SUB_SETTINGS -> {
                // If Tailscale opened on a sub-page like "DNS settings", step back to Settings.
                if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                    SwitchState.lastActionElapsedMs = now
                }
            }
            Screen.MAIN -> handleMainScreen(nodes, screenWidth, screenHeight)
        }
    }

    private var lastPassiveSyncElapsedMs: Long = 0L

    private fun maybeSyncActiveAccountPassively() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPassiveSyncElapsedMs < PASSIVE_SYNC_COOLDOWN_MS) return
        lastPassiveSyncElapsedMs = now

        val slot1Match = SwitcherPrefs.getSlot(this, 1).matchText.lowercase()
        val slot2Match = SwitcherPrefs.getSlot(this, 2).matchText.lowercase()
        if (slot1Match.isBlank() && slot2Match.isBlank()) return

        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != SwitcherPrefs.TAILSCALE_PACKAGE) return

        val nodes = collectNodes(root)
        if (nodes.isEmpty()) return

        val screenHeight = resources.displayMetrics.heightPixels
        val screen = detectScreen(nodes, screenHeight)
        var changed = false

        val detectedSlot = when (screen) {
            Screen.ACCOUNTS -> detectSelectedAccountSlot(nodes, screenHeight, slot1Match, slot2Match)
            Screen.SETTINGS -> detectSettingsAccountSlot(nodes, screenHeight, slot1Match, slot2Match)
            Screen.MAIN -> detectMainHeaderAccountSlot(nodes, screenHeight, slot1Match, slot2Match)
            Screen.SUB_SETTINGS -> null
        }

        if (detectedSlot != null && detectedSlot != SwitcherPrefs.getActiveSlot(this)) {
            Log.d(TAG, "Passive sync updated active slot to $detectedSlot")
            SwitcherPrefs.setActiveSlot(this, detectedSlot)
            changed = true
        }

        if (screen == Screen.MAIN) {
            val detectedVpnOn = detectMainHeaderVpnState(nodes, screenHeight)
            if (detectedVpnOn != null && detectedVpnOn != SwitcherPrefs.isVpnOn(this)) {
                Log.d(TAG, "Passive sync updated VPN state to $detectedVpnOn")
                SwitcherPrefs.setVpnOn(this, detectedVpnOn)
                changed = true
            }
        }

        if (changed) {
            TailscaleWidgetProvider.updateAllWidgets(this)
        }
    }

    private fun detectMainHeaderVpnState(
        nodes: List<AccessibilityNodeInfo>,
        screenHeight: Int,
    ): Boolean? {
        val headerBottom = (screenHeight * 0.25f).toInt()
        val switchNode = nodes.firstOrNull { node ->
            val bounds = boundsOf(node)
            val className = node.className?.toString().orEmpty()
            bounds.top in 0..headerBottom &&
                node.isCheckable &&
                (className.contains("Switch", ignoreCase = true) ||
                    className.contains("CompoundButton", ignoreCase = true))
        }
        return switchNode?.isChecked
    }

    private fun detectSelectedAccountSlot(
        nodes: List<AccessibilityNodeInfo>,
        screenHeight: Int,
        slot1Match: String,
        slot2Match: String,
    ): Int? {
        val topHeaderLimit = (screenHeight * 0.18f).toInt()
        val headerNode = nodes.firstOrNull { node ->
            equalsIgnoreCase(node.text, "Accounts") && boundsOf(node).top < topHeaderLimit
        }
        val minRowCenterY = headerNode?.let { boundsOf(it).bottom }
            ?: (screenHeight * 0.08f).toInt()

        val selectedNodes = nodes.filter { node ->
            boundsOf(node).centerY() > minRowCenterY &&
                !isReservedAccountAction(node.text) &&
                hasSelectedAncestorOrSelf(node)
        }
        return matchUniqueSlot(selectedNodes, slot1Match, slot2Match)
    }

    private fun detectSettingsAccountSlot(
        nodes: List<AccessibilityNodeInfo>,
        screenHeight: Int,
        slot1Match: String,
        slot2Match: String,
    ): Int? {
        val topHeaderLimit = (screenHeight * 0.18f).toInt()
        val settingsHeader = nodes.firstOrNull { node ->
            equalsIgnoreCase(node.text, "Settings") && boundsOf(node).top < topHeaderLimit
        }
        val headerBottom = settingsHeader?.let { boundsOf(it).bottom }
            ?: (screenHeight * 0.08f).toInt()
        val firstNonAccountSectionTop = nodes
            .filter { boundsOf(it).centerY() > headerBottom && isNonAccountSettingsTitle(it.text) }
            .minOfOrNull { boundsOf(it).top }
            ?: (screenHeight * 0.45f).toInt()

        val userRowNodes = nodes.filter { node ->
            val bounds = boundsOf(node)
            bounds.centerY() > headerBottom && bounds.top < firstNonAccountSectionTop
        }
        return matchUniqueSlot(userRowNodes, slot1Match, slot2Match)
    }

    private fun detectMainHeaderAccountSlot(
        nodes: List<AccessibilityNodeInfo>,
        screenHeight: Int,
        slot1Match: String,
        slot2Match: String,
    ): Int? {
        val headerBottom = (screenHeight * 0.25f).toInt()
        val headerNodes = nodes.filter { boundsOf(it).top in 0..headerBottom }
        return matchUniqueSlot(headerNodes, slot1Match, slot2Match)
    }

    private fun matchUniqueSlot(
        nodes: List<AccessibilityNodeInfo>,
        slot1Match: String,
        slot2Match: String,
    ): Int? {
        val matches1 = slot1Match.isNotBlank() && nodes.any { nodeMatches(it, slot1Match) }
        val matches2 = slot2Match.isNotBlank() && nodes.any { nodeMatches(it, slot2Match) }
        return when {
            matches1 && !matches2 -> 1
            matches2 && !matches1 -> 2
            else -> null
        }
    }

    private fun nodeMatches(node: AccessibilityNodeInfo, queryLower: String): Boolean {
        val text = node.text?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        return text.contains(queryLower) || desc.contains(queryLower)
    }

    private enum class Screen {
        MAIN,
        SETTINGS,
        ACCOUNTS,
        SUB_SETTINGS,
    }

    private fun detectScreen(nodes: List<AccessibilityNodeInfo>, screenHeight: Int): Screen {
        val topHeaderLimit = (screenHeight * 0.18f).toInt()
        val headerTexts = nodes
            .filter { boundsOf(it).top in 0 until topHeaderLimit }
            .mapNotNull { it.text?.toString()?.trim()?.lowercase() }
            .filter { it.isNotEmpty() }

        val hasAccountsHeader = headerTexts.any { it == "accounts" }
        val hasSettingsHeader = headerTexts.any { it == "settings" }
        val hasSubSettingsHeader = headerTexts.any { it in SUB_SETTINGS_TITLES }
        val hasAccountsFooterItem = nodes.any { node ->
            equalsIgnoreCase(node.text, "Add account") ||
                equalsIgnoreCase(node.text, "Reauthenticate")
        }

        return when {
            hasAccountsHeader || hasAccountsFooterItem -> Screen.ACCOUNTS
            hasSubSettingsHeader -> Screen.SUB_SETTINGS
            hasSettingsHeader -> Screen.SETTINGS
            else -> Screen.MAIN
        }
    }

    private fun handleAccountsScreen(
        nodes: List<AccessibilityNodeInfo>,
        targetMatch: String,
        screenHeight: Int,
    ) {
        val topHeaderLimit = (screenHeight * 0.18f).toInt()
        val headerNode = nodes.firstOrNull { node ->
            equalsIgnoreCase(node.text, "Accounts") && boundsOf(node).top < topHeaderLimit
        }
        // Use the actual header bottom so the very first account row is never skipped.
        val minRowCenterY = headerNode?.let { boundsOf(it).bottom }
            ?: (screenHeight * 0.08f).toInt()

        val matchLower = targetMatch.lowercase()

        val candidateNodes = nodes.filter { node ->
            val bounds = boundsOf(node)
            bounds.centerY() > minRowCenterY && !isReservedAccountAction(node.text)
        }

        // Prefer exact match on text or contentDescription, then fall back to substring match.
        val matchedNode = candidateNodes.firstOrNull { node ->
            equalsIgnoreCase(node.text, targetMatch) ||
                equalsIgnoreCase(node.contentDescription, targetMatch)
        } ?: candidateNodes.firstOrNull { node ->
            node.text?.toString()?.lowercase()?.contains(matchLower) == true ||
                node.contentDescription?.toString()?.lowercase()?.contains(matchLower) == true
        } ?: return

        // In Tailscale's UserSwitcherView, the current user sets semantics { selected = true }
        // on the row container with no onClick handler.
        if (hasSelectedAncestorOrSelf(matchedNode)) {
            Log.d(TAG, "Target account already selected; returning home")
            completeSwitchAndGoHome()
            return
        }

        val clickable = findClickableAncestorOrSelf(matchedNode)
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.d(TAG, "Clicked target account row")
            completeSwitchAndGoHome()
        }
    }

    private fun handleSettingsScreen(
        nodes: List<AccessibilityNodeInfo>,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        val topHeaderLimit = (screenHeight * 0.18f).toInt()
        val settingsHeader = nodes.firstOrNull { node ->
            equalsIgnoreCase(node.text, "Settings") && boundsOf(node).top < topHeaderLimit
        }

        // Measure the real top bar bottom dynamically instead of guessing a screen percentage.
        val headerBottom = settingsHeader?.let { boundsOf(it).bottom }
            ?: (screenHeight * 0.08f).toInt()

        // Find the top of "DNS settings" (or "Split tunneling") so we never click it or below it.
        val firstNonAccountSectionTop = nodes
            .filter { node ->
                val bounds = boundsOf(node)
                bounds.centerY() > headerBottom && isNonAccountSettingsTitle(node.text)
            }
            .minOfOrNull { boundsOf(it).top }
            ?: (screenHeight * 0.45f).toInt()

        // 1. Literal "Accounts" row (when logged out or on Tailscale builds that label it explicitly).
        val accountsRow = nodes.firstOrNull { node ->
            boundsOf(node).centerY() > headerBottom &&
                (equalsIgnoreCase(node.text, "Accounts") ||
                    equalsIgnoreCase(node.contentDescription, "Accounts"))
        }
        if (accountsRow != null && clickNodeOrAncestor(accountsRow)) {
            Log.d(TAG, "Clicked literal Accounts row")
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
            return
        }

        // 2. Current Play Store Tailscale shows the logged-in UserView row directly under Settings.
        val configuredMatches = listOf(
            SwitcherPrefs.getSlot(this, 1).matchText,
            SwitcherPrefs.getSlot(this, 2).matchText,
        ).filter { it.isNotBlank() }

        val userRowByText = nodes.firstOrNull { node ->
            val bounds = boundsOf(node)
            if (bounds.centerY() <= headerBottom || bounds.top >= firstNonAccountSectionTop) {
                return@firstOrNull false
            }
            val text = node.text?.toString()?.lowercase().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            configuredMatches.any { match ->
                val m = match.lowercase()
                text.contains(m) || desc.contains(m)
            }
        }
        if (userRowByText != null && clickNodeOrAncestor(userRowByText)) {
            Log.d(TAG, "Clicked UserView row matched by configured account text")
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
            return
        }

        // 3. Fallback: first wide clickable row strictly between the Settings header
        // and "DNS settings" / other non-account rows.
        val fallbackRow = nodes
            .filter { node ->
                val bounds = boundsOf(node)
                val className = node.className?.toString().orEmpty()
                val isSwitch = className.contains("Switch", ignoreCase = true) ||
                    className.contains("CompoundButton", ignoreCase = true)
                !isSwitch &&
                    isActionClickable(node) &&
                    bounds.top >= headerBottom - 16 &&
                    bounds.centerY() > headerBottom &&
                    bounds.bottom <= firstNonAccountSectionTop + 12 &&
                    bounds.width() >= (screenWidth * 0.5f).toInt() &&
                    !subtreeContainsNonAccountSettingsRow(node)
            }
            .minByOrNull { boundsOf(it).top }

        if (fallbackRow != null && fallbackRow.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.d(TAG, "Clicked fallback UserView row in Settings")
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
            Log.d(TAG, "Clicked Settings icon by label")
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
            Log.d(TAG, "Clicked top-right Avatar fallback")
            SwitchState.lastActionElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    private fun completeSwitchAndGoHome() {
        SwitcherPrefs.setActiveSlot(this, SwitchState.targetSlot)
        SwitcherPrefs.setVpnOn(this, true)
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

    private fun hasSelectedAncestorOrSelf(
        startNode: AccessibilityNodeInfo,
        maxDepth: Int = 8,
    ): Boolean {
        var current: AccessibilityNodeInfo? = startNode
        var depth = 0
        while (current != null && depth <= maxDepth) {
            if (current.isSelected) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    private fun isActionClickable(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return true
        return node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
    }

    private fun subtreeContainsNonAccountSettingsRow(root: AccessibilityNodeInfo): Boolean {
        val subtree = collectNodes(root, maxNodes = 20)
        return subtree.any { node ->
            val t = node.text?.toString()?.trim()?.lowercase().orEmpty()
            t in NON_ACCOUNT_SETTINGS_KEYWORDS ||
                NON_ACCOUNT_SETTINGS_KEYWORDS.any { keyword -> t.contains(keyword) }
        }
    }

    private fun collectNodes(
        root: AccessibilityNodeInfo,
        maxNodes: Int = MAX_NODES,
    ): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(64)
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty() && result.size < maxNodes) {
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

    private fun isNonAccountSettingsTitle(label: CharSequence?): Boolean {
        val t = label?.toString()?.trim()?.lowercase().orEmpty()
        if (t.isEmpty()) return false
        return NON_ACCOUNT_SETTINGS_KEYWORDS.any { keyword -> t.contains(keyword) }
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
        private const val TAG = "TailscaleSwitcher"
        private const val INITIAL_DELAY_MS = 120L
        private const val POLL_INTERVAL_MS = 150L
        private const val ACTION_COOLDOWN_MS = 300L
        private const val HOME_DELAY_MS = 450L
        private const val PASSIVE_SYNC_COOLDOWN_MS = 750L
        private const val MAX_NODES = 300

        private val SUB_SETTINGS_TITLES = setOf(
            "dns settings",
            "split tunneling",
            "app-based split tunneling",
            "tailnet lock",
            "subnet routing",
            "permissions",
            "bug report",
            "about",
            "about tailscale",
        )

        private val NON_ACCOUNT_SETTINGS_KEYWORDS = listOf(
            "dns settings",
            "using tailscale dns",
            "not using tailscale dns",
            "split tunneling",
            "tailnet lock",
            "subnet routing",
            "client remote logging",
            "permissions",
            "bug report",
            "about",
            "admin console",
            "managed by",
        )

        @Volatile
        private var instanceRef: WeakReference<TailscaleAccessibilityService>? = null

        fun requestSwitch(context: android.content.Context, slot: Int, matchText: String) {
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
