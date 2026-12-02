package io.github.gcbond.openhc

import android.app.Application
import io.github.gcbond.openhc.diagnostics.LogRecorder
import io.github.gcbond.openhc.startup.ProjectionSurfacer
import io.github.gcbond.openhc.wireless.LePairingNames
import io.github.gcbond.openhc.wifi.CarHotspotAuto
import io.github.gcbond.openhc.wifi.ScanPause
import io.github.gcbond.openhc.wifi.createCarHotspotAuto
import io.github.gcbond.openhc.wifi.createScanPause
import io.github.gcbond.openhc.wireless.WirelessController

class OpenHcApp : Application() {

    private val wirelessLazy = lazy {
        WirelessController(
            this,
            // 车机不支持有线：五个回调恒为「没有有线」，签名保留（与 B 定制包一致）。
            wiredActive = { false },
            wiredWaitingForPhone = { false },
            stopWiredWaiting = {},
            resumeWiredWaiting = {},
            phoneOnCable = { false },
        ).also { controller ->
            controller.addHostListener { surfacer.onStateChanged() }
        }
    }

    /** 无线投屏的总调度，进程内唯一。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    /** 「连接时暂停车机 WiFi 扫描」（可选，默认关）。 */
    internal val scanPause: ScanPause by lazy { createScanPause(this) }

    /** 「自动打开车机热点」（可选，默认关）。 */
    internal val carHotspotAuto: CarHotspotAuto by lazy { createCarHotspotAuto(this) }

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun onCreate() {
        super.onCreate()
        // 一启动就开始记自己的日志（「设置 → 诊断 → 导出诊断日志」用），越早越能把启动过程记全。
        LogRecorder.start(this)
        registerActivityLifecycleCallbacks(uiVisibility)
        // 「补全手机蓝牙配对」上次没改回去的车机蓝牙名称（进程中途没了）：现在改回去，蓝牙关着就等它打开。
        LePairingNames.restoreIfNeeded(this, "应用启动")
        // 上次暂停了车机 WiFi 扫描、没来得及恢复（进程中途没了）：现在恢复。
        scanPause.recover("应用启动")
        // 上次自动打开的车机热点没来得及关：现在关掉。
        carHotspotAuto.recover("应用启动")
    }
}
