package io.github.gcbond.openhc.callwindow

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/** 系统无障碍服务：只在窗口变化时把事件交给 [CallWindowWatcher]，由它决定要不要按返回。 */
class CallWindowService : AccessibilityService() {
    companion object {
        /** 服务是否真的和系统绑上了（设置里开关为开不等于绑上，覆盖安装后会脱绑）。 */
        @Volatile
        var bound: Boolean = false
            private set
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        CallWindowWatcher.onEvent(event, this) { performGlobalAction(GLOBAL_ACTION_BACK) }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        bound = true
        CallWindowWatcher.onServiceConnected()
    }

    override fun onDestroy() {
        bound = false
        CallWindowWatcher.onServiceDisconnected("服务被销毁（多半是应用被更新或进程被杀）")
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        bound = false
        CallWindowWatcher.onServiceDisconnected("系统解绑（多半是应用被更新或进程被杀）")
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        // 系统打断，无需处理
    }
}
