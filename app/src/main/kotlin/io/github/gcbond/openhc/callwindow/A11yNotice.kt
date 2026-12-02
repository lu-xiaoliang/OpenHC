package io.github.gcbond.openhc.callwindow

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * 无障碍服务「设置里开着但没绑上」时提醒一次（每次进程生命周期只弹一次）。
 * 覆盖安装 APK 后系统会保留开关状态却不重新绑定，这是最常见的坑。
 */
object A11yNotice {
    private const val CHANNEL_ID = "callwin"
    private const val NOTIFICATION_ID = 7301

    @Volatile
    private var shown: Boolean = false

    @SuppressLint("MissingPermission")
    fun notifyNotBound(context: Context) {
        if (shown) return
        shown = true
        try {
            val manager = NotificationManagerCompat.from(context)
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManager.IMPORTANCE_HIGH)
                    .setName("原车通话窗")
                    .setDescription("无障碍服务没绑上时提醒一次")
                    .build(),
            )
            val intent = Intent("android.settings.ACCESSIBILITY_SETTINGS")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("原车通话窗藏不住")
                .setContentText("无障碍服务没绑上（设置里显示开着也不算）。把它关一下再打开就恢复。")
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        "无障碍服务没绑上：设置里显示「已开启」也可能没生效，多半是刚覆盖安装过 APK。" +
                            "到 设置 → 无障碍 → OpenHC 通话窗 里关一次再打开，下一次通话就能把原车电话窗收起来。",
                    ),
                )
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (e: RuntimeException) {
            // 通知发不出去也不影响投屏
        }
    }
}
