package com.wilin.asagent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect

class WeChatNavigationService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ACTIVE, false)) return
        val root = rootInActiveWindow ?: return
        val phase = prefs.getInt(KEY_PHASE, 0)
        when (phase) {
            0 -> {
                val search = findNode(root) { node ->
                    val label = (node.text?.toString() + " " + node.contentDescription?.toString()).lowercase()
                    label.contains("搜索") || label.contains("search")
                }
                if (search?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) prefs.edit().putInt(KEY_PHASE, 1).apply()
            }
            1 -> {
                val field = findNode(root) { it.className?.toString()?.contains("EditText") == true }
                if (field != null) {
                    val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "乘车码") }
                    prefs.edit().putInt(KEY_PHASE, 2).apply()
                    if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        prefs.edit().putInt(KEY_PHASE, 1).apply()
                    }
                }
            }
            2 -> {
                // Submit on the next UI event, after the search screen has rendered the entered text.
                val submit = findNode(root) { node ->
                    val label = (node.text?.toString() + " " + node.contentDescription?.toString()).trim()
                    label == "搜索" || label.equals("search", ignoreCase = true)
                }
                if (submit?.let(::clickableAncestor)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    prefs.edit().putInt(KEY_PHASE, 3).apply()
                } else if (clickRideCodeResult(root)) {
                    finishNavigation(prefs)
                }
            }
            3 -> if (clickRideCodeResult(root)) finishNavigation(prefs)
        }
    }

    override fun onInterrupt() = Unit

    private fun findNode(root: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(root)) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val match = findNode(child, predicate)
            if (match != null) return match
        }
        return null
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        repeat(6) {
            if (current?.isClickable == true) return current
            current = current?.parent
        }
        return null
    }

    private fun clickRideCodeResult(root: AccessibilityNodeInfo): Boolean {
        val screenHeight = resources.displayMetrics.heightPixels
        val matches = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, matches) { node ->
            val label = "${node.text ?: ""} ${node.contentDescription ?: ""}".trim()
            val isRideCode = label.contains("乘车码") || label.contains("公交地铁刷码")
            val isInput = node.className?.toString()?.contains("EditText", ignoreCase = true) == true
            val bounds = Rect().also(node::getBoundsInScreen)
            // Exclude the top search field; it also contains the query text and must never be clicked as a result.
            isRideCode && !isInput && bounds.top > screenHeight * 0.12
        }
        val target = matches.sortedBy { node -> Rect().also(node::getBoundsInScreen).top }
            .firstNotNullOfOrNull(::clickableAncestor) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        output: MutableList<AccessibilityNodeInfo>,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ) {
        if (predicate(node)) output.add(node)
        for (i in 0 until node.childCount) node.getChild(i)?.let { collectNodes(it, output, predicate) }
    }

    private fun finishNavigation(prefs: android.content.SharedPreferences) {
        prefs.edit().putBoolean(KEY_ACTIVE, false).putInt(KEY_PHASE, 0).apply()
    }

    companion object {
        const val PREFS = "wechat_navigation"
        const val KEY_ACTIVE = "open_ride_code"
        const val KEY_PHASE = "phase"

        fun accessibilityEnabled(context: android.content.Context): Boolean {
            val expected = "${context.packageName}/${WeChatNavigationService::class.java.name}"
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
