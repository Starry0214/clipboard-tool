package com.tools.commuterec

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 无障碍服务：自动进入 OA 考勤打卡页（两步导航）。
 *
 * 触发：OaLauncher 拉起 OA 成功后调用 [requestAutoEnter]。
 * 路径：OA 冷启动落在「消息」tab → 点底部「首页」tab → 在首页找「考勤/签到」入口点击
 *       → 检测到打卡页特征（上班签入/下班签出/中途签到）即完成，签到留给用户手点。
 * 点击方式：优先 ACTION_CLICK；节点不可点（WebView/H5 常见）则 dispatchGesture 点中心。
 * 防护：只点屏幕上有效的矩形（left<right && top<bottom）；同一目标 3 秒内不重复派发。
 */
class TriggerAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "CommuteAccess"
        private const val OA_PACKAGE = "com.epoint.workplatform.epoint.oa"

        /** 目标页特征文本：出现任一即视为已进入目标页 */
        private val TARGET_PAGE_MARKS = listOf("上班签入", "下班签出", "中途签到")

        /** 第一步：底部「首页」tab */
        private val HOME_TAB_KEYS = listOf("首页")

        /** 第二步：首页里的考勤入口关键词 */
        private val ENTRY_KEYWORDS = listOf("考勤", "签到", "打卡")

        private var instance: TriggerAccessibilityService? = null

        fun isConnected(): Boolean = instance != null

        /** 拉起 OA 后调用：请求自动进入打卡页（幂等，到达后自动停止）。 */
        fun requestAutoEnter() {
            instance?.scheduleAutoEnter()
        }
    }

    /** 导航阶段 */
    @Volatile private var stage = Stage.INIT
    private enum class Stage { INIT, NEED_HOME, NEED_ENTRY, DONE }

    private val handler = Handler(Looper.getMainLooper())
    private val pending = AtomicBoolean(false)
    private val lastClickAt = AtomicLong(0L)
    private var lastClickKey = ""
    @Volatile private var enteredEntryAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "无障碍服务已连接")
    }

    private fun scheduleAutoEnter() {
        stage = Stage.NEED_HOME
        pending.set(true)
        handler.post { step() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !pending.get()) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != OA_PACKAGE) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> handler.post { step() }
        }
    }

    private fun step() {
        if (!pending.get()) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != OA_PACKAGE) return

        // 到达打卡页？
        if (findValid(root, TARGET_PAGE_MARKS) != null) {
            pending.set(false)
            stage = Stage.DONE
            Log.i(TAG, "已到达目标页，自动跳转完成")
            return
        }

        when (stage) {
            Stage.NEED_HOME -> {
                val home = findValid(root, HOME_TAB_KEYS)
                if (home != null && click(home, "home")) {
                    stage = Stage.NEED_ENTRY   // 点了首页就进入下一步等渲染
                    enteredEntryAt = System.currentTimeMillis()
                    Log.i(TAG, "已点击底部「首页」tab，等待首页渲染")
                } else {
                    Log.i(TAG, "未找到目标 tab，尝试直接找目标入口")
                    stage = Stage.NEED_ENTRY
                    enteredEntryAt = System.currentTimeMillis()
                }
            }
            Stage.NEED_ENTRY -> {
                // 刚切到本阶段 2 秒内不点（等 H5 渲染，避免在旧页面误触）
                if (System.currentTimeMillis() - enteredEntryAt < 2_000L) return
                val entry = findEntry(root)
                if (entry != null) {
                    if (click(entry, "entry")) {
                        Log.i(TAG, "已点击目标入口: text=${entry.text}")
                    }
                } else {
                    Log.i(TAG, "未找到目标入口，等待界面变化重试")
                }
            }
            else -> {}
        }
    }

    /** 点击节点：自身不可点则向上找最近可点击祖先；再不行手势点中心 */
    private fun click(n: AccessibilityNodeInfo, key: String): Boolean {
        val now = System.currentTimeMillis()
        if (key == lastClickKey && now - lastClickAt.get() < 3_000L) return false   // 节流
        lastClickKey = key
        lastClickAt.set(now)
        var target: AccessibilityNodeInfo? = n
        while (target != null && !target.isClickable) target = target.parent
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return gestureClick(n)
    }

    /** 命中关键词、矩形有效（祖先链可点击由 click() 负责上溯） */
    private fun findClickableValid(root: AccessibilityNodeInfo, keys: List<String>): AccessibilityNodeInfo? =
        findValid(root, keys)

    /** 考勤入口：命中关键词且不在底部导航区（排除「首页」等 tab 自身） */
    private fun findEntry(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val screenH = resources.displayMetrics.heightPixels
        return findValid(root, ENTRY_KEYWORDS) { n ->
            val r = Rect(); n.getBoundsInScreen(r)
            r.centerY() < screenH * 0.9   // 底部 10% 是导航栏，跳过
        }
    }

    private fun findValid(
        root: AccessibilityNodeInfo,
        keys: List<String>,
        extra: ((AccessibilityNodeInfo) -> Boolean)? = null
    ): AccessibilityNodeInfo? {
        if (matches(root, keys) && isValidRect(root) && (extra == null || extra(root))) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            findValid(child, keys, extra)?.let { return it }
        }
        return null
    }

    private fun matches(n: AccessibilityNodeInfo, keys: List<String>): Boolean {
        val t = n.text?.toString() ?: ""
        val d = n.contentDescription?.toString() ?: ""
        return keys.any { t.contains(it) || d.contains(it) }
    }

    /** 屏幕矩形有效性：宽高为正且在屏内（排除 left>right 的隐藏节点） */
    private fun isValidRect(n: AccessibilityNodeInfo): Boolean {
        val r = Rect(); n.getBoundsInScreen(r)
        return r.left >= 0 && r.top >= 0 && r.right > r.left && r.bottom > r.top
    }

    /** 手势派发单击节点中心 */
    private fun gestureClick(n: AccessibilityNodeInfo): Boolean {
        val r = Rect(); n.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 120)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }
}
