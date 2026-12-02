package io.github.gcbond.openhc.startup

import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 开机静默连接：开机分流、后台等待建立没有、什么时候把界面带到前台。车机不支持有线，只有无线一条路。 */
class SilentConnectPolicyTest {

    private val booleans = listOf(false, true)

    @Test
    fun silentOffKeepsTheOldBootPathForEveryInput() {
        for (identity in booleans) for (permissions in booleans) for (hotspot in booleans) {
            assertEquals(
                BootRoute.OPEN_UI,
                SilentConnectPolicy.route(
                    silent = false, identityLoaded = identity,
                    wirelessPermissionsGranted = permissions, hotspotSupported = hotspot,
                ),
                "身份参数=$identity 权限=$permissions 本地热点=$hotspot",
            )
        }
    }

    @Test
    fun withoutLocalHotspotOpensTheUi() {
        // 安卓 8.0 以下没有本地热点、用不了无线：打开界面说明（车机不支持有线，没有等插线这条路）。
        assertEquals(BootRoute.UI_FOR_NO_WIRELESS, route(hotspotSupported = false))
        assertEquals(BootRoute.UI_FOR_NO_WIRELESS, route(hotspotSupported = false, wirelessPermissionsGranted = false))
        assertTrue(BootRoute.UI_FOR_NO_WIRELESS.opensUi)
    }

    @Test
    fun silentWaitsInTheBackgroundWhenNothingIsMissing() {
        assertEquals(BootRoute.SILENT_WIRELESS, route())
        assertFalse(BootRoute.SILENT_WIRELESS.opensUi)
    }

    @Test
    fun whatOnlyTheUiCanFixOpensTheUi() {
        assertEquals(BootRoute.UI_FOR_IDENTITY, route(identityLoaded = false))
        assertEquals(BootRoute.UI_FOR_PERMISSIONS, route(wirelessPermissionsGranted = false))
        for (r in listOf(BootRoute.OPEN_UI, BootRoute.UI_FOR_IDENTITY, BootRoute.UI_FOR_NO_WIRELESS, BootRoute.UI_FOR_PERMISSIONS)) {
            assertTrue(r.opensUi, "$r")
        }
    }

    @Test
    fun wirelessStandsByWhenAutoConnectIsReady() {
        val route = BootRoute.SILENT_WIRELESS
        assertEquals(SilentCheck.PENDING, SilentConnectPolicy.check(route, snapshot(), deadlineReached = false), "还没判断过")
        assertEquals(SilentCheck.OPEN_UI, SilentConnectPolicy.check(route, snapshot(), deadlineReached = true))
        // 都准备好了：待命，等手机蓝牙连上时系统把本应用叫起来。
        assertEquals(SilentCheck.STANDBY, SilentConnectPolicy.check(route, snapshot(hold = AutoHold.READY), deadlineReached = false))
        // 车机开机时蓝牙常比应用晚：先接着看，到点就待命。
        assertEquals(SilentCheck.PENDING, SilentConnectPolicy.check(route, snapshot(hold = AutoHold.BLUETOOTH_OFF), deadlineReached = false))
        assertEquals(SilentCheck.STANDBY, SilentConnectPolicy.check(route, snapshot(hold = AutoHold.BLUETOOTH_OFF), deadlineReached = true))
        // 前台服务进了前台：等上了。
        assertEquals(SilentCheck.WAITING, SilentConnectPolicy.check(route, snapshot(wirelessWaiting = true), deadlineReached = false))
        // 只有界面能补上的：打开界面，由首页说明。（HOTSPOT_UNSUPPORTED 前移到 route，这里走默认分支。）
        for (hold in listOf(
            AutoHold.HOTSPOT_UNSUPPORTED, AutoHold.NO_KNOWN_PHONE, AutoHold.OVERLAY_MISSING, AutoHold.DISABLED,
            AutoHold.BLUETOOTH_ADDRESS_MISSING, AutoHold.PERMISSIONS_MISSING, AutoHold.IDENTITY_MISSING, AutoHold.START_FAILED,
        )) {
            assertEquals(SilentCheck.OPEN_UI, SilentConnectPolicy.check(route, snapshot(hold = hold), deadlineReached = false), "$hold")
        }
    }

    @Test
    fun uiRoutesNeverWaitInTheBackground() {
        for (r in listOf(BootRoute.OPEN_UI, BootRoute.UI_FOR_IDENTITY, BootRoute.UI_FOR_NO_WIRELESS, BootRoute.UI_FOR_PERMISSIONS)) {
            assertEquals(SilentCheck.OPEN_UI, SilentConnectPolicy.check(r, snapshot(wirelessWaiting = true), false), "$r")
        }
    }

