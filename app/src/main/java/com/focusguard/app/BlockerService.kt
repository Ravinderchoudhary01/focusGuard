package com.focusguard.app

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * Watches YouTube and Instagram. When the Shorts / Reels screen is visible it
 * sends the user back; everything else stays usable. Time spent on the rest of
 * the app is counted against the daily limit (chats are exempt).
 *
 * Only view IDs and selected/visible flags are read - never text content.
 */
class BlockerService : AccessibilityService() {

    private lateinit var prefs: Prefs
    private lateinit var rules: Rules
    private lateinit var powerManager: PowerManager
    private val handler = Handler(Looper.getMainLooper())

    // Event throttling: scan at most every SCAN_DELAY_MS, always with the latest event's app.
    private var scanQueued = false
    private var pendingRule: AppRule? = null
    private val scanRunnable = Runnable {
        scanQueued = false
        pendingRule?.let { scan(it) }
    }

    // Time tracking.
    private var currentBucket: String? = null
    private var lastTickMs = 0L
    private var tickerRunning = false
    private val ticker = object : Runnable {
        override fun run() {
            tickerRunning = false
            val bucket = currentBucket ?: return
            val rule = rules.forPackage(rootInActiveWindow?.packageName?.toString())
            if (rule == null || !powerManager.isInteractive || !prefs.isActiveNow()) {
                stopTracking()
                return
            }
            flush()
            warnIfClose(bucket)
            scan(rule) // may enforce the limit or stop tracking
            if (currentBucket != null && !tickerRunning) {
                tickerRunning = true
                handler.postDelayed(this, TICK_MS)
            }
        }
    }

    // Loop protection.
    private var lastActionMs = 0L
    private val recentBlocks = mutableListOf<Long>()
    private var lastDebugSignature = ""

