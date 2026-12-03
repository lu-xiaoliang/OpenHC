package io.github.gcbond.openhc.projection

import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 投屏时的窗口栏处理，三种形态：
 * - 全屏（默认）：状态栏和底部导航栏都藏起来，内容铺到整块屏幕；
 * - 非全屏：只藏状态栏、保留底部导航栏，内容不画到导航栏下面（画面让出它的位置）；
 * - 保留底部状态栏（高德模式，[keepBottomBar]）：内容铺满整屏，但系统栏全部常驻浮在画面之上——
 *   实测车机高德就是这个形态（顶部状态条 22:34 和底部空调栏都在），它没有进沉浸模式。
 *   这台车机的 ROM 藏状态栏会连坐整条系统 UI（含空调栏），所以高德模式下一个栏都不能藏。
 *
 * 车机上只藏状态栏是不够的：导航栏还占着屏幕底部，画面就少一块（实测）。从屏幕边缘划一下栏会临时出现，
 * 过一会儿自己收回。安卓 11 起用 WindowInsetsController，更早的系统由 androidx 换成 systemUiVisibility 的
 * 全屏、隐藏导航栏和粘性沉浸标志，效果相同。
 */
internal object SystemBars {
    private val BARS = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()

    /**
     * [fullScreen] 为 false 时只藏状态栏、保留底部导航栏，内容不画到导航栏下面（画面让出它的位置）。
     * [keepBottomBar] 为 true 时（高德模式，优先级最高）内容铺满整屏但底部导航栏常驻浮在画面之上。
     */
    fun hide(window: Window, view: View, fullScreen: Boolean = true, keepBottomBar: Boolean = false) {
        if (keepBottomBar) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            applyCutoutShortEdges(window)
            // 什么都不藏（高德的实测形态：连顶部状态条都留着，空调栏自然浮在画面上）。
            // 这台车机的 ROM 在我们藏状态栏时会连坐整条系统 UI（含空调栏），所以这里一个 hide 都不发，
            // 显式把两类栏都 show 回来，兜住之前留下的沉浸状态。
            WindowCompat.getInsetsController(window, view).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                show(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
            }
            return
        }
        if (!fullScreen) {
            WindowCompat.setDecorFitsSystemWindows(window, true)
            WindowCompat.getInsetsController(window, view).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.statusBars())
                show(WindowInsetsCompat.Type.navigationBars())
            }
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyCutoutShortEdges(window)
        WindowCompat.getInsetsController(window, view).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(BARS)
        }
    }

    /** 安卓 9 起：屏幕有挖孔时内容也铺到挖孔两侧的短边上（车机屏一般没有挖孔，这里只是不留黑边）。 */
    private fun applyCutoutShortEdges(window: Window) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attributes = window.attributes
            if (attributes.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = attributes
            }
        }
    }

    fun show(window: Window, view: View) {
        WindowCompat.getInsetsController(window, view).show(BARS)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attributes = window.attributes
            if (attributes.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT) {
                attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                window.attributes = attributes
            }
        }
    }
}
