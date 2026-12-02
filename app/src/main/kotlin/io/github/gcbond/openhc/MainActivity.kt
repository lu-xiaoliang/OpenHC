package io.github.gcbond.openhc

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.PendingSetting
import io.github.gcbond.openhc.settings.ReconnectReminder
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.ui.HomeActions
import io.github.gcbond.openhc.ui.HomeScreen
import io.github.gcbond.openhc.ui.OpenHcTheme
import io.github.gcbond.openhc.ui.Palette
import io.github.gcbond.openhc.ui.ProjectionScreen
import io.github.gcbond.openhc.ui.ReconnectReminderDialog
import io.github.gcbond.openhc.ui.SettingsScreen
import io.github.gcbond.openhc.ui.WirelessActions
import io.github.gcbond.openhc.ui.pendingSettingsSnapshot
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在无线前台服务里，界面关掉不影响。
 *
 * 车机不支持有线：本界面只有无线连接，没有插线启动链、没有 VPN 授权（对齐比亚迪定制包）。
 * 首页仍用 [HomeScreen] 的骨架，但有线状态恒为 [ConnectionUiState] 空闲、有线操作都是 no-op；
 * 投屏页显示的是无线画面。
 *
 * 开机自动打开：设置打开后，开机广播接收器打开本界面，这里当作「界面回到前台」让无线看要不要自动连手机
 * （见 [WirelessController.onAppForeground]）；「开机静默连接」开着时手机连上后用 SHOW_PROJECTION 把本界面带到前台，
 * 这时不开始任何连接，投屏页由无线状态自己切过去。
 *
 * 开始之前要的授权按顺序拿：通知权限（安卓 13 起，只问一次，拒绝了也照常连接）→ 录音权限（开着车机麦克风时，
 * 只自动问一次，拒绝了照常连接、不声明麦克风），然后走无线扫码（[WirelessStartFlow]）。
 */
class MainActivity : ComponentActivity() {

    private lateinit var settings: AppSettings
    private val wireless: WirelessController get() = (application as OpenHcApp).wireless

    /** 无线连接开始前申请权限；结果回调要在 onCreate 之前注册，所以在构造时创建。 */
    private val wirelessStart = WirelessStartFlow(this) { wireless }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { askNextPermission() }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Log.i(TAG, "用户没有给录音权限：这次不声明车机麦克风")
                Toast.makeText(this, R.string.mic_permission_denied, Toast.LENGTH_LONG).show()
            }
            askNextPermission()
        }

    override fun onResume() {
        super.onResume()
        CarHome.attach(this)
        // 记下底部导航栏的实际高度（不管此刻显不显示），「全屏显示」关时按它让出画面、算声明尺寸。
        window.decorView.post {
            val insets = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView) ?: return@post
            val bar = insets.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
            if (bar > 0) io.github.gcbond.openhc.connection.DisplayArea.measuredNavigationBarHeight = bar
        }
    }

    override fun onPause() {
        CarHome.detach(this)
        super.onPause()
    }

    /**
     * 界面没处理的方向盘、媒体键交给 [io.github.gcbond.openhc.input.MediaKeys]：有能发键的连接时转给手机并吃掉，
     * 系统就不再把它派给别的媒体应用；没有连接时照常交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean =
        io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean =
        io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        Palette.dark = settings.darkTheme
        val identity = IdentityLoader.load(this)
        // 车机不支持有线：HomeActions 只保留无线会用到的 onStart、停止、重置信任库；其余有线操作是 no-op。
        val actions = HomeActions(
            onStart = { askNextPermission() },
            onStop = { wireless.stop() },
            onRetryNow = {},
            onGrantVpn = {},
            onResetTrustStore = { wireless.resetTrustStoreAndStart() },
            phonePlugged = { false },
        )
        setContent {
            OpenHcTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Palette.Background) {
                    AppRoot(settings, identity, actions, wireless, wirelessStart)
                }
            }
        }
        if (savedInstanceState == null) handleLaunch(intent)
    }

    override fun onStart() {
        super.onStart()
        wireless.onAppForeground()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: android.content.Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            Log.i(TAG, "开机自动打开：按「界面回到前台」让无线看要不要自动连手机")
            wireless.onAppForeground()
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            Log.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        } else {
            Log.i(TAG, "界面打开")
        }
    }

    /** 开始前的运行时权限按顺序问，每样只自动问一次；问完（同意与否）接着开无线。 */
    private fun askNextPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            settings.notificationPermissionAsked = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val audio = AudioPreferences(this)
        if (audio.micEnabled && !audio.micPermissionAsked && !MicPermission.granted(this)) {
            audio.micPermissionAsked = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        wirelessStart.start()
    }

    private companion object {
        const val TAG = "OpenHC-App"
    }
}

