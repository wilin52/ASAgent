package com.wilin.asagent

import android.accessibilityservice.AccessibilityService
import android.os.Build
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
        val run = WeChatRun.current() ?: return
        val root = rootInActiveWindow ?: run {
            AgentDebugLog.add(this, "无活动窗口节点；事件=${event?.eventType ?: -1}")
            return
        }
        if (root.packageName?.toString() != WECHAT_PACKAGE) {
            val now = System.currentTimeMillis()
            if (now - run.lastWindowLog > 3_000L) {
                AgentDebugLog.add(this, "等待微信窗口；当前活动窗口=${root.packageName ?: "unknown"}")
                run.lastWindowLog = now
            }
            return
        }
        val phase = run.phase
        if (run.loggedPhase != phase) {
            AgentDebugLog.add(this, "导航进入阶段 $phase，窗口=${event?.packageName ?: "unknown"}，事件=${event?.eventType ?: -1}")
            run.loggedPhase = phase
        }
        when (phase) {
            0 -> {
                if (run.draft != null) {
                    val contacts = findNode(root) { node ->
                        node.text?.toString()?.trim() == "通讯录" || node.contentDescription?.toString()?.trim() == "通讯录"
                    }?.let(::clickableAncestor)
                    val search = findSearchControl(root)
                    if (contacts?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                        AgentDebugLog.add(this, "阶段0：进入微信通讯录")
                        run.phase = 10
                    } else if (search?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                        AgentDebugLog.add(this, "阶段0：从当前微信页面打开搜索，查找联系人")
                        run.phase = 1
                        run.backCount = 0
                    } else {
                        returnToWeChatHome(run)
                    }
                } else {
                    val search = findSearchControl(root)
                    if (search?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                        AgentDebugLog.add(this, "阶段0：点击微信全局搜索入口")
                        run.phase = 1
                        run.backCount = 0
                    } else if (search == null) {
                        returnToWeChatHome(run)
                    } else AgentDebugLog.add(this, "阶段0：搜索入口不可点击，等待微信界面更新")
                }
            }
            10 -> {
                val search = findSearchControl(root)
                if (search?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    AgentDebugLog.add(this, "阶段10：从通讯录进入联系人搜索")
                    run.phase = 1
                } else AgentDebugLog.add(this, "阶段10：通讯录页面未找到搜索入口")
            }
            1 -> {
                val field = findNode(root) { it.className?.toString()?.contains("EditText") == true }
                if (field != null) {
                    val query = run.draft?.contact ?: "乘车码"
                    val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query) }
                    run.phase = 2
                    val set = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    AgentDebugLog.add(this, "阶段1：搜索输入框已找到，查询词写入=$set")
                    if (!set) {
                        run.phase = 1
                    }
                } else AgentDebugLog.add(this, "阶段1：没有找到可编辑输入框")
            }
            2 -> {
                // Submit the text first. WeChat can expose search suggestions before a real results page exists.
                val input = findNode(root) { it.className?.toString()?.contains("EditText", ignoreCase = true) == true }
                val imeSubmitted = Build.VERSION.SDK_INT >= 30 &&
                    input?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
                if (imeSubmitted) {
                    AgentDebugLog.add(this, "阶段2：通过输入法搜索动作提交成功")
                    run.phase = 3
                    return
                }
                val submit = findNode(root) { node ->
                    listOf(node.text, node.contentDescription).any { value ->
                        val label = value?.toString()?.trim()
                        label == "搜索" || label.equals("search", ignoreCase = true)
                    }
                }
                if (submit?.let(::clickableAncestor)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    AgentDebugLog.add(this, "阶段2：点击搜索提交按钮成功")
                    run.phase = 3
                } else AgentDebugLog.add(this, "阶段2：输入法动作和搜索按钮都未提交；等待下一次界面事件")
            }
            3 -> {
                if (run.draft != null) {
                    val contact = run.draft.contact
                    if (clickMatchingResult(root, contact)) {
                        AgentDebugLog.add(this, "阶段3：联系人结果已点击")
                        run.phase = 4
                    } else if (findChatInput(root) != null && hasChatTitle(root, contact)) {
                        // The user may have selected the contact manually when WeChat hides result labels.
                        AgentDebugLog.add(this, "阶段3：联系人结果无法读取；检测到聊天输入框，继续填草稿")
                        run.phase = 4
                    } else AgentDebugLog.add(this, "阶段3：联系人结果尚未匹配到；可在微信里手动点开联系人")
                } else if (clickRideCodeResult(root)) {
                    AgentDebugLog.add(this, "阶段3：点击乘车码结果成功")
                    finishNavigation()
                } else AgentDebugLog.add(this, "阶段3：结果页未找到可点击乘车码条目")
            }
            4 -> {
                val field = findChatInput(root)
                if (field == null) AgentDebugLog.add(this, "阶段4：未找到聊天输入框，等待界面更新")
                else {
                    val draft = run.draft ?: return finishNavigation()
                    if (!hasChatTitle(root, draft.contact) || !field.text.isNullOrBlank()) {
                        AgentDebugLog.add(this, "聊天标题未核实或输入框已有内容，停止填写")
                        return finishNavigation()
                    }
                    val body = draft.message
                    val args = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, body) }
                    if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        AgentDebugLog.add(this, "阶段4：消息草稿已填入；未执行发送")
                        finishNavigation()
                    } else AgentDebugLog.add(this, "阶段4：输入框拒绝写入草稿")
                }
            }
        }
    }

    override fun onInterrupt() = WeChatRun.clear()

    private fun hasChatTitle(root: AccessibilityNodeInfo, contact: String): Boolean =
        findNode(root) { node ->
            val rect = Rect().also(node::getBoundsInScreen)
            node.isVisibleToUser && !node.isEditable && rect.top >= 0 &&
                rect.bottom in 1..(resources.displayMetrics.heightPixels / 5) &&
                listOf(node.text, node.contentDescription).any { it?.toString()?.trim() == contact }
        } != null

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
            val bounds = Rect().also(node::getBoundsInScreen)
            !node.className?.toString().orEmpty().contains("EditText", ignoreCase = true) &&
                node.isVisibleToUser && listOf(node.text, node.contentDescription).any { it?.toString()?.trim() == query } && bounds.top > screenHeight * 0.12
        }
        val target = matches.singleOrNull()?.let(::clickableAncestor) ?: return false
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

    private fun finishNavigation() {
        AgentDebugLog.add(this, "导航流程结束")
        WeChatRun.clear()
    }

    private fun returnToWeChatHome(run: WeChatRun) {
        val count = run.backCount
        if (count >= MAX_HOME_BACKS) {
            AgentDebugLog.add(this, "阶段0：已尝试返回微信主界面 $MAX_HOME_BACKS 次；停止自动返回，等待用户操作")
            return
        }
        val now = System.currentTimeMillis()
        val lastBackAt = run.lastBackAt
        if (now - lastBackAt < HOME_BACK_INTERVAL_MS) return
        if (performGlobalAction(GLOBAL_ACTION_BACK)) {
            run.backCount++
            run.lastBackAt = now
            AgentDebugLog.add(this, "阶段0：当前不在微信主界面，执行返回 ${count + 1}/$MAX_HOME_BACKS")
        } else AgentDebugLog.add(this, "阶段0：系统拒绝返回操作")
    }

    companion object {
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
