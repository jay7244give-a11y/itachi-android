package com.itachi.android.hands

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.itachi.android.core.Ids
import com.itachi.android.core.guardian.Outcome
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardened ItachiAccessibilityService (Pro Audit High Fix #9 & Security #5b):
 * - Recycles AccessibilityNodeInfo safely on API < 33 to prevent node-pool leaks.
 * - Verifies active `packageName == target.ui.packageName` before clicking cached target (prevents stale cross-app clicks).
 * - Checks `isVisibleToUser && !isPassword` inside `findNodeByBounds` and `findEditableNode`.
 * - Blocks system settings, password managers, banking/payment apps, installers, and ITACHI itself.
 */
class ItachiAccessibilityService : AccessibilityService() {

    companion object {
        private val instanceRef = AtomicReference<ItachiAccessibilityService?>(null)
        val instance: ItachiAccessibilityService? get() = instanceRef.get()

        private val protectedPackageSubstrings = listOf(
            "com.itachi.android",
            "com.android.settings",
            "1password", "agilebits", "bitwarden", "keepass", "lastpass", "dashlane",
            "packageinstaller", "permissioncontroller", "biometric", "keyguard",
            "com.google.android.apps.authenticator", "com.authy", "com.microsoft.azureauthenticator",
            "com.android.vending.billing", "wallet", "alipay", "tenpay", "bank", "cmbchina", "icbc", "chinamworld"
        )

        fun isProtectedPackage(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            val low = pkg.lowercase()
            return protectedPackageSubstrings.any { low.contains(it) }
        }

        private fun safeRecycle(node: AccessibilityNodeInfo?) {
            if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
            }
        }
    }

    private data class CachedTarget(
        val ui: UiTarget,
        val bounds: Rect
    )

    @Volatile private var lastTargets: List<CachedTarget> = emptyList()
    @Volatile private var lastPackage: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef.set(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            lastPackage = pkg
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instanceRef.compareAndSet(this, null)
        super.onDestroy()
    }

    fun captureScreen(): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (isProtectedPackage(pkg)) return null

            val items = mutableListOf<CachedTarget>()
            var idx = 1

            fun walk(node: AccessibilityNodeInfo?, depth: Int, isRoot: Boolean) {
                if (node == null || depth > 18 || items.size >= 120) return
                try {
                    if (!node.isVisibleToUser || node.isPassword) return
                    val label = listOfNotNull(
                        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ).firstOrNull().orEmpty()

                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val validBounds = rect.width() >= 4 && rect.height() >= 4

                    if (label.isNotBlank() && validBounds) {
                        val cls = node.className?.toString().orEmpty().substringAfterLast('.')
                        val kind = when {
                            node.isEditable || cls.contains("EditText", true) -> "field"
                            cls.contains("Button", true) -> "button"
                            cls.contains("CheckBox", true) || cls.contains("Switch", true) -> "toggle"
                            node.isClickable -> "item"
                            else -> "text"
                        }
                        items.add(
                            CachedTarget(
                                ui = UiTarget(
                                    index = idx++,
                                    name = label.take(120),
                                    kind = kind,
                                    packageName = pkg,
                                    boundsText = "${rect.left},${rect.top},${rect.right},${rect.bottom}"
                                ),
                                bounds = rect
                            )
                        )
                    }
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i)
                        walk(child, depth + 1, isRoot = false)
                    }
                } finally {
                    if (!isRoot) safeRecycle(node)
                }
            }

            walk(root, 0, isRoot = true)
            lastTargets = items
            return ScreenSnapshot(
                packageName = pkg,
                title = pkg.substringAfterLast('.'),
                items = items.map { it.ui }
            )
        } finally {
            safeRecycle(root)
        }
    }

    private fun screenFingerprint(): String {
        val root = rootInActiveWindow ?: return "none"
        try {
            val sb = StringBuilder(root.packageName?.toString().orEmpty())
            fun collect(node: AccessibilityNodeInfo?, depth: Int, isRoot: Boolean) {
                if (node == null || depth > 10 || sb.length > 4000) return
                try {
                    if (!node.isVisibleToUser || node.isPassword) return
                    sb.append('|').append(node.text ?: "").append(':').append(node.contentDescription ?: "")
                    for (i in 0 until node.childCount) collect(node.getChild(i), depth + 1, isRoot = false)
                } finally {
                    if (!isRoot) safeRecycle(node)
                }
            }
            collect(root, 0, isRoot = true)
            return Ids.sha256Hex(sb.toString())
        } finally {
            safeRecycle(root)
        }
    }

    fun pressByNumber(number: Int): Outcome {
        val target = lastTargets.firstOrNull { it.ui.index == number }
            ?: return Outcome(false, "编号 #$number 已失效，请重新读取屏幕。")
        return pressCached(target)
    }

    fun pressByLabel(label: String): Outcome {
        captureScreen()
        val norm = label.lowercase().trim()
        val match = lastTargets.firstOrNull { it.ui.name.lowercase() == norm }
            ?: lastTargets.firstOrNull { it.ui.name.lowercase().contains(norm) }
            ?: return Outcome(false, "在当前屏幕上未找到「$label」。")
        return pressCached(match)
    }

    private fun pressCached(target: CachedTarget): Outcome {
        val root = rootInActiveWindow ?: return Outcome(false, "无法访问当前窗口。")
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (isProtectedPackage(pkg)) {
                return Outcome(false, "当前应用属于受保护的安全/金融/密码应用或系统设置，拒绝自动点击。")
            }
            // Pro Audit High Fix #9: refuse stale cross-app clicks if foreground app changed!
            if (target.ui.packageName.isNotBlank() && pkg != target.ui.packageName) {
                return Outcome(false, "前台应用已切换（从 ${target.ui.packageName} 变为 $pkg），为防误点已取消，请重新读取屏幕。")
            }
            val before = screenFingerprint()
            val node = findNodeByBounds(root, target.bounds)
            var acted = false
            if (node != null && !node.isPassword && node.isVisibleToUser) {
                var cur: AccessibilityNodeInfo? = node
                while (cur != null) {
                    if (cur.isClickable) {
                        acted = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        break
                    }
                    val parent = cur.parent
                    if (cur !== node && cur !== root) safeRecycle(cur)
                    cur = parent
                }
                if (node !== root) safeRecycle(node)
            }
            if (!acted) {
                acted = tapPoint(target.bounds.centerX().toFloat(), target.bounds.centerY().toFloat())
            }
            if (!acted) return Outcome(false, "未能点击「${target.ui.name}」。")
            Thread.sleep(220)
            val changed = screenFingerprint() != before
            return Outcome(
                ok = true,
                message = if (changed) "已点击「${target.ui.name}」。" else "已点击「${target.ui.name}」（界面未检测到明显变化）。",
                verified = changed
            )
        } finally {
            safeRecycle(root)
        }
    }

    fun typeIntoFocusedOrField(text: String, fieldHint: String?): Outcome {
        val root = rootInActiveWindow ?: return Outcome(false, "无法访问当前窗口。")
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (isProtectedPackage(pkg)) {
                return Outcome(false, "当前应用受安全保护，禁止自动输入。")
            }
            var target: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (target == null || !target.isEditable || !target.isVisibleToUser) {
                if (target !== root) safeRecycle(target)
                target = findEditableNode(root, fieldHint)
            }
            if (target == null) return Outcome(false, "未找到可输入的文本框。")
            try {
                if (target.isPassword) return Outcome(false, "检测到密码输入框，出于安全原则请由你本人手动输入。")
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                return Outcome(ok, if (ok) "已输入文字（未自动发送）。" else "目标输入框拒绝写入文本。", verified = ok)
            } finally {
                if (target !== root) safeRecycle(target)
            }
        } finally {
            safeRecycle(root)
        }
    }

    fun scroll(down: Boolean): Outcome {
        val root = rootInActiveWindow ?: return Outcome(false, "无法访问当前窗口。")
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (isProtectedPackage(pkg)) return Outcome(false, "当前应用受安全保护，禁止自动滚动。")
            val before = screenFingerprint()
            val scrollable = findScrollableNode(root)
            val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            val ok = try {
                scrollable?.performAction(action) ?: swipeVertical(down)
            } finally {
                if (scrollable !== root) safeRecycle(scrollable)
            }
            if (!ok) return Outcome(false, "当前页面无法继续滚动。")
            Thread.sleep(180)
            val changed = screenFingerprint() != before
            return Outcome(true, if (down) "已向下滚动。" else "已向上滚动。", verified = changed)
        } finally {
            safeRecycle(root)
        }
    }

    fun performNav(action: String): Outcome {
        val global = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return Outcome(false, "当前安卓版本不支持无障碍锁屏。")
            else -> return Outcome(false, "不支持的系统操作：$action")
        }
        val ok = performGlobalAction(global)
        return Outcome(ok, if (ok) "已执行系统操作 ($action)。" else "系统拒绝执行 $action。", verified = ok)
    }

    private fun findNodeByBounds(root: AccessibilityNodeInfo, targetRect: Rect): AccessibilityNodeInfo? {
        if (!root.isVisibleToUser || root.isPassword) return null
        val r = Rect()
        root.getBoundsInScreen(r)
        if (r == targetRect) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findNodeByBounds(child, targetRect)
            if (found != null) {
                if (found !== child) safeRecycle(child)
                return found
            }
            safeRecycle(child)
        }
        return null
    }

    private fun findEditableNode(root: AccessibilityNodeInfo, hint: String?): AccessibilityNodeInfo? {
        if (!root.isVisibleToUser || root.isPassword) return null
        if (root.isEditable) {
            if (hint.isNullOrBlank()) return root
            val hay = "${root.text ?: ""} ${root.contentDescription ?: ""} ${root.hintText ?: ""}".lowercase()
            if (hay.contains(hint.lowercase())) return root
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findEditableNode(child, hint)
            if (found != null) {
                if (found !== child) safeRecycle(child)
                return found
            }
            safeRecycle(child)
        }
        return null
    }

    private fun findScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!root.isVisibleToUser) return null
        if (root.isScrollable) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findScrollableNode(child)
            if (found != null) {
                if (found !== child) safeRecycle(child)
                return found
            }
            safeRecycle(child)
        }
        return null
    }

    private fun tapPoint(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun swipeVertical(down: Boolean): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val startY = if (down) dm.heightPixels * 0.72f else dm.heightPixels * 0.28f
        val endY = if (down) dm.heightPixels * 0.28f else dm.heightPixels * 0.72f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }
}