private enum class Screen { HOME, SETTINGS, PROJECTION }

@Composable
private fun AppRoot(
    settings: AppSettings,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    wireless: WirelessController,
    wirelessStart: WirelessStartFlow,
) {
    // 车机不支持有线：有线状态恒为空闲，首页的有线分支永远不触发，投屏页只显示无线画面。
    val wiredState = ConnectionUiState()
    val wState by wireless.state.collectAsState()
    val wDecoder by wireless.decoder.collectAsState()
    val wTouchResets by wireless.touchResets.collectAsState()
    val wirelessProjecting = wState.phase == WirelessPhase.PROJECTING
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    // 已经自动切到投屏页的那次连接：用户按返回回到首页后，同一次连接不再强拉回去。
    var autoShownWireless by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    // 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。
    var settingsOnEntry by remember { mutableStateOf<Map<PendingSetting, String>?>(null) }
    var reconnectReminder by remember { mutableStateOf<List<PendingSetting>>(emptyList()) }
    var reminderWhileProjecting by remember { mutableStateOf(false) }
    val openSettings = {
        settingsOnEntry = pendingSettingsSnapshot(context, settings)
        screen = Screen.SETTINGS
    }

    LaunchedEffect(wState.phase, wState.attempt) {
        when {
            wirelessProjecting && autoShownWireless != wState.attempt -> {
                autoShownWireless = wState.attempt
                screen = Screen.PROJECTION
            }
            // 投屏结束回首页。
            screen == Screen.PROJECTION && !wirelessProjecting -> screen = Screen.HOME
        }
    }
    // 设置可能改了：空闲时照回到前台一样看要不要自动连接；正在进行的连接不重开，改动要重新连接才生效，提醒一下。
    val closeSettings = {
        val before = settingsOnEntry
        settingsOnEntry = null
        if (before != null) {
            reconnectReminder = ReconnectReminder.changed(
                before,
                pendingSettingsSnapshot(context, settings),
                wiredActive = false,
                wirelessActive = ReconnectReminder.wirelessUsesOldSettings(wState.phase),
            )
            reminderWhileProjecting = wirelessProjecting
        }
        wireless.onSettingsClosed()
        screen = Screen.HOME
    }
    // 返回键：设置页、投屏页都回首页；投屏时连接保持，可以再回到投屏画面。
    BackHandler(enabled = screen != Screen.HOME) {
        if (screen == Screen.SETTINGS) closeSettings() else screen = Screen.HOME
    }

    when (screen) {
        Screen.HOME -> HomeScreen(
            wired = wiredState,
            wireless = wState,
            identity = identity,
            actions = actions,
            wirelessActions = WirelessActions(
                onStart = wirelessStart::start,
                onStop = wireless::stop,
                onShowProjection = {
                    if (wirelessProjecting) screen = Screen.PROJECTION
                },
                onOpenSettings = openSettings,
                onOpenAppSettings = wirelessStart::openAppSettings,
                onEnableBluetooth = wirelessStart::requestEnableBluetooth,
                onResetTrustStore = wireless::resetTrustStoreAndStart,
            ),
            onShowProjection = {},
            onOpenSettings = openSettings,
        )
        Screen.SETTINGS -> {
            val screenSpec = remember {
                io.github.gcbond.openhc.connection.DisplayArea.screenFor(context, settings.fullScreen, settings.keepBottomBar)
            }
            val systemBluetooth = remember { DeviceInfo.systemBluetoothAddress() }
            SettingsScreen(settings, screenSpec, systemBluetooth, onBack = closeSettings)
        }
        Screen.PROJECTION -> ProjectionScreen(wState.projection, wDecoder, wTouchResets, onInput = wireless::sendInput)
    }
    if (reconnectReminder.isNotEmpty() && screen == Screen.HOME) {
        ReconnectReminderDialog(reconnectReminder, reminderWhileProjecting) { reconnectReminder = emptyList() }
    }
}