    // Channel filter state.
    private var watchSinceMs = 0L
    private var watchLastSeenMs = 0L
    private var channelApproved = false
    private var lastChannelLog = ""

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            stopTracking()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        rules = Rules.load(this)
        powerManager = getSystemService(PowerManager::class.java)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        rules = Rules.load(this) // pick up an updated rules.json
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val rule = rules.forPackage(event?.packageName?.toString()) ?: return
        pendingRule = rule
        if (!scanQueued) {
            scanQueued = true
            handler.postDelayed(scanRunnable, SCAN_DELAY_MS)
        }
    }

    override fun onInterrupt() {
        stopTracking()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopTracking()
        runCatching { unregisterReceiver(screenOffReceiver) }
        return super.onUnbind(intent)
    }

    // ---- Screen inspection --------------------------------------------------

    private fun scan(rule: AppRule) {
        if (!prefs.isActiveNow()) {
            stopTracking()
            return
        }
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != rule.pkg) return

        var blocked = false
        var exempt = false
        var watchOpen = false
        // Text is only collected while the channel filter is on, kept in memory for this scan only.
        val filterOn = prefs.channelMode && rule.watchIds.isNotEmpty() &&
            prefs.allowedChannels.isNotEmpty()
        val precise = mutableListOf<String>()
        val allText = mutableListOf<String>()
        val seen = if (prefs.debug) sortedSetOf<String>() else null
        val selectedLabels = if (prefs.debug) sortedSetOf<String>() else null
        val dump = if (prefs.debug) linkedSetOf<String>() else null

        walk(root) { node ->
            val fullId = node.viewIdResourceName
            if (fullId != null) {
                val id = fullId.substringAfter(":id/")
                seen?.add(id)
                if (node.isVisibleToUser && rule.blockIds.any { id.contains(it) }) blocked = true
                if (node.isSelected && rule.blockSelectedIds.any { id.contains(it) }) blocked = true
                if (rule.exemptIds.any { id.contains(it) }) exempt = true
                if (node.isVisibleToUser && rule.watchIds.any { id.contains(it) }) watchOpen = true
            }
            // Label fallback: only short labels of *selected* nodes (e.g. the active "Reels" tab).
            if (node.isSelected && node.isVisibleToUser &&
                (rule.blockSelectedLabels.isNotEmpty() || seen != null)
            ) {
                for (raw in listOf(node.text, node.contentDescription)) {
                    val label = raw?.toString()?.trim()?.lowercase()
                    if (label.isNullOrEmpty() || label.length > 30) continue
                    selectedLabels?.add(label)
                    if (label in rule.blockSelectedLabels) blocked = true
                }
            }
            if (filterOn && node.isVisibleToUser) {
                val shortId = fullId?.substringAfter(":id/")
                val isChannelNode = shortId != null && rule.channelNameIds.any { shortId.contains(it) }
                for (raw in listOf(node.text, node.contentDescription)) {
                    val s = raw?.toString()?.trim()?.lowercase()
                    if (s.isNullOrEmpty() || s.length > 80) continue
                    if (isChannelNode) precise.add(s) else if (allText.size < 400) allText.add(s)
                }
            }
            // Screen inspector: structure plus short labels of buttons/tabs only (never long text).
            if (dump != null && node.isVisibleToUser && dump.size < 150) {
                val label = listOf(node.text, node.contentDescription)
                    .mapNotNull { it?.toString()?.trim() }
                    .firstOrNull { it.isNotEmpty() && it.length <= 25 }
                if (node.isClickable || node.isSelected || fullId != null || label != null) {
                    dump.add(
                        buildString {
                            append(node.className?.toString()?.substringAfterLast('.') ?: "?")
                            if (fullId != null) append(" #").append(fullId.substringAfter(":id/"))
                            if (node.isSelected) append(" [selected]")
                            if (node.isClickable) append(" [click]")
                            if (label != null) append(" \"").append(label).append('"')
                        },
                    )
                }
            }
            false // keep walking
        }

        if (seen != null) logIds(rule, seen, blocked, exempt, selectedLabels.orEmpty())
        if (dump != null) recordDump(rule, dump, blocked)

        val now = SystemClock.elapsedRealtime()
        if (watchOpen) {
            watchLastSeenMs = now
        } else if (now - watchLastSeenMs > WATCH_RESET_MS) {
            watchSinceMs = 0L
            channelApproved = false
        }
        if (filterOn && prefs.debug) {
            val signature = "$watchOpen|$precise"
            if (signature != lastChannelLog) {
                lastChannelLog = signature
                Log.d(TAG, "watchOpen=$watchOpen channelNames=$precise")
            }
        }
        val channelBlocked = filterOn && !blocked && watchOpen && channelNotAllowed(precise, allText)

        when {
            blocked && prefs.blocks(rule.kind) -> {
                stopTracking()
                block("${rule.kindLabel} blocked", rule.kind)
            }
            channelBlocked -> {
                stopTracking()
                block("Channel not on your list", Prefs.KIND_CHANNEL)
            }
            exempt -> stopTracking()
            else -> {
                track(rule.bucket)
                if (limitReached(rule.bucket)) enforceLimit(rule, root)
            }
        }
    }

    /** Depth-first walk over the node tree. [visit] returns true to stop early. */
    private fun walk(
        root: AccessibilityNodeInfo,
        visit: (AccessibilityNodeInfo) -> Boolean,
    ) {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var count = 0
        while (stack.isNotEmpty() && count < MAX_NODES) {
            val node = stack.removeLast()
            count++
            if (visit(node)) return
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.addLast(it) }
            }
        }
    }

    // ---- Actions -------------------------------------------------------------

    private fun block(label: String, statKind: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastActionMs < ACTION_DEBOUNCE_MS) return
        lastActionMs = now

        recentBlocks.add(now)
        recentBlocks.removeAll { now - it > 4_000 }
        if (recentBlocks.size >= 3) {
            // Back isn't getting us out (e.g. Shorts is the app's only screen): go Home.
            performGlobalAction(GLOBAL_ACTION_HOME)
            recentBlocks.clear()
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
        prefs.addBlock(statKind)
        toast(label)
    }

    private fun enforceLimit(rule: AppRule, root: AccessibilityNodeInfo) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastActionMs < LIMIT_DEBOUNCE_MS) return
        lastActionMs = now
        prefs.markLimitHit()

        // Chats must stay reachable: jump to the inbox if we can, otherwise go Home.
        if (clickInbox(root, rule)) {
            toast("${rule.bucketLabel} limit reached - chats are still open")
        } else {
            performGlobalAction(GLOBAL_ACTION_HOME)
            toast("${rule.bucketLabel} daily limit reached")
        }
        stopTracking()
    }

    /**
     * True when the open video screen does not belong to an allowed channel.
     * Uses the channel-name views when they are found; otherwise looks for an
     * allowed name anywhere in the visible text. If the channel can't be read
     * (e.g. fullscreen) a video already approved in this session stays allowed.
     */
    private fun channelNotAllowed(precise: List<String>, allText: List<String>): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (watchSinceMs == 0L) watchSinceMs = now
        val allowed = prefs.allowedChannels.map { it.lowercase() }

        fun matches(list: List<String>) = list.any { s ->
            allowed.any { a -> s == a || (s.contains(a) && s.length <= a.length + 40) }
        }

        if (precise.isNotEmpty()) {
            if (matches(precise)) {
                channelApproved = true
                return false
            }
            return now - watchSinceMs >= CHANNEL_GRACE_MS
        }
        if (matches(allText)) {
            channelApproved = true
            return false
        }
        if (channelApproved) return false
        return now - watchSinceMs >= CHANNEL_GRACE_MS
    }

    private fun clickInbox(root: AccessibilityNodeInfo, rule: AppRule): Boolean {
        if (rule.inboxIds.isEmpty()) return false
        var clicked = false
        walk(root) { node ->
            val id = node.viewIdResourceName?.substringAfter(":id/")
            if (id != null && rule.inboxIds.any { id.contains(it) }) {
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    clicked = true
                }
                true // stop walking
            } else {
                false
            }
        }
        return clicked
    }

    // ---- Time tracking -------------------------------------------------------

    private fun track(bucket: String) {
        val now = SystemClock.elapsedRealtime()
        if (currentBucket != bucket) {
            flush()
            currentBucket = bucket
            lastTickMs = now
        }
        if (!tickerRunning) {
            tickerRunning = true
            handler.postDelayed(ticker, TICK_MS)
        }
    }

    /** Adds the time since the last flush to the current bucket. */
    private fun flush() {
        val bucket = currentBucket ?: return
        val now = SystemClock.elapsedRealtime()
        prefs.addUsage(bucket, now - lastTickMs)
        lastTickMs = now
    }

    private fun stopTracking() {
        flush()
        currentBucket = null
        handler.removeCallbacks(ticker)
        tickerRunning = false
    }

    private fun limitReached(bucket: String): Boolean {
        val limit = prefs.limitMin(bucket)
        return limit > 0 && prefs.usageMs(bucket) >= limit * 60_000L
    }

    private fun warnIfClose(bucket: String) {
        val limit = prefs.limitMin(bucket)
        if (limit <= 0 || prefs.warned(bucket)) return
        val used = prefs.usageMs(bucket)
        if (used >= limit * 60_000L * 3 / 4 && used < limit * 60_000L) {
            prefs.setWarned(bucket)
            toast("${used / 60_000} of $limit min used today")
        }
    }

    // ---- Helpers --------------------------------------------------------------

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private var lastDumpSig = 0
    private var lastDumpAt = 0L

    /** Saves what the screen looked like (when it changes) so the app can show it. */
    private fun recordDump(rule: AppRule, lines: Set<String>, blocked: Boolean) {
        val sig = lines.hashCode()
        val now = SystemClock.elapsedRealtime()
        if (sig == lastDumpSig || now - lastDumpAt < 1_500) return
        lastDumpSig = sig
        lastDumpAt = now
        val time = java.time.LocalTime.now().withNano(0)
        prefs.appendDump("== $time ${rule.name} blocked=$blocked\n${lines.joinToString("\n")}\n\n")
    }

    private fun logIds(
        rule: AppRule,
        ids: Set<String>,
        blocked: Boolean,
        exempt: Boolean,
        selected: Set<String>,
    ) {
        val signature = "${rule.pkg}|$blocked|$exempt|$ids|$selected"
        if (signature == lastDebugSignature) return
        lastDebugSignature = signature
        Log.d(TAG, "${rule.name} blocked=$blocked exempt=$exempt selectedLabels=$selected ids=$ids")
    }

    companion object {
        private const val TAG = "FocusGuard"
        private const val SCAN_DELAY_MS = 250L
        private const val TICK_MS = 5_000L
        private const val ACTION_DEBOUNCE_MS = 800L
        private const val LIMIT_DEBOUNCE_MS = 1_500L
        private const val MAX_NODES = 2_000
        private const val CHANNEL_GRACE_MS = 3_000L
        private const val WATCH_RESET_MS = 2_000L
    }
}
