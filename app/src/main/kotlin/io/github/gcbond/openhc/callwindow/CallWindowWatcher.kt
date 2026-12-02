package io.github.gcbond.openhc.callwindow

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import io.github.gcbond.openhc.platform.log.Log
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 通话时把车机自己的蓝牙电话界面收起来的逻辑（对应比亚迪定制包的同名对象）。
 *
 * 思路：原生无障碍服务只在通话期间「瞄」窗口，看到像电话的窗口弹出来，就用系统返回键收一次；
 * 最多按两次，且两次之间隔 [BACK_INTERVAL_MILLIS]，避免连按把投屏也退掉。
 * 如果这通电话本来就是从原车通讯界面拨的（不是从投屏里拨的），完全不插手——那是车主自己的电话，
 * 我们按返回会把人家的通话流程弄乱。
 *
 * 本对象不读取任何窗口文字内容，只看窗口的包名和类型。
 */
object CallWindowWatcher {
    private const val TAG = "OpenHC-CallWin"
    private const val BACK_INTERVAL_MILLIS = 900L
    private const val LOG_INTERVAL_MILLIS = 1000L
    private const val MAX_BACKS = 2

    /** 车机电话界面的包名/类名里常见的片段。 */
    private val PHONE_HINTS = listOf("callui", "byd.bt", "incall", "phone", "dialer", "telephony")

    @Volatile
    private var active: Boolean = false
    private var attemptId: Int = 0
    private val backs = AtomicInteger()
    private val lastBackAt = AtomicLong()
    private val lastLogAt = AtomicLong()

    /** 这通电话是不是从原车界面拨的——由最近一次窗口扫描决定。 */
    @Volatile
    private var originalDial: Boolean = false
    private var toldOriginal: Boolean = false

    /** 无障碍服务是否在系统「已启用的服务」里。设置页和通话开始时都用它判断。 */
    fun isServiceEnabled(context: Context): Boolean {
        val component = ComponentName(context, CallWindowService::class.java)
        val flattened = component.flattenToString()
        val short = component.flattenToShortString()
        val setting = try {
            Settings.Secure.getString(context.contentResolver, "enabled_accessibility_services")
        } catch (e: RuntimeException) {
            null
        } ?: return false
        return setting.split(':').any { item ->
            item.equals(flattened, ignoreCase = true) || item.equals(short, ignoreCase = true)
        }
    }

    fun getOriginalDial(): Boolean = originalDial

    private fun looksLikePhone(className: String?, packageName: String?): Boolean {
        val pkg = packageName ?: ""
        return PHONE_HINTS.any { hint ->
            className?.contains(hint, ignoreCase = true) == true || pkg.contains(hint, ignoreCase = true)
        }
    }

