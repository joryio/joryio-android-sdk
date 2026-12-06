package io.joryio.sdk

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import io.joryio.sdk.core.IdentityManager
import io.joryio.sdk.core.Logger
import io.joryio.sdk.core.SessionManager
import io.joryio.sdk.core.StorageManager
import io.joryio.sdk.messaging.InAppMessagingManager
import io.joryio.sdk.models.InAppCampaign
import io.joryio.sdk.models.InAppContent
import io.joryio.sdk.network.NetworkClient
import io.joryio.sdk.queue.JoryioDatabase
import kotlinx.coroutines.runBlocking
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
 * Embeds and custom code in in-app messages: what the sync declares
 * (`content.embed` with HTML, `content.script` only with both switches), the
 * config default, and the server's `customCode` mark on the content.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InAppCustomCodeCapabilityTest {

    private lateinit var api: TestServer
    private lateinit var app: Application
    private val logger = Logger(false, LogLevel.ERROR)
    private val key = "jry_sdk_android_test_${UUID.randomUUID()}"

    @Before
    fun setUp() {
        api = TestServer()
        app = ApplicationProvider.getApplicationContext()
        allowNetwork(app)
        JoryioDatabase.clearInstance()
    }

    @After
    fun tearDown() {
        api.shutdown()
        JoryioDatabase.clearInstance()
    }

    private fun syncedCapabilities(html: Boolean, scripts: Boolean, declared: List<String>? = null): List<String> = runBlocking {
        val storage = StorageManager(app, key, logger)
        val m = InAppMessagingManager(
            networkClient = NetworkClient(context = app, sdkKey = key, apiHost = api.apiHost, logger = logger, maxRetries = 0),
            identityManager = IdentityManager(storage, logger),
            sessionManager = SessionManager(storage, logger),
            storage = storage,
            logger = logger,
            allowHtmlJsInAppMessages = html,
            allowCustomScriptsInAppMessages = scripts,
        )
        m.canSend = { true }
        m.hostCapabilities = declared
        api.answers["/v1/in-app/sync"] = { TestServer.json("""{"success":true,"evaluatedAt":"x","campaigns":[]}""") }
        m.sync()
        val body = api.seen.last { it.path.endsWith("/v1/in-app/sync") }.body
        Gson().fromJson(body, com.google.gson.JsonObject::class.java).getAsJsonArray("capabilities").map { it.asString }
    }

    // Scan 8: a host renderer's declared content.script is sent only with both app switches on.
    @Test
    fun `a declared content_script needs both app switches - a list alone never sends it`() {
        val declared = listOf("content.native", "content.html", "content.script")
        assertFalse(syncedCapabilities(html = true, scripts = false, declared = declared).contains("content.script"))
        assertFalse(syncedCapabilities(html = false, scripts = true, declared = declared).contains("content.script"))
        assertTrue(syncedCapabilities(html = true, scripts = true, declared = declared).contains("content.script"))
        // A list narrows: both switches on and no content.script declared = not sent.
        assertFalse(syncedCapabilities(html = true, scripts = true, declared = listOf("content.native", "content.html")).contains("content.script"))
    }

    @Test
    fun `HTML on reports content_embed, and content_script only with the custom switch`() {
        val html = syncedCapabilities(html = true, scripts = false)
        assertTrue(html.toString(), html.containsAll(listOf("content.html", "content.game", "content.embed")))
        assertFalse(html.contains("content.script"))
        val both = syncedCapabilities(html = true, scripts = true)
        assertTrue(both.toString(), both.containsAll(listOf("content.html", "content.embed", "content.script")))
    }

    @Test
    fun `the custom switch alone reports nothing new`() {
        val caps = syncedCapabilities(html = false, scripts = true)
        assertFalse(caps.contains("content.script"))
        assertFalse(caps.contains("content.embed"))
        assertFalse(caps.contains("content.html"))
    }

    @Test
    fun `off by default`() {
        assertFalse(JoryioConfig().allowCustomScriptsInAppMessages)
    }

    @Test
    fun `the server's customCode mark reaches the content`() {
        fun parse(extra: String) = Gson().fromJson(
            """{"id":"c","name":"c","type":"modal","content":{"kind":"html","html":"<p>x</p>","css":""$extra}}""",
            InAppCampaign::class.java,
        ).content as InAppContent.Html
        assertTrue(parse(""","customCode":true""").customCode)
        assertFalse(parse("").customCode)
        assertFalse(parse(""","customCode":false""").customCode)
    }
}
