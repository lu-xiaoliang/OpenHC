package io.github.gcbond.openhc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.WirelessNotice
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState

/**
 * 首页操作。车机不支持有线：这里的字段全部保留以维持调用签名，
 * 但纯无线首页只会用到 wirelessActions，本类里的回调不再从首页触发。
 */
internal class HomeActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onRetryNow: () -> Unit,
    val onGrantVpn: () -> Unit,
    val onResetTrustStore: () -> Unit,
    val phonePlugged: () -> Boolean,
)

/** 内容宽到这个值，等扫码时二维码和说明左右排。 */
private val WIDE_CARD_MIN = 640.dp

/**
 * 首页：顶栏左边应用名、正中深浅色切换、右边「设置」；下面一张「连接手机」卡片，页脚是当前模式和版本。
 * 车机不支持有线：卡片只有扫码一种连法，空闲显示「开始连接」，连接中显示无线状态（等扫码时是二维码）。
 * [wired] 与 [actions] 仅为兼容调用签名保留，纯无线首页不使用。窄屏整页滚动。
 */
@Composable
internal fun HomeScreen(
    wired: ConnectionUiState,
    wireless: WirelessUiState,
    identity: IdentityLoader.Result,
    actions: HomeActions,
    wirelessActions: WirelessActions,
    onShowProjection: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { WirelessPreferences(context) }
    val identityLoaded = identity is IdentityLoader.Result.Loaded
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .systemBarsPadding(),
    ) {
        val compact = maxHeight < Dimens.CompactHeight
        val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val wide = maxWidth - side * 2 >= WIDE_CARD_MIN
        // 够高才让卡片撑满一屏（二维码按剩下的空间取大小）；竖屏小屏整页滚动。
        val fill = wide || maxHeight >= maxWidth
        val gap = if (compact) 12.dp else 20.dp
        CompositionLocalProvider(LocalCompact provides compact) {
            Column(
                Modifier
                    .fillMaxSize()
                    .then(if (fill) Modifier else Modifier.verticalScroll(rememberScrollState()))
                    .padding(horizontal = side),
            ) {
                HomeTopBar(onOpenSettings, Modifier.padding(top = if (compact) 10.dp else 18.dp))
                IdentityHomeNotice(identity, Modifier.padding(top = gap))
                WifiRestoreCard(Modifier.padding(top = gap))
                HomeBanners(wireless, wirelessActions, Modifier.padding(top = gap))
                ConnectCard(
                    wireless,
                    identityLoaded,
                    wirelessActions,
                    fillHeight = fill,
                    wide = wide,
                    modifier = (if (fill) Modifier.weight(1f) else Modifier)
                        .fillMaxWidth()
                        .padding(top = gap, bottom = if (compact) 8.dp else 12.dp),
                )
                HomeFooter(prefs)
            }
        }
    }
}

/** 顶栏：左边「设置」（靠近驾驶位，和设置页的「返回」同一位置），正中深浅色切换，右边应用标记和名称。 */
@Composable
private fun HomeTopBar(onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
    TopBar(
        start = { TopBarButton(stringResource(R.string.action_settings), onOpenSettings, modifier = Modifier.padding(start = HomeKeyAvoidance), glyph = Glyphs.Gear) },
        end = {
            AppMark()
            PageTitle(stringResource(R.string.app_name))
        },
        modifier = modifier,
    )
}

/**
 * 首页的卡片：无线在进行就显示无线的状态（等扫码时是二维码），空闲就是扫码一种连法和「开始连接」。
 * 除了等扫码，都是居中排：大图标、状态、一两句说明、按钮；内容少时在卡片里上下居中，多了能滚动。
 */
@Composable
private fun ConnectCard(
    wireless: WirelessUiState,
    identityLoaded: Boolean,
    wirelessActions: WirelessActions,
    fillHeight: Boolean,
    wide: Boolean,
    modifier: Modifier,
) {
    CardBox(modifier) {
        when {
            wireless.phase != WirelessPhase.IDLE -> {
                val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
                if (qr != null) {
                    WirelessScanContent(wireless, qr, wirelessActions, fillHeight, wide)
                } else {
                    Hero(
                        fillHeight,
                        top = { StatusHead(Glyphs.Wifi, wirelessPhaseTitle(wireless)) },
                        body = { WirelessStatusBody(wireless) },
                        buttons = { WirelessActiveButtons(wireless, wirelessActions) },
                    )
                }
            }
            else -> Hero(
                fillHeight,
                top = { ScanWay() },
                body = { IdleLines(wireless) },
                buttons = { WirelessIdleButtons(wireless, identityLoaded, wirelessActions) },
                buttonsFirst = true,
            )
        }
    }
}

