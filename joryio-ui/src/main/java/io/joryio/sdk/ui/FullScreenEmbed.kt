package io.joryio.sdk.ui

import android.graphics.Color
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.widget.FrameLayout

/**
 * Full-screen playback of an embedded player (BACKLOG D590): YouTube or
 * Vimeo in a message or a placement asks for full screen, the WebView hands
 * its player view to [WebChromeClient.onShowCustomView], and this puts it
 * over everything in [container] (the message dialog's window, or the
 * activity's decor view for a placement) until the player, the back key or
 * the message going away ends it.
 *
 * Holds the player view and its callback only while full screen: [exit] on
 * every way out (back, dismiss, the view leaving its window) drops both, so
 * nothing outlives the message or a rotation.
 */
internal class FullScreenEmbed(private val container: () -> ViewGroup?) {
    private var view: View? = null
    private var parent: ViewGroup? = null
    private var callback: WebChromeClient.CustomViewCallback? = null

    val isShowing: Boolean get() = view != null

    /** onShowCustomView: show [player] full screen. False (and the player told) when there is nowhere to show it. */
    fun show(player: View?, cb: WebChromeClient.CustomViewCallback?): Boolean {
        if (player == null) {
            cb?.onCustomViewHidden()
            return false
        }
        if (view != null) exit()
        val host = container()
        if (host == null) {
            cb?.onCustomViewHidden()
            return false
        }
        (player.parent as? ViewGroup)?.removeView(player)
        player.setBackgroundColor(Color.BLACK)
        player.isFocusable = true
        player.isFocusableInTouchMode = true
        // Back leaves full screen first; it never closes the message underneath.
        player.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                exit()
                true
            } else {
                keyCode == KeyEvent.KEYCODE_BACK
            }
        }
        host.addView(player, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        player.requestFocus()
        view = player
        parent = host
        callback = cb
        return true
    }

    /** onHideCustomView: the player left full screen itself. */
    fun hidden() {
        remove()
    }

    /** Leave full screen from our side (back, dismiss, detach): the player is told. */
    fun exit() {
        val cb = callback
        remove()
        try { cb?.onCustomViewHidden() } catch (_: Throwable) {}
    }

    private fun remove() {
        val v = view
        val p = parent
        view = null
        parent = null
        callback = null
        if (v != null) {
            v.setOnKeyListener(null)
            (p ?: v.parent as? ViewGroup)?.removeView(v)
        }
    }

    /** The WebChromeClient a message or placement WebView gets. */
    fun chromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            show(view, callback)
        }

        override fun onHideCustomView() {
            hidden()
        }
    }
}
