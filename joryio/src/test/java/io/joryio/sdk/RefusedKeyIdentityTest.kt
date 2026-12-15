package io.joryio.sdk

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.joryio.sdk.core.Logger
import io.joryio.sdk.core.PreInitStore
import io.joryio.sdk.core.StorageManager
import io.joryio.sdk.core.StoredDecisions
import io.joryio.sdk.queue.JoryioDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * BACKLOG D619: the SDK after a REFUSED initialize() (a key for another
 * platform, no key, no host).
 *
 * iOS stays unstarted then: `getAnonymousId()` "", `getUserId()` nil,
 * `getSessionId()` "", nothing stored, and a later initialize() with a valid
 * key starts the SDK. React Native and Unity answer the same. Android built a
 * no-send instance whose getters generated and persisted an anonymous id,
 * took the consent and the calls made before initialize(), and was kept as
 * THE instance, so a valid key later in the process was ignored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RefusedKeyIdentityTest {
    private lateinit var api: TestServer
    private lateinit var app: Application
    private val logger = Logger(false, LogLevel.ERROR)

    @Before
    fun setUp() {
        Joryio.resetForTesting()
        api = TestServer()
        app = ApplicationProvider.getApplicationContext()
        allowNetwork(app)
        warmUpSqlite()
        PreInitStore.appContext = app
        app.getSharedPreferences("joryio_decisions", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        Joryio.resetForTesting()
        PreInitStore.clear()
        api.shutdown()
    }

    private fun key() = "jry_sdk_android_test_${UUID.randomUUID()}"
    private fun cfg() = JoryioConfig(flushInterval = 60_000, maxRetries = 0, trackSessionStart = false)
    private fun bodiesOf(p: String) = api.seen.filter { it.path.endsWith(p) }.map { it.body }

    private fun assertEmptyIds(sdk: Joryio) {
        assertEquals("", sdk.getAnonymousId())
        assertNull(sdk.getUserId())
        assertEquals("", sdk.getSessionId())
        assertEquals(null to "", sdk.getIdentity())
        assertEquals("", sdk.getSessionInfo().sessionId)
    }

    /** Nothing stored under [key]: no anonymous id, no consent copy, no queue database. */
    private fun assertNothingStored(key: String) {
        assertFalse("an anonymous id was persisted", StorageManager(app, key, logger).hasStoredAnonymousId())
        assertTrue(
            "the consent copy was written",
            app.getSharedPreferences("joryio_consent_${key.hashCode()}", android.content.Context.MODE_PRIVATE).all.isEmpty(),
        )
        assertFalse("the queue database was created", JoryioDatabase.databaseFile(app, key).exists())
    }

    @Test
    fun `a key for another platform - empty ids, nothing generated or stored`() {
        val refusedKey = "jry_sdk_ios_${UUID.randomUUID()}"
        val sdk = Joryio.initialize(app, refusedKey, api.apiHost, cfg().copy(userId = "u-config", anonymousId = "anon-config"))
        sdk.identify("u-1")
        sdk.track("Should Not Send")
        pumpFor(500)
        assertEmptyIds(sdk)
        assertNothingStored(refusedKey)
        assertEquals(emptyList<String>(), api.paths())
    }

    @Test
    fun `a missing key or host - empty ids`() {
        assertEmptyIds(Joryio.initialize(app, null, api.apiHost, cfg()))
        Joryio.resetForTesting()
        assertEmptyIds(Joryio.initialize(app, key(), null, cfg()))
    }

    @Test
    fun `a refused instance does not overwrite the stored decisions read before initialize()`() {
        StoredDecisions.set(app, StoredDecisions.OPTED_OUT, true)
        Joryio.initialize(app, "jry_sdk_web_${UUID.randomUUID()}", api.apiHost, cfg())
        assertEquals(true, StoredDecisions.get(app, StoredDecisions.OPTED_OUT))
        assertTrue(Joryio.isUserOptedOut())
    }

    @Test
    fun `a valid key after a refused one starts the SDK exactly as a first initialize()`() {
        val refused = Joryio.initialize(app, "jry_sdk_ios_${UUID.randomUUID()}", api.apiHost, cfg())
        assertEmptyIds(refused)

        val k = key()
        val sdk = Joryio.initialize(app, k, api.apiHost, cfg())
        assertNotSame(refused, sdk)
        assertSame(sdk, Joryio.getInstance())
        val anon = sdk.getAnonymousId()
        assertNotEquals("", anon)
        assertTrue(StorageManager(app, k, logger).hasStoredAnonymousId())

        // The same SDK again: an ordinary repeat, not another replacement.
        assertSame(sdk, Joryio.initialize(app, k, api.apiHost, cfg()))

        sdk.track("After")
        sdk.flush()
        assertTrue(pumpUntil(6_000) { bodiesOf("/v1/track/batch").any { it.contains("\"After\"") } })
        assertTrue(bodiesOf("/v1/track/batch").first { it.contains("\"After\"") }.contains(anon))
    }

    @Test
    fun `calls and consent made before initialize() wait through a refused one for the valid one`() {
        Joryio.track("Buffered")
        Joryio.initialize(app, "jry_sdk_ios_${UUID.randomUUID()}", api.apiHost, cfg())
        pumpFor(300)
        // Made after the refused initialize(): still "before the SDK started".
        Joryio.track("Also Buffered")
        val sdk = Joryio.initialize(app, key(), api.apiHost, cfg())
        pumpFor(300)
        sdk.flush()
        assertTrue(pumpUntil(6_000) { bodiesOf("/v1/track/batch").joinToString().let { it.contains("\"Buffered\"") && it.contains("\"Also Buffered\"") } })
    }

    @Test
    fun `an opt-out made before initialize() survives a refused one and applies to the valid one`() {
        Joryio.optOut()
        Joryio.initialize(app, "jry_sdk_ios_${UUID.randomUUID()}", api.apiHost, cfg())
        val sdk = Joryio.initialize(app, key(), api.apiHost, cfg())
        assertTrue(sdk.isUserOptedOut())
        sdk.track("Opted Out")
        sdk.flush()
        pumpFor(800)
        assertTrue(bodiesOf("/v1/track/batch").none { it.contains("\"Opted Out\"") })
    }

    @Test
    fun `a buffered call awaiting an answer is answered by a refused initialize()`() {
        var answered: Boolean? = null
        Joryio.resetTo(UUID.randomUUID().toString()) { answered = it }
        Joryio.initialize(app, "jry_sdk_ios_${UUID.randomUUID()}", api.apiHost, cfg())
        assertTrue(pumpUntil(2_000) { answered != null })
        assertEquals(false, answered)
    }

    // A privacy decision made while the SDK is refused is never lost (D619):
    // recorded as one made before initialize(), and the valid init applies it.

    @Test
    fun `refused, optOut() on the refused instance, then a valid key - still opted out, nothing sent`() {
        val refused = Joryio.initialize(app, "jry_sdk_ios_${UUID.randomUUID()}", api.apiHost, cfg())
        refused.optOut()
        assertTrue(refused.isUserOptedOut())
        assertTrue(Joryio.isUserOptedOut())
        val sdk = Joryio.initialize(app, key(), api.apiHost, cfg())
        assertTrue(sdk.isUserOptedOut())
        sdk.track("Opted Out")
        sdk.flush()
        pumpFor(800)
        assertTrue(bodiesOf("/v1/track/batch").none { it.contains("\"Opted Out\"") })
    }

    @Test
    fun `refused, the static optOut(), then a valid key - still opted out`() {
        Joryio.initialize(app, null, api.apiHost, cfg())
        Joryio.optOut()
        val sdk = Joryio.initialize(app, key(), api.apiHost, cfg())
        assertTrue(sdk.isUserOptedOut())
    }

    @Test
    fun `refused, consent denied on the refused instance, then a valid key - denied`() {
        val refused = Joryio.initialize(app, "jry_sdk_web_${UUID.randomUUID()}", api.apiHost, cfg())
        refused.updateConsent(TrackingConsent.DENIED)
        assertEquals(TrackingConsent.DENIED, refused.getTrackingConsent())
        val sdk = Joryio.initialize(app, key(), api.apiHost, cfg())
        assertEquals(TrackingConsent.DENIED, sdk.getTrackingConsent())
    }

    @Test
    fun `an opt-out on a refused instance reaches the disk for a later process`() {
        val refused = Joryio.initialize(app, "jry_sdk_ios_${UUID.randomUUID()}", api.apiHost, cfg())
        refused.optOut()
        assertEquals(true, PreInitStore.load()?.optOut)
    }
}
