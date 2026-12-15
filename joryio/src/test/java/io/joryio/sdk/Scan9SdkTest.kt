package io.joryio.sdk

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.joryio.sdk.core.IdentityManager
import io.joryio.sdk.core.Logger
import io.joryio.sdk.core.PreInitStore
import io.joryio.sdk.core.StorageManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Scan 9 (2026-12-05), findings 3 and 4.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Scan9SdkTest {
    private lateinit var api: TestServer
    private lateinit var app: Application

    @Before
    fun setUp() {
        Joryio.resetForTesting()
        api = TestServer()
        app = ApplicationProvider.getApplicationContext()
        allowNetwork(app)
        warmUpSqlite()
        PreInitStore.appContext = app
        app.getSharedPreferences("joryio_decisions", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        Joryio.resetForTesting()
        PreInitStore.clear()
        api.shutdown()
    }

    private fun key() = "jry_sdk_android_test_${UUID.randomUUID()}"
    private fun cfg() = JoryioConfig(flushInterval = 60_000, maxRetries = 0, trackSessionStart = false)
    private fun registersFor(userId: String) =
        api.seen.filter { it.path.endsWith("/v1/push/register") && it.body.contains("\"userId\":\"$userId\"") }

    // ── finding 3: identify() to another user re-binds the push token ──

    @Test
    fun `identify to a different user without reset re-registers the push token under them`() {
        val sdk = Joryio.initialize(app, key(), api.apiHost, cfg())
        sdk.identify("user-a")
        var r: io.joryio.sdk.push.PushRegistrationResult? = null
        sdk.registerPushToken("tok-shared") { r = it }
        assertTrue(pumpUntil { r != null })
        assertTrue(pumpUntil(6_000) { registersFor("user-a").isNotEmpty() })

        sdk.identify("user-b")
        assertTrue(
            "B's registration: ${api.seen.filter { it.path.endsWith("/v1/push/register") }.map { it.body }}",
            pumpUntil(6_000) { registersFor("user-b").isNotEmpty() },
        )
        assertTrue(registersFor("user-b").first().body.contains("\"token\":\"tok-shared\""))
    }

    @Test
    fun `identify of the same user again does not re-register`() {
        val sdk = Joryio.initialize(app, key(), api.apiHost, cfg())
        sdk.identify("user-a")
        var r: io.joryio.sdk.push.PushRegistrationResult? = null
        sdk.registerPushToken("tok-same") { r = it }
        assertTrue(pumpUntil { r != null })
        pumpFor(500)
        val before = api.seen.count { it.path.endsWith("/v1/push/register") }
        sdk.identify("user-a")
        pumpFor(1_000)
        assertEquals(before, api.seen.count { it.path.endsWith("/v1/push/register") })
    }

    // ── finding 4: the attribute bag is safe across threads ──

    @Test
    fun `concurrent attribute writes and reads neither throw nor lose increments`() {
        val logger = Logger(false, LogLevel.ERROR)
        val im = IdentityManager(StorageManager(app, key(), logger), logger)
        val threads = 8
        val perThread = 2_000
        val pool = Executors.newFixedThreadPool(threads + 1)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) { t ->
            pool.execute {
                try {
                    start.await()
                    repeat(perThread) { i ->
                        im.incrementAttribute("count", 1)
                        im.setAttributes(mapOf("k_${t}_$i" to i))
                        if (i % 3 == 0) im.unsetAttribute("k_${t}_${i - 1}")
                    }
                } catch (e: Throwable) {
                    errors += e
                } finally {
                    done.countDown()
                }
            }
        }
        // The reader: what the in-app sync and flags do on Main.
        pool.execute {
            try {
                start.await()
                while (done.count > 0) {
                    im.getUserAttributes().forEach { (k, v) -> k.length + (v?.hashCode() ?: 0) }
                }
            } catch (e: Throwable) {
                errors += e
            }
        }
        start.countDown()
        assertTrue(done.await(60, TimeUnit.SECONDS))
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)
        assertTrue("errors: $errors", errors.isEmpty())
        assertEquals(threads * perThread, im.getAttribute("count"))
    }
}
