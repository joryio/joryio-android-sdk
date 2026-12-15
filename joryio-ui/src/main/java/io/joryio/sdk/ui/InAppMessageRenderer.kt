package io.joryio.sdk.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import io.joryio.sdk.InAppMessagePresenter
import io.joryio.sdk.core.JoryioLinkSource
import io.joryio.sdk.core.LinkRouter
import io.joryio.sdk.models.InAppCampaign
import io.joryio.sdk.models.ButtonAction
import io.joryio.sdk.models.InAppContent
import io.joryio.sdk.models.InAppSizing
import io.joryio.sdk.models.MessageType

/**
 * Renders an in-app campaign's HTML in a WebView.
 *
 * Mirrors `packages/sdk-web/src/core/inapp.ts` deliberately rather than
 * inventing a second behaviour. That renderer is the proven one - the same
 * documents, authored in the same editor, already display through it on the
 * web - so anywhere the two could differ (bridge method names, per-type
 * placement, URL safety rules) this follows it.
 *
 * The message document is UNTRUSTED in the same sense a web page is: it is
 * authored in the dashboard and kept as written by the server, so it may
 * carry <script> and on* handlers. Those do not run - the nonce CSP in
 * buildDocument lets only the SDK's bootstrap execute - and the document gets
 * no file access, no ability to navigate the app, and reaches the SDK only
 * through the explicit bridge methods below.
 */