    @Test
    fun outcomeNamesWhatIsWaiting() {
        assertEquals(BootOutcome.SILENT_WIRELESS, SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.WAITING))
        assertEquals(BootOutcome.SILENT_STANDBY, SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.STANDBY))
        assertNull(SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.PENDING))
        assertNull(SilentConnectPolicy.outcome(BootRoute.SILENT_WIRELESS, SilentCheck.OPEN_UI), "打开界面那条路自己记结果")
        assertNull(SilentConnectPolicy.outcome(BootRoute.OPEN_UI, SilentCheck.WAITING))
    }

    // ---------------------------------------------------------------- 带到前台

    @Test
    fun surfacesWhenProjectionStartsInTheBackground() {
        val tracker = SilentSurfaceTracker()
        assertNull(tracker.see(wireless = WirelessPhase.CONNECTING, wirelessAttempt = 1))
        assertEquals(
            SilentSurfaceTracker.Surface(attempt = 1, what = SilentSurfaceTracker.What.PROJECTION),
            tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 1),
        )
        assertNull(tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 1), "同一次连接只带一次")
    }

    @Test
    fun nextConnectionSurfacesAgain() {
        val tracker = SilentSurfaceTracker()
        assertTrue(tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 1) != null)
        assertNull(tracker.see(wireless = WirelessPhase.IDLE, wirelessAttempt = 1))
        assertEquals(
            SilentSurfaceTracker.Surface(attempt = 2, what = SilentSurfaceTracker.What.PROJECTION),
            tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 2),
            "手机断开后回连上来是新的一次",
        )
    }

    @Test
    fun aVisibleUiIsLeftAloneEvenAfterTheDriverLeaves() {
        val tracker = SilentSurfaceTracker()
        assertNull(tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 1, uiVisible = true), "界面在前台时自己切到投屏页")
        assertNull(tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 1, uiVisible = false), "车主按了主页键离开：同一次连接不再拉回来")
    }

    @Test
    fun silentOffNeverSurfacesAndIsAskedOnlyWhenNeeded() {
        val tracker = SilentSurfaceTracker()
        var asked = 0
        val off = { asked++; false }
        assertNull(tracker.see(wireless = WirelessPhase.CONNECTING, wirelessAttempt = 1, silent = off))
        assertEquals(0, asked, "没有要带的事，不读设置")
        assertNull(tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 1, uiVisible = true, silent = off))
        assertEquals(0, asked, "界面在前台，不读设置")
        assertNull(tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 2, silent = off))
        assertEquals(1, asked)
        assertNull(tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 2, silent = { true }), "静默关着时看过的也算看过")
    }

    @Test
    fun screensTheDriverMustSeeAlsoSurface() {
        val tracker = SilentSurfaceTracker()
        assertEquals(
            SilentSurfaceTracker.What.PIN,
            tracker.see(wireless = WirelessPhase.CONNECTING, wirelessStep = WirelessStep.AUTH_PAIRING, wirelessAttempt = 1)?.what,
            "没配对过的手机靠广播找到车机，要输车机上的连接码",
        )
        assertNull(tracker.see(wireless = WirelessPhase.CONNECTING, wirelessStep = WirelessStep.AUTH_TRUSTED, wirelessAttempt = 2))
        assertEquals(
            SilentSurfaceTracker.What.PROJECTION,
            tracker.see(wireless = WirelessPhase.PROJECTING, wirelessAttempt = 3)?.what,
        )
    }

    private fun route(
        identityLoaded: Boolean = true,
        wirelessPermissionsGranted: Boolean = true,
        hotspotSupported: Boolean = true,
    ) = SilentConnectPolicy.route(true, identityLoaded, wirelessPermissionsGranted, hotspotSupported)

    private fun snapshot(
        wirelessWaiting: Boolean = false,
        hold: AutoHold? = null,
    ) = SilentSnapshot(wirelessWaiting, hold)

    private fun SilentSurfaceTracker.see(
        wireless: WirelessPhase = WirelessPhase.IDLE,
        wirelessStep: WirelessStep? = null,
        wirelessAttempt: Int = 0,
        uiVisible: Boolean = false,
        silent: () -> Boolean = { true },
    ) = observe(uiVisible, wireless, wirelessStep, wirelessAttempt, silent)
}
