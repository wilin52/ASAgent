package com.wilin.asagent

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect

class WeChatNavigationService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        AgentDebugLog.add(this, "无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ACTIVE, false)) return
        val root = rootInActiveWindow ?: run {
            AgentDebugLog.add(this, "无活动窗口节点；事件=${event?.eventType ?: -1}")
            return
        }
        if (root.packageName?.toString() != WECHAT_PACKAGE) {
            val now = System.currentTimeMillis()
            if (now - prefs.getLong(KEY_LAST_FOREIGN_WINDOW_LOG, 0L) > 3_000L) {
                AgentDebugLog.add(this, "等待微信窗口；当前活动窗口=${root.packageName ?: "unknown"}")
                prefs.edit().putLong(KEY_LAST_FOREIGN_WINDOW_LOG, now).apply()
            }
            return
        }
        val phase = prefs.getInt(KEY_PHASE, 0)
        if (prefs.getInt("logged_phase", -1) != phase) {
            AgentDebugLog.add(this, "导航进入阶段 $phase，窗口=${event?.packageName ?: "unknown"}，事件=${event?.eventType ?: -1}")
            prefs.edit().putInt("logged_phase", phase).apply()
        }
        when (phase) {
            0 -> {
                if (prefs.getString(KEY_ACTION, "ride_code") == "wechat_message") {
                    val contacts = findNode(root) { node ->
                        node.text?.toString()?.trim() == "通讯录" || node.contentDescription?.toString()?.trim() == "通讯录"
                    }?.let(::clickableAncestor)
                    val search = findSearchControl(root)
                    if (contacts?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                        AgentDebugLog.add(this, "阶段0：进入微信通讯录")
                        prefs.edit().putInt(KEY_PHASE, 10).apply()
                    } else if (search?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                        AgentDebugLog.add(this, "阶段0：从当前微信页面打开搜索，查找联系人")
                        prefs.edit().putInt(KEY_PHASE, 1).putInt(KEY_BACK_COUNT, 0).apply()
                    } else {
                        returnToWeChatHome(prefs)
                    }
                } else {
                    val search = findSearchControl(root)
                    if (search?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                        AgentDebugLog.add(this, "阶段0：点击微信全局搜索入口")
                        prefs.edit().putInt(KEY_PHASE, 1).putInt(KEY_BACK_COUNT, 0).apply()
                    } else if (search == null) {
                        returnToWeChatHome(prefs)
                    } else AgentDebugLog.add(this, "阶段0：搜索入口不可点击，等待微信界面更新")
                }
            }
            10 -> {
                val search = findSearchControl(root)
                if (search?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    AgentDebugLog.add(this, "阶段10：从通讯录进入联系人搜索")
                    prefs.edit().putInt(KEY_PHASE, 1).apply()
                } else AgentDebugLog.add(this, "阶段10：通讯录页面未找到搜索入口")
            }
            1 -> {
                val field = findNode(root) { it.className?.toString()?.contains("EditText") == true }
                if (field != null) {
                    val query = if (prefs.getString(KEY_ACTION, "ride_code") == "wechat_message")
                        prefs.getString(KEY_CONTACT, "").orEmpty() else "乘车码"
                    val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query) }
                    prefs.edit().putInt(KEY_PHASE, 2).apply()
                    val set = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    AgentDebugLog.add(this, "阶段1：搜索输入框已找到，查询词写入=$set")
                    if (!set) {
                        prefs.edit().putInt(KEY_PHASE, 1).apply()
                    }
                } else AgentDebugLog.add(this, "阶段1：没有找到可编辑输入框")
            }
            2 -> {
                // Submit the text first. WeChat can expose search suggestions before a real results page exists.
                val input = findNode(root) { it.className?.toString()?.contains("EditText", ignoreCase = true) == true }
                val imeSubmitted = input?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
                if (imeSubmitted) {
                    AgentDebugLog.add(this, "阶段2：通过输入法搜索动作提交成功")
                    prefs.edit().putInt(KEY_PHASE, 3).apply()
                    return
                }
                val submit = findNode(root) { node ->
                    val label = (node.text?.toString() + " " + node.contentDescription?.toString()).trim()
                    label == "搜索" || label.equals("search", ignoreCase = true)
                }
                if (submit?.let(::clickableAncestor)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    AgentDebugLog.add(this, "阶段2：点击搜索提交按钮成功")
                    prefs.edit().putInt(KEY_PHASE, 3).apply()
                } else AgentDebugLog.add(this, "阶段2：输入法动作和搜索按钮都未提交；等待下一次界面事件")
            }
            3 -> {
                val action = prefs.getString(KEY_ACTION, "ride_code")
                if (action == "wechat_message") {
                    val contact = prefs.getString(KEY_CONTACT, "").orEmpty()
                    if (clickMatchingResult(root, contact)) {
                        AgentDebugLog.add(this, "阶段3：联系人结果已点击")
                        prefs.edit().putInt(KEY_PHASE, 4).apply()
                    } else if (findChatInput(root) != null) {
                        // The user may have selected the contact manually when WeChat hides result labels.
                        AgentDebugLog.add(this, "阶段3：联系人结果无法读取；检测到聊天输入框，继续填草稿")
                        prefs.edit().putInt(KEY_PHASE, 4).apply()
                    } else AgentDebugLog.add(this, "阶段3：联系人结果尚未匹配到；可在微信里手动点开联系人")
                } else if (clickRideCodeResult(root)) {
                    AgentDebugLog.add(this, "阶段3：点击乘车码结果成功")
                    finishNavigation(prefs)
                } else AgentDebugLog.add(this, "阶段3：结果页未找到可点击乘车码条目")
            }
            4 -> {
                val field = findChatInput(root)
                if (field == null) AgentDebugLog.add(this, "阶段4：未找到聊天输入框，等待界面更新")
                else {
                    val body = prefs.getString(KEY_MESSAGE, "").orEmpty()
                    val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, body) }
                    if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        AgentDebugLog.add(this, "阶段4：消息草稿已填入；未执行发送")
                        finishNavigation(prefs)
                    } else AgentDebugLog.add(this, "阶段4：输入框拒绝写入草稿")
                }
            }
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

    private fun findSearchControl(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val node = findNode(root) { n ->
            val label = "${n.text ?: ""} ${n.contentDescription ?: ""}".trim().lowercase()
            label == "搜索" || label == "search" || label.contains("搜索联系人")
        } ?: return null
        return clickableAncestor(node)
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
            .firstNotNullOfOrNull(::clickableAncestor)
        if (target == null) {
            AgentDebugLog.add(this, "结果扫描：下方匹配节点=${matches.size}，没有可点击父项")
            return false
        }
        val clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        AgentDebugLog.add(this, "结果扫描：匹配节点=${matches.size}，点击结果=$clicked")
        return clicked
    }

    private fun clickMatchingResult(root: AccessibilityNodeInfo, query: String): Boolean {
        if (query.isBlank()) return false
        val screenHeight = resources.displayMetrics.heightPixels
        val matches = mutableListOf<AccessibilityNodeInfo>()
        collectNodes(root, matches) { node ->
            val label = "${node.text ?: ""} ${node.contentDescription ?: ""}".trim()
            val bounds = Rect().also(node::getBoundsInScreen)
            !node.className?.toString().orEmpty().contains("EditText", ignoreCase = true) &&
                label.contains(query, ignoreCase = true) && bounds.top > screenHeight * 0.12
        }
        val target = matches.sortedBy { Rect().also(it::getBoundsInScreen).top }.firstNotNullOfOrNull(::clickableAncestor) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findChatInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? = findNode(root) { node ->
        node.className?.toString()?.contains("EditText", ignoreCase = true) == true &&
            Rect().also(node::getBoundsInScreen).top > resources.displayMetrics.heightPixels * 0.45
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
        AgentDebugLog.add(this, "导航流程结束")
        prefs.edit().putBoolean(KEY_ACTIVE, false).putInt(KEY_PHASE, 0).putInt(KEY_BACK_COUNT, 0).apply()
    }

    private fun returnToWeChatHome(prefs: android.content.SharedPreferences) {
        val count = prefs.getInt(KEY_BACK_COUNT, 0)
        if (count >= MAX_HOME_BACKS) {
            AgentDebugLog.add(this, "阶段0：已尝试返回微信主界面 $MAX_HOME_BACKS 次；停止自动返回，等待用户操作")
            return
        }
        val now = System.currentTimeMillis()
        val lastBackAt = prefs.getLong(KEY_LAST_BACK_AT, 0L)
        if (now - lastBackAt < HOME_BACK_INTERVAL_MS) return
        if (performGlobalAction(GLOBAL_ACTION_BACK)) {
            prefs.edit().putInt(KEY_BACK_COUNT, count + 1).putLong(KEY_LAST_BACK_AT, now).apply()
            AgentDebugLog.add(this, "阶段0：当前不在微信主界面，执行返回 ${count + 1}/$MAX_HOME_BACKS")
        } else AgentDebugLog.add(this, "阶段0：系统拒绝返回操作")
    }

    companion object {
        const val PREFS = "wechat_navigation"
        const val KEY_ACTIVE = "open_ride_code"
        const val KEY_PHASE = "phase"
        const val KEY_ACTION = "action"
        const val KEY_CONTACT = "contact"
        const val KEY_MESSAGE = "message"
        const val KEY_BACK_COUNT = "home_back_count"
        private const val KEY_LAST_BACK_AT = "last_home_back_at"
        private const val KEY_LAST_FOREIGN_WINDOW_LOG = "last_foreign_window_log"
        private const val MAX_HOME_BACKS = 3
        private const val HOME_BACK_INTERVAL_MS = 800L
        private const val WECHAT_PACKAGE = "com.tencent.mm"

        fun accessibilityEnabled(context: android.content.Context): Boolean {
            val expected = android.content.ComponentName(context, WeChatNavigationService::class.java)
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            val listedInSecureSettings = enabled.split(':').any { raw ->
                android.content.ComponentName.unflattenFromString(raw)?.let { component ->
                    component.packageName == expected.packageName && component.className == expected.className
                } == true
            }
            if (listedInSecureSettings) return true

            // Some Android builds format the secure setting differently. Ask the
            // framework's accessibility manager as a fallback before prompting again.
            val manager = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
                ?: return false
            return manager.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            ).any { service ->
                android.content.ComponentName.unflattenFromString(service.id)?.let { component ->
                    component.packageName == expected.packageName && component.className == expected.className
                } == true
            }
        }
    }
}
