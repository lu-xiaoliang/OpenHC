package io.github.gcbond.openhc.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.callwindow.CallWindowWatcher

/**
 * 通话界面设置：告诉车主有没有开「收起原车电话界面」的无障碍服务，给出一键跳转系统无障碍设置。
 * 开关状态不用持久化——直接读系统里这个服务有没有启用；从设置页返回后重新读一次。
 */
@Composable
internal fun CallWindowSettingsSection() {
    val context: Context = LocalContext.current
    var enabled by remember { mutableStateOf(CallWindowWatcher.isServiceEnabled(context)) }
    SettingsGroup(stringResource(R.string.settings_group_call_window)) {
        RowHeader(
            title = stringResource(R.string.settings_call_window_title),
            help = stringResource(R.string.settings_call_window_hint),
            summary = stringResource(
                R.string.settings_call_window_summary,
                stringResource(if (enabled) R.string.settings_call_window_on else R.string.settings_call_window_off),
            ),
        )
        ActionButton(text = stringResource(R.string.settings_call_window_button), onClick = {
            try {
                context.startActivity(
                    Intent("android.settings.ACCESSIBILITY_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (e: RuntimeException) {
                try {
                    context.startActivity(
                        Intent(
                            "android.settings.APPLICATION_DETAILS_SETTINGS",
                            Uri.parse("package:${context.packageName}"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (e2: RuntimeException) {
                    // 车机没有设置页就只当没点，不影响投屏
                }
            }
            enabled = CallWindowWatcher.isServiceEnabled(context)
        })
    }
}
