package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.content.Context

/**
 * 投屏画面区域：「全屏显示」开时是整块屏幕；关时保留系统底部导航栏，画面让出它的位置（比如车机装了常驻
 * 悬浮底栏，全屏时会被它挡住）。声明给手机的屏幕尺寸必须和画面区域一致，手机才按它编码、不拉伸。
 *
 * 「保留底部状态栏（高德模式）」[activeKeepBottomBar] 开时，画面同样铺满整块屏幕——车机底部空调栏是浮在
 * 画面之上的，不占画面区域，所以声明尺寸还是整屏。
 */
internal object DisplayArea {
    /**
     * 这次连接开始时用的全屏设置。投屏页按它藏栏，保证画面区域和这次声明给手机的尺寸一致：
     * 连接中途改设置不影响本次（手机中途不理会尺寸变化）。
     */
    @Volatile
    var activeFullScreen: Boolean = true

    /**
     * 这次连接开始时用的「保留底部状态栏（高德模式）」设置。优先级高于 [activeFullScreen]：
     * 开着它时画面铺满整屏，但底部导航栏（车机空调栏）浮在画面之上、不被藏掉。
     */
    @Volatile
    var activeKeepBottomBar: Boolean = false

    /** 实测的底部导航栏高度（像素，不管它此刻显不显示）；0 表示还没测到。由界面拿到窗口插入量时记下。 */
    @Volatile
    var measuredNavigationBarHeight: Int = 0

    /** 声明用的屏幕参数：全屏或高德模式时是整块屏幕，否则高度减去底部导航栏。 */
    fun screenFor(context: Context, fullScreen: Boolean, keepBottomBar: Boolean = false): ScreenSpec {
        val screen = DeviceInfo.screen(context)
        if (fullScreen || keepBottomBar) return screen
        val bar = navigationBarHeight(context)
        val height = (screen.height - bar).coerceAtLeast(1) and 1.inv()
        return screen.copy(height = height)
    }

    /** 底部导航栏高度：优先用实测值，没有就用系统资源里的默认高度，再没有就是 0。 */
    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    fun navigationBarHeight(context: Context): Int {
        measuredNavigationBarHeight.takeIf { it > 0 }?.let { return it }
        val id = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id != 0) context.resources.getDimensionPixelSize(id) else 0
    }
}
