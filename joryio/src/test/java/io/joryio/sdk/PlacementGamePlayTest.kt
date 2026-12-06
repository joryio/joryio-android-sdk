package io.joryio.sdk

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.joryio.sdk.placements.Placement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Game blocks in placements (BACKLOG D586). With `allowHtmlJsInAppMessages`
 * the placements request says `placements.game` (PlacementView runs the
 * shared game runtime), unless the app declared its own renderer cannot
 * play; a play posts the ITEM's delivery token to POST /v1/in-app/game-play
 * with exactly the web placement frame's keys (no campaignId) and hands the
 * server's draw back as JSON.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlacementGamePlayTest {

    private lateinit var api: TestServer
    private lateinit var app: Application

    @Before
    fun setUp() {
        Joryio.resetForTesting()
        api = TestServer()
        app = ApplicationProvider.getApplicationContext()
        allowNetwork(app)
        warmUpSqlite()
    }

    @After
    fun tearDown() {
        Joryio.resetForTesting()
        api.shutdown()
    }

    private fun init(allowHtml: Boolean, token: String? = "signed.item.token"): Joryio {
        val tokenJson = token?.let { ""","deliveryToken":"$it"""" } ?: ""
        api.answers["/v1/in-app/placements"] = {
            TestServer.json(
                """{"success":true,"placements":{"home_hero":{"placementKey":"home_hero","emptyBehavior":"collapse","maxItems":1,"ttlSeconds":300,"isControl":false,""" +
                    """"items":[{"id":"journey-row-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"$tokenJson,"kind":"html","data":{},"content":{"kind":"html","html":"<div data-jry-game=\"spin\"></div>"}}]}}}""",
            )
        }
        api.answers["/v1/in-app/game-play"] = {
            TestServer.json("""{"ok":true,"playId":"g123456789","prizeId":"p15","segment":3,"win":true,"code":"SPIN15"}""")
        }
        return Joryio.initialize(
            app,
            "jry_sdk_android_test_${UUID.randomUUID()}",
            api.apiHost,
            JoryioConfig(flushInterval = 60_000, trackSessionStart = false, allowHtmlJsInAppMessages = allowHtml),
        )
    }

    private fun serves() = api.seen.filter { it.path.endsWith("/v1/in-app/placements") }
    private fun plays() = api.seen.filter { it.path.endsWith("/v1/in-app/game-play") }

    private fun load(sdk: Joryio): Placement {
        var got: Map<String, Placement>? = null
        sdk.getPlacements(listOf("home_hero")) { got = it }
        assertTrue(pumpUntil { got != null })
        return got!!.getValue("home_hero")
    }

    @Test
    fun `with HTML JS on, the request says placements_game and a play posts the item token with the web keys`() {
        val sdk = init(allowHtml = true)
        assertTrue(sdk.placementViewsRunScript)
        val item = load(sdk).items.single()
        assertTrue(serves().first().body, serves().first().body.contains("\"placements.game\""))
        assertTrue(serves().first().body.contains("\"content.html\""))

        var answer: String? = null
        item.playGame("spin", "g123456789") { answer = it }
        assertTrue(pumpUntil { answer != null && plays().isNotEmpty() })
        val body = plays().first().body
        assertTrue(body, body.contains("\"deliveryToken\":\"signed.item.token\""))
        assertTrue(body, body.contains("\"gameId\":\"spin\""))
        assertTrue(body, body.contains("\"playId\":\"g123456789\""))
        // The item id is not a campaign id (a journey row's is longer than the route takes): never sent.
        assertFalse(body, body.contains("campaignId"))
        assertTrue(answer!!, answer!!.contains("\"segment\":3") && answer!!.contains("\"code\":\"SPIN15\""))
    }

    @Test
    fun `an app that draws placements itself and declares no games is served none`() {
        val sdk = init(allowHtml = true)
        sdk.setPlacementCapabilities(listOf("content.native"))
        load(sdk)
        val last = serves().last().body
        assertFalse(last, last.contains("placements.game"))
        assertTrue(last, last.contains("\"content.html\""))
        sdk.setPlacementCapabilities(listOf("content.native", "placements.game"))
        assertEquals(listOf("placements", "content.native", "content.data", "content.html", "placements.game"), sdk.placementCapabilities())
        sdk.setPlacementCapabilities(null)
        assertTrue(sdk.placementCapabilities().contains("placements.game"))
    }

    @Test
    fun `with HTML JS off, neither HTML nor games are asked for, whatever the app declares`() {
        val sdk = init(allowHtml = false)
        assertFalse(sdk.placementViewsRunScript)
        sdk.setPlacementCapabilities(listOf("content.native", "placements.game"))
        load(sdk)
        val body = serves().first().body
        assertFalse(body, body.contains("placements.game"))
        assertFalse(body, body.contains("content.html"))
    }

    @Test
    fun `no delivery token - refused on the device, nothing sent`() {
        val sdk = init(allowHtml = true, token = null)
        val item = load(sdk).items.single()
        var answer: String? = null
        item.playGame("spin", "g123456789") { answer = it }
        assertTrue(pumpUntil { answer != null })
        assertTrue(answer!!, answer!!.contains("\"ok\":false") && answer!!.contains("\"reason\":\"unavailable\""))
        assertTrue(plays().isEmpty())
    }
}
