package io.joryio.sdk.ui

import io.joryio.sdk.models.InAppCampaign
import io.joryio.sdk.models.InAppContent
import io.joryio.sdk.models.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A tap on the dimmed backdrop closes a modal / fullscreen in-app message, as
 * on iOS (InAppWebMessageView / InAppNativeMessageView `backdropTapped`) and
 * web (`dismiss(id, 'backdrop')`). Found on a device test of 1.5.0-beta.2:
 * on Android only the back button closed an HTML modal, and the native
 * path's setCanceledOnTouchOutside could never fire because the dialog
 * window fills the screen. Since 2026-12-06 the "Tapping outside closes it"
 * setting applies to HTML (Drag & drop / HTML) messages as well as native.
 */
class BackdropDismissTest {

    @Test
    fun `modal and fullscreen close on the backdrop when the setting is on`() {
        assertTrue(InAppMessageRenderer.backdropDismisses(MessageType.MODAL, backdropDismissible = true))
        assertTrue(InAppMessageRenderer.backdropDismisses(MessageType.FULLSCREEN, backdropDismissible = true))
    }

    @Test
    fun `switched off, a tap outside does nothing`() {
        assertFalse(InAppMessageRenderer.backdropDismisses(MessageType.MODAL, backdropDismissible = false))
        assertFalse(InAppMessageRenderer.backdropDismisses(MessageType.FULLSCREEN, backdropDismissible = false))
    }

    @Test
    fun `banner and slide-up have no backdrop to tap`() {
        assertFalse(InAppMessageRenderer.backdropDismisses(MessageType.BANNER, backdropDismissible = true))
        assertFalse(InAppMessageRenderer.backdropDismisses(MessageType.SLIDEUP, backdropDismissible = true))
    }

    @Test
    fun `html and native both read the setting from the wire, absent meaning on`() {
        fun campaign(kind: String, flag: Boolean?) = InAppCampaign(
            id = "c",
            name = "n",
            type = MessageType.MODAL,
            contentPayload = InAppCampaign.ContentPayload(kind = kind, html = "<p>x</p>", body = "b", backdropDismissible = flag),
        )
        assertEquals(true, (campaign("html", null).content as InAppContent.Html).backdropDismissible)
        assertEquals(false, (campaign("html", false).content as InAppContent.Html).backdropDismissible)
        assertEquals(true, (campaign("native", null).content as InAppContent.Native).backdropDismissible)
        assertEquals(false, (campaign("native", false).content as InAppContent.Native).backdropDismissible)
    }

    @Test
    fun `only a point outside the message body counts as the backdrop`() {
        // Body at (60,400)-(1020,1200) inside a 1080x1920 window.
        assertTrue(InAppMessageRenderer.outsideBody(60, 400, 1020, 1200, 30f, 800f))
        assertTrue(InAppMessageRenderer.outsideBody(60, 400, 1020, 1200, 500f, 100f))
        assertTrue(InAppMessageRenderer.outsideBody(60, 400, 1020, 1200, 500f, 1200f))
        assertFalse(InAppMessageRenderer.outsideBody(60, 400, 1020, 1200, 500f, 800f))
        assertFalse(InAppMessageRenderer.outsideBody(60, 400, 1020, 1200, 60f, 400f))
        // A fullscreen body fills the window: nowhere is outside it.
        assertFalse(InAppMessageRenderer.outsideBody(0, 0, 1080, 1920, 5f, 5f))
    }

    @Test
    fun `the backdrop reason is the web SDK's`() {
        assertEquals("backdrop", InAppMessageRenderer.DISMISS_REASON_BACKDROP)
    }

    @Test
    fun `both dialogs wire the backdrop tap and neither relies on setCanceledOnTouchOutside`() {
        val src = listOf(
            File("src/main/java/io/joryio/sdk/ui/InAppMessageRenderer.kt"),
            File("joryio-ui/src/main/java/io/joryio/sdk/ui/InAppMessageRenderer.kt"),
        ).first { it.exists() }.readText()
        // Called once for HTML (show) and once for native (showNative), each
        // gated by its own content's setting.
        assertEquals(2, Regex("""onBackdropTap\(root, """).findAll(src).count())
        assertTrue(src.contains("backdropDismisses(campaign.type, html.backdropDismissible)"))
        assertTrue(src.contains("backdropDismisses(campaign.type, content.backdropDismissible)"))
        assertFalse(src.contains("setCanceledOnTouchOutside("))
    }
}
