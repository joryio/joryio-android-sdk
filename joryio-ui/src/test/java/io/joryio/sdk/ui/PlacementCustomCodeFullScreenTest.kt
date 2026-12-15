package io.joryio.sdk.ui

import io.joryio.sdk.placements.PlacementContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 2 of embeds and custom code (BACKLOG D590): a placement item's
 * custom-code policy, the API 23 navigation rule that lets an embed move
 * inside its own frame, and the full-screen hand-off.
 */
class PlacementCustomCodeFullScreenTest {
    private fun csp(doc: String): String = Regex("""Content-Security-Policy" content="([^"]+)"""").find(doc)!!.groupValues[1]

    @Test
    fun `a custom-code placement item runs under the in-app custom-code policy, with no nonce`() {
        val content = PlacementContent(kind = "html", html = "<p>x</p><script>go()</script>", css = "", customCode = true)
        val doc = PlacementView.placementDocument("item-1", content, runScript = true, bridgeKey = "pk", custom = true)
        assertEquals(InAppMessageRenderer.CUSTOM_CSP, csp(doc))
        assertFalse(doc.contains("nonce"))
        assertTrue(doc.contains("<script>(function(){"))
        assertTrue(doc.contains("var CID = \"pk\";"))
    }

    @Test
    fun `without both switches the item keeps the strict policy (embeds only)`() {
        val content = PlacementContent(kind = "html", html = "<script>go()</script>", css = "", customCode = true)
        val strict = csp(PlacementView.placementDocument("item-1", content, runScript = true, bridgeKey = "pk", custom = false))
        assertTrue(strict.contains("script-src 'nonce-"))
        assertTrue(strict.contains(InAppMessageRenderer.EMBED_FRAME_SRC))
        // custom asked for but scripts off: no script at all.
        val off = csp(PlacementView.placementDocument("item-1", content, runScript = false, bridgeKey = "pk", custom = true))
        assertTrue(off.contains("script-src 'none'"))
    }

    @Test
    fun `API 23 lets an untapped load from the allow-list through, a tapped one still opens outside`() {
        assertTrue(InAppMessageRenderer.legacyNavigationAllowed("https://www.youtube-nocookie.com/embed/abc?autoplay=1", tapped = false, custom = false))
        assertTrue(InAppMessageRenderer.legacyNavigationAllowed("https://player.vimeo.com/video/1", tapped = false, custom = false))
        assertFalse(InAppMessageRenderer.legacyNavigationAllowed("https://www.youtube.com/watch?v=abc", tapped = true, custom = false))
        assertFalse(InAppMessageRenderer.legacyNavigationAllowed("https://evil.example/", tapped = false, custom = false))
        assertTrue(InAppMessageRenderer.legacyNavigationAllowed("https://widgets.example/x", tapped = false, custom = true))
        assertFalse(InAppMessageRenderer.legacyNavigationAllowed("http://widgets.example/x", tapped = false, custom = true))

        val opened = mutableListOf<String>()
        val client = PlacementView.PlacementWebViewClient(now = { 5_000L }) { opened.add(it) }
        @Suppress("DEPRECATION")
        assertFalse(client.shouldOverrideUrlLoading(null, "https://player.vimeo.com/video/1"))
        @Suppress("DEPRECATION")
        assertTrue(client.shouldOverrideUrlLoading(null, "https://evil.example/"))
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun `both WebViews hand full screen to FullScreenEmbed`() {
        val chrome = FullScreenEmbed { null }.chromeClient()::class.java
        chrome.getDeclaredMethod("onShowCustomView", android.view.View::class.java, android.webkit.WebChromeClient.CustomViewCallback::class.java)
        chrome.getDeclaredMethod("onHideCustomView")
    }

    @Test
    fun `with nowhere to show it, the player is told it was hidden and nothing is held`() {
        var hidden = 0
        val fs = FullScreenEmbed { null }
        val cb = android.webkit.WebChromeClient.CustomViewCallback { hidden++ }
        assertFalse(fs.show(null, cb))
        assertEquals(1, hidden)
        assertFalse(fs.isShowing)
        fs.exit() // nothing held: no second call
        assertEquals(1, hidden)
    }
}