internal class InAppMessageRenderer(
    /**
     * Whether HTML in-app messages are displayed. See
     * JoryioConfig.allowHtmlJsInAppMessages - off by default, because an
     * HTML message needs a JavaScript-enabled WebView inside the host app
     * (author script in it is blocked by the CSP; only the bridge runs).
     */
    private val allowHtmlJsInAppMessages: Boolean = false,
    /**
     * JoryioConfig.allowCustomScriptsInAppMessages: a message the server
     * marked as containing custom code runs its scripts (customCsp). Only
     * with [allowHtmlJsInAppMessages]; every other message stays strict.
     */
    private val allowCustomScriptsInAppMessages: Boolean = false,
) {
    /** Bridge object name. Must match the web SDK and the authored templates. */
    internal companion object {
        const val BRIDGE = "joryioBridge"
        const val DEFAULT_MODAL_MARGIN_DP = 24
        /** Space kept on each side of a slide-up, as on iOS. */
        const val SLIDEUP_MARGIN_DP = 12

        /** A navigation this soon after a tap counts as the tap's (API 23 only). */
        const val TAP_WINDOW_MS = 1_000L

        /**
         * The `reason` a backdrop tap dismisses with - the web SDK's
         * `dismiss(id, 'backdrop')`. iOS reports no reason, only the
         * `dismissed` action, and that action is the only part that reaches
         * the server on every platform.
         */
        const val DISMISS_REASON_BACKDROP = "backdrop"

        /**
         * Whether a tap on the dimmed backdrop closes the message - the same
         * rule on iOS (InAppWebMessageView / InAppNativeMessageView) and web:
         * only modal and fullscreen have a backdrop at all (a banner or
         * slide-up does not dim, so there is nothing to tap), and then the
         * message's "Tapping outside closes it" setting decides -
         * `backdropDismissible`, HTML and native alike, true when absent.
         */
        fun backdropDismisses(type: MessageType, backdropDismissible: Boolean): Boolean =
            (type == MessageType.MODAL || type == MessageType.FULLSCREEN) && backdropDismissible

        /**
         * A point (in the parent's coordinates) outside the message's own
         * bounds - on the backdrop, not on the card or the WebView. A tap on
         * the card's empty space must never close it.
         */
        fun outsideBody(left: Int, top: Int, right: Int, bottom: Int, x: Float, y: Float): Boolean =
            x < left || x >= right || y < top || y >= bottom

        /**
         * Author CSS, made unable to end the `<style>` element it sits in
         * (contract item 57): `</` becomes `<\/` - the same characters to the
         * CSS parser (`\/` is an escaped `/`), not an end tag to the HTML
         * parser. Without it `</style><meta http-equiv="refresh" ...>` in a
         * template's CSS put live markup into the document.
         */
        fun escapeCss(css: String?): String = css.orEmpty().replace("</", "<\\/")

        /** Only a tapped http(s) link leaves the message, and only for the browser. */
        fun navigationOpensExternally(url: String, tapped: Boolean): Boolean =
            tapped && (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))

        /**
         * The height, in px, a partial (non-fullscreen) message is given for a
         * reported content height in CSS px: the content's height, following
         * it DOWN as well as up, at least 1px, at most 90% of the screen
         * (beyond that the WebView scrolls inside itself).
         */
        fun contentHeightPx(reportedCss: Int, density: Float, screenHeightPx: Int): Int =
            minOf(maxOf((reportedCss * density).toInt(), 1), (screenHeightPx * 0.9).toInt())

        /**
         * Game blocks (BACKLOG D586): the same script as the web SDK's
         * inapp-game-script.ts, byte for byte (the backend parity suite
         * checks). One copy on Android: the message bootstrap and
         * PlacementView's both put this constant in their documents.
         */
        const val GAME_SCRIPT = """/*jry-game*/(function(){var R=document.documentElement,PID='';function pid(){if(!PID){var a='',c='abcdefghijklmnopqrstuvwxyz0123456789',i;try{var b=new Uint8Array(24);crypto.getRandomValues(b);for(i=0;i<b.length;i++)a+=c.charAt(b[i]%36)}catch(x){for(i=0;i<24;i++)a+=c.charAt(Math.floor(Math.random()*36))}PID='g'+a}return PID}function up(el,attr){while(el&&el.getAttribute&&!el.hasAttribute(attr))el=el.parentNode;return el&&el.getAttribute?el:null}function fail(why){var end=',sold_out,expired,not_available,not_eligible,limit_reached,'.indexOf(','+why+',')>=0;R.setAttribute('data-jry-game-state',end?'ended':'error');R.setAttribute('data-jry-game-error',why||'error');if(end){var b=document.querySelectorAll('[data-jry-game-play]');for(var k=0;k<b.length;k++){b[k].setAttribute('disabled','');b[k].setAttribute('aria-disabled','true')}}}document.addEventListener('click',function(e){var el=up(e.target,'data-jry-game-play');if(!el)return;var g=up(el,'data-jry-game');if(!g)return;e.preventDefault();var st=R.getAttribute('data-jry-game-state');if(st&&st!=='error')return;var pick=el.getAttribute('data-jry-game-pick');if(pick)R.setAttribute('data-jry-game-pick',pick);R.setAttribute('data-jry-game-state','playing');R.removeAttribute('data-jry-game-error');var ms=parseInt(g.getAttribute('data-jry-game-ms'),10)||0;var b=window.joryioBridge,p=null;try{p=b&&typeof b.playGame==='function'?b.playGame(g.getAttribute('data-jry-game'),pid()):null}catch(x){}if(!p||typeof p.then!=='function'){fail('unavailable');return}p.then(function(r){if(!r||!r.ok){fail(r&&r.reason);return}R.setAttribute('data-jry-game-segment',String(r.segment));R.setAttribute('data-jry-game-result',r.win?'win':'lose');if(r.prizeId)R.setAttribute('data-jry-game-prize',String(r.prizeId));var l=document.querySelectorAll('[data-jry-game-code]');for(var i=0;i<l.length;i++)l[i].textContent=r.code||'';setTimeout(function(){R.setAttribute('data-jry-game-state','done')},ms)},function(){fail('network')})},true)})();/*/jry-game*/"""

        /**
         * Countdown blocks (BACKLOG D613): the same script as the web SDK's
         * inapp-countdown-script.ts, byte for byte (the backend parity suite
         * checks). One copy on Android: the message bootstrap and
         * PlacementView's both put it in their documents. An evergreen
         * block's first-seen time comes from the bridge's `countdownSeen`
         * ([CountdownSeenStore]): the message document has no storage.
         */
        const val COUNTDOWN_SCRIPT = """/*jry-countdown*/(function(){var M={},T=null;function seen(k,n){var b=window.joryioBridge,v;try{if(b&&typeof b.countdownSeen==='function'){v=Number(b.countdownSeen(k,n));if(v>0)return v}}catch(x){}try{var s=window.localStorage,i='jry-cd:'+k;v=Number(s.getItem(i));if(v>0)return v;s.setItem(i,String(n));return n}catch(x){}if(!M[k])M[k]=n;return M[k]}function q(e,s){return e.querySelector(s)}function show(e,on){if(e)e.style.display=on?'':'none'}function p2(n){return n<10?'0'+n:String(n)}function endOf(el,now){var e=Date.parse(el.getAttribute('data-jry-cd-end')||'');if(e===e)return e;if(el.hasAttribute('data-jry-cd-end'))return NaN;var d=parseInt(el.getAttribute('data-jry-cd-for'),10);return d>0?seen(el.getAttribute('data-jry-countdown')||'cd',now)+d*1000:NaN}function over(el){el.setAttribute('data-jry-cd-state','ended');var a=el.getAttribute('data-jry-cd-ended'),d=q(el,'[data-jry-cd-done]');show(q(el,'[data-jry-cd-live]'),false);if(a==='text'&&d){show(d,true);return}el.style.display='none';if(a!=='close')return;var b=window.joryioBridge,s=el.closest?el.closest('section'):null;if(b&&typeof b.closeMessage==='function'){try{b.closeMessage()}catch(x){}}else if(s)s.style.display='none'}function draw(el,now){if(el.__jryEnd===undefined)el.__jryEnd=endOf(el,now);var E=el.__jryEnd;if(E!==E)return false;var r=Math.floor((E-now)/1000);if(r<=0){over(el);return false}var u=el.querySelectorAll('[data-jry-cd-unit]'),has={},val={},S={d:86400,h:3600,m:60,s:1},o='dhms',i,k;for(i=0;i<u.length;i++)has[u[i].getAttribute('data-jry-cd-unit')]=1;for(i=0;i<4;i++){k=o.charAt(i);if(has[k]){val[k]=Math.floor(r/S[k]);r-=val[k]*S[k]}}for(i=0;i<u.length;i++){var v=q(u[i],'[data-jry-cd-v]'),t=v&&(q(v,'bdi')||v);if(t)t.textContent=p2(val[u[i].getAttribute('data-jry-cd-unit')]||0)}if(el.getAttribute('data-jry-cd-state')!=='live'){el.setAttribute('data-jry-cd-state','live');show(q(el,'[data-jry-cd-live]'),true)}return true}function tick(){var l=document.querySelectorAll('[data-jry-countdown]'),now=Date.now(),any=false;for(var i=0;i<l.length;i++){if(l[i].getAttribute('data-jry-cd-state')!=='ended'&&draw(l[i],now))any=true}if(!any&&T){clearInterval(T);T=null}return any}function go(){if(tick()&&!T)T=setInterval(tick,1000)}if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',go);else go()})();/*/jry-countdown*/"""

        /**
         * The embed allow-list (owner decision 2026-12-04): YouTube, Vimeo,
         * Wistia, Loom, Spotify, Google Maps. The same directive, byte for
         * byte, on every SDK and in the backend (IN_APP_EMBED_FRAME_SRC; the
         * backend parity suite checks).
         */
        const val EMBED_FRAME_SRC = "frame-src https://www.youtube.com https://www.youtube-nocookie.com https://player.vimeo.com https://fast.wistia.net https://fast.wistia.com https://www.loom.com https://open.spotify.com https://www.google.com/maps/ https://maps.google.com"

        /** The origins (and one path prefix) of [EMBED_FRAME_SRC]. */
        private val EMBED_SOURCES: List<String> = EMBED_FRAME_SRC.removePrefix("frame-src ").split(' ')

        /** The strict policy: only the bootstrap (by nonce) runs; frames only from the allow-list; no network. */
        fun strictCsp(nonce: String): String =
            "default-src 'none'; script-src 'nonce-$nonce'; style-src 'unsafe-inline'; img-src https: data:; media-src https: data:; font-src https: data:; $EMBED_FRAME_SRC; connect-src 'none'; form-action 'none'; base-uri 'none'; upgrade-insecure-requests"

        /**
         * A custom-code message's policy (both switches on, and the server
         * marked it): author scripts run, the network is reachable over
         * https, any https frame may load. No nonce: a nonce makes the
         * engine ignore 'unsafe-inline'.
         */
        const val CUSTOM_CSP = "default-src 'none'; script-src 'unsafe-inline' https:; style-src 'unsafe-inline' https:; img-src https: data:; media-src https: data:; font-src https: data:; frame-src https:; connect-src https:; form-action 'none'; base-uri 'none'; upgrade-insecure-requests"

        /**
         * May a sub-frame (an iframe in the message) load [url]? Strict: an
         * http(s) URL on the embed allow-list. Custom: any https URL. The CSP
         * says the same; this is the WebView's own gate in front of it.
         */
        fun subFrameAllowed(url: String, custom: Boolean): Boolean {
            val u = url.trim()
            if (custom) return u.startsWith("https://", ignoreCase = true)
            if (!u.startsWith("https://", ignoreCase = true)) return false
            val lower = u.lowercase()
            return EMBED_SOURCES.any { src ->
                if (src.endsWith("/")) lower.startsWith(src)
                else lower == src || lower.startsWith("$src/") || lower.startsWith("$src?") || lower.startsWith("$src#")
            }
        }

        /**
         * API 23's navigation callback (the String overload) does not say
         * which frame navigates. An embed navigating inside its own frame
         * (a player moving between its pages) loads a URL from the allow-list
         * (custom code: any https) WITHOUT a tap on a link - that is let
         * through. A tapped link still opens outside, and a main-frame load
         * that slips through this way is stopped by onPageStarted (only the
         * main frame reports it), so the message document stays the one
         * document with the bridge.
         */
        fun legacyNavigationAllowed(url: String, tapped: Boolean, custom: Boolean): Boolean =
            !tapped && subFrameAllowed(url, custom)

        /** A fresh, unguessable key binding a document's bootstrap to its bridge. */
        fun newBridgeKey(): String = java.math.BigInteger(128, java.security.SecureRandom()).toString(16)

        /** The document loadDataWithBaseURL(null, ...) itself. */
        fun isInitialDocument(url: String): Boolean =
            url == "about:blank" || url.startsWith("data:", ignoreCase = true)
    }

    private var current: Dialog? = null

    fun isShowing(): Boolean = current?.isShowing == true

    /**
     * Display [campaign] over [activity].
     *
     * @param onEvent impression/click/dismiss, forwarded to the manager for
     *   `/v1/in-app/track`. Called on the main thread.
     * @return false when the campaign carries nothing renderable - the caller
     *   must not count an impression in that case.
     */
    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun show(
        activity: Activity,
        campaign: InAppCampaign,
        onEvent: (action: String, meta: Map<String, Any?>) -> Unit,
    ): Boolean {
        val content = campaign.content
        if (content == null) {
            // An empty modal the user must dismiss is worse than no message, and
            // counting an impression for it would inflate the campaign's reach.
            UiLog.warn("Campaign ${campaign.id} has no renderable content; skipping")
            return false
        }

        // `custom` means the HOST app places the content. Rendering our own
        // container would override the very decision the type expresses.
        if (campaign.type == MessageType.CUSTOM) {
            UiLog.debug("Campaign ${campaign.id} is type=custom; host app renders it")
            return false
        }

        // Native content takes an entirely different path: real Android views,
        // no WebView. See InAppNativeView for why that is the point rather than
        // an optimisation.
        if (content is InAppContent.Native) {
            return showNative(activity, campaign, content, onEvent)
        }
        val html = content as InAppContent.Html

        // HTML needs a JavaScript-enabled WebView in this app's process (only
        // the SDK bridge runs; the CSP blocks author script). An app that has
        // not opted in never reaches a WebView at all - and this is a
        // SKIP, not a failure: native campaigns keep displaying, so the channel
        // stays usable rather than becoming all-or-nothing.
        if (!allowHtmlJsInAppMessages) {
            UiLog.warn(
                "Campaign ${campaign.id} is an HTML in-app message, but " +
                    "JoryioConfig.allowHtmlJsInAppMessages is false - not displaying it.",
            )
            return false
        }

        // Custom code (scripts run) only with both switches on and the server's mark.
        val custom = allowCustomScriptsInAppMessages && html.customCode
        // The bridge object is visible to EVERY frame in the WebView, an
        // embedded third-party iframe included. Only the document holding this
        // key (our bootstrap) can make a call count.
        val bridgeKey = newBridgeKey()
        val webView = WebView(activity).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // No filesystem or content-provider reach from the document.
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Video (D507): WebView plays a <video> inline by default. An
            // embedded player's own full-screen button goes through the
            // WebChromeClient below (FullScreenEmbed, D590). Sound only after a
            // tap; a muted autoplay (the Video block's only autoplay) may start
            // by itself - iOS's `.audio` rule. The default, set here so it is a
            // decision, not an accident.
            settings.mediaPlaybackRequiresUserGesture = true
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
        }
        if (custom) {
            // Author code reaches the network: never with the app's cookies
            // for other sites (the WebView default, stated as a decision).
            try { android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false) } catch (_: Throwable) {}
        }

        // Full screen (D590): over the whole dialog window, which is the full
        // screen (MATCH_PARENT) - the activity's own decor sits behind it.
        var dialogRef: Dialog? = null
        val fullScreen = FullScreenEmbed { dialogRef?.window?.decorView as? ViewGroup }
        webView.webChromeClient = fullScreen.chromeClient()

        // HTML modal / slide-up: min(maxWidth, screen - margins) wide.
        val root = wrap(activity, webView, campaign.type, campaign.maxWidth)
        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(root)
            // Back button ALWAYS dismisses, whatever "Tapping outside closes
            // it" says. A message the user cannot escape is a trap.
            setCancelable(true)
            setOnCancelListener { onEvent("dismissed", mapOf("reason" to "back")) }
            // Any way the dialog goes (replaced by the next message included).
            // Delivered after a user's "dismissed", so the SDK reads it as
            // "removed unseen" only when nobody acted on the message.
            setOnDismissListener {
                // Never keep the player (or the message) alive past the message.
                fullScreen.exit()
                onEvent(InAppMessagePresenter.EVENT_HIDDEN, emptyMap())
            }
            // Back while a player is full screen leaves full screen, not the message.
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && fullScreen.isShowing) {
                    if (event.action == android.view.KeyEvent.ACTION_UP) fullScreen.exit()
                    true
                } else {
                    false
                }
            }
            window?.apply {
                setBackgroundDrawable(ColorDrawable(backdropColor(campaign.type)))
                setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setGravity(gravityFor(campaign.type))
            }
        }
        dialogRef = dialog

        // A tap on the dimmed backdrop closes a modal / fullscreen message when
        // its "Tapping outside closes it" is on, as on iOS and web. The dialog
        // window fills the screen, so this has to be our own listener: only
        // back used to close it.
        if (backdropDismisses(campaign.type, html.backdropDismissible)) {
            onBackdropTap(root, webView) {
                if (dialog.isShowing && !fullScreen.isShowing) {
                    dialog.dismiss()
                    current = null
                    onEvent("dismissed", mapOf("reason" to DISMISS_REASON_BACKDROP))
                }
            }
        }

        webView.addJavascriptInterface(
            Bridge(
                key = bridgeKey,
                type = campaign.type,
                webViewProvider = { webView },
                dismiss = { reason ->
                    activity.runOnUiThread {
                        dialog.dismiss()
                        current = null
                        onEvent("dismissed", mapOf("reason" to reason))
                    }
                },
                onEvent = { action, meta -> activity.runOnUiThread { onEvent(action, meta) } },
                openUrl = { url -> activity.runOnUiThread { openExternally(activity, url, campaign.id) } },
                requestPush = { activity.runOnUiThread { requestPushPermission(activity) } },
                seen = { key, now -> CountdownSeenStore.get(activity).firstSeen(key, now) },
            ),
            BRIDGE,
        )

        // The last time the person touched the message: below API 24 the
        // WebView does not say whether a navigation came from a tap.
        var lastTouchAt = 0L
        webView.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP) lastTouchAt = android.os.SystemClock.uptimeMillis()
            false
        }

        webView.webViewClient = object : WebViewClient() {
            // ONLY the initial document load is allowed (contract item 57;
            // scan 5, iOS S1 checked here): every other navigation - a link,
            // a meta refresh, a form, a frame - is CANCELLED, so no other
            // page can ever run inside the message with the bridge attached.
            // A link the person TAPPED opens in the system browser; anything
            // the document starts on its own (a meta refresh smuggled in
            // through the CSS) opens nothing.
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val req = request ?: return true
                val url = req.url?.toString() ?: return true
                // An iframe in the message (an embed): its own navigation, inside
                // its frame. Allowed from the allow-list (custom: any https).
                if (!req.isForMainFrame) return !subFrameAllowed(url, custom)
                val tapped = req.hasGesture() && req.isForMainFrame
                if (navigationOpensExternally(url, tapped)) {
                    openExternally(activity, url, campaign.id)
                    onEvent("clicked", mapOf("action" to "link", "url" to url))
                }
                return true
            }

            // API 23: the request form above is not called there, and this
            // one returned false - ALLOWING the navigation. It cannot tell an
            // embed's frame from the message: see legacyNavigationAllowed.
            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                val target = url ?: return true
                val tapped = android.os.SystemClock.uptimeMillis() - lastTouchAt < TAP_WINDOW_MS
                if (legacyNavigationAllowed(target, tapped, custom)) return false
                if (navigationOpensExternally(target, tapped)) {
                    openExternally(activity, target, campaign.id)
                    onEvent("clicked", mapOf("action" to "link", "url" to target))
                }
                return true
            }

            // Belt and braces: a navigation that reached the page anyway is
            // stopped before it renders.
            private var initialStarted = false

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                val first = !initialStarted
                initialStarted = true
                if (!first && url != null && !isInitialDocument(url)) {
                    view?.stopLoading()
                    UiLog.warn("In-app message ${campaign.id} tried to navigate away; stopped")
                    return
                }
                super.onPageStarted(view, url, favicon)
            }
        }

        webView.loadDataWithBaseURL(
            null,
            buildDocument(campaign.id, html, campaign.type, bridgeKey = bridgeKey, custom = custom),
            "text/html",
            "UTF-8",
            null,
        )

        current?.dismiss()
        current = dialog
        dialog.show()
        // On screen - not yet COUNTED: the base SDK reports `displayed` after
        // IN_APP_DISPLAY_DWELL_MS on a resumed screen, or at a click/dismissal.
        onEvent("displayed", emptyMap())
        return true
    }

    fun dismiss(reason: String = "programmatic") {
        current?.dismiss()
        current = null
    }


    /**
     * Display structured content using the app's own views.
     *
     * Shares the dialog, placement and backdrop rules with the HTML path -
     * those are properties of the message TYPE, not of its content - and
     * differs only in what goes inside.
     */
    private fun showNative(
        activity: Activity,
        campaign: InAppCampaign,
        content: InAppContent.Native,
        onEvent: (action: String, meta: Map<String, Any?>) -> Unit,
    ): Boolean {
        var dialog: Dialog? = null

        val host = object : InAppNativeView.Host {
            override fun onButton(buttonId: String, action: ButtonAction, url: String?) {
                onEvent("clicked", mapOf("action" to buttonId.ifBlank { "button" }))
                when (action) {
                    ButtonAction.URL, ButtonAction.DEEP_LINK -> url?.let { openExternally(activity, it, campaign.id) }
                    ButtonAction.REQUEST_PUSH_PERMISSION ->
                        // Reflective: joryio-ui must not gain a compile-time
                        // dependency on the base SDK's Joryio class - the split
                        // between the two artifacts is the whole point. The base
                        // SDK is always present at runtime when this renders.
                        requestPushPermission(activity)
                    ButtonAction.DISMISS -> Unit
                }
                // EVERY button dismisses. A message the user has acted on and
                // which stays on screen reads as broken, and an unknown action
                // decodes to DISMISS precisely so a future action type cannot
                // trap someone in a modal.
                dialog?.dismiss()
                current = null
                onEvent("dismissed", mapOf("reason" to "button"))
            }

            override fun onClose(reason: String) {
                dialog?.dismiss()
                current = null
                onEvent("dismissed", mapOf("reason" to reason))
            }
        }

        val body = InAppNativeView.build(activity, content, campaign.type, host)

        val root = wrap(activity, body, campaign.type)
        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(root)
            // Honour the author's choice (the backdrop tap below), but the
            // back button ALWAYS works: backdropDismissible=false must not
            // become "cannot be closed". No setCanceledOnTouchOutside: the
            // window fills the screen, so there is no "outside" for it to see.
            setCancelable(true)
            setOnCancelListener { onEvent("dismissed", mapOf("reason" to "back")) }
            // Any way the dialog goes (replaced by the next message included).
            // Delivered after a user's "dismissed", so the SDK reads it as
            // "removed unseen" only when nobody acted on the message.
            setOnDismissListener { onEvent(InAppMessagePresenter.EVENT_HIDDEN, emptyMap()) }
            window?.apply {
                setBackgroundDrawable(ColorDrawable(backdropColor(campaign.type)))
                setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setGravity(gravityFor(campaign.type))
            }
        }
        dialog = d

        if (backdropDismisses(campaign.type, content.backdropDismissible)) {
            onBackdropTap(root, body) {
                if (d.isShowing) {
                    d.dismiss()
                    current = null
                    onEvent("dismissed", mapOf("reason" to DISMISS_REASON_BACKDROP))
                }
            }
        }

        current?.dismiss()
        current = d
        d.show()
        // On screen - not yet COUNTED: the base SDK reports `displayed` after
        // IN_APP_DISPLAY_DWELL_MS on a resumed screen, or at a click/dismissal.
        onEvent("displayed", emptyMap())
        return true
    }

    // ── Presentation ────────────────────────────────────────────────────────

    /**
     * Calls [onTap] for a tap that starts AND ends on [root] outside [body]
     * (its direct child) - the backdrop. A touch the body takes (the WebView,
     * a button) never reaches [root]'s listener; a touch on the body's own
     * empty space does, and is let through untouched by the bounds check.
     * A drag that starts on the card and ends on the backdrop is not a tap.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun onBackdropTap(root: View, body: View, onTap: () -> Unit) {
        var downOutside = false
        root.setOnTouchListener { v, event ->
            val outside = outsideBody(body.left, body.top, body.right, body.bottom, event.x, event.y)
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downOutside = outside
                    downOutside
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val tap = downOutside && outside
                    downOutside = false
                    if (tap) {
                        v.performClick()
                        onTap()
                    }
                    tap
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    downOutside = false
                    false
                }
                else -> downOutside
            }
        }
    }

    /** Placement per type, matching the web renderer. */
    private fun gravityFor(type: MessageType): Int = when (type) {
        MessageType.BANNER -> Gravity.TOP
        MessageType.SLIDEUP -> Gravity.BOTTOM
        else -> Gravity.CENTER
    }

    /**
     * Only the screen-blocking types dim the app behind them. A banner or
     * slide-up that dimmed the screen would read as blocking when its whole
     * point is that the app stays usable.
     */
    private fun backdropColor(type: MessageType): Int = when (type) {
        MessageType.MODAL, MessageType.FULLSCREEN -> Color.argb(102, 0, 0, 0)
        else -> Color.TRANSPARENT
    }

    /**
     * @param maxWidthDp for an HTML modal / slide-up: the widest it may be.
     *   The body is then min(maxWidth, screen width - margins) wide, re-derived
     *   on every measure, so a rotation or a resized window re-fits it. Before
     *   this an HTML modal spanned a tablet edge to edge whatever the design
     *   was authored for. Null keeps the previous full-width layout (banner,
     *   fullscreen, and native content, which draws its own card).
     */
    private fun wrap(activity: Activity, body: View, type: MessageType, maxWidthDp: Int? = null): View {
        val density = activity.resources.displayMetrics.density
        val margin = (DEFAULT_MODAL_MARGIN_DP * density).toInt()

        if (maxWidthDp != null && (type == MessageType.MODAL || type == MessageType.SLIDEUP)) {
            val sideDp = if (type == MessageType.MODAL) DEFAULT_MODAL_MARGIN_DP else SLIDEUP_MARGIN_DP
            val side = (sideDp * density).toInt()
            return MaxWidthFrame(activity, (maxWidthDp * density).toInt(), side).apply {
                setBackgroundColor(Color.TRANSPARENT)
                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    // Height tracks the content, driven by the bridge's setSize.
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    // Modal centred; slide-up in the bottom trailing corner,
                    // as on web and iOS.
                    gravity = if (type == MessageType.MODAL) Gravity.CENTER else Gravity.BOTTOM or Gravity.END
                    if (type == MessageType.SLIDEUP) {
                        marginEnd = side
                        bottomMargin = side
                    }
                }
                addView(body, lp)
            }
        }

        return FrameLayout(activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (type == MessageType.FULLSCREEN) {
                    ViewGroup.LayoutParams.MATCH_PARENT
                } else {
                    // Height tracks the content, driven by the bridge's setSize.
                    ViewGroup.LayoutParams.WRAP_CONTENT
                },
            ).apply {
                gravity = gravityFor(type)
                if (type == MessageType.MODAL) {
                    leftMargin = margin
                    rightMargin = margin
                }
            }
            addView(body, lp)
        }
    }

    // ── Document ────────────────────────────────────────────────────────────

    /**
     * Compose the document the WebView loads: the campaign's CSS, its HTML, and
     * a small shim that (a) tags the device class so the editor's "mobile only"
     * / "desktop only" rules resolve, and (b) reports content height back so a
     * non-fullscreen message is exactly as tall as its content.
     */
    internal fun buildDocument(
        campaignId: String,
        content: InAppContent.Html,
        type: MessageType,
        bridgeKey: String = campaignId,
        custom: Boolean = false,
    ): String {
        // CID is the bridge key (newBridgeKey), not the campaign id: a frame
        // that does not hold it cannot call the bridge.
        val cid = jsString(bridgeKey)
        /*
         * A fresh, unpredictable nonce per message.
         *
         * The server keeps the author's markup as written (it drops only
         * <base> and meta refresh), so <script> and on* handlers ARE in this
         * document, and this WebView has JavaScript enabled because the
         * bootstrap below needs it. The nonce is the control: only that
         * bootstrap can execute, so nothing the author wrote runs. There is no
         * server sanitiser in front of it.
         *
         * SecureRandom, not Random: a guessable nonce is one an attacker can
         * put on their own injected <script>, which defeats the point entirely.
         */
        val nonce = java.math.BigInteger(128, java.security.SecureRandom()).toString(16)
        // Author CSS that cannot close its <style> element (contract item 57).
        val css = escapeCss(content.css)
        val csp = if (custom) CUSTOM_CSP else strictCsp(nonce)
        // Custom mode: no nonce on the bootstrap (the policy has none).
        val scriptOpen = if (custom) "<script>" else "<script nonce=\"$nonce\">"
        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta http-equiv="Content-Security-Policy" content="$csp">
            <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
            <style>
              html,body{margin:0;padding:0;background:transparent;}
              /* Responsive by default - see the iOS renderer for why. Before
                 the author stylesheet, so an explicit width still wins. */
              img,video{max-width:100%;height:auto;}
              ${if (type == MessageType.FULLSCREEN) "html,body{height:100%;}" else "body{display:flow-root;}"}
            </style>
            <style>${css}</style>
            </head>
            <body>
            ${content.html}
            $scriptOpen
            (function(){
              var CID = $cid;
              // The editor emits jr-vp-* classes for per-device visibility. On
              // mobile the message viewport IS the device, so this is simply the
              // width - unlike web, where the iframe is message-sized and the
              // host page width has to be read instead.
              try {
                document.documentElement.className +=
                  (window.innerWidth <= 480 ? ' jr-vp-mobile' : ' jr-vp-desktop');
              } catch (e) {}

              // The same surface as the web SDK's joryioBridge, over the
              // Java interface (which takes strings): the object the message
              // sees keeps the web method signatures, and the Java side gets
              // JSON. BACKLOG C23 (2026-09-26): logCustomEvent and friends
              // used to be missing here, so a script calling them did nothing.
              var native = window.$BRIDGE;
              var pending = {}, seq = 0;
              window.__joryioFormResult = function(id, result) {
                var p = pending[id]; delete pending[id];
                if (p) { p(result || {ok: false}); }
              };
              function str(v) { return v === undefined || v === null ? '' : String(v); }
              window.$BRIDGE = {
                logCustomEvent: function(name, props){ try { native.logCustomEvent(CID, str(name), JSON.stringify(props || {})); } catch (e) {} },
                setCustomUserAttribute: function(k, v){ try { native.setCustomUserAttribute(CID, str(k), JSON.stringify({value: v})); } catch (e) {} },
                changeUser: function(uid){ try { native.changeUser(CID, str(uid)); } catch (e) {} },
                requestPushPermission: function(){ try { native.requestPushPermission(CID); } catch (e) {} },
                logConversion: function(ev){ try { native.logConversion(CID, str(ev || 'in_app_conversion')); } catch (e) {} },
                logClick: function(action){ try { native.trackClick(CID, str(action || 'click')); } catch (e) {} },
                trackClick: function(cid, action){ try { native.trackClick(CID, str(action || 'click')); } catch (e) {} },
                closeMessage: function(){ try { native.closeMessage(CID); } catch (e) {} },
                navigate: function(url, target){
                  if (typeof target === 'string' && /^https?:/i.test(target) && !/^https?:/i.test(String(url))) { url = target; target = arguments[2]; }
                  try { native.navigate(CID, str(url), target ? str(target) : null); } catch (e) {}
                },
                setSize: function(cid, h){ try { native.setSize(CID, h | 0); } catch (e) {} },
                submitForm: function(values){
                  return new Promise(function(resolve){
                    var id = 'f' + (++seq);
                    pending[id] = resolve;
                    try { native.submitForm(CID, id, JSON.stringify(values || {})); } catch (e) { delete pending[id]; resolve({ok: false}); }
                  });
                },
                // A game block (BACKLOG D586): the server's draw comes back
                // through the same promise table as a form's answer.
                playGame: function(gameId, playId){
                  return new Promise(function(resolve){
                    var id = 'g' + (++seq);
                    pending[id] = resolve;
                    try { native.playGame(CID, id, str(gameId), str(playId)); } catch (e) { delete pending[id]; resolve({ok: false, reason: 'unavailable'}); }
                  });
                },
                // A countdown block (BACKLOG D613): when this device first saw
                // it, kept by the app (CountdownSeenStore), answered at once.
                countdownSeen: function(key, now){
                  try { var v = Number(native.countdownSeen(CID, str(key), String(now))); return v > 0 ? v : now; } catch (e) { return now; }
                }
              };

              // data-joryio-action buttons, as on web.
              document.addEventListener('click', function(e){
                var el = e.target;
                while (el && el !== document.body && el !== document.documentElement) {
                  var action = el.getAttribute && el.getAttribute('data-joryio-action');
                  if (action && typeof window.$BRIDGE[action] === 'function') { e.preventDefault(); window.$BRIDGE[action](el.getAttribute('data-joryio-event') || undefined); return; }
                  var tag = el.tagName;
                  if (tag === 'A' || tag === 'BUTTON') {
                    // As on web: every link and button click is reported, named
                    // by data-action when the author gave one. A link opens
                    // outside the message; navigate only opens, so one click.
                    if (el.type === 'submit') { return; }
                    var da = el.getAttribute('data-action');
                    var href = tag === 'A' ? el.getAttribute('href') : null;
                    window.$BRIDGE.trackClick(CID, da || (href ? 'link_click' : 'cta_click'));
                    // ONE backslash per escape: this is a Kotlin RAW string, so a doubled
                    // backslash reached the page doubled, which ended the regex early - a
                    // SyntaxError that stopped the whole bootstrap (no bridge, no setSize,
                    // no clicks) on device.
                    if (href && /^(https?:\/\/|\/(?!\/))/i.test(href)) { e.preventDefault(); window.$BRIDGE.navigate(href, el.getAttribute('target')); }
                    return;
                  }
                  el = el.parentNode;
                }
              }, true);

              // Forms (data-jry-form): serialise, hand the values to the app,
              // show the answer in place. A redirect goes through navigate.
              document.addEventListener('submit', function(ev){
                var f = ev.target;
                if (!(f && f.tagName === 'FORM' && f.hasAttribute('data-jry-form'))) return;
                ev.preventDefault();
                if (f.getAttribute('data-jry-busy')) return;
                var d = {}, els = f.querySelectorAll('input,select,textarea');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i], n = el.name; if (!n || el.disabled) continue;
                  if (el.type === 'checkbox') { if (!el.checked) continue; if (d[n] === undefined) d[n] = []; d[n].push(el.value || 'on'); }
                  else if (el.type === 'radio') { if (el.checked) d[n] = el.value; }
                  else d[n] = el.value;
                }
                function msg(text, ok){
                  var b = f.querySelector('[data-jry-message]');
                  if (!b) { b = document.createElement('div'); b.setAttribute('data-jry-message', ''); b.setAttribute('role', 'status'); f.appendChild(b); }
                  b.textContent = text; b.className = ok ? 'jry-form-success' : 'jry-form-error';
                  report();
                }
                f.setAttribute('data-jry-busy', '1');
                var btn = f.querySelector('button[type="submit"],input[type="submit"]'); if (btn) btn.disabled = true;
                window.$BRIDGE.logClick('form_submit');
                window.$BRIDGE.submitForm(d).then(function(r){
                  if (r && r.ok) {
                    if (r.redirect) { window.$BRIDGE.navigate(r.redirect, '_top'); return; }
                    var all = f.querySelectorAll('input,select,textarea,button'); for (var j = 0; j < all.length; j++) { all[j].disabled = true; }
                    msg(r.message || 'Thank you.', true);
                  } else {
                    msg((r && (r.message || (r.errors && r.errors[0]))) || 'Something went wrong. Please try again.', false);
                    f.removeAttribute('data-jry-busy'); if (btn) btn.disabled = false;
                  }
                });
              }, true);

              // Game blocks (BACKLOG D586): the same script as the web SDK's
              // inapp-game-script.ts, byte for byte (the backend parity suite checks).
              $GAME_SCRIPT

              // Countdown blocks (BACKLOG D613): the same script as the web SDK's
              // inapp-countdown-script.ts, byte for byte (the backend parity suite checks).
              $COUNTDOWN_SCRIPT

              // The BODY's height (flow-root, so child margins are inside it),
              // not the root's: the root's scrollHeight is never below the
              // WebView's own height, so a message could grow and never shrink
              // (a form replaced by its thank-you line kept the form's height).
              // Same measure as the web SDK and iOS.
              function report() {
                try {
                  var b = document.body;
                  if (!b) return;
                  var h = Math.ceil(Math.max(b.scrollHeight, b.getBoundingClientRect().height));
                  if (h > 0 && native) native.setSize(CID, h);
                } catch (e) {}
              }
              window.addEventListener('load', report);
              // Images and web fonts land after load and change the height, so
              // a single measurement would leave the message clipped.
              if (window.ResizeObserver && document.body) {
                new ResizeObserver(report).observe(document.body);
              }
              setTimeout(report, 60);
            })();
            </script>
            </body>
            </html>
        """.trimIndent()
    }

    /**
     * Hand the primer's "yes" to the base SDK, which owns the permission flow.
     *
     * Called by reflection so this UI artifact keeps zero compile-time coupling
     * to `io.joryio.sdk.Joryio`. A failure here is logged and swallowed: the
     * message has already been acted on, and no primer is worth crashing an app.
     */
    private fun requestPushPermission(activity: android.app.Activity) {
        try {
            val joryio = Class.forName("io.joryio.sdk.Joryio")
            val instance = joryio.getMethod("getInstance").invoke(null)
            joryio.getMethod(
                "requestPushPermission",
                android.app.Activity::class.java,
                kotlin.jvm.functions.Function1::class.java,
            ).invoke(instance, activity, null)
        } catch (t: Throwable) {
            UiLog.warn("Could not request push permission: ${t.message}")
        }
    }

    /**
     * A link in a message: http(s) or an app deep link, through the app-wide
     * link handler first (`Joryio.setLinkHandler`, source in_app). Without a
     * handler (or when it declines) http(s) opens with the system as before,
     * and an app deep link - which a message has no `onDeepLink` for - is not
     * opened. Anything else is refused before the handler sees it.
     */
    private fun openExternally(activity: Activity, url: String, campaignId: String) {
        LinkRouter.route(url, JoryioLinkSource.IN_APP, campaignId = campaignId) {
            if (!isSafeUrl(url)) return@route
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                UiLog.warn("No activity to open $url: ${e.message}")
            }
        }
    }

    /**
     * http(s) only.
     *
     * Same rule as the web renderer, for the same reason: a campaign document
     * is authored content, and `javascript:`, `data:`, `file:` and `intent:`
     * URLs are how authored content escapes its container. Deep links are
     * deliberately routed through the host app's own click handler rather than
     * being opened here.
     */
    private fun isSafeUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    /** JSON-safe string literal for embedding in the shim. */
    private fun jsString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003c") + "\""

    // ── Bridge ──────────────────────────────────────────────────────────────

    /**
     * The ONLY surface the document's script - the SDK bootstrap; the CSP
     * blocks author script - can reach. Method names match the web SDK's
     * `joryioBridge` so a template authored once works on both.
     */
    internal class Bridge(
        /** The per-document key the bootstrap passes first (newBridgeKey); never the campaign id. */
        private val key: String,
        private val type: MessageType,
        /** A provider, so a JVM unit test can build the bridge without a WebView (it is read only to answer or resize). */
        private val webViewProvider: () -> WebView,
        private val dismiss: (String) -> Unit,
        private val onEvent: (String, Map<String, Any?>) -> Unit,
        private val openUrl: (String) -> Unit,
        private val requestPush: () -> Unit,
        /** A countdown block's first-seen time (BACKLOG D613): key, now -> the stored time, or now stored. */
        private val seen: (String, Long) -> Long = { _, now -> now },
    ) {
        private val webView: WebView get() = webViewProvider()

        /**
         * When this device first saw countdown block [blockKey] (BACKLOG D613,
         * evergreen "N minutes after first seen"): the stored time, else
         * [now] stored and returned. Synchronous, so the block starts at
         * once. Epoch milliseconds as a string, as the bootstrap passes them.
         */
        @JavascriptInterface
        fun countdownSeen(cid: String, blockKey: String?, now: String?): String {
            val at = now?.toLongOrNull() ?: System.currentTimeMillis()
            if (cid != key || blockKey.isNullOrBlank()) return at.toString()
            return seen(blockKey, at).toString()
        }

        // The rest of the web bridge (BACKLOG C23, 2026-09-26). Arguments
        // arrive as JSON strings from the bootstrap; the base SDK does the work
        // through onEvent, so this artifact stays free of a dependency on it.
        @JavascriptInterface
        fun logCustomEvent(cid: String, name: String?, propertiesJson: String?) {
            if (cid != key || name.isNullOrBlank()) return
            onEvent("custom_event", mapOf("name" to name, "properties" to parseJsonObject(propertiesJson)))
        }

        @JavascriptInterface
        fun setCustomUserAttribute(cid: String, attribute: String?, valueJson: String?) {
            // `attribute`, never `key`: a parameter named `key` shadowed the
            // bridge key property, so the check compared the frame's cid with
            // the attribute name - real calls were dropped and any frame that
            // passed cid == name could set attributes (Scan 8, #1182).
            if (cid != this.key || attribute.isNullOrBlank()) return
            val value = parseJsonObject(valueJson)["value"] ?: return
            onEvent("set_attribute", mapOf("key" to attribute, "value" to value))
        }

        @JavascriptInterface
        fun changeUser(cid: String, userId: String?) {
            if (cid != key || userId.isNullOrBlank()) return
            onEvent("change_user", mapOf("userId" to userId))
        }

        @JavascriptInterface
        fun requestPushPermission(cid: String) {
            if (cid != key) return
            requestPush()
        }

        @JavascriptInterface
        fun logConversion(cid: String, event: String?) {
            if (cid != key) return
            onEvent("converted", mapOf("event" to (event ?: "in_app_conversion")))
        }

        /**
         * A form inside the message. The base SDK posts the values with its
         * identity and answers through `respond`, which lands the JSON in the
         * message's promise (window.__joryioFormResult).
         */
        @JavascriptInterface
        fun submitForm(cid: String, requestId: String?, valuesJson: String?) {
            if (cid != key || requestId.isNullOrBlank()) return
            val id = requestId.replace("\\", "\\\\").replace("'", "\\'")
            val respond: (String) -> Unit = { json ->
                webView.post { webView.evaluateJavascript("window.__joryioFormResult('$id', $json);", null) }
            }
            onEvent("form_submit", mapOf("values" to parseJsonObject(valuesJson), "respond" to respond))
        }

        /**
         * A game block's play (BACKLOG D586). The base SDK posts it with the
         * message's delivery token; the server's draw lands in the message's
         * promise (window.__joryioFormResult, the shared answer table).
         */
        @JavascriptInterface
        fun playGame(cid: String, requestId: String?, gameId: String?, playId: String?) {
            if (cid != key || requestId.isNullOrBlank()) return
            val id = requestId.replace("\\", "\\\\").replace("'", "\\'")
            val respond: (String) -> Unit = { json ->
                webView.post { webView.evaluateJavascript("window.__joryioFormResult('$id', $json);", null) }
            }
            onEvent("game_play", mapOf("gameId" to gameId, "playId" to playId, "respond" to respond))
        }

        @JavascriptInterface
        fun trackClick(cid: String, action: String?) {
            if (cid != key) return
            onEvent("clicked", mapOf("action" to (action ?: "click")))
        }

        @JavascriptInterface
        fun closeMessage(cid: String) {
            if (cid != key) return
            dismiss("bridge_close")
        }

        @JavascriptInterface
        fun navigate(cid: String, url: String?, target: String?) {
            if (cid != key || url == null) return
            openUrl(url)
        }

        /**
         * Size the container to the content.
         *
         * Fullscreen ignores this - it already fills the screen, and honouring a
         * reported height there would shrink it to its content and leave a
         * dimmed backdrop with a floating strip.
         */
        @JavascriptInterface
        fun setSize(cid: String, height: Int) {
            if (cid != key || height <= 0 || type == MessageType.FULLSCREEN) return
            webView.post {
                val metrics = webView.resources.displayMetrics
                webView.layoutParams = webView.layoutParams?.apply {
                    this.height = contentHeightPx(height, metrics.density, metrics.heightPixels)
                } ?: return@post
                webView.requestLayout()
            }
        }
    }
}

/** A JSON object from the bootstrap as a plain map (strings, numbers, booleans, lists, nested maps). File-level so the nested Bridge can use it. */
@Suppress("UNCHECKED_CAST")
private fun parseJsonObject(json: String?): Map<String, Any?> {
    if (json.isNullOrBlank()) return emptyMap()
    return try {
        toKotlin(org.json.JSONObject(json)) as Map<String, Any?>
    } catch (_: Exception) {
        emptyMap()
    }
}

private fun toKotlin(v: Any?): Any? = when (v) {
    null, org.json.JSONObject.NULL -> null
    is org.json.JSONObject -> v.keys().asSequence().associateWith { k -> toKotlin(v.opt(k)) }
    is org.json.JSONArray -> (0 until v.length()).map { i -> toKotlin(v.opt(i)) }
    else -> v
}

/**
 * A container whose child is min(maxWidth, own width - 2 * margin) wide.
 *
 * Measured, not computed once from the display metrics: the dialog's window is
 * the real available width (split screen, a foldable, a rotation), and
 * re-measuring follows it without any listener.
 */
internal class MaxWidthFrame(
    context: Context,
    private val maxWidthPx: Int,
    private val marginPx: Int,
) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec)
        val target = InAppSizing.frameWidth(maxWidthPx, available, marginPx)
        for (i in 0 until childCount) {
            val lp = getChildAt(i).layoutParams
            if (lp.width != target) lp.width = target
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
