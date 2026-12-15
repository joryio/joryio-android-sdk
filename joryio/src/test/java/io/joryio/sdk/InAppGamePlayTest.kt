package io.joryio.sdk

import android.app.Activity
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.joryio.sdk.models.InAppCampaign
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Game blocks (BACKLOG D586): a play posts the message's DELIVERY TOKEN to
 * POST /v1/in-app/game-play (the server plays the campaign, variant and
 * person it served) and hands the server's draw back as JSON - from the
 * bridge of a message the SDK drew, and from the public playInAppGame a
 * host-rendered message (Unity, React Native) calls with the campaign id.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InAppGamePlayTest {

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

    private fun init(campaignJson: String): Joryio {
        api.answers["/v1/in-app/sync"] = {
            TestServer.json("""{"success":true,"evaluatedAt":"x","campaigns":[$campaignJson]}""")
        }
        api.answers["/v1/in-app/game-play"] = {
            TestServer.json("""{"ok":true,"playId":"g123456789","prizeId":"p15","segment":3,"win":true,"code":"SPIN15"}""")
        }
        return Joryio.initialize(
            app,
            "jry_sdk_android_test_${UUID.randomUUID()}",
            api.apiHost,
            JoryioConfig(flushInterval = 60_000, trackSessionStart = false),
        )
    }

    private fun plays() = api.seen.filter { it.path.endsWith("/v1/in-app/game-play") }

    private fun present(sdk: Joryio) {
        val presented = mutableListOf<String>()
        sdk.setInAppPresenter(object : InAppMessagePresenter {
            override fun present(activity: Activity, campaign: InAppCampaign, onEvent: (String, Map<String, Any?>) -> Unit): Boolean {
                presented.add(campaign.id)
                return true
            }
        })
        Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(pumpUntil { presented.contains("c1") })
    }

    @Test
    fun `a host-rendered play posts the delivery token and answers the server's draw`() {
        val sdk = init("""{"id":"c1","name":"One","type":"modal","deliveryToken":"signed.delivery.token"}""")
        present(sdk)
        var answer: String? = null
        sdk.playInAppGame("c1", "spin", "g123456789") { answer = it }
        assertTrue(pumpUntil { answer != null && plays().isNotEmpty() })
        val body = plays().first().body
        assertTrue(body, body.contains("\"deliveryToken\":\"signed.delivery.token\""))
        assertTrue(body, body.contains("\"gameId\":\"spin\""))
        assertTrue(body, body.contains("\"playId\":\"g123456789\""))
        assertTrue(body, body.contains("\"campaignId\":\"c1\""))
        assertTrue(answer!!, answer!!.contains("\"segment\":3") && answer!!.contains("\"code\":\"SPIN15\""))
    }

    @Test
    fun `no delivery token (a message the server did not serve) - refused on the device, nothing sent`() {
        val sdk = init("""{"id":"c1","name":"One","type":"modal"}""")
        present(sdk)
        var answer: String? = null
        sdk.playInAppGame("c1", "spin", "g123456789") { answer = it }
        assertTrue(pumpUntil { answer != null })
        assertTrue(answer!!, answer!!.contains("\"ok\":false") && answer!!.contains("\"reason\":\"unavailable\""))
        assertTrue(plays().isEmpty())
    }
}