/**
 * 居中的一屏：[top]（大图标和状态，或连法），[body]（说明），[buttons]。[buttonsFirst] 时按钮紧跟在 [top] 下面、
 * 说明放最后（空闲时「开始连接」要显眼）。[fillHeight] 时在卡片里上下居中，内容多了能滚动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.Hero(
    fillHeight: Boolean,
    top: @Composable ColumnScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
    buttons: @Composable () -> Unit,
    buttonsFirst: Boolean = false,
) {
    val compact = LocalCompact.current
    val gap = if (compact) 14.dp else 24.dp
    val buttonRow: @Composable () -> Unit = {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { buttons() }
    }
    val content: @Composable ColumnScope.() -> Unit = {
        top()
        Spacer(Modifier.height(gap))
        CompositionLocalProvider(LocalCenteredText provides true) {
            if (buttonsFirst) {
                buttonRow()
                Spacer(Modifier.height(gap / 2))
                body()
            } else {
                body()
                Spacer(Modifier.height(gap))
                buttonRow()
            }
        }
    }
    if (fillHeight) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                content = content,
            )
        }
    } else {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/** 进行中的状态：大图标，下面状态。 */
@Composable
private fun StatusHead(glyph: ImageVector, title: String) {
    val compact = LocalCompact.current
    IconTile(glyph, large = true)
    Text(
        title,
        style = UiType.cardTitle(compact),
        color = Palette.Text,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
    )
}

/** 空闲：唯一的连法——扫码连接。 */
@Composable
private fun ScanWay() {
    WayTile(
        Glyphs.Wifi,
        stringResource(R.string.home_way_scan_title),
        stringResource(R.string.home_way_scan_text),
        Modifier.widthIn(max = WAY_TILE_MAX).fillMaxWidth(),
    )
}

private val WAY_TILE_MAX = 380.dp

/** 一种连法：上面大图标，下面名称和一句话，居中。 */
@Composable
private fun WayTile(glyph: ImageVector, title: String, text: String, modifier: Modifier) {
    val compact = LocalCompact.current
    Column(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.SegmentBackground)
            .padding(horizontal = 20.dp, vertical = if (compact) 16.dp else 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        IconTile(glyph, large = true)
        Text(
            title,
            style = UiType.cardTitle(compact).copy(fontSize = UiType.rowTitle(compact).fontSize * 1.15f),
            color = Palette.Text,
            modifier = Modifier.padding(top = if (compact) 10.dp else 14.dp),
        )
        Text(
            text,
            style = UiType.rowSummary(compact),
            color = Palette.Muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** 空闲时的小字：车机蓝牙和无线方式，自动连接的情况（只是说明的那些）。要处理的事在上方提示条里。 */
@Composable
private fun IdleLines(wireless: WirelessUiState) {
    Line(stringResource(R.string.wireless_tagline) + " " + wirelessNetworkText(wireless), Palette.Muted)
    WirelessIdleLines(wireless)
}

/**
 * 空闲时要车主注意的事，放在卡片上方的琥珀色提示条里：上次无线连接为什么结束、为什么开始不了、自动连接缺什么
 * （缺的能直接去处理时带一个按钮）。连接进行中这些写在卡片里。
 */
@Composable
private fun HomeBanners(
    wireless: WirelessUiState,
    actions: WirelessActions,
    modifier: Modifier,
) {
    if (wireless.phase != WirelessPhase.IDLE) return
    val wirelessNotice = wireless.notice
        ?.takeUnless { it == WirelessNotice.WiredOnly }
        ?.let { wirelessNoticeText(it) }
    val hold = wireless.autoHold?.takeIf { it.needsAction() && it != AutoHold.IDENTITY_MISSING }
    val holdText = hold?.let { wirelessAutoHoldText(it) }
    if (wirelessNotice == null && holdText == null) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        wirelessNotice?.let { WarnBanner(it) }
        if (hold != null && holdText != null) {
            val (label, onAction) = when (hold) {
                AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.BLUETOOTH_ADDRESS_MISSING ->
                    stringResource(R.string.home_banner_open_settings) to actions.onOpenSettings
                AutoHold.BLUETOOTH_OFF -> stringResource(R.string.wireless_action_enable_bt) to actions.onEnableBluetooth
                AutoHold.PERMISSIONS_MISSING -> stringResource(R.string.wireless_action_grant) to actions.onStart
                else -> null to null
            }
            WarnBanner(holdText, action = label, onAction = onAction)
        }
    }
}

/** 页脚：左边当前模式，右边版本。 */
@Composable
private fun HomeFooter(prefs: WirelessPreferences, modifier: Modifier = Modifier) {
    val style = UiType.footer(LocalCompact.current)
    Row(
        modifier
            .fillMaxWidth()
            .padding(bottom = if (LocalCompact.current) 8.dp else 14.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(stringResource(R.string.home_mode, modeSummary(prefs)), style = style, color = Palette.Muted, modifier = Modifier.weight(1f))
        Text(stringResource(R.string.home_version, BuildConfig.VERSION_NAME), style = style, color = Palette.Muted)
    }
}

/** 当前模式一句话：车机只有「无线」，后面接开着的自动连接选项。首页页脚共用。 */
@Composable
internal fun modeSummary(prefs: WirelessPreferences): String {
    val parts = mutableListOf(stringResource(R.string.home_mode_wireless))
    if (prefs.connectOnBluetooth) parts += stringResource(R.string.home_mode_connect_on_bt)
    return parts.joinToString(" · ")
}
