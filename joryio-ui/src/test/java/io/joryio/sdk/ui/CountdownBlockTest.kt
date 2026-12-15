package io.joryio.sdk.ui

import io.joryio.sdk.models.MessageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Countdown blocks (BACKLOG D613): the shared runtime is in the message and
 * placement documents, and an evergreen block's first-seen time is kept by
 * the app and answered through the bridge with the per-render key only.
 */
class CountdownBlockTest {

    private class MemoryPrefs : CountdownSeenStore.SharedPreferencesLike {
        val map = linkedMapOf<String, Long>()
        override fun getLong(key: String): Long? = map[key]
        override fun putLong(key: String, value: Long) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
        override fun entries(): Map<String, Long> = map.toMap()
    }

    @Test
    fun `the first-seen time is stored once and answered the same every time`() {
        val store = CountdownSeenStore(MemoryPrefs())
        assertEquals(1_000L, store.firstSeen("cd_abc", 1_000L))
        assertEquals(1_000L, store.firstSeen("cd_abc", 5_000L))
        assertEquals(7_000L, store.firstSeen("cd_other", 7_000L))
    }

    @Test
    fun `an invalid key is never stored`() {
        val prefs = MemoryPrefs()
        val store = CountdownSeenStore(prefs)
        assertEquals(9L, store.firstSeen("bad key!", 9L))
        assertTrue(prefs.map.isEmpty())
    }

    @Test
    fun `at most MAX_ENTRIES blocks are kept, the oldest going first`() {
        val prefs = MemoryPrefs()
        val store = CountdownSeenStore(prefs)
        for (i in 0..CountdownSeenStore.MAX_ENTRIES) store.firstSeen("cd_$i", 1_000L + i)
        assertEquals(CountdownSeenStore.MAX_ENTRIES, prefs.map.size)
        assertFalse(prefs.map.containsKey(CountdownSeenStore.PREFIX + "cd_0"))
        assertTrue(prefs.map.containsKey(CountdownSeenStore.PREFIX + "cd_${CountdownSeenStore.MAX_ENTRIES}"))
    }

    private val realKey = "k-real-0123456789"

    private fun bridge(seen: (String, Long) -> Long) = InAppMessageRenderer.Bridge(
        key = realKey,
        type = MessageType.MODAL,
        webViewProvider = { error("the bridge must not touch the WebView here") },
        dismiss = {},
        onEvent = { _, _ -> },
        openUrl = {},
        requestPush = {},
        seen = seen,
    )

    @Test
    fun `countdownSeen answers the stored time with the real key only`() {
        val store = CountdownSeenStore(MemoryPrefs())
        store.firstSeen("cd_abc", 1_000L)
        val b = bridge { k, n -> store.firstSeen(k, n) }
        assertEquals("1000", b.countdownSeen(realKey, "cd_abc", "5000"))
        // Another frame (no key): its own now, nothing read or stored.
        assertEquals("5000", b.countdownSeen("cd_abc", "cd_abc", "5000"))
        assertEquals("6000", b.countdownSeen(realKey, "", "6000"))
    }

    @Test
    fun `the message and placement documents carry the shared countdown runtime`() {
        assertTrue(InAppMessageRenderer.COUNTDOWN_SCRIPT.startsWith("/*jry-countdown*/"))
        assertTrue(InAppMessageRenderer.COUNTDOWN_SCRIPT.endsWith("/*/jry-countdown*/"))
        val doc = InAppMessageRenderer().buildDocument("c1", io.joryio.sdk.models.InAppContent.Html("<p>x</p>", ""), MessageType.MODAL)
        assertTrue(doc.contains(InAppMessageRenderer.COUNTDOWN_SCRIPT))
        assertTrue(doc.contains("countdownSeen: function(key, now)"))
        val placement = PlacementView.placementBootstrap("k")
        assertTrue(placement.contains(InAppMessageRenderer.COUNTDOWN_SCRIPT))
        assertTrue(placement.contains("countdownSeen: function(key, now)"))
    }
}
