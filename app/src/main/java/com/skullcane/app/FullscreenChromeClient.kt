package com.skullcane.app

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.view.View
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Makes the fullscreen button of embedded video players work. */
open class FullscreenChromeClient(
    private val activity: Activity,
    private val fullscreenHost: FrameLayout,
    private val mainContent: View
) : WebChromeClient() {

    private var customView: View? = null
    private var callback: CustomViewCallback? = null

    fun isFullscreen(): Boolean = customView != null

    fun exit() {
        onHideCustomView()
    }

    override fun onShowCustomView(view: View?, cb: CustomViewCallback?) {
        if (view == null) return
        if (customView != null) {
            cb?.onCustomViewHidden()
            return
        }
        customView = view
        callback = cb
        fullscreenHost.addView(
            view,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        fullscreenHost.visibility = View.VISIBLE
        mainContent.visibility = View.GONE
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        setBars(false)
    }

    override fun onHideCustomView() {
        val v = customView ?: return
        fullscreenHost.removeView(v)
        fullscreenHost.visibility = View.GONE
        mainContent.visibility = View.VISIBLE
        customView = null
        callback?.onCustomViewHidden()
        callback = null
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        setBars(true)
    }

    override fun getDefaultVideoPoster(): Bitmap? =
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

    private fun setBars(show: Boolean) {
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (show) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}
