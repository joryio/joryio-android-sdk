package io.joryio.sdk.ui

import io.joryio.sdk.models.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every bridge method acts on the per-render key and nothing else (Scan 8,
 * #1182). setCustomUserAttribute's parameter used to be named `key`, which
 * shadowed the bridge key: the real key was refused and a frame passing
 * cid == attribute name was obeyed.
 */
class InAppBridgeKeyTest {

    private val realKey = "k-real-0123456789"

    private class Recorder {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        val dismissed = mutableListOf<String>()
        val opened = mutableListOf<String>()
        var pushRequests = 0
    }

    private fun bridge(r: Recorder) = InAppMessageRenderer.Bridge(
        key = realKey,
        type = MessageType.MODAL,
        webViewProvider = { error("the bridge must not touch the WebView here") },
        dismiss = { r.dismissed += it },
        onEvent = { action, meta -> r.events += action to meta },
        openUrl = { r.opened += it },
        requestPush = { r.pushRequests++ },
    )

    private fun callAll(b: InAppMessageRenderer.Bridge, cid: String) {
        b.logCustomEvent(cid, "evt", "{\"a\":1}")
        b.setCustomUserAttribute(cid, "plan", "{\"value\":\"gold\"}")
        b.changeUser(cid, "user-1")
        b.requestPushPermission(cid)
        b.logConversion(cid, "bought")
        b.submitForm(cid, "req-1", "{\"email\":\"x\"}")
        b.playGame(cid, "req-2", "game-1", "play-1")
        b.trackClick(cid, "cta")
        b.closeMessage(cid)
        b.navigate(cid, "https://example.com", null)
    }

    @Test
    fun `setCustomUserAttribute with the real key sets the attribute`() {
        val r = Recorder()
        bridge(r).setCustomUserAttribute(realKey, "plan", "{\"value\":\"gold\"}")
        assertEquals(listOf("set_attribute" to mapOf<String, Any?>("key" to "plan", "value" to "gold")), r.events)
    }

    @Test
    fun `setCustomUserAttribute with the attribute name as cid does nothing`() {
        val r = Recorder()
        bridge(r).setCustomUserAttribute("plan", "plan", "{\"value\":\"gold\"}")
        assertTrue(r.events.isEmpty())
    }

    @Test
    fun `every method answers the real key`() {
        val r = Recorder()
        callAll(bridge(r), realKey)
        assertEquals(
            listOf("custom_event", "set_attribute", "change_user", "converted", "form_submit", "game_play", "clicked"),
            r.events.map { it.first },
        )
        assertEquals(1, r.pushRequests)
        assertEquals(listOf("bridge_close"), r.dismissed)
        assertEquals(listOf("https://example.com"), r.opened)
    }

    @Test
    fun `no method answers a wrong key`() {
        for (wrong in listOf("", "wrong", "plan", "user-1", "evt", "campaign-1")) {
            val r = Recorder()
            val b = bridge(r)
            callAll(b, wrong)
            b.setSize(wrong, 400)
            assertTrue("events for '$wrong': ${r.events}", r.events.isEmpty())
            assertEquals(0, r.pushRequests)
            assertTrue(r.dismissed.isEmpty())
            assertTrue(r.opened.isEmpty())
        }
    }
}
