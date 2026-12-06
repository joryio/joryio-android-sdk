package io.joryio.sdk.ui

import io.joryio.sdk.models.InAppContent
import io.joryio.sdk.models.MessageType
import io.joryio.sdk.placements.PlacementContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Embeds for everyone and custom code by opt-in (owner decisions 2026-12-04):
 * the two CSPs, the sub-frame rule, and the bridge key that keeps an embedded
 * frame (which sees the Java interface too) from calling the bridge.
 */
class InAppEmbedsCustomCodeTest {

    private val list = "frame-src https://www.youtube.com https://www.youtube-nocookie.com https://player.vimeo.com https://fast.wistia.net https://fast.wistia.com https://www.loom.com https://open.spotify.com https://www.google.com/maps/ https://maps.google.com"
    private val custom = "default-src 'none'; script-src 'unsafe-inline' https:; style-src 'unsafe-inline' https:; img-src https: data:; media-src https: data:; font-src https: data:; frame-src https:; connect-src https:; form-action 'none'; base-uri 'none'; upgrade-insecure-requests"

    private fun csp(doc: String): String = Regex("""Content-Security-Policy" content="([^"]+)"""").find(doc)!!.groupValues[1]

    @Test
    fun `the allow-list directive is the shared text`() {
        assertEquals(list, InAppMessageRenderer.EMBED_FRAME_SRC)
        assertEquals(custom, InAppMessageRenderer.CUSTOM_CSP)
    }

    @Test
    fun `strict documents allow the embed list, run only the nonce, and reach no network`() {
        val doc = InAppMessageRenderer().buildDocument("c", InAppContent.Html("<p>x</p>", ""), MessageType.MODAL)
        val policy = csp(doc)
        assertTrue(policy, policy.contains("font-src https: data:; $list; connect-src 'none'"))
        assertTrue(policy.contains("script-src 'nonce-"))
        assertFalse(policy.contains("unsafe-inline' https:"))
        assertTrue(doc.contains("<script nonce=\""))
    }

    @Test
    fun `a custom-code document gets the custom policy and a nonce-less bootstrap`() {
        val doc = InAppMessageRenderer().buildDocument("c", InAppContent.Html("<p>x</p>", "", customCode = true), MessageType.MODAL, bridgeKey = "k1", custom = true)
        assertEquals(custom, csp(doc))
        assertFalse(doc.contains("nonce"))
        assertTrue(doc.contains("var CID = \"k1\";"))
    }

    @Test
    fun `the bootstrap holds the bridge key, not the campaign id`() {
        val doc = InAppMessageRenderer().buildDocument("campaign-1", InAppContent.Html("<p>x</p>", ""), MessageType.MODAL, bridgeKey = "secret-k")
        assertTrue(doc.contains("var CID = \"secret-k\";"))
        assertFalse(doc.contains("campaign-1"))
        val a = InAppMessageRenderer.newBridgeKey()
        val b = InAppMessageRenderer.newBridgeKey()
        assertNotEquals(a, b)
        assertTrue(a.length >= 16)
    }

    @Test
    fun `sub-frames load from the allow-list only, unless the message is custom code`() {
        val ok = listOf(
            "https://www.youtube-nocookie.com/embed/abc",
            "https://www.youtube.com/embed/abc?start=3",
            "https://player.vimeo.com/video/1",
            "https://fast.wistia.net/embed/iframe/x",
            "https://www.loom.com/embed/x",
            "https://open.spotify.com/embed/track/x",
            "https://www.google.com/maps/embed?pb=1",
            "https://maps.google.com/maps?q=x",
        )
        for (u in ok) assertTrue(u, InAppMessageRenderer.subFrameAllowed(u, custom = false))
        val no = listOf(
            "https://evil.example/",
            "https://www.youtube.com.evil.example/x",
            "https://www.google.com/search?q=x",
            "http://www.youtube.com/embed/abc",
            "javascript:alert(1)",
            "data:text/html,x",
        )
        for (u in no) assertFalse(u, InAppMessageRenderer.subFrameAllowed(u, custom = false))
        assertTrue(InAppMessageRenderer.subFrameAllowed("https://anything.example/x", custom = true))
        assertFalse(InAppMessageRenderer.subFrameAllowed("http://anything.example/x", custom = true))
        assertFalse(InAppMessageRenderer.subFrameAllowed("javascript:alert(1)", custom = true))
    }

    @Test
    fun `a placement document allows the embed list and carries the bridge key`() {
        val content = PlacementContent(kind = "html", html = "<p>x</p>", css = "")
        val doc = PlacementView.placementDocument("item-1", content, runScript = true, bridgeKey = "pk")
        assertTrue(csp(doc).contains(list))
        assertTrue(doc.contains("var CID = \"pk\";"))
    }
}