    /** 只看应用窗口：若最上面是车机自己的电话界面，标记这通是原车拨的。 */
    private fun updateTopApplication(windows: List<AccessibilityWindowInfo>?, ownPackage: String) {
        val list = windows ?: return
        for (window in list) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val pkg = try {
                window.root?.packageName?.toString()
            } catch (e: RuntimeException) {
                null
            }
            if (!pkg.isNullOrEmpty() && pkg != ownPackage && looksLikePhone(pkg, null)) {
                originalDial = true
                return
            }
        }
        originalDial = false
    }

    /** 无障碍事件回调：发现像电话的窗口弹出来时，按一次返回把它收起来。 */
    fun onEvent(event: AccessibilityEvent, service: AccessibilityService, back: () -> Unit) {
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return

        val now = SystemClock.elapsedRealtime()
        val ownPackage = service.applicationContext?.packageName ?: return
        val windows = try {
            service.windows
        } catch (e: RuntimeException) {
            null
        }
        updateTopApplication(windows, ownPackage)
        if (!active) return

        val logThis = now - lastLogAt.get() >= LOG_INTERVAL_MILLIS
        if (logThis) lastLogAt.set(now)

        val sb = StringBuilder()
        var phoneWindow: AccessibilityWindowInfo? = null
        if (windows != null) {
            for (window in windows) {
                val pkg = try {
                    window.root?.packageName?.toString()
                } catch (e: RuntimeException) {
                    null
                }
                val typeText = when (window.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> "应用"
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "输入法"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "系统"
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "无障碍层"
                    else -> "类型${window.type}"
                }
                val bounds = Rect()
                try {
                    window.getBoundsInScreen(bounds)
                } catch (e: RuntimeException) {
                    // 取不到边界不影响判断
                }
                if (logThis) {
                    sb.append('[').append(pkg).append(' ').append(typeText)
                        .append(' ').append(bounds.width()).append('x').append(bounds.height())
                        .append('@').append(bounds.left).append(',').append(bounds.top).append("] ")
                }
                if (phoneWindow == null && pkg != ownPackage &&
                    looksLikePhone(pkg, event.className?.toString())
                ) {
                    phoneWindow = window
                }
            }
        }
        val eventPkg = event.packageName?.toString()
        val eventClassName = event.className?.toString()
        val eventFromPhone = eventPkg != ownPackage && looksLikePhone(eventClassName, eventPkg)
        if (logThis && sb.isNotEmpty()) Log.i(TAG, "[$attemptId] 通话中的窗口：$sb")

        if (!eventFromPhone && phoneWindow == null) return
        if (originalDial) {
            if (!toldOriginal) {
                toldOriginal = true
                Log.i(TAG, "[$attemptId] 这通是原车界面拨的，不按返回（原车电话界面留给车主自己收）")
            }
            return
        }
        if (backs.get() >= MAX_BACKS) {
            if (logThis) Log.i(TAG, "[$attemptId] 这通电话已经按过 2 次返回，不再按")
            return
        }
        if (now - lastBackAt.get() < BACK_INTERVAL_MILLIS) return
        lastBackAt.set(now)
        val n = backs.incrementAndGet()
        val cls = eventClassName?.substringAfterLast('.', "") ?: ""
        Log.i(TAG, "[$attemptId] 按第 $n 次返回收起原车电话界面（$eventPkg / $cls）")
        back()
    }

    fun onServiceConnected() {
        Log.i(TAG, "无障碍服务绑上了（原车通话窗可以收起来了）")
    }

    fun onServiceDisconnected(reason: String) {
        Log.i(TAG, "无障碍服务没绑上：$reason")
    }

    /** 通话开始/结束时由 [io.github.gcbond.openhc.audio.AudioOutput] 调用。 */
    fun setCallActive(active: Boolean, attemptId: Int, context: Context?) {
        this.active = active
        if (active) {
            this.attemptId = attemptId
            backs.set(0)
            lastBackAt.set(0)
            lastLogAt.set(0)
            toldOriginal = false
            val prefix = if (originalDial) "原车界面拨的（我们完全不插手）" else "投屏里拨的（该我们想办法把声音弄到车机）"
            if (context != null) {
                val bound = CallWindowService.bound
                val enabled = isServiceEnabled(context)
                val status = when {
                    bound -> "绑上了（能收窗口事件）"
                    enabled -> "设置里开着但没绑上（覆盖安装 / 进程重启后常见，要在设置里关一次再打开）"
                    else -> "没开启（开了才会帮它按返回）"
                }
                Log.i(TAG, "[$attemptId] 通话开始：这通是 $prefix；瞄原车电话界面；无障碍服务$status")
                if (!bound) A11yNotice.notifyNotBound(context)
            } else {
                Log.i(TAG, "[$attemptId] 通话开始：这通是 $prefix；瞄原车电话界面")
            }
        } else {
            Log.i(TAG, "[$attemptId] 通话结束：停止瞄原车电话界面（这通按了 ${backs.get()} 次返回）")
        }
    }
}
