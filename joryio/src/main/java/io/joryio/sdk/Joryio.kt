package io.joryio.sdk

import android.app.Application
import io.joryio.sdk.push.PushRegistrationResult
import android.os.Handler
import android.os.Looper
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import io.joryio.sdk.core.*
import io.joryio.sdk.messaging.InAppMessagingManager
import io.joryio.sdk.models.*
import io.joryio.sdk.network.ChannelSubscriptionRequest
import io.joryio.sdk.network.SubscriptionGroupRequest
import io.joryio.sdk.network.IdentifyRequest
import io.joryio.sdk.network.JoryioTransportError
import io.joryio.sdk.network.NetworkClient
import io.joryio.sdk.network.NetworkResult
import io.joryio.sdk.network.SetAttributesRequest
import io.joryio.sdk.push.PendingTokenStore
import io.joryio.sdk.push.PushPermission
import io.joryio.sdk.push.PushPermissionStatus
import io.joryio.sdk.push.PushNotificationManager
import io.joryio.sdk.queue.QueueManager
import io.joryio.sdk.ecommerce.EcommerceConfig
import io.joryio.sdk.ecommerce.EcommerceTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.util.Date

/**
 * Main Joryio SDK class
 */
class Joryio private constructor(
    context: Context,
    internal val sdkKey: String,
    /**
     * The host this SDK is ACTUALLY sending to.
     *
     * A property rather than a bare constructor parameter so the companion can
     * compare it on a repeat initialize(), and so a host app can display the
     * live value instead of the config it believes it set. Those two diverge
     * the moment initialize() runs twice, and a console showing intent rather
     * than reality turns a one-line misconfiguration into a long debugging
     * session.
     */
    val apiHost: String,
    config: JoryioConfig,
    /**
     * The Activity initialize() was called with, if it was called with one
     * (Unity passes its player Activity; a React Native bridge can pass the
     * current Activity). Seeds [currentActivity]: an SDK initialized AFTER the
     * first Activity resumed never saw that resume, so it had no Activity to
     * display an in-app message or the permission prompt on until the user
     * navigated somewhere else. Not stored strongly.
     */
    seedActivity: android.app.Activity? = null,
) {
    private val appContext: Context = context.applicationContext

    /**
     * initialize() refused this SDK: a key that is not an Android SDK key, or
     * no key or no API host (BACKLOG D619). Such an instance is INERT, like
     * iOS's unstarted SDK after a refused initialize(): it sends nothing,
     * collects nothing, generates and persists nothing (memory-only storage
     * and queue), and its id getters answer the empty values iOS answers -
     * `getAnonymousId()` "", `getUserId()` null, `getSessionId()` "". It does
     * not take the consent decided before initialize() nor the calls
     * buffered before it: both wait for a later initialize() with a valid
     * key, which replaces this instance and starts exactly like a first one.
     */
    internal val keyRefused: Boolean = !sdkKey.startsWith(SDK_KEY_PREFIX)

    /**
     * The Activity currently in the foreground, or null.
     *
     * The SDK cannot display an in-app message without one - a Dialog needs an
     * Activity, not an application Context. The renderer shipped unwired
     * because this was missing, so in-app messages only appeared in apps that
     * implemented their own host via setInAppMessageCallback.
     *
     * Weakly held: a strong reference here would leak every Activity the user
     * ever visited.
     */
    private var currentActivity: java.lang.ref.WeakReference<android.app.Activity>? = null

    /**
     * How messages get drawn. Base names no view class - that is what lets the
     * rendering layer ship as a separate artifact an app can omit.
     *
     * Discovered reflectively from `joryio-android-ui` if it is on the
     * classpath, so adding that dependency is the whole integration step and
     * there is no register() call to forget. Null means no UI artifact and no
     * host callback: messages are then simply not displayed, which is the
     * correct outcome for an analytics-and-push-only integration.
     */
    /**
     * Captured from the constructor's `config`, which is a parameter rather
     * than a property and so is not visible from member functions. The old
     * `by lazy` renderer read it directly because property initialisers DO run
     * in constructor scope.
     */
    private val allowHtmlJsInAppMessages: Boolean = config.allowHtmlJsInAppMessages
    private val allowCustomScriptsInAppMessages: Boolean = config.allowCustomScriptsInAppMessages
    private val debugEnabled: Boolean = config.enableDebug
    /** Captured at init like [debugEnabled]: `config` is a constructor parameter, not a property. */
    private val sendImmediately: Boolean = config.sendImmediately
    private val requestPushPermissionAtLaunch: Boolean = config.requestPushPermissionAtLaunch

    /**
     * [JoryioConfig.holdInAppMessagesForHandler]: true from initialize() until
     * the app first sets or clears the in-app callback. While true, a message
     * that is ready is parked in [heldForHandler] instead of being drawn.
     * Guarded by [heldForHandler].
     */
    private var holdingForHandler: Boolean = config.holdInAppMessagesForHandler

    /**
     * Messages that became ready during the hold, in arrival order, each
     * still CLAIMED (so the same campaign is not offered twice) and with
     * nothing spent or reported. Handed to the callback when one is set, or
     * drawn by the SDK when the app clears instead.
     */
    private val heldForHandler = ArrayList<HeldForHandler>()

    /**
     * A held message and WHO it was chosen for. Delivered only to that same
     * person (anonymous id and user id unchanged) and only while fresh - a
     * message is never handed to, or drawn for, someone else. Every identity,
     * opt-out and consent change also drops the list outright
     * ([dropHeldForHandler]); this check is the second line of defence.
     */
    private class HeldForHandler(
        val campaign: InAppCampaign,
        val anonymousId: String,
        val userId: String?,
        val heldAtMs: Long,
    )

    /**
     * The host's hand-off while a callback is set, so a message the default
     * route receives after the hold ended reaches the host and is never drawn
     * by the SDK or dropped (the hold and the callback change hands on
     * different threads).
     */
    @Volatile
    private var hostHandoff: ((InAppCampaign) -> Unit)? = null
    /** One attempt per process; a refused prompt must not be re-fired every foreground. */
    private var launchPromptAttempted = false

    private var inAppPresenter: InAppMessagePresenter? = null

    /**
     * Supply a presenter explicitly.
     *
     * Rarely needed - the UI artifact is found on its own. Useful for tests, or
     * for an app that wants the SDK's display lifecycle but its own drawing.
     */
    fun setInAppPresenter(presenter: InAppMessagePresenter?) {
        inAppPresenter = presenter
    }

    /**
     * Look for the optional UI artifact.
     *
     * Reflection rather than a compile-time reference, because a compile-time
     * reference is exactly the coupling the split removes. Failure is expected
     * and silent at debug level: "no UI artifact" is a valid, deliberate
     * integration, not an error.
     */
    private fun discoverInAppPresenter(): InAppMessagePresenter? = try {
        val cls = Class.forName("io.joryio.sdk.ui.DefaultInAppMessagePresenter")
        val bool = Boolean::class.javaPrimitiveType
        // (html, customScripts, debug) since custom code; an older UI artifact
        // has only (html, debug) - then custom-code messages render strict.
        try {
            cls.getDeclaredConstructor(bool, bool, bool)
                .newInstance(allowHtmlJsInAppMessages, allowCustomScriptsInAppMessages, debugEnabled) as InAppMessagePresenter
        } catch (e: NoSuchMethodException) {
            cls.getDeclaredConstructor(bool, bool)
                .newInstance(allowHtmlJsInAppMessages, debugEnabled) as InAppMessagePresenter
        }
    } catch (e: ClassNotFoundException) {
        logger.debug("joryio-android-ui not on the classpath; in-app messages will not be displayed by the SDK")
        null
    } catch (e: Throwable) {
        logger.warn("Found joryio-android-ui but could not initialise it: ${e.message}")
        null
    }
    private val logger: Logger
    private val storage: StorageManager
    private val identityManager: IdentityManager
    private val sessionManager: SessionManager
    private val networkClient: NetworkClient
    private val queueManager: QueueManager
    private val inAppMessagingManager: InAppMessagingManager

    /** Placements: spots inside the app filled per person (placements/PlacementManager.kt). */
    private val placementManager: io.joryio.sdk.placements.PlacementManager

    /** Content cards: the person's feed (cards/CardManager.kt). */
    private val cardManager: io.joryio.sdk.cards.CardManager
    internal val pushManager: PushNotificationManager?

    /** Feature flags + remote config (flags/FlagsManager.kt, BACKLOG D446). */
    private val flagsManager: io.joryio.sdk.flags.FlagsManager

    /**
     * Every coroutine the SDK launches runs here.
     *
     * The CoroutineExceptionHandler is not optional politeness: without one, an
     * uncaught throwable inside any `scope.launch { }` reaches the thread's default
     * handler and CRASHES THE HOST APP. An analytics SDK must never do that — a
     * failed in-app sync or a malformed response is our problem, not the app's.
     * SupervisorJob alone does not give this: it stops siblings being cancelled, it
     * does not stop the crash.
     */
    private val scope = CoroutineScope(
        Dispatchers.Main + SupervisorJob() +
            kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
                // android.util.Log, not `logger`: this property initializer runs
                // BEFORE logger is assigned (the compiler rejects capturing it), and
                // a last-resort safety net must not depend on SDK state that may not
                // exist yet — the moment it is needed most is a half-built SDK.
                android.util.Log.e("Joryio", "Unhandled error in a Joryio coroutine (contained)", t)
            }
    )
    /** Coalescing window for attribute writes; see scheduleAttributeFlush(). */
    private var attributeFlushJob: kotlinx.coroutines.Job? = null
    /**
     * Held for the whole of every attribute request - the pending-set flush
     * AND an attribute op (unset, increment, sealed sets) sent from the
     * outbox (contract item 46; scan 4, Android finding S2). Without it an
     * unsetAttribute() made while a flush of the same key was on the wire
     * (or being retried inside the client) could reach the server FIRST, and
     * the older set then landed after it and brought the value back.
     */
    private val attributeSendMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Answered refusals of the pending-set flush in a row (401 for the
     * current user, `success: false`) - capped like an outbox write
     * (contract item 40), so values the server keeps refusing are dropped
     * instead of re-sent on every trigger for the life of the install.
     */
    @Volatile
    private var attributeRefusals = 0

    /** Serializes attribute flushes; see flushPendingAttributes(). */
    private val flushLock = Any()
    private var isFlushingAttributes = false
    private var flushAgainRequested = false

    @Volatile
    private var isOptedOut = false
    @Volatile
    private var isInitialized = false

    /**
     * Tracking consent - the app's banner (shared SDK contract items 4 and
     * 24, consent model A). INDEPENDENT of [isOptedOut], the person's own
     * switch: collection needs consent GRANTED and no opt-out. DENIED is
     * persisted; PENDING keeps everything on the device and sends nothing
     * until updateConsent(GRANTED). Resolved in init; see [TrackingConsent].
     */
    @Volatile
    private var consent: TrackingConsent = TrackingConsent.GRANTED

    private val trackSessionStartEnabled: Boolean = config.trackSessionStart

    /**
     * A Session Start that was due while collection was blocked (opted out or
     * consent denied); a new session with its Session Start begins when the
     * block lifts. While consent is merely PENDING the Session Start is
     * queued on the device like any event, so it stays ahead of the events of
     * its session (contract item 32).
     */
    @Volatile
    private var sessionStartDeferred = false
        set(value) {
            field = value
            // Persisted (contract v8 85; scan 8, web S2 - the same gap here):
            // in memory only, a launch blocked by a denial or an opt-out
            // started a session whose Session Start was deferred, and the
            // next launch - allowed now, inside the session timeout - RESUMED
            // that session and announced it with no Session Start at all.
            try {
                storage.setSessionStartDue(value)
            } catch (t: Throwable) {
                // Kept in memory for this process.
            }
        }

    /**
     * Identify, addAlias, attribute increments/unsets and subscription
     * changes, kept until the server acknowledges them - also while consent
     * is PENDING (released on optIn(), dropped on optOut()). Events and
     * set-attributes have their own durable queues; these are the rest. See
     * [WriteOutbox].
     */
    private val outbox: WriteOutbox

    /** The retry a failed outbox send scheduled, if any. */
    private var outboxRetryJob: kotlinx.coroutines.Job? = null

    /**
     * Guards an identity CHANGE (reset, wipeData) against a write that reads
     * the identity and the pending attributes in two steps. Without it an
     * attribute flush could snapshot person A's pending values and then pick
     * up person B's anonymous id - one person's traits on the next person's
     * profile.
     */
    private val identityLock = Any()

    /** Bumped by every identity change; an ack from before it is ignored. */
    @Volatile
    private var identityGeneration = 0

    /** The push-click tracker, kept so a late init can check the current Activity. */
    private val pushOpenTracker = io.joryio.sdk.push.PushOpenTracker { trackingId ->
        // Not ready yet: left for the check the constructor makes when it is.
        if (!isInitialized) {
            false
        } else {
            trackPushClick(trackingId)
            true
        }
    }

    /** An in-app message that was ready when no Activity was; shown on the next resume. */
    @Volatile
    private var pendingCampaign: InAppCampaign? = null

    /**
     * Messages the SDK drew that do not count as displayed yet: `displayed` is
     * reported (and the frequency cap spent) only once a message has stayed on
     * a resumed screen for [io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS].
     */
    private val displayDwell = io.joryio.sdk.messaging.InAppDisplayDwell()

    /** Sending allowed: initialized, not opted out, consent granted. */
    private fun canSend(): Boolean =
        isInitialized && !isOptedOut && consent == TrackingConsent.GRANTED

    /**
     * Collection refused outright: the person opted out, or consent is
     * DENIED. Any "no" wins (contract item 24). PENDING is not blocked - it
     * collects on the device and sends nothing.
     */
    private fun blocked(): Boolean = isOptedOut || consent == TrackingConsent.DENIED

    /**
     * Whether one outbox entry may be sent now. A WITHDRAWAL - an
     * unsubscribe, the opt-out marker - is the person saying stop, not
     * tracking: it is delivered while they are opted out and whatever the
     * consent (contract item 36, owner decision 2026-10-06). The marker used
     * to wait for consent GRANTED, and an unsubscribe was refused outright
     * while opted out or denied - the one message that must always get
     * through.
     */
    private fun canSendEntry(entry: io.joryio.sdk.network.OutboxEntry): Boolean =
        if (isWithdrawal(entry)) isInitialized else canSend()

    /**
     * A withdrawal: an unsubscribe, or the opt-out marker set to TRUE. The
     * marker set back to `false` (optIn()) is not one - it says "track me
     * again", which waits for consent like any write, and the backend refuses
     * it from a suspended account (scan 5, Android NICE 1). It used to go out
     * by kind while consent was still denied or pending.
     */
    private fun isWithdrawal(entry: io.joryio.sdk.network.OutboxEntry): Boolean =
        entry.kind == KIND_UNSUBSCRIBE ||
            (entry.kind == KIND_OPT_OUT_MARKER && entry.body.contains("\"$TRACKING_OPTED_OUT_ATTRIBUTE\":true"))

    private fun isWithdrawalKind(kind: String): Boolean = kind == KIND_OPT_OUT_MARKER || kind == KIND_UNSUBSCRIBE

    /** Push the consent / opt-out state into the subsystems that send on their own. */
    private fun applySendGate() {
        queueManager.paused = isOptedOut || consent != TrackingConsent.GRANTED
    }

    /**
     * Hold a write in the outbox and send it when allowed. The request is
     * serialised NOW, on the caller's thread, so a replay - after consent, a
     * retry, a restart - carries the identity it was made under (a userId
     * that arrived since is added at send time, see [withCurrentUserId]).
     * Opted out or consent denied: nothing (callers check first) - except a
     * withdrawal, which is always kept and delivered (contract item 36).
     *
     * @param key what the write is about, when a newer write for the same
     *   key replaces a queued older one (contract item 37).
     */
    private fun enqueueWrite(
        kind: String,
        path: String,
        request: Any,
        key: String? = null,
        alsoReplaces: String? = null,
    ) {
        if (blocked() && !isWithdrawalKind(kind)) return
        // Per-key call order across set / unset / increment (contract item
        // 31; scan 3, finding 5): attribute SETS wait in the pending set and
        // were sent on their own path, so an unset or increment queued here
        // could land after a LATER set of the same key - or a set could
        // overtake an older unset. Every set made before this op is moved
        // into the outbox ahead of it, and the pending path sends nothing
        // while attribute ops wait here (see flushPendingAttributes).
        if (kind == KIND_ATTRIBUTES) sealPendingAttributes()
        addToOutbox(kind, path, request, key, alsoReplaces)
        if (holdOutboxDrain) return
        // A withdrawal does not wait out the SDK's own backoff (a 402
        // suspension's can reach minutes): the forced drain sends it now,
        // still behind a server Retry-After (scan 6, Android NICE 1).
        if (isWithdrawalKind(kind) && isInitialized) {
            scope.launch { drainOutbox(force = true) }
        } else if (canSend()) {
            scope.launch { drainOutbox() }
        }
    }

    /**
     * True while initialize() records the withdrawals made before a pre-init
     * wipe: they are only queued then (under the identity being erased), and
     * init's own outbox drain sends them once the SDK is fully built.
     */
    private var holdOutboxDrain = false

    // Declared ahead of init {}: initialize() runs the withdrawals made before
    // a pre-init wipe from inside it, and a property declared below init {} is
    // still null there.
    private val SUBSCRIPTION_CHANNELS = listOf("email", "sms", "whatsapp", "push", "viber")
    private val SUBSCRIPTION_STATUSES = listOf("optedIn", "subscribed", "unsubscribed")

    /**
     * Push clicks made while consent was PENDING (this launch only, like the
     * Session Start's hold). Above init {}: init can discard collected data
     * and take a launch tap.
     */
    private val heldPushClicks = ArrayDeque<String>()

    /**
     * Click-link tokens (`jr_t`) this process has accepted - sent or held -
     * so the same link handed in twice (onCreate and onNewIntent, say) is
     * sent once. Memory only: a token is never persisted. Guarded by itself.
     */
    private val acceptedLinkTokens = HashSet<String>()

    /**
     * Click-link tokens held while consent is PENDING - in memory only, never
     * on disk; sent on GRANTED, dropped on DENIED, an opt-out or a reset().
     * Guarded by [acceptedLinkTokens].
     */
    private val heldLinkTokens = ArrayDeque<String>()

    // ── Read from the foreground handler: declared ahead of init {} ───────
    //
    // init {} posts the lifecycle observer to the main thread when
    // initialize() runs elsewhere (the React Native bridge calls it from a
    // background thread). ON_START can then fire - and flags refresh, the
    // attribute retry run - while this constructor is still going, and a
    // property declared BELOW init {} is still null then: 1.4.0-beta.14 died
    // with a NullPointerException on `flagsAppVersion`'s lazy delegate in
    // FlagsManager.onForeground -> refresh on cold launches, and that refresh
    // was lost (caught by the coroutine handler). Keep anything the ON_START
    // path reads up here.

    /** The app's version, read once (sent as `context.appVersion`). */
    private val flagsAppVersion: String? by lazy {
        try {
            val pm = appContext.packageManager
            val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(appContext.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(appContext.packageName, 0)
            }
            info.versionName
        } catch (e: Exception) {
            null
        }
    }

    /** Failed pending-set flushes in a row; the retry backoff grows with it. */
    @Volatile
    private var attributeRetryFailures = 0
    private var attributeRetryJob: kotlinx.coroutines.Job? = null

    private fun addToOutbox(kind: String, path: String, request: Any, key: String? = null, alsoReplaces: String? = null) {
        val body = try {
            io.joryio.sdk.network.WireJson.gson.toJson(request)
        } catch (t: Throwable) {
            logger.error("Could not encode a $kind request: ${t.message}")
            return
        }
        outbox.add(
            io.joryio.sdk.network.OutboxEntry(java.util.UUID.randomUUID().toString(), kind, path, body, key = key),
            alsoReplaces = alsoReplaces,
        )
    }

    /**
     * Ids resolved at SEND time (contract item 38; scan 4, web finding 3):
     * a write captured with only the anonymous id - a newsletter signup
     * before login - that is sent after identify() carries the userId too,
     * as long as its anonymous id is still the current one. Under SDK
     * Authentication the server refuses an anonymous write to a profile that
     * has since been identified (403 SDK_ANONYMOUS_ID_IDENTIFIED), and that
     * 403 dropped the write. A write of a previous identity (reset() since)
     * keeps its own ids.
     */
    private fun withCurrentUserId(body: String): String {
        val (userId, anonymousId) = synchronized(identityLock) {
            identityManager.getUserId() to identityManager.getAnonymousId()
        }
        if (userId == null) return body
        return try {
            val json = com.google.gson.JsonParser.parseString(body) as? com.google.gson.JsonObject ?: return body
            val written = json.get("userId")
            val hasUser = written != null && written.isJsonPrimitive && written.asString.isNotBlank()
            val anon = json.get("anonymousId")?.takeIf { it.isJsonPrimitive }?.asString
            if (hasUser || anon != anonymousId) return body
            json.addProperty("userId", userId)
            io.joryio.sdk.network.WireJson.gson.toJson(json)
        } catch (e: Exception) {
            body
        }
    }

    /** Move the not-yet-sent attribute sets into the outbox, in front of whatever comes next. */
    private fun sealPendingAttributes() {
        synchronized(identityLock) { sealPendingAttributesLocked() }
    }

    /** [sealPendingAttributes] for a caller already holding [identityLock]. */
    private fun sealPendingAttributesLocked() {
        run {
            val values = identityManager.pending.pending()
            if (values.isEmpty()) return
            addToOutbox(
                KIND_ATTRIBUTES,
                "v1/attributes",
                SetAttributesRequest(
                    userId = identityManager.getUserId(),
                    anonymousId = identityManager.getAnonymousId(),
                    attributes = values,
                ),
            )
            // By value: a write that landed meanwhile stays pending.
            identityManager.pending.acknowledge(values)
        }
    }

    /**
     * Forget the retired SDK-auth tokens whose user has nothing left queued -
     * no outbox write, no event, no push unregister (owner decision D-a: a
     * token lives exactly as long as its user's leftovers).
     */
    private suspend fun pruneRetiredTokens() {
        try {
            if (networkClient.retiredTokenUserIds().isEmpty()) return
            val queued = queueManager.queuedUserIds() ?: return
            val active = HashSet<String>(queued)
            // The signed-in and the held (D-b) user's kept token is never
            // "nothing left": they are the ones who may still need it.
            identityManager.getUserId()?.let { active += it }
            storage.getHeldUserId()?.let { active += it }
            outbox.snapshot().forEach { entry -> userIdOf(entry.body)?.let { active += it } }
            storage.getPendingUnregister()?.let { json ->
                Regex("\"userId\"\\s*:\\s*\"([^\"]+)\"").findAll(json).forEach { active += it.groupValues[1] }
            }
            networkClient.pruneRetiredTokens(active)
        } catch (t: Throwable) {
            logger.debug("Could not prune retired SDK-auth tokens: ${t.message}")
        }
    }

    /**
     * wipeData(): the users whose kept token must survive the erasure - the
     * signed-in and held (D-b) users and anyone with a withdrawal still
     * queued (the outbox holds only withdrawals by then; the push unregister).
     */
    private fun usersWithWithdrawalsKept(): Set<String> {
        val keep = HashSet<String>()
        try {
            identityManager.getUserId()?.let { keep += it }
            storage.getHeldUserId()?.let { keep += it }
            outbox.snapshot().forEach { entry -> userIdOf(entry.body)?.let { keep += it } }
            storage.getPendingUnregister()?.let { json ->
                Regex("\"userId\"\\s*:\\s*\"([^\"]+)\"").findAll(json).forEach { keep += it.groupValues[1] }
            }
        } catch (t: Throwable) {
            logger.debug("Could not list the users with queued withdrawals: ${t.message}")
        }
        return keep
    }

    /** The userId a serialised outbox body carries, or null for an anonymous write. */
    private fun userIdOf(body: String): String? = try {
        (com.google.gson.JsonParser.parseString(body) as? com.google.gson.JsonObject)
            ?.get("userId")
            ?.takeIf { it.isJsonPrimitive }
            ?.asString
    } catch (e: Exception) {
        null
    }

    /** Send what the outbox holds, in order; schedule a retry when a send fails. */
    internal suspend fun drainOutbox(force: Boolean = false) {
        val retryIn = try {
            outbox.drain(
                force,
                canSend = { canSendEntry(it) },
                // A subscription change for a profile the server does not
                // have yet: the queued events are what create it.
                onProfileMissing = { queueManager.flush(force = true) },
                onDone = { entry -> onOutboxEntryDone(entry) },
                // Refused for good: never sent again, so its marks are stored.
                onDropped = { entry -> if (entry.kind == KIND_FLAG_EXPOSURES) flagsManager.exposuresSettled(entry.body) },
            ) { entry ->
                val body = withCurrentUserId(entry.body)
                val writer = userIdOf(body)
                if (entry.kind == KIND_FLAG_EXPOSURES) {
                    // One attempt per drain, no in-request retries: an attempt
                    // never outlives a wipeData() or an opt-out by re-sending
                    // itself. The outbox's own rules decide what comes next.
                    val answer = networkClient.postFlagExposures(body)
                    return@drain if (answer.status in 200..299) {
                        io.joryio.sdk.core.OutboxResult.Done
                    } else {
                        io.joryio.sdk.core.OutboxResult.from(
                            io.joryio.sdk.network.NetworkResult.Error(
                                "HTTP ${answer.status}",
                                isRetryable = true,
                                code = answer.status.takeIf { it > 0 },
                                retryAfterMs = answer.retryAfterMs,
                            ),
                            forCurrentUser = writer == null || isCurrentUser(writer),
                        )
                    }
                }
                val result = if (entry.kind == KIND_ATTRIBUTES) {
                    // One attribute request on the wire at a time: see
                    // attributeSendMutex.
                    attributeSendMutex.withLock { networkClient.postJson(entry.path, body) }
                } else {
                    networkClient.postJson(entry.path, body)
                }
                io.joryio.sdk.core.OutboxResult.from(
                    result,
                    forCurrentUser = writer == null || isCurrentUser(writer),
                )
            }
        } catch (e: Exception) {
            logger.error("Write outbox failed: ${e.message}", e)
            null
        }
        pruneRetiredTokens()
        if (retryIn == null) return
        outboxRetryJob?.cancel()
        outboxRetryJob = scope.launch {
            kotlinx.coroutines.delay(retryIn)
            drainOutbox()
        }
    }

    /**
     * A flag exposures batch the server did not take: into the outbox as it
     * was sent. At most FLAG_EXPOSURE_MARKS_MAX exposures wait there (the
     * oldest batch goes first), so exposures never crowd out the profile
     * writes.
     *
     * It counts as having failed once (1.4.0-beta.14): its first outbox
     * attempt waits the first backoff step, or the failed send's Retry-After
     * when longer - the drain below no longer re-sends it milliseconds later.
     */
    private fun enqueueFlagExposures(json: String, retryAfterMs: Long? = null) {
        val incoming = io.joryio.sdk.flags.exposureMarks(json).size
        while (true) {
            val waiting = outbox.snapshot().filter { it.kind == KIND_FLAG_EXPOSURES }
            if (waiting.isEmpty() || waiting.sumOf { io.joryio.sdk.flags.exposureMarks(it.body).size } + incoming <= io.joryio.sdk.flags.FLAG_EXPOSURE_MARKS_MAX) break
            val oldest = waiting.first().id
            outbox.removeIf { it.id == oldest }
        }
        outbox.addAfterFailedSend(
            io.joryio.sdk.network.OutboxEntry(java.util.UUID.randomUUID().toString(), KIND_FLAG_EXPOSURES, "v1/flags/exposures", json),
            retryAfterMs,
        )
        if (canSend()) scope.launch { drainOutbox() }
    }

    private fun onOutboxEntryDone(entry: io.joryio.sdk.network.OutboxEntry) {
        when (entry.kind) {
            KIND_FLAG_EXPOSURES -> flagsManager.exposuresSettled(entry.body)
            KIND_OPT_OUT_MARKER -> {
                // What the server holds for the person on the device now. A
                // logged-out user's marker reached THEIR profile, which says
                // nothing about this one's (contract v7 74).
                if (isCurrentMarkerSubject(entry.body, currentMarkerSubject())) {
                    storage.setOptOutMarkerAcked(entry.body.contains("\"$TRACKING_OPTED_OUT_ATTRIBUTE\":true"))
                }
                // The switch may have moved while this was on the wire.
                syncOptOutMarker()
            }
            KIND_ATTRIBUTES -> {
                try {
                    val attrs = (com.google.gson.JsonParser.parseString(entry.body) as? com.google.gson.JsonObject)
                        ?.getAsJsonObject("attributes")
                    attrs?.get(PUSH_PERMISSION_ATTRIBUTE)?.takeIf { it.isJsonPrimitive }?.asString?.let {
                        noteAttributesStored(mapOf(PUSH_PERMISSION_ATTRIBUTE to it))
                    }
                } catch (e: Exception) {
                    // Only the push_permission bookkeeping; the write is through.
                }
                // The last attribute op is through: the sets made after it may go.
                if (!outbox.any { it.kind == KIND_ATTRIBUTES } && !identityManager.pending.isEmpty()) {
                    scope.launch { flushPendingAttributes() }
                }
            }
        }
    }

    /**
     * Attributes the server confirmed. `push_permission` is remembered as
     * reported only HERE (scan 4, Android finding M6): it used to be stored
     * when the write was queued, so a write lost before delivery (an opt-out
     * discards pending writes, a 400 drops them) was remembered as sent and
     * the state was never reported again.
     */
    private fun noteAttributesStored(values: Map<String, Any?>) {
        (values[PUSH_PERMISSION_ATTRIBUTE] as? String)?.let { storage.setReportedPushPermission(it) }
    }

    /**
     * Keep the `tracking_opted_out` profile marker in step with the opt-out
     * switch (contract item 33; scan 3, findings 8 and 10): queued when the
     * switch differs from what the server last acknowledged - including a
     * decision made at init or before it - retried through the outbox until
     * acknowledged, and NOT sent when nothing changed. optIn() used to queue
     * a `false` on every call, and an opt-out decided at init was never
     * recorded at all.
     */
    private fun syncOptOutMarker() {
        val wanted = isOptedOut
        // Only the CURRENT person's unsent marker is superseded by the current
        // state (contract v7 74; scan 7, Android S2). A marker queued for
        // someone else - an opt-out made by a user who has logged out since -
        // is theirs and keeps its ids: it used to be removed here and queued
        // again under the CURRENT ids, at every launch, so the profile of the
        // person who opted out never got the record.
        val me = currentMarkerSubject()
        val mine = outbox.snapshot().filter { it.kind == KIND_OPT_OUT_MARKER && isCurrentMarkerSubject(it.body, me) }
        if (mine.lastOrNull()?.body?.contains("\"$TRACKING_OPTED_OUT_ATTRIBUTE\":$wanted") == true) {
            // Already on its way (the same guard as iOS).
            if (isInitialized) scope.launch { drainOutbox(force = wanted) }
            return
        }
        if (mine.isNotEmpty()) outbox.removeIf { it.kind == KIND_OPT_OUT_MARKER && isCurrentMarkerSubject(it.body, me) }
        if (wanted == storage.getOptOutMarkerAcked()) return
        addToOutbox(
            KIND_OPT_OUT_MARKER,
            "v1/attributes",
            SetAttributesRequest(
                // A withdrawal: the user an identify() held while tracking
                // was refused (D-b) - the same rule as an unsubscribe and a
                // push unregister on every SDK (contract v6 63). It used to go
                // to the anonymous profile only.
                userId = withdrawalUserId(),
                anonymousId = identityManager.getAnonymousId(),
                attributes = if (wanted) {
                    mapOf(TRACKING_OPTED_OUT_ATTRIBUTE to true)
                } else {
                    mapOf(TRACKING_OPTED_OUT_ATTRIBUTE to false)
                },
            ),
        )
        // The marker set to true is a withdrawal: it does not wait out the
        // SDK's own backoff (a 402 suspension's reaches minutes), like one
        // queued through enqueueWrite; a server Retry-After still holds
        // (contract v7 74; scan 7, Android NICE 1).
        if (isInitialized) scope.launch { drainOutbox(force = wanted) }
    }

    /**
     * Whether a queued opt-out marker is about the person on the device now:
     * the current anonymous id, and no user id or the user withdrawals go
     * out for (an anonymous marker is sent as the user identified since, see
     * [withCurrentUserId]). After reset() or identify() of another user the
     * old markers are someone else's.
     */
    private fun isCurrentMarkerSubject(body: String, current: MarkerSubject): Boolean = try {
        val json = com.google.gson.JsonParser.parseString(body) as? com.google.gson.JsonObject
        val anon = json?.get("anonymousId")?.takeIf { it.isJsonPrimitive }?.asString
        val user = json?.get("userId")?.takeIf { it.isJsonPrimitive }?.asString
        anon == current.anonymousId && (user.isNullOrBlank() || user in current.userIds)
    } catch (e: Exception) {
        true
    }

    private class MarkerSubject(val anonymousId: String, val userIds: Set<String>)

    /** Read before any outbox lock is taken: the identity lock is never taken inside it. */
    private fun currentMarkerSubject(): MarkerSubject = synchronized(identityLock) {
        MarkerSubject(
            identityManager.getAnonymousId(),
            setOfNotNull(withdrawalUserId(), identityManager.getUserId()),
        )
    }

    /**
     * The user a WITHDRAWAL is sent for (owner decision D-b; contract v6 63):
     * the one an identify() held while tracking was refused, else the
     * identified user. Used by every withdrawal - unsubscribes, group leaves,
     * the opt-out marker, the push unregister - and as the "current" user for
     * SDK-Authentication refusals, so a 401 on the held user's withdrawal asks
     * the app for a token instead of dropping it as a logged-out user's.
     */
    private fun withdrawalUserId(): String? = storage.getHeldUserId() ?: identityManager.getUserId()

    /** Whether [userId] is the person on this device now: identified, or held (D-b). */
    private fun isCurrentUser(userId: String): Boolean =
        userId == identityManager.getUserId() || userId == storage.getHeldUserId()

    init {
        // Initialize logger
        logger = Logger(
            enabled = config.enableDebug,
            // effectiveLogLevel, not logLevel: an unset level must follow
            // enableDebug, or turning debugging on logs nothing. See JoryioConfig.
            logLevel = config.effectiveLogLevel
        )

        logger.info("Initializing Joryio SDK v${Logger.SDK_VERSION}")

        // Kick off the push store's keystore setup NOW so it runs alongside the
        // main store's rather than after it. Android Keystore initialisation is
        // by far the most expensive thing in init (~163ms measured for the first
        // store), and bootstrapToken() reads this second file on the caller's
        // thread later in this same constructor.
        if (!keyRefused) PendingTokenStore.prewarm(appContext)

        // Initialize storage - in memory only when the key is refused (D619).
        storage = StorageManager(
            context = context,
            sdkKey = sdkKey,
            logger = logger,
            ephemeral = keyRefused,
        )

        // Consent, as early as storage allows - before any collection path can
        // run. The PERSISTED flag wins on its own: a user who called optOut()
        // last run must stay opted out even when the host app passes its
        // default config, which is the common case.
        //
        // An optOut() / optIn() / updateConsent() made BEFORE initialize()
        // (through the static methods) is applied HERE, not replayed after
        // init: replayed, it arrived after init had already started an in-app
        // sync and a push registration for a user who had said no.
        // A refused instance leaves them for the initialize() that succeeds (D619).
        val preInit = if (keyRefused) PreInitConsent(optOut = null, consent = null, wipe = false) else takePreInitConsent(appContext)
        // A refused instance records the privacy calls made on it as pre-init
        // decisions: give the recorder its Context, so they reach the disk too.
        if (keyRefused && PreInitStore.appContext == null) PreInitStore.appContext = appContext

        // The OPT-OUT switch (the person's own). `optOut = true` is PERSISTED
        // like an optOut() call; an optIn() / optOut() made before init wins
        // over the config.
        when {
            preInit.optOut != null -> storage.setOptedOut(preInit.optOut)
            config.optOut -> storage.setOptedOut(true)
        }
        isOptedOut = storage.getOptedOut()
        if (isOptedOut) logger.warn("User has opted out of tracking")

        // The CONSENT switch (the app's banner) - consent model A, contract
        // item 24. Independent of the opt-out: DENIED no longer turns into
        // an opt-out (scan 3, finding 4 - Android alone did that, so the same
        // banner answer meant different things on different platforms).
        consent = resolveConsentAtInit(preInit.consent ?: config.trackingConsent)
        when (consent) {
            TrackingConsent.DENIED -> logger.warn("Tracking consent denied: collecting nothing")
            TrackingConsent.PENDING -> logger.info(
                "Tracking consent pending: collecting on the device, sending nothing until updateConsent(GRANTED)",
            )
            TrackingConsent.GRANTED -> {}
        }

        // The channel name the messaging service shows; persisted because the
        // service can run before initialize() in a cold process.
        if (!keyRefused) io.joryio.sdk.push.PushSettings.saveChannelName(
            appContext,
            config.notificationChannelName?.takeIf { it.isNotBlank() } ?: io.joryio.sdk.push.PushSettings.DEFAULT_CHANNEL_NAME,
        )

        // Initialize identity manager
        identityManager = IdentityManager(
            storage = storage,
            logger = logger,
            initialUserId = config.userId,
            // Was never passed, so a caller-supplied anonymous id did nothing (A17).
            initialAnonymousId = config.anonymousId
        )
        // An explicit init userId wins over an identify() held by an earlier
        // launch (contract v6 63).
        if (!config.userId.isNullOrBlank() && storage.getHeldUserId() != null) storage.setHeldUserId(null)

        // Initialize session manager
        sessionManager = SessionManager(
            storage = storage,
            logger = logger,
            sessionTimeout = config.sessionTimeout
        )

        // Initialize network client
        networkClient = NetworkClient(
            context = context,
            sdkKey = sdkKey,
            apiHost = apiHost,
            logger = logger,
            maxRetries = config.maxRetries,
            retryBackoffMs = config.retryBackoffMs,
            enableDebug = config.enableDebug,
            enableSdkAuthentication = config.enableSdkAuthentication,
            sdkAuthenticationToken = config.sdkAuthenticationToken,
            // Was never passed; OkHttp sat on a hard-coded 30 s (A17).
            requestTimeoutMs = config.requestTimeout
        )

        // Logged-out users' SDK-auth tokens, kept with their leftovers across
        // a restart (owner decision D-a; scan 5, Android S5).
        networkClient.attachRetiredTokenStore(object : io.joryio.sdk.network.SdkAuthenticator.Store {
            override fun load() = storage.getRetiredAuthTokens()
            override fun save(tokens: Map<String, io.joryio.sdk.network.SdkAuthenticator.Retired>) =
                storage.setRetiredAuthTokens(tokens)
        })

        // Initialize queue manager
        queueManager = QueueManager(
            context = context,
            sdkKey = sdkKey,
            logger = logger,
            batchSize = config.batchSize,
            flushInterval = config.flushInterval,
            // Was never passed, so QueueManager's own 10,000 applied against a documented 1,000.
            maxQueueSize = config.maxQueueSize,
            ephemeral = keyRefused,
        )
        // Nothing is ever queued by a refused instance: no flush loop either.
        if (keyRefused) queueManager.stopAutoFlush()

        outbox = WriteOutbox(storage = storage, logger = logger, isWithdrawal = { isWithdrawal(it) })

        // What the server said, reduced to what the queue must do about it
        // (shared SDK contract item 3). It used to be Success -> delete, so a
        // 200 `success: false` deleted events the server had NOT stored.
        queueManager.onFlush = { batch ->
            io.joryio.sdk.queue.BatchSendResult.from(networkClient.trackBatch(batch))
        }

        // Initialize in-app messaging
        inAppMessagingManager = InAppMessagingManager(
            networkClient = networkClient,
            identityManager = identityManager,
            sessionManager = sessionManager,
            storage = storage,
            logger = logger,
            allowHtmlJsInAppMessages = allowHtmlJsInAppMessages,
            allowCustomScriptsInAppMessages = allowCustomScriptsInAppMessages,
        )
        inAppMessagingManager.canSend = { canSend() }

        placementManager = io.joryio.sdk.placements.PlacementManager(
            transport = object : io.joryio.sdk.placements.PlacementTransport {
                override suspend fun fetch(json: String) = networkClient.fetchPlacements(json)
                override suspend fun track(json: String) {
                    networkClient.postJson("v1/in-app/track", json)
                }
            },
            store = object : io.joryio.sdk.placements.PlacementCacheStore {
                override fun load() = storage.getPlacementsCache()
                override fun save(json: String?) = storage.setPlacementsCache(json)
            },
            consent = { placementConsent() },
            userId = { identityManager.getUserId() },
            anonymousId = { identityManager.getAnonymousId() },
            sessionId = { sessionManager.getSessionId() },
            capabilities = { placementCapabilities() },
            postMain = { r -> Handler(Looper.getMainLooper()).post(r) },
            log = { logger.debug(it) },
            // "Show when" (D465): `seconds` counts on the time_on_screen clock;
            // an event re-check goes only after its event has left the queue.
            screenClock = inAppMessagingManager.screenClock,
            deliverEvent = { queueManager.deliver(it) },
            isEventQueued = { queueManager.isQueued(it) },
            // A placement item's game block (BACKLOG D586): the web SDK's body - no campaignId.
            postGamePlay = { token, gameId, playId, onResult -> postGamePlay(token, gameId, playId, null, onResult) },
        )
        queueManager.afterFlush = { placementManager.onEventsFlushed() }

        cardManager = io.joryio.sdk.cards.CardManager(
            transport = object : io.joryio.sdk.cards.CardTransport {
                override suspend fun fetch(json: String) = networkClient.fetchCards(json)
                override suspend fun track(json: String) {
                    networkClient.postJson("v1/in-app/track", json)
                }
            },
            store = object : io.joryio.sdk.cards.CardStore {
                override fun loadFeed() = storage.getCardsCache()
                override fun saveFeed(json: String?) = storage.setCardsCache(json)
                override fun loadDeviceState() = storage.getCardsDeviceState()
                override fun saveDeviceState(json: String?) = storage.setCardsDeviceState(json)
            },
            consent = { placementConsent() },
            userId = { identityManager.getUserId() },
            anonymousId = { identityManager.getAnonymousId() },
            sessionId = { sessionManager.getSessionId() },
            capabilities = { listOf(io.joryio.sdk.cards.CARD_SDK_CAPABILITY, "content.native") },
            postMain = { r -> Handler(Looper.getMainLooper()).post(r) },
            log = { logger.debug(it) },
        )

        flagsManager = io.joryio.sdk.flags.FlagsManager(
            scope = scope,
            post = { path, json -> networkClient.postFlags(path, json) },
            postExposures = { json -> networkClient.postFlagExposures(json) },
            // A batch the server did not take goes to the persisted outbox, as
            // it was sent (1.4.0-beta.13); waiting there counts as exposed.
            enqueueExposures = { json, retryAfterMs -> enqueueFlagExposures(json, retryAfterMs) },
            pendingExposures = { outbox.snapshot().filter { it.kind == KIND_FLAG_EXPOSURES }.map { it.body } },
            canSend = { canSend() },
            userId = { identityManager.getUserId() },
            anonymousId = { identityManager.getAnonymousId() },
            sessionId = { sessionManager.getSessionId() },
            attributes = { identityManager.getUserAttributes() },
            context = { flagsContext() },
            load = { storage.getFlagsCache() },
            save = { storage.setFlagsCache(it) },
            loadExposures = { storage.getFlagExposures() },
            saveExposures = { storage.setFlagExposures(it) },
            postMain = { r -> Handler(Looper.getMainLooper()).post(r) },
            log = { logger.debug(it) },
        )

        // In-app display. Registered here so an integrating app gets working
        // in-app messaging without writing its own host - a setInAppMessageCallback
        // later overrides this rather than duplicating it.
        //
        // MUST come after `inAppMessagingManager` is constructed: this assigns
        // its `onMessageReady`. It used to run ~60 lines earlier, before the
        // manager existed, so initialize() died with a NullPointerException on
        // EVERY launch - which the RN bridge turned into a rejected promise and
        // in-app messaging never worked on Android at all.
        //
        // A refused instance (D619) skips it inside: it displays nothing, and a
        // later valid initialize() registers its own callbacks.
        setupDefaultInAppDisplay(context)

        // Clicks on notifications the SYSTEM drew (app in the background):
        // they open the launcher directly, never the trampoline. See
        // PushOpenTracker.
        if (!keyRefused) (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(pushOpenTracker)

        // Initialize push notifications (if FCM is available).
        //
        // Throwable, not Exception: firebase-messaging is compileOnly, so "not
        // available" arrives as NoClassDefFoundError — an Error. See
        // PushNotificationManager.bootstrapToken for the full note.
        pushManager = if (keyRefused) null else try {
            PushNotificationManager(
                context = appContext,
                networkClient = networkClient,
                identityManager = identityManager,
                storage = storage,
                logger = logger
            ).also { it.canSend = { canSend() } }
        } catch (t: Throwable) {
            logger.warn("FCM not available, push notifications disabled")
            null
        }

        applySendGate()
        // The held user (D-b) counts as current: their withdrawals carry
        // their token, and a refusal reaches the auth handler (contract v6 63).
        queueManager.currentUserId = { withdrawalUserId() }
        networkClient.currentUserId = { withdrawalUserId() }
        networkClient.isCurrentUser = { isCurrentUser(it) }
        pushManager?.withdrawalUserId = { withdrawalUserId() }

        // An SDK-auth token and handler set before initialize() apply HERE,
        // before the pre-init wipe, the in-app sync and the outbox drain below
        // (RN scan 7, N1; as iOS's pendingAuthToken): replayed from the
        // buffer, they landed after those first requests had gone out with no
        // token. Only a token set before any pre-init identify(), reset() or
        // wipeData() is taken early - one set after them keeps its place in
        // the replay, so a logout replayed later never retires the next
        // user's token. The buffered call still replays (the same token: no
        // change).
        preInit.authHandler?.let { setSdkAuthenticationErrorHandler(it) }
        preInit.authToken?.let { setSdkAuthenticationToken(it) }

        // wipeData() called before initialize(): erased HERE, before the
        // Session Start, the in-app sync and the push registration below
        // could run against the data being erased (contract item 25).
        if (preInit.wipe) {
            // The withdrawals made before that wipe go first, under the
            // identity it erases. The public methods refuse to run before the
            // SDK is marked ready, so it is marked for just these calls (this
            // instance is not published yet: nothing else can see it). With a
            // key for another platform nothing is ever sent, so they are not run.
            if (sdkKey.startsWith(SDK_KEY_PREFIX)) {
                isInitialized = true
                holdOutboxDrain = true
                try {
                    runActionsMadeBeforeTheWipe(this)
                } finally {
                    holdOutboxDrain = false
                    isInitialized = false
                }
            }
            wipeData(keepingToken = networkClient.currentSdkAuthenticationToken())
        }

        // Blocked at launch (opted out, or consent denied): nothing collected
        // before is kept either - the queue, the attribute writes and the
        // outbox a previous launch left behind.
        if (!keyRefused && blocked()) discardCollectedData()

        // The opt-out marker follows the switch, init-time decisions included.
        if (!keyRefused) syncOptOutMarker()

        // Validate the SDK-key format. A wrong/legacy key silently 401s every
        // request, so match the severity of the web SDK (which throws) WITHOUT
        // crashing the host app: log a prominent error and stay in a no-send state
        // (isInitialized stays false → every tracking call warn-drops).
        if (keyRefused) {
            android.util.Log.e(
                "Joryio",
                "Invalid SDK key: an Android SDK key starts with '$SDK_KEY_PREFIX'" +
                    (if (sdkKey.startsWith("jry_sdk_")) " - this is a key for another platform (iOS, web or a store)" else "") +
                    ". The SDK will NOT send any data. Copy the Android app's SDK key from Settings -> Apps in the Joryio dashboard."
            )
            logger.error("Invalid SDK key format; SDK running in no-send mode")
        } else {
            // Resolve the session BEFORE the lifecycle observer can fire
            // ON_START: with no stored session, checkAndRenew() there would see
            // none, start one and emit a second Session Start beside the one
            // below.
            //
            // A cold start that RESUMES an unexpired session sends no Session
            // Start (contract item 32): that session already has one. Every
            // launch inside the timeout used to send another.
            val resumedSession = sessionManager.resumedAtLaunch
            // The ONE place init starts a session (reads never do - contract
            // item 54): extends a resumed one, otherwise starts the new one
            // whose Session Start is sent below.
            sessionManager.checkAndRenew()

            // Setup lifecycle observer
            setupLifecycleObserver(context)

            // Mark ready BEFORE emitting the first event so trackSessionStart() is
            // not dropped by the isInitialized guard.
            isInitialized = true

            // An Activity that was already on screen when init ran (a late
            // init, a bridge that initializes from its Activity): no resume
            // callback is coming for it, so take it now.
            // initializeAsync() / a late init: the Activity that resumed while
            // the SDK was being built, seen from process start (scan 5, S3).
            val seed = seedActivity ?: ForegroundActivity.current()
            seed?.let { activity ->
                currentActivity = java.lang.ref.WeakReference(activity)
                try {
                    pushOpenTracker.handleAlreadyResumed(activity)
                } catch (t: Throwable) {
                    logger.debug("Could not check the launch intent: ${t.message}")
                }
            }

            // An identify() held while tracking was refused (D-b) runs now
            // when this launch may track - a config or pre-init grant / optIn
            // lifted the block. Before the Session Start, and before the calls
            // buffered before initialize() (replayed after this constructor),
            // which came later (contract v6 63; scan 6, Android S1). It used
            // to wait for a runtime updateConsent(GRANTED) / optIn() that never
            // came, and the stale held id then took over a later user's
            // withdrawals.
            releaseHeldIdentifyIfAllowed()

            // Track session start if enabled - for a NEW session only, or
            // for a resumed one that an earlier, blocked launch never
            // announced (its Session Start still owed - contract v8 85).
            val sessionStartOwed = storage.isSessionStartDue()
            if (sessionStartOwed) sessionStartDeferred = false
            if (trackSessionStartEnabled && (!resumedSession || sessionStartOwed)) {
                // An owed start opens a NEW session when it can be sent now;
                // while still blocked it stays owed, and the release starts one.
                if (resumedSession && !blocked()) sessionManager.startNewSession()
                trackSessionStartOrDefer()
            }

            // Sync in-app messages (a no-op while consent is pending)
            scope.launch {
                inAppMessagingManager.sync()
            }

            // Flags: the stored answer is readable at once; refreshed now
            // (only on a device whose app reads flags - nothing is fetched before).
            flagsManager.start()

            // Recover any FCM token captured before init and proactively register
            // the current token so onNewToken-before-init is never lost.
            //
            // Guarded because push is an OPTIONAL subsystem and this is the last
            // statement of initialize(): anything it throws would abort init after
            // isInitialized was already set, leaving a half-built SDK. This exact
            // call did that (NoClassDefFoundError from the compileOnly Firebase
            // artifact) in every app without push. No optional subsystem gets to
            // take down initialization.
            try {
                // A pre-init unregisterPush() waits in the buffer: push is
                // off from now, before the automatic token fetch below can
                // register (contract v6 69).
                if (hasBufferedUnregisterPush()) storage.setPushUnregistered(true)
                pushManager?.retryPendingUnregister()
                pushManager?.bootstrapToken()
            } catch (t: Throwable) {
                logger.warn("Push bootstrap failed, continuing without push: ${t.message}")
            }

            // Writes a previous launch could not deliver.
            if (outbox.size() > 0) scope.launch { drainOutbox(force = true) }

            // Report the permission state once the SDK is live. Cheap: only
            // sends when it differs from the last reported value.
            reportPushPermissionIfChanged()

            // The seeded Activity can host the opt-in launch prompt now.
            if (seed != null) postToMain { maybeRequestPushPermissionAtLaunch() }

            logger.info("Joryio SDK initialized successfully")
        }
        // Test seam: runs where an early ON_START can (every property
        // declared below init {} is still unassigned here).
        endOfInitForTesting?.invoke(this)
    }

    private fun postToMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else Handler(Looper.getMainLooper()).post(action)
    }

    /**
     * Setup app lifecycle observer
     */
    private fun setupLifecycleObserver(context: Context) {
        if (context !is Application) return

        // ProcessLifecycleOwner requires the MAIN thread. initialize() is not
        // guaranteed to run there - the React Native bridge calls it from a
        // background thread - and the resulting IllegalStateException aborted
        // initialize() entirely, so the SDK never started on RN Android.
        // Hop to the main looper rather than demanding callers know this.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { setupLifecycleObserver(context) }
            return
        }

        run {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> {
                            logger.debug("App came to foreground")
                            // A new session when the old one timed out while we
                            // were away - with its Session Start, as on iOS.
                            // This was updateActivity(), which refreshed the
                            // EXPIRED session instead: a session never ended
                            // while the process lived, however long the app
                            // sat in the background.
                            if (sessionManager.checkAndRenew() && trackSessionStartEnabled) {
                                trackSessionStartOrDefer()
                            }
                            // Resume periodic flushing (stopped on ON_STOP).
                            queueManager.startAutoFlush()
                            // A user can revoke notifications in system Settings
                            // while we are backgrounded; foreground is the only
                            // moment we can notice.
                            reportPushPermissionIfChanged()
                            maybeRequestPushPermissionAtLaunch()
                            // The time_on_screen clock resumes.
                            inAppMessagingManager.onForeground()
                            // Placements on screen whose answer outlived its TTL.
                            placementManager.onForeground()
                            // The card feed, when the app reads it and its TTL passed.
                            cardManager.onForeground()
                            // Flags: at most once per FLAGS_MIN_REFRESH_SECONDS.
                            flagsManager.onForeground()
                            // No-op when the backend already confirmed this
                            // token; retries only a registration that failed.
                            pushManager?.retryPendingUnregister()
                            pushManager?.retryRegistrationIfUnconfirmed()
                            scope.launch {
                                drainOutbox(force = true)
                                // Retry attributes BEFORE syncing: anything set
                                // while offline should be in the profile by the
                                // time targeting is evaluated, otherwise the
                                // sync decides on data we know to be stale and
                                // the message appears one foreground late.
                                flushPendingAttributes()
                                inAppMessagingManager.sync()
                            }
                        }
                        Lifecycle.Event.ON_STOP -> {
                            logger.debug("App went to background")
                            // Background time does not count toward time_on_screen.
                            inAppMessagingManager.onBackground()
                            scope.launch {
                                // Send what we have, THEN stop the periodic loop.
                                //
                                // The loop is `while (isActive) { delay(5s); flush() }`
                                // and nothing used to stop it, so a backgrounded app
                                // kept waking every 5 seconds for as long as the
                                // process lived — each tick running a SQLite
                                // getCount() against an empty queue. That is roughly
                                // 17k disk reads a day spent to discover there is
                                // nothing to do, on a device the user is not even
                                // using. Events tracked while backgrounded still
                                // persist to Room and go out on the next foreground
                                // (or immediately, when a batch fills).
                                queueManager.flush(force = true)
                                queueManager.stopAutoFlush()
                            }
                        }
                        else -> {}
                    }
                }
            )
        }
    }

    /**
     * Track session start event
     */
    private fun trackSessionStart() {
        val deviceId = storage.getDeviceId()
        val deviceProperties = DeviceInfo.getTrackingProperties(appContext, deviceId)
        val properties = deviceProperties.toMutableMap()
        properties["session_id"] = sessionManager.getSessionId()
        track(SESSION_START_EVENT, properties)
    }

    /**
     * Session Start now - queued on the device while consent is PENDING, so
     * it stays ahead of the events of its session when they are released
     * (contract item 32; it used to be held back and sent AFTER them) - or,
     * while collection is blocked, when the block lifts.
     */
    private fun trackSessionStartOrDefer() {
        if (blocked()) {
            sessionStartDeferred = true
            return
        }
        trackSessionStart()
    }

    /**
     * Consent at launch (contract item 24): an explicit GRANTED lifts a stored
     * denial, an explicit DENIED is stored, PENDING holds this launch only and
     * never overrides a stored denial, and "not set" (null) keeps a stored
     * denial or otherwise behaves as granted.
     */
    private fun resolveConsentAtInit(explicit: TrackingConsent?): TrackingConsent = when (explicit) {
        TrackingConsent.GRANTED -> {
            storage.setConsentDenied(false)
            TrackingConsent.GRANTED
        }
        TrackingConsent.DENIED -> {
            storage.setConsentDenied(true)
            TrackingConsent.DENIED
        }
        TrackingConsent.PENDING ->
            if (storage.getConsentDenied()) TrackingConsent.DENIED else TrackingConsent.PENDING
        null ->
            if (storage.getConsentDenied()) TrackingConsent.DENIED else TrackingConsent.GRANTED
    }

    // MARK: - Event Tracking

    /**
     * Track an event.
     *
     * Parameters are nullable for Java callers (the Unity bridge passes null
     * for "no properties"): a null from Java used to throw a
     * NullPointerException inside Kotlin's parameter check - a crash in the
     * host app from an analytics call.
     */
    @JvmOverloads
    fun track(eventName: String?, properties: Map<String, Any?>? = emptyMap()) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot track event")
            return
        }
        if (blocked()) {
            logger.debug("User opted out or consent denied, skipping track")
            return
        }
        // Empty only, not blank: the backend's name rule is 1-255 characters
        // and nothing else (isValidSdkEventName; contract item 41), so a
        // whitespace-only name is a name it stores - the same on every SDK.
        if (eventName.isNullOrEmpty()) {
            logger.warn("track() needs an event name; ignored")
            return
        }
        // NaN / Infinity: that property dropped with a warning, the event
        // still tracked (contract item 49). The whole event used to be
        // dropped as "cannot be serialized", where web sent the rest.
        val props = NonFinite.sanitize(properties ?: emptyMap(), logger, "track('${eventName.take(64)}')")

        // The backend's limits, checked HERE (contract item 29): an event the
        // server refuses for good used to be queued, refused, kept for retry
        // and sent again forever.
        io.joryio.sdk.core.EventLimits.violation(eventName, props)?.let { why ->
            logger.error("Event '${eventName.take(64)}' not tracked: $why")
            return
        }

        // A session that timed out while the app stayed in the FOREGROUND
        // (no ON_START to notice it): start the new one with its Session
        // Start, before this event, as iOS does. getSessionId() below used to
        // roll the session over silently, so a long foreground idle produced a
        // new session id with no Session Start at all.
        if (eventName != SESSION_START_EVENT && sessionManager.checkAndRenew() && trackSessionStartEnabled) {
            trackSessionStartOrDefer()
        }

        // Built NOW, on the caller's thread: the identity an event carries is
        // the one in force when it was tracked. Built inside the coroutine it
        // could pick up the NEXT identity when reset() or identify() landed
        // between the call and the coroutine running.
        val event = Event(
            type = eventName,
            properties = props,
            timestamp = Date(),
            userId = identityManager.getUserId(),
            anonymousId = identityManager.getAnonymousId(),
            sessionId = sessionManager.getSessionId()
        )
        // Captured now for the same reason: an optOut() between this call and
        // the insert must still discard this event.
        val queueGeneration = queueManager.generation

        val enqueued = scope.launch {
            try {
                queueManager.enqueue(event, queueGeneration)
                sessionManager.updateActivity()

                // Send immediately if configured. `sendImmediately` was stored and
                // never read here (audit 2026-09-26, A17); web and iOS flush after
                // each track when it is on, so Android now does the same.
                if (sendImmediately) {
                    queueManager.flush()
                }
            } catch (e: Exception) {
                logger.error("Failed to track event: ${e.message}", e)
            }
        }

        // Show anything waiting on this event - locally, no round trip. AFTER
        // the event is queued: the event is data and must be recorded whether
        // or not it triggers a message.
        try {
            inAppMessagingManager.onEventTracked(eventName, props)
            // A Show when re-check runs once THIS event is queued, then sent.
            placementManager.onEventTracked(eventName, props, event) { enqueued.join() }
            // A screen view also moves the time_on_screen clock (ScreenClock.kt) -
            // from the event, so a trackScreen held before initialize() and a
            // hand-written track("Screen Viewed") count too.
            if (eventName == "Screen Viewed") {
                (props["screen_name"] as? String)?.let { inAppMessagingManager.onScreenViewed(it) }
            }
        } catch (e: Exception) {
            logger.error("In-app trigger evaluation failed: ${e.message}", e)
        }
    }

    /**
     * Track screen view
     */
    @JvmOverloads
    fun trackScreen(screenName: String?, properties: Map<String, Any?>? = emptyMap()) {
        if (screenName.isNullOrBlank()) {
            logger.warn("trackScreen() needs a screen name; ignored")
            return
        }
        val enrichedProperties = (properties ?: emptyMap()).toMutableMap()
        enrichedProperties["screen_name"] = screenName

        track("Screen Viewed", enrichedProperties)
    }

    // MARK: - User Identity

    /**
     * Identify a user
     */
    fun identify(userId: String?) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot identify user")
            return
        }
        if (userId.isNullOrBlank()) {
            logger.warn("identify() needs a user id; ignored")
            return
        }
        if (blocked()) {
            // Owner decision D-b: kept on the device only - no request, no
            // profile write, no tracking - so a withdrawal made meanwhile (an
            // unsubscribe) carries the right userId. The real identify runs
            // when tracking is allowed again (releaseHeldWork).
            storage.setHeldUserId(userId)
            // A token kept on standby for them is theirs now (contract v9 89):
            // no longer "the next user's", so no wipe drops it.
            networkClient.unflagStandbySdkAuthenticationToken(userId)
            logger.debug("Opted out or consent denied: identify held on the device for withdrawals only")
            return
        }
        // A real identify replaces any held one (contract v6 63): left in
        // place, a stale held id took over this user's withdrawals.
        if (storage.getHeldUserId() != null) storage.setHeldUserId(null)

        // Under the identity lock: an identify right after reset() must merge
        // with the NEW anonymous id, never the one reset() replaced.
        var switchedUser = false
        val (request, changed) = synchronized(identityLock) {
            val before = identityManager.getUserId()
            if (before != null && before != userId) {
                switchedUser = true
                // Another user WITHOUT reset() (contract item 53): treated as
                // reset-then-identify for what belongs to the outgoing user.
                // Their attribute writes not yet sent go out under THEIR ids
                // (sealed into the outbox now, ids captured now), and the
                // session's SDK-auth token goes with their leftovers - unless
                // the app already set the incoming user's. Both used to go out
                // under the new user: A's traits on B's profile, and A's
                // queued writes with B's token, refused and dropped.
                sealPendingAttributesLocked()
                // ...and their attributes are not the next user's: cleared before
                // any request for the new user (flags, in-app sync), as on iOS.
                identityManager.clearTraitBag()
                identityGeneration++
                networkClient.retireSdkAuthenticationTokenOnSwitch(before, userId)
            }
            identityManager.identify(userId)
            networkClient.adoptRetiredSdkAuthenticationToken(userId)
            IdentifyRequest(
                userId = userId,
                anonymousId = identityManager.getAnonymousId(),
                attributes = emptyMap()
            ) to (before != userId)
        }
        // Another user: the previous user's exposure marks go too (BACKLOG D479).
        if (switchedUser) flagsManager.clearExposureMarks()
        sessionManager.updateActivity()
        enqueueWrite("identify", "v1/identify", request)
        // A sync in flight was asked for the previous identity: its answer is
        // discarded and a fresh sync follows it (contract item 26).
        if (changed) {
            inAppMessagingManager.invalidate()
            // A message held for the previous person is not this one's.
            dropHeldForHandler()
            placementManager.invalidate()
            // A new person: the anonymous visitor's read / dismissed state goes too.
            cardManager.invalidate(clearDeviceState = true)
            // Nor the flags; their unsent exposures go as them.
            flagsManager.onIdentityChanged()
            // The stored push token is re-bound to the new person, as iOS does
            // and reset() already did here (Scan 9, finding 3). Without it a
            // switch A -> B without reset() left A's pushes landing on the
            // device B signed in on until the next unrelated re-registration.
            // Only on a change: the same user identified again sends nothing.
            pushManager?.reregisterToken()
        }
    }

    /**
     * Attach a labelled identifier to this person - a loyalty number, a CRM id.
     *
     * Works BEFORE identify() too (shared SDK contract item 2): the alias is
     * sent with the anonymous id (and the user id once there is one), so it
     * lands on the anonymous profile and follows it through the merge at
     * login. It used to refuse with "user is not identified".
     *
     * @param label lowercase letters, digits and underscores, e.g. "loyalty_id"
     * @param name the identifier itself
     */
    fun addAlias(label: String?, name: String?) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot add alias")
            return
        }
        if (blocked()) {
            logger.debug("User opted out or consent denied, skipping addAlias")
            return
        }
        if (label.isNullOrBlank() || name.isNullOrBlank()) {
            logger.warn("addAlias() needs a label and a name; ignored")
            return
        }
        val request = io.joryio.sdk.network.AddAliasRequest(
            anonymousId = identityManager.getAnonymousId(),
            userId = identityManager.getUserId(),
            aliasLabel = label,
            aliasName = name,
        )
        enqueueWrite("alias", "v1/alias/add", request)
    }

    /**
     * Logout (shared SDK contract item 6).
     *
     * Starts a NEW anonymous identity and forgets everything held for the
     * outgoing person: user id, unsent attribute writes and their timer,
     * requests waiting on consent, held and delayed in-app messages. Then
     * re-registers the push token under the new identity (unless opted out)
     * and re-syncs in-app messages for it.
     *
     * Synchronous, so a track() on the next line is already recorded under
     * the new identity. It used to run inside a coroutine, and the anonymous
     * id survived it.
     */
    fun reset() = resetIdentity(null)

    /**
     * [reset], then adopt [anonymousId] instead of a new random id (BACKLOG
     * D366). For a host that keeps its own visitor id, so the SDK and the
     * host stay ONE visitor after a logout.
     *
     * Everything [reset] does happens. The id must be 8 to 255 letters,
     * digits, `.`, `_`, `:` or `-` ([ResetTo.ANONYMOUS_ID_PATTERN]), must not
     * have the shape of a Joryio profile id (24 lowercase hex) and must not be
     * the user id this SDK holds (signed in, or kept for withdrawals), nor the
     * anonymous id it holds while a user is signed in (that id is tied to the
     * signed-in user's profile). A refused id is logged and the call is a
     * plain [reset] - a random id - so a logout is never skipped. The same
     * rule on all five SDKs.
     *
     * [onResult] gets `true` when the id was adopted, `false` when it was
     * refused (a random id was used) or the SDK is not initialized. It runs
     * once, when the call runs: for a call held before initialize(), after
     * initialize(); a held call discarded before then never answers.
     *
     * An anonymous id is a claim, not a credential: whoever holds one already
     * tied to an identified profile is treated as that visitor, unless SDK
     * Authentication is on (anonymous writes to an identified profile are
     * then refused). Adopt only ids your own app issued for this device.
     */
    fun resetTo(anonymousId: String?, onResult: ((Boolean) -> Unit)? = null) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot reset")
            answerResetTo(onResult, false)
            return
        }
        val userId = identityManager.getUserId()
        val refusal = ResetTo.refusal(
            anonymousId,
            listOf(userId, storage.getHeldUserId()),
            if (userId != null) identityManager.getAnonymousId() else null,
            storage.getSignedInAnonymousIds(),
        )
        if (refusal != null) logger.error("$refusal; a random anonymous id is used instead")
        resetIdentity(if (refusal == null) anonymousId else null)
        answerResetTo(onResult, refusal == null)
    }

    private fun answerResetTo(onResult: ((Boolean) -> Unit)?, adopted: Boolean) {
        try {
            onResult?.invoke(adopted)
        } catch (t: Throwable) {
            logger.error("resetTo callback threw: ${t.message}", t)
        }
    }

    private fun resetIdentity(anonymousId: String?) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot reset")
            return
        }

        try {
            // Identity and session FIRST, synchronously (shared SDK contract
            // item 16): an identify() on the next line must use the NEW
            // anonymous id. Anything already queued carries its own ids and is
            // flushed afterwards, never re-labelled.
            attributeFlushJob?.cancel()
            // The SDK-Authentication token is the outgoing user's (contract
            // item 39): kept as the session's, it went out on the next
            // person's requests; cleared outright, the outgoing user's own
            // last events got a 401 and were dropped. It stays bound to them.
            // Never standby when it is the signed-in user's own (contract v9 89).
            networkClient.retireSdkAuthenticationToken(withdrawalUserId(), identityManager.getUserId())
            // The outgoing user's anonymous id is tied to their profile: a
            // later resetTo() must never hand it to someone else (D366).
            if (identityManager.getUserId() != null) storage.rememberSignedInAnonymousId(identityManager.getAnonymousId())
            synchronized(identityLock) {
                identityGeneration++
                identityManager.reset(anonymousId)
            }
            storage.setHeldUserId(null)
            // A click-link token held for the outgoing visitor is not the
            // next one's: it would attribute the new visitor's events to them.
            synchronized(acceptedLinkTokens) { heldLinkTokens.clear() }
            // Attribute ops of the outgoing person are dropped with their
            // pending writes (contract item 6). Identify, aliases and
            // subscription changes stay: they carry the outgoing ids and are
            // still true.
            outbox.removeIf { it.kind == KIND_ATTRIBUTES }
            attributeRefusals = 0
            sessionManager.startNewSession()
            inAppMessagingManager.clear()
            placementManager.invalidate()
            cardManager.invalidate(clearDeviceState = true)
            pendingCampaign = null
            dropHeldForHandler()
            // The previous person's flags; their unsent exposures go as them.
            flagsManager.onIdentityChanged()
            // ...and their exposure marks (BACKLOG D479).
            flagsManager.clearExposureMarks()

            // Re-associate the device token with the fresh anonymous
            // identity so a new user does not inherit the previous user's
            // token association. The backend keys devices by userId, so
            // skipping this leaves the row pointing at the person who just
            // logged out - the next user of the phone would receive their
            // notifications. Skipped (inside) while opted out or pending.
            pushManager?.reregisterToken()

            // A new person, a new session - with its Session Start, as on web.
            if (trackSessionStartEnabled) trackSessionStartOrDefer()

            scope.launch {
                drainOutbox(force = true)
                queueManager.flush(force = true)
                pruneRetiredTokens()
                inAppMessagingManager.sync()
            }

            logger.info("User identity reset")
        } catch (e: Exception) {
            logger.error("Failed to reset user: ${e.message}", e)
        }
    }

    // MARK: - User Attributes

    /**
     * Set user attributes
     */
    fun setAttributes(attributes: UserAttributes?) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot set attributes")
            return
        }
        if (blocked()) {
            logger.debug("User opted out or consent denied, skipping setAttributes")
            return
        }
        if (attributes.isNullOrEmpty()) return
        // NaN / Infinity: that key dropped with a warning, the rest set
        // (contract item 49; scan 5, B1 - it threw into the host and then
        // poisoned every later attribute flush and in-app sync).
        @Suppress("NAME_SHADOWING")
        val attributes = NonFinite.sanitize(attributes, logger, "setAttributes")

        // A null value means "remove this attribute" (shared SDK contract
        // item 19), the same on every platform. Sent as a null it was dropped
        // by the JSON encoder - the call did nothing at all.
        val nullKeys = attributes.filter { it.value == null }.keys.filter { it.isNotBlank() }
        if (nullKeys.isNotEmpty()) unsetAttributes(nullKeys.toList())
        val toSet = attributes.filter { it.value != null && it.key.isNotBlank() }
        if (toSet.isEmpty()) return
        setAttributesInternal(toSet)
    }

    private fun setAttributesInternal(attributes: Map<String, Any?>) {
        // Save locally
        identityManager.setAttributes(attributes)

        // A differential-sync campaign may be waiting on one of these. Cheap:
        // returns immediately unless a campaign actually watches the key.
        inAppMessagingManager.attributesDidChange(attributes.keys)

        // Not acknowledged until the server says so. Recorded BEFORE the
        // attempt so a failure needs no special handling - the value is already
        // queued, and the flush below either clears it or leaves it for the
        // next trigger. While consent is pending it simply waits here.
        identityManager.pending.mark(attributes)

        scheduleAttributeFlush()
    }

    /**
     * Send everything the server has not acknowledged, and clear what it took.
     *
     * Retried rather than dropped: called after every [setAttributes], on
     * foreground, and before an in-app sync. A failure leaves the values
     * queued, so the next trigger picks them up - which is what makes an
     * attribute set while offline survive.
     *
     * Sends the whole pending set, not just the newest call: if three writes
     * failed while offline, reconnecting must deliver all three.
     */
    /**
     * Coalesce a burst of writes into one request - see the iOS twin.
     *
     * A debounce, not a fixed interval: a single write still goes out promptly
     * and only a burst is held. The foreground and pre-sync paths call
     * [flushPendingAttributes] directly, bypassing this, so nothing set while
     * offline waits on a timer.
     */
    private fun scheduleAttributeFlush() {
        attributeFlushJob?.cancel()
        attributeFlushJob = scope.launch {
            kotlinx.coroutines.delay(ATTRIBUTE_FLUSH_DEBOUNCE_MS)
            // The flush itself is launched OUTSIDE this job, so a newer write
            // cancels only the wait, never a request already on the wire -
            // cancelling one mid-flight lost its acknowledgement and sent the
            // same values again.
            scope.launch { flushPendingAttributes() }
        }
    }

    internal suspend fun flushPendingAttributes() {
        // Nothing leaves the device while consent is pending or opted out; the
        // values wait in the pending set (opt-out clears it).
        if (!canSend()) return

        // Attribute ops (unset / increment, and the sets sealed ahead of them)
        // still waiting in the outbox are OLDER than everything here: they go
        // first, or a set could overtake an unset of the same key (contract
        // item 31). The outbox calls back when its last attribute op is
        // through (onOutboxEntryDone).
        if (outbox.any { it.kind == KIND_ATTRIBUTES }) {
            drainOutbox()
            if (outbox.any { it.kind == KIND_ATTRIBUTES }) return
        }

        // Serialize + coalesce - see the iOS twin. A burst of setAttributes
        // must not become a burst of overlapping requests.
        synchronized(flushLock) {
            if (isFlushingAttributes) {
                flushAgainRequested = true
                return
            }
            isFlushingAttributes = true
        }

        try {
            // Snapshot AND send inside the attribute lock (contract item 46):
            // an attribute op queued in the outbox meanwhile is older than
            // nothing read here, and one queued while this is on the wire
            // waits for it - so the newer op always lands last.
            attributeSendMutex.withLock {
                // Re-checked under the lock: an op that sealed these values
                // into the outbox since the check above goes first.
                if (outbox.any { it.kind == KIND_ATTRIBUTES }) return@withLock
                // Values, ids and generation read together: see identityLock.
                val (toSend, request, generation) = synchronized(identityLock) {
                    val values = identityManager.pending.pending()
                    Triple(
                        values,
                        SetAttributesRequest(
                            userId = identityManager.getUserId(),
                            anonymousId = identityManager.getAnonymousId(),
                            attributes = values
                        ),
                        identityGeneration,
                    )
                }
                if (toSend.isEmpty()) return@withLock
                sendPendingAttributes(toSend, request, generation)
            }
        } finally {
            val again = synchronized(flushLock) {
                isFlushingAttributes = false
                val a = flushAgainRequested
                flushAgainRequested = false
                a
            }
            if (again) flushPendingAttributes()
        }
    }

    private suspend fun sendPendingAttributes(
        toSend: Map<String, Any?>,
        request: SetAttributesRequest,
        generation: Int,
    ) {
        // Dropped after the same number of answered refusals as an outbox
        // write (contract item 40); offline, 429 and 5xx never count.
        fun refused(why: String) {
            if (++attributeRefusals >= io.joryio.sdk.core.WriteOutbox.MAX_ATTEMPTS_PER_ENTRY) {
                attributeRefusals = 0
                if (generation == identityGeneration) identityManager.pending.acknowledge(toSend)
                logger.error("Attributes ${toSend.keys} still refused after repeated attempts ($why); dropped")
            } else {
                logger.warn("Server did not store attributes; will retry: $why")
                scheduleAttributeRetry()
            }
        }
        try {
            // Acknowledged ONLY on a confirmed success. setAttributes()
            // reports failure as a value, not an exception, and the ack used
            // to run regardless - so an attribute set offline was
            // "acknowledged" by the failed request and never sent, the exact
            // loss this pending set exists to prevent.
            when (val result = networkClient.setAttributes(request)) {
                is NetworkResult.Success -> if (result.data.success) {
                    attributeRefusals = 0
                    attributeRetryFailures = 0
                    // Clears only keys whose value is still the one we sent, so a
                    // write that landed mid-flight stays pending, not acked away.
                    // Not at all after a reset: those are the next person's.
                    if (generation == identityGeneration) {
                        identityManager.pending.acknowledge(toSend)
                        noteAttributesStored(toSend)
                    }
                    logger.info("Attributes sent to server (${toSend.size})")
                } else {
                    refused(result.data.message ?: "success: false")
                }
                is NetworkResult.Error -> when (result.code) {
                    // Refused as sent (validation, too large) or by the
                    // identity policy: it will never be accepted. Dropped -
                    // it was retried on every trigger for the life of the
                    // install (scan 3, finding 9; contract item 28).
                    400, 403, 413, 422 -> {
                        if (generation == identityGeneration) identityManager.pending.acknowledge(toSend)
                        logger.error(
                            "Server refused attributes ${toSend.keys} (${result.message}); dropped",
                        )
                    }
                    401, 404 -> refused(result.message)
                    else -> {
                        logger.warn("Failed to send attributes, will retry: ${result.message}")
                        scheduleAttributeRetry(result.retryAfterMs)
                    }
                }
            }
        } catch (e: Exception) {
            logger.error("Failed to send attributes, will retry: ${e.message}", e)
            scheduleAttributeRetry()
        }
    }

    /**
     * Retry a failed pending-set flush on a backoff (scan 5, Android NICE 3;
     * contract item 3). It used to wait for the next setAttributes(),
     * foreground or sync - so attributes set while offline could sit unsent
     * for as long as the app stayed open. Offline and 5xx never count toward
     * dropping; this only decides WHEN to try again.
     */
    private fun scheduleAttributeRetry(retryAfterMs: Long? = null) {
        attributeRetryFailures++
        val backoff = (ATTRIBUTE_RETRY_BASE_MS * (1L shl attributeRetryFailures.coerceAtMost(7)))
            .coerceAtMost(io.joryio.sdk.core.WriteOutbox.MAX_BACKOFF_MS)
        val wait = maxOf(backoff, retryAfterMs ?: 0L)
        attributeRetryJob?.cancel()
        attributeRetryJob = scope.launch {
            kotlinx.coroutines.delay(wait)
            flushPendingAttributes()
        }
    }

    // MARK: - Tracking consent and opt-out
    //
    // Consent model A (shared SDK contract item 24), the same on every SDK.
    // Two independent switches:
    //   consent  updateConsent(GRANTED / DENIED / PENDING) - the app's banner
    //   opt-out  optOut() / optIn()                         - the person's own
    // The SDK collects only when consent is GRANTED and the person has not
    // opted out; any "no" wins. A consent value never lifts an opt-out, and
    // the opt-out never changes stored consent. Android used to map
    // updateConsent(DENIED) to optOut() and GRANTED to optIn().

    /**
     * Record the app's tracking-consent decision (its consent banner).
     *
     * - [TrackingConsent.GRANTED]: collect and send - releasing what was held
     *   while consent was pending. Lifts a stored denial. Does NOT lift an
     *   opt-out: only [optIn] does.
     * - [TrackingConsent.DENIED]: collect nothing and discard what is held.
     *   PERSISTED until updateConsent(GRANTED). Does not opt the person out.
     * - [TrackingConsent.PENDING]: keep events and attributes on the device and
     *   send nothing until a decision. This launch only; ignored while consent
     *   is DENIED.
     */
    fun updateConsent(consent: TrackingConsent?) {
        // A privacy decision is never lost (D619): on a refused instance it is
        // recorded as one made before initialize() - in memory and on disk
        // (PreInitStore) - and the valid initialize() applies it.
        if (keyRefused) {
            Companion.updateConsent(consent)
            return
        }
        when (consent) {
            TrackingConsent.GRANTED -> {
                val was = this.consent
                storage.setConsentDenied(false)
                this.consent = TrackingConsent.GRANTED
                applySendGate()
                logger.info("Tracking consent granted")
                if (!isInitialized) return
                if (was == TrackingConsent.GRANTED) {
                    // Nothing was held by consent - but an identify held by an
                    // earlier launch's denial still runs (contract v6 63).
                    releaseHeldIdentifyIfAllowed()
                    return
                }
                inAppMessagingManager.invalidate()
                dropHeldForHandler()
                placementManager.invalidate()
                cardManager.invalidate(clearDeviceState = false)
                // Flags: a withdrawal drops unsent exposures; a grant fetches.
                flagsManager.onIdentityChanged()
                if (isOptedOut) {
                    // Nothing to release; the opt-out marker may go out now.
                    scope.launch { drainOutbox(force = true) }
                } else {
                    scope.launch { releaseHeldWork() }
                }
            }
            TrackingConsent.DENIED -> {
                storage.setConsentDenied(true)
                this.consent = TrackingConsent.DENIED
                applySendGate()
                discardCollectedData()
                inAppMessagingManager.invalidate()
                dropHeldForHandler()
                placementManager.invalidate()
                cardManager.invalidate(clearDeviceState = false)
                // Flags: a withdrawal drops unsent exposures; a grant fetches.
                flagsManager.onIdentityChanged()
                logger.info("Tracking consent denied: collecting nothing")
            }
            TrackingConsent.PENDING -> {
                if (this.consent == TrackingConsent.DENIED || storage.getConsentDenied()) {
                    // "Undecided" does not reopen a denial (contract item 24).
                    logger.info("updateConsent(PENDING) ignored: consent is denied; updateConsent(GRANTED) lifts it")
                    return
                }
                this.consent = TrackingConsent.PENDING
                applySendGate()
                inAppMessagingManager.invalidate()
                dropHeldForHandler()
                placementManager.invalidate()
                cardManager.invalidate(clearDeviceState = false)
                // Flags: a withdrawal drops unsent exposures; a grant fetches.
                flagsManager.onIdentityChanged()
                logger.info("Tracking consent pending: holding data on the device")
            }
            null -> logger.warn("updateConsent() needs a value; ignored")
        }
    }

    /** The current tracking consent (the banner switch); see [isUserOptedOut] for the opt-out. */
    fun getTrackingConsent(): TrackingConsent =
        // A refused instance answers what is decided or stored (D619), as before initialize().
        if (keyRefused) Companion.getTrackingConsent() ?: TrackingConsent.GRANTED else consent

    /**
     * The person's own opt-out. PERSISTED, so it survives a restart; only
     * [optIn] lifts it - a consent value never does.
     *
     * Everything collected and not yet sent is DROPPED, not delivered later:
     * queued events, pending attribute writes, held requests, a Session Start
     * waiting on consent - except withdrawals (an unsubscribe not yet
     * delivered, a push unregister), which are still sent. Then the opt-out
     * is recorded on the profile as `tracking_opted_out: true` - a consent
     * RECORD, not tracking - sent whatever the
     * consent, and retried until the server has it (contract item 36).
     */
    fun optOut() {
        // Recorded for the valid initialize() on a refused instance (D619).
        if (keyRefused) {
            Companion.optOut()
            return
        }
        isOptedOut = true
        storage.setOptedOut(true)
        applySendGate()
        discardCollectedData()
        inAppMessagingManager.invalidate()
        dropHeldForHandler()
        placementManager.invalidate()
        cardManager.invalidate(clearDeviceState = false)
        flagsManager.onIdentityChanged()
        syncOptOutMarker()
        logger.info("User opted out of tracking")
    }

    /**
     * Everything collected and not yet sent: dropped, never delivered later.
     * Withdrawals stay - the opt-out marker (the record of this very
     * decision) and unsubscribes (contract item 36: a person who opts out
     * right after unsubscribing must still be unsubscribed) - and their
     * retries continue.
     */
    private fun discardCollectedData() {
        attributeFlushJob?.cancel()
        attributeRetryJob?.cancel()
        identityManager.pending.clear()
        attributeRefusals = 0
        outbox.removeIf { !isWithdrawal(it) }
        if (!outbox.any { isWithdrawal(it) }) outboxRetryJob?.cancel()
        // The session's Session Start goes with it; a new session starts with
        // its own when collection is allowed again.
        sessionStartDeferred = trackSessionStartEnabled
        pendingCampaign?.let { inAppMessagingManager.releaseClaim(it.id) }
        pendingCampaign = null
        dropHeldForHandler()
        queueManager.requestClear()
        synchronized(heldPushClicks) { heldPushClicks.clear() }
        synchronized(acceptedLinkTokens) { heldLinkTokens.clear() }
    }

    /**
     * Lift the person's opt-out - the only call that does. Collection resumes
     * when consent allows it too (an opted-in user whose consent is DENIED
     * still sends nothing). The profile marker is set back to false, once.
     */
    fun optIn() {
        // Recorded for the valid initialize() on a refused instance (D619).
        if (keyRefused) {
            Companion.optIn()
            return
        }
        val wasOptedOut = isOptedOut
        isOptedOut = false
        storage.setOptedOut(false)
        applySendGate()
        syncOptOutMarker()
        logger.info("User opted in to tracking")
        if (!isInitialized || !wasOptedOut) return
        inAppMessagingManager.invalidate()
        dropHeldForHandler()
        placementManager.invalidate()
        cardManager.invalidate(clearDeviceState = false)
        flagsManager.onIdentityChanged()
        if (!blocked()) scope.launch { releaseHeldWork() }
    }

    /**
     * What a block or consent PENDING held back, in the order it was
     * produced: held writes, a Session Start that was due while blocked (in a
     * new session), attribute writes, queued events, then the in-app sync and
     * the push registration that were waiting.
     */
    private suspend fun releaseHeldWork() {
        // The marker back to `false` waits for consent like any write and is
        // discarded with them on a denial (it is not a withdrawal); queued
        // again here if the profile still says opted out.
        syncOptOutMarker()
        // An identify made while tracking was refused (D-b) runs for real
        // now - before the Session Start below (contract v6 63).
        releaseHeldIdentifyIfAllowed()
        drainOutbox(force = true)
        if (sessionStartDeferred && !blocked()) {
            sessionStartDeferred = false
            sessionManager.startNewSession()
            if (trackSessionStartEnabled) trackSessionStart()
        }
        flushPendingAttributes()
        queueManager.flush(force = true)
        releaseHeldPushClicks()
        releaseHeldLinkTokens()
        inAppMessagingManager.sync()
        try {
            pushManager?.bootstrapToken()
            pushManager?.retryRegistrationIfUnconfirmed()
        } catch (t: Throwable) {
            logger.warn("Push registration after consent failed: ${t.message}")
        }
        reportPushPermissionIfChanged()
    }

    /**
     * An identify() held while tracking was refused (owner decision D-b):
     * once tracking is allowed, the normal identify runs and the held id is
     * forgotten. Called at init, on a runtime grant and on optIn() - the same
     * points as iOS (releaseHeldIdentifyIfAllowed) and web.
     */
    private fun releaseHeldIdentifyIfAllowed() {
        if (!isInitialized || blocked()) return
        val held = storage.getHeldUserId() ?: return
        storage.setHeldUserId(null)
        if (held != identityManager.getUserId()) identify(held)
    }

    /** The person's own opt-out switch only - consent is [getTrackingConsent]. */
    fun isUserOptedOut(): Boolean =
        if (keyRefused) Companion.isUserOptedOut() else isOptedOut

    /*
     * Mirrors the backend's SUBSCRIPTION_CHANNELS and the web SDK's list. Five,
     * including viber - it was added to the backend and to no SDK, so a
     * preference centre could not offer a channel the API accepts.
     */

    // ─── Marketing subscription ────────────────────────────────────────────
    //
    // A DIFFERENT consent from optIn/optOut above. That one is whether we may
    // OBSERVE this person; this is whether we may MESSAGE them. Neither implies
    // the other - somebody can decline tracking and still want the newsletter.
    //
    // This existed on web only, so a mobile app could not offer an in-app
    // preference centre at all: an Android user had to find an email and click
    // its unsubscribe link. Unsubscribing being harder on mobile than on the
    // web is the wrong way round for the one action that must always be easy.
    //
    // A subscribe is a write like any other: refused while opted out or
    // consent is denied, held while consent is pending (shared SDK contract
    // items 4 and 5). An UNSUBSCRIBE is a withdrawal: always accepted and
    // delivered, kept through optOut(), a denial and wipeData() (item 36).

    /**
     * Set the marketing subscription status for one channel.
     *
     * @param channel one of email, sms, whatsapp, push, viber
     * @param status  one of optedIn, subscribed, unsubscribed
     */
    fun setSubscription(channel: String?, status: String?) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot update subscription")
            return
        }
        if (channel == null || !SUBSCRIPTION_CHANNELS.contains(channel)) {
            logger.error("Invalid channel: $channel. Must be one of: ${SUBSCRIPTION_CHANNELS.joinToString(", ")}")
            return
        }
        if (status == null || !SUBSCRIPTION_STATUSES.contains(status)) {
            logger.error("Invalid status: $status. Must be one of: ${SUBSCRIPTION_STATUSES.joinToString(", ")}")
            return
        }
        // An unsubscribe is a withdrawal: accepted and delivered while opted
        // out or consent is denied or pending (contract item 36). Only a
        // subscribe / opt-in is refused then.
        val withdrawal = status == "unsubscribed"
        if (blocked() && !withdrawal) {
            logger.debug("User opted out or consent denied, skipping setSubscription")
            return
        }
        val userId = subjectUserId(withdrawal)
        val anonymousId = identityManager.getAnonymousId()
        val request = ChannelSubscriptionRequest(
            channel = channel,
            status = status,
            // One identifier, never both - same rule as the web SDK.
            userId = userId,
            anonymousId = if (userId == null) anonymousId else null
        )
        enqueueWrite(
            if (withdrawal) KIND_UNSUBSCRIBE else KIND_SUBSCRIPTION,
            "v1/subscriptions/channel",
            request,
            // A newer change of this person's channel replaces a queued older
            // one - of the SAME identity only (contract item 52; scan 5,
            // Android S2): keyed by the id the write is sent under. Keyed by
            // the anonymous id alone, which identify() keeps, another user's
            // subscribe after an account switch without reset() replaced the
            // previous user's queued unsubscribe, and the withdrawal was lost.
            key = "channel|$channel|${supersedeSubject(userId, anonymousId)}",
            alsoReplaces = resolvedAnonymousKey(userId, anonymousId)?.let { "channel|$channel|$it" },
        )
    }

    /**
     * The userId a subscription write is sent under: the identified user, or
     * - for a withdrawal made while tracking is refused - the userId an
     * identify() held on the device then (owner decision D-b).
     */
    private fun subjectUserId(withdrawal: Boolean): String? =
        if (withdrawal) withdrawalUserId() else identityManager.getUserId()

    /** The identity in a supersede key: the userId, or the anonymous id when anonymous. */
    private fun supersedeSubject(userId: String?, anonymousId: String): String =
        if (userId != null) "user:$userId" else "anon:$anonymousId"

    /**
     * The subject of the queued ANONYMOUS writes this write for [userId] also
     * replaces (contract v6 64; iOS scan 6, B1): a write captured under the
     * current anonymous id with no userId is sent as the identified user
     * (ids resolved at send time, [withCurrentUserId]), so it is the same
     * person's. Keyed apart, a newsletter subscribe held by consent PENDING
     * before identify() was released AFTER the user's later unsubscribe - a
     * withdrawal goes out at once - and resubscribed them. Only for the
     * identified user: a held (D-b) user's write is not what those resolve to.
     */
    private fun resolvedAnonymousKey(userId: String?, anonymousId: String): String? =
        if (userId != null && userId == identityManager.getUserId()) "anon:$anonymousId" else null

    /** Join a subscription group (list) on a channel. */
    fun addToSubscriptionGroup(groupId: String?, channel: String?) =
        updateSubscriptionGroup(groupId, channel, "subscribe")

    /** Leave a subscription group (list) on a channel. */
    fun removeFromSubscriptionGroup(groupId: String?, channel: String?) =
        updateSubscriptionGroup(groupId, channel, "unsubscribe")

    private fun updateSubscriptionGroup(groupId: String?, channel: String?, action: String) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot update subscription group")
            return
        }
        if (groupId.isNullOrBlank()) {
            logger.error("Cannot update subscription group: groupId is required")
            return
        }
        if (channel == null || !SUBSCRIPTION_CHANNELS.contains(channel)) {
            logger.error("Invalid channel: $channel. Must be one of: ${SUBSCRIPTION_CHANNELS.joinToString(", ")}")
            return
        }
        // Leaving a group is a withdrawal (contract item 36): see setSubscription.
        val withdrawal = action == "unsubscribe"
        if (blocked() && !withdrawal) {
            logger.debug("User opted out or consent denied, skipping subscription group update")
            return
        }
        val userId = subjectUserId(withdrawal)
        val anonymousId = identityManager.getAnonymousId()
        val request = SubscriptionGroupRequest(
            groupId = groupId,
            channel = channel,
            action = action,
            userId = userId,
            anonymousId = if (userId == null) anonymousId else null
        )
        enqueueWrite(
            if (withdrawal) KIND_UNSUBSCRIBE else KIND_SUBSCRIPTION,
            "v1/subscriptions/group",
            request,
            key = "group|$groupId|$channel|${supersedeSubject(userId, anonymousId)}",
            alsoReplaces = resolvedAnonymousKey(userId, anonymousId)?.let { "group|$groupId|$channel|$it" },
        )
    }

    /**
     * Delete everything this SDK stored on the device.
     *
     * Deliberately SEPARATE from [optOut]. "Stop collecting" and "delete what
     * you have" are different requests - kept apart on purpose - and
     * conflating them means neither can be done precisely. This is the one an
     * erasure request needs. Does not opt the user out - and KEEPS an
     * existing opt-out (shared SDK contract item 21): deleting data is not
     * consent, and clearing the whole store used to opt the user back in.
     *
     * Erases the anonymous and user id, the event queue, pending writes and
     * the outbox, in-app state and impression history, the session, the
     * device id and the push token - and unregisters that token on the
     * server, under the identity being erased. Push then stays off until
     * registerPushToken() or a permission grant. Withdrawals not yet
     * delivered (an unsubscribe, the opt-out marker) are kept and still sent.
     */
    // Recorded for the valid initialize() on a refused instance (D619).
    fun wipeData() = if (keyRefused) Companion.wipeData() else wipeData(keepingToken = null)

    /**
     * [keepingToken]: the pre-init wipe at init keeps the token supplied for
     * THIS launch - the config's or one set before initialize() (contract 84;
     * iOS scan 9 S1, Android identical). It was seeded before the wipe, which
     * filed it as standby (its `sub` is not the erased user) and dropped it:
     * the next identify() found nothing to adopt and went out with no token.
     * It stays on standby for its user and is adopted at their identify().
     */
    private fun wipeData(keepingToken: String?) {
        // Built BEFORE the erase: the token and the identity it is registered
        // under are part of what is being erased.
        val unregister = try {
            pushManager?.unregisterRequestForWipe()
        } catch (t: Throwable) {
            null
        }
        attributeFlushJob?.cancel()
        // Withdrawals survive the erasure (contract item 36): they carry the
        // ids they were made under, and erasing an unsubscribe before the
        // server had it would keep messaging the person who asked to stop.
        outbox.removeIf { !isWithdrawal(it) }
        if (!outbox.any { isWithdrawal(it) }) outboxRetryJob?.cancel()
        identityManager.pending.clear()
        attributeRefusals = 0
        queueManager.requestClear()
        // Bound to the erased user's withdrawals still in the outbox - and
        // never standby when its `sub` is the signed-in user, also with a
        // different user held (contract v9 89; scan 9, Android B1).
        networkClient.retireSdkAuthenticationToken(withdrawalUserId(), identityManager.getUserId())
        // A next user's token on standby belongs to nobody being erased. The
        // signed-in and held users' entries, and those of anyone with a
        // withdrawal still queued, stay (contract v9 89; scan 9, Android B1b).
        networkClient.dropStandbySdkAuthenticationTokens(usersWithWithdrawalsKept(), keepingToken)
        synchronized(identityLock) {
            identityGeneration++
            identityManager.reset()
            // Everything in the store EXCEPT the opt-out (contract item 21):
            // anonymous and user id, session, device id, push token and its
            // confirmation, impression history, pending writes.
            storage.clearAllData()
            identityManager.onDataWiped()
        }
        // The store was cleared under the withdrawals kept above: write them back.
        outbox.persist()
        // After an erasure the device stays off push until the app asks again
        // (registerPushToken() or a permission grant) - the same on every
        // Joryio SDK. Without this the next launch re-registered the token
        // automatically under the new anonymous id.
        storage.setPushUnregistered(true)
        io.joryio.sdk.push.PendingTokenStore.clear(appContext)
        inAppMessagingManager.clear()
        placementManager.invalidate()
        cardManager.invalidate(clearDeviceState = true)
        inAppMessagingManager.resetDisplayedCampaigns()
        pendingCampaign = null
        dropHeldForHandler()
        flagsManager.wipe()
        sessionStartDeferred = false
        // A fresh session; the next event opens it with a Session Start.
        sessionManager.endSession()
        // The server still holds the token under the erased identity:
        // unregister it there too. Kept until confirmed, and sent even when
        // opted out - switching a device off is not tracking.
        unregister?.let { pushManager?.queueUnregister(it); pushManager?.retryPendingUnregister() }
        if (isInitialized && outbox.size() > 0) scope.launch { drainOutbox(force = true) }
        logger.info("Local SDK data wiped (opt-out kept)")
    }

    fun setAttribute(key: String?, value: Any?) {
        if (key.isNullOrBlank()) {
            logger.warn("setAttribute() needs a key; ignored")
            return
        }
        setAttributes(mapOf(key to value))
    }

    /**
     * Increment a numeric user attribute
     */
    @JvmOverloads
    fun incrementAttribute(key: String?, by: Number? = 1) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot increment attribute")
            return
        }
        // Opt-out covers EVERY write path (shared SDK contract item 5); this
        // one used to send regardless.
        if (blocked()) {
            logger.debug("User opted out or consent denied, skipping incrementAttribute")
            return
        }
        if (key.isNullOrBlank()) {
            logger.warn("incrementAttribute() needs a key; ignored")
            return
        }
        val delta: Number = by ?: 1
        if (NonFinite.isNonFinite(delta)) {
            logger.warn("incrementAttribute('$key') needs a finite number (got $delta); ignored")
            return
        }

        // In-memory optimistic echo only (for in-session read-back).
        identityManager.incrementAttribute(key, delta)

        // Send the DELTA as an atomic `$inc` op — never a locally-computed
        // absolute — so concurrent devices don't clobber the counter.
        val request = SetAttributesRequest(
            userId = identityManager.getUserId(),
            anonymousId = identityManager.getAnonymousId(),
            increment = mapOf(key to delta)
        )
        enqueueWrite(KIND_ATTRIBUTES, "v1/attributes", request)
    }

    /**
     * Unset a user attribute
     */
    fun unsetAttribute(key: String?) {
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot unset attribute")
            return
        }
        if (blocked()) {
            logger.debug("User opted out or consent denied, skipping unsetAttribute")
            return
        }
        if (key.isNullOrBlank()) {
            logger.warn("unsetAttribute() needs a key; ignored")
            return
        }
        unsetAttributes(listOf(key))
    }

    /** One unset op for every key - also what a null value in setAttributes() becomes. */
    private fun unsetAttributes(keys: List<String>) {
        keys.forEach { identityManager.unsetAttribute(it) }
        // A pending SET of the same key must not land after the unset.
        identityManager.pending.drop(keys)

        // Send an atomic `$unset` op.
        val request = SetAttributesRequest(
            userId = identityManager.getUserId(),
            anonymousId = identityManager.getAnonymousId(),
            unset = keys
        )
        enqueueWrite(KIND_ATTRIBUTES, "v1/attributes", request)
    }

    // MARK: - In-App Messaging

    /**
     * Set callback for in-app messages
     */
    /**
     * Take over in-app display.
     *
     * Setting a callback OVERRIDES the SDK's own rendering - the SDK will not
     * also display the message, so a host app that renders its own UI does not
     * get two copies. Leave it unset and the SDK displays messages itself.
     *
     * YOU MUST REPORT WHAT HAPPENED via [trackInAppImpression], with
     * `displayed`, `clicked` or `dismissed`. The SDK cannot see a message it did
     * not draw: only your `displayed` report emits `in_app.displayed` and
     * spends the frequency budget (the per-campaign cap and the gap before the
     * next campaign). A message you never report reads as delivered to nobody,
     * and revenue attribution joins on that exact event. Report `displayed`
     * once per message - the SDK does not report it for you - and only once
     * the message has been visible for
     * [io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS] (1 second), which is
     * the rule the SDK's own renderer follows: a message whose screen closes
     * sooner (a sign-in redirect, a logout) was not seen and must not spend
     * the cap. A click or dismissal sooner counts - report `displayed` first.
     *
     * Matches the same warning on iOS `setInAppMessageCallback`.
     */
    /**
     * @param capabilities what YOUR renderer can draw, e.g.
     *   `listOf("content.native")` for a game canvas, adding `"content.html"`
     *   only if you host a WebView. Null keeps the SDK describing its OWN
     *   renderer, which is what every existing caller gets and is wrong only in
     *   the sense that it describes views that will not run. Declaring is
     *   strictly better: the server targets campaigns on this, and its rollup
     *   resolves an absent capability to "no" rather than to "unknown".
     */
    @JvmOverloads
    fun setInAppMessageCallback(
        callback: ((InAppCampaign) -> Unit)?,
        capabilities: List<String>? = null,
    ) {
        if (callback == null) {
            clearInAppMessageCallback()
            return
        }
        inAppMessagingManager.hostCapabilities = capabilities
        // Wrapped so the cross-campaign gap is stamped on handoff. The host owns
        // rendering from here, so handing the message over IS the display as far
        // as the SDK can tell. Without this wrapper the gap would never be
        // stamped for host-rendered apps (React Native included) and every
        // eligible campaign would fire back-to-back.
        val handoff: (InAppCampaign) -> Unit = handoff@{ campaign ->
            // The frequency budget is NOT spent here (shared SDK contract
            // item 17): only a reported "displayed" spends it. Handing a
            // message over is not showing it - a host mid-cutscene may decline.
            // The claim it holds is released only by a reported dismissal
            // (or its expiry), so a host-rendered message keeps the slot
            // while it is on screen (contract item 43).
            if (!canSend()) {
                inAppMessagingManager.releaseClaim(campaign.id)
                return@handoff
            }
            inAppHandedOff++
            try {
                callback(campaign)
            } catch (t: Throwable) {
                // Nothing was shown: the campaign may be offered again.
                inAppMessagingManager.releaseClaim(campaign.id)
                logger.error("Your in-app message callback threw: ${t.message}", t)
            }
            warnIfInAppNeverReported()
        }
        hostHandoff = handoff
        inAppMessagingManager.onMessageReady = handoff
        hostHandlesDisplay = true
        // Messages held for this callback (holdInAppMessagesForHandler) are
        // the host's now, in the order they became ready, on the main thread
        // like every other hand-off.
        val held = endHoldForHandler()
        if (held.isNotEmpty()) {
            logger.info("Handing ${held.size} held in-app message(s) to your callback")
            onMainThread { held.forEach { handoff(it) } }
        }
    }

    /**
     * Receive EVERY link the SDK is about to open - an in-app message button
     * or link, a placement button, a card tap - before it opens: http(s)
     * links and app deep links (`myapp://cart`) alike, with where it came
     * from ([io.joryio.sdk.core.JoryioLink.source]: in_app, placement, card)
     * and the ids that go with it.
     *
     * Return true to take the link over (route it in your app), false to let
     * the SDK do what it does without a handler: open http(s) with the system
     * (which routes your verified App Links to your app) and hand an app deep
     * link to the view's `onDeepLink`, as before. To decide later, return true
     * and call `link.openDefault()` when you decline. A refused scheme
     * (`javascript:`, `data:`, `file:`, `intent:`, ...) never reaches it.
     * Called on the main thread; a handler that throws declines. Safe before
     * initialize(). Push links are not routed here: the SDK never opens them
     * on Android, your launcher activity receives `jry_deep_link`. Same name
     * on iOS, React Native, Unity (`SetLinkHandler`) and web.
     */
    fun setLinkHandler(handler: io.joryio.sdk.core.JoryioLinkHandler?) {
        io.joryio.sdk.core.LinkRouter.handler = handler
    }

    /** Remove the handler set with [setLinkHandler]: links open as they do without one. */
    fun clearLinkHandler() {
        io.joryio.sdk.core.LinkRouter.handler = null
    }

    /**
     * Hand in-app display back to the SDK's own renderer: drops the callback
     * and the host's declared capabilities. A React Native screen that
     * unmounts its message host calls this, so messages are not handed to a
     * callback nobody listens to.
     */
    fun clearInAppMessageCallback() {
        inAppMessagingManager.hostCapabilities = null
        hostHandoff = null
        hostHandlesDisplay = false
        inAppMessagingManager.onMessageReady = { campaign -> routeReadyMessage(campaign) }
        // The app said it is not drawing: a message held for a callback
        // (holdInAppMessagesForHandler) is drawn by the SDK now. One message
        // at a time, as on every other route; the rest are released unspent
        // and offered again by the next sync or trigger.
        val held = endHoldForHandler()
        held.firstOrNull()?.let { displayWithPresenter(it) }
        held.drop(1).forEach { inAppMessagingManager.releaseClaim(it.id) }
    }

    /**
     * The SDK's own route for a ready message: held while the app has said it
     * will set a callback (holdInAppMessagesForHandler), handed to the host if
     * a callback was set meanwhile, otherwise drawn by the SDK.
     */
    private fun routeReadyMessage(campaign: InAppCampaign) {
        if (holdForHandler(campaign)) return
        val host = hostHandoff
        if (host != null) host(campaign) else displayWithPresenter(campaign)
    }

    /** Park [campaign] for the callback; false when no hold is in force. */
    private fun holdForHandler(campaign: InAppCampaign): Boolean {
        val evicted: InAppCampaign?
        synchronized(heldForHandler) {
            if (!holdingForHandler) return false
            if (heldForHandler.any { it.campaign.id == campaign.id }) return true
            evicted = if (heldForHandler.size >= MAX_HELD_FOR_HANDLER) heldForHandler.removeAt(0).campaign else null
            heldForHandler.add(
                HeldForHandler(
                    campaign,
                    identityManager.getAnonymousId(),
                    identityManager.getUserId(),
                    System.currentTimeMillis(),
                ),
            )
        }
        // The oldest goes unspent: it is offered again by the next sync.
        evicted?.let { inAppMessagingManager.releaseClaim(it.id) }
        logger.info("Holding in-app message ${campaign.id} until your app sets its in-app callback (holdInAppMessagesForHandler)")
        return true
    }

    /**
     * End the hold for good and take what it held - only the messages chosen
     * for the person who is current NOW and held for less than a claim's
     * lifetime. The rest are released unspent, never delivered.
     */
    private fun endHoldForHandler(): List<InAppCampaign> {
        val held = synchronized(heldForHandler) {
            holdingForHandler = false
            heldForHandler.toList().also { heldForHandler.clear() }
        }
        val anonymousId = identityManager.getAnonymousId()
        val userId = identityManager.getUserId()
        val now = System.currentTimeMillis()
        val (current, stale) = held.partition {
            it.anonymousId == anonymousId && it.userId == userId && now - it.heldAtMs < HELD_FOR_HANDLER_TTL_MS
        }
        stale.forEach {
            inAppMessagingManager.releaseClaim(it.campaign.id)
            logger.debug("Dropping held in-app message ${it.campaign.id}: chosen for another identity, or expired")
        }
        return current.map { it.campaign }
    }

    /**
     * Drop what the hold parked, without ending it: the person changed
     * (reset, wipe) or collecting stopped, so those messages are not theirs
     * to see. Claims are released, nothing was spent.
     */
    private fun dropHeldForHandler() {
        // The same holds for a message the SDK drew that has not counted as
        // displayed yet: it was chosen for the previous person, or may no
        // longer be reported at all - it never will be.
        onMainThread { displayDwell.abandonAll() }
        val held = synchronized(heldForHandler) {
            heldForHandler.toList().also { heldForHandler.clear() }
        }
        held.forEach { inAppMessagingManager.releaseClaim(it.campaign.id) }
    }

    private fun onMainThread(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }

    /** Test seam: the ids parked by holdInAppMessagesForHandler. */
    @androidx.annotation.VisibleForTesting
    internal fun heldForHandlerIdsForTesting(): List<String> = synchronized(heldForHandler) { heldForHandler.map { it.campaign.id } }

    /** Test seam: the local impression history frequency caps count. */
    @androidx.annotation.VisibleForTesting
    internal fun inAppImpressionCountForTesting(campaignId: String): Int = storage.getCampaignImpressions(campaignId).size

    /** Test seam: messages drawn that do not count as displayed yet. */
    @androidx.annotation.VisibleForTesting
    internal fun pendingDisplayIdsForTesting(): List<String> = displayDwell.pendingIds()

    /** Test seam: the Activity in-app messages would be drawn on. */
    @androidx.annotation.VisibleForTesting
    internal fun currentActivityForTesting(): android.app.Activity? = currentActivity?.get()

    /** Test seam: a flags refresh now, on the caller's thread (the ON_START path's request). */
    @androidx.annotation.VisibleForTesting
    internal suspend fun refreshFlagsForTesting() = flagsManager.refreshFlags()

    /** True once the host app has claimed display via setInAppMessageCallback. */
    @Volatile
    private var hostHandlesDisplay = false

    // Host-rendered in-app messages report nothing unless the host calls
    // trackInAppImpression, and the failure is silent: the campaign spends its
    // frequency budget, emits no in_app.displayed, and reads as delivered to
    // nobody. Nothing else in the system can notice - the server sees an SDK
    // that synced campaigns and never showed one, which is indistinguishable
    // from an audience nobody matched. So the SDK says it, once, where the
    // developer is already looking.
    private var inAppHandedOff = 0
    private var inAppReported = 0
    private var warnedAboutUnreportedInApp = false

    /** Cached e-commerce tracker, replaced when a caller passes a fresh config. */
    private var ecommerceTracker: EcommerceTracker? = null

    /**
     * Display in-app messages using the SDK's own renderer.
     *
     * Registered at init so an integrating app gets working in-app messaging
     * without writing a host, matching iOS - which has always rendered its own.
     * Android previously handed every message to the app and displayed nothing
     * on its own, so the same campaign worked on one platform and silently did
     * nothing on the other.
     */
    private fun setupDefaultInAppDisplay(context: Context) {
        if (keyRefused) return
        if (inAppPresenter == null) inAppPresenter = discoverInAppPresenter()

        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: android.app.Activity) {
                    // The SDK's own invisible Activities (the permission
                    // prompt, the push trampoline) finish within moments; a
                    // message drawn on one vanished with it, unseen, after
                    // spending the budget.
                    if (io.joryio.sdk.push.isSdkActivity(activity)) return
                    currentActivity = java.lang.ref.WeakReference(activity)
                    // A message still on this screen from before it was paused
                    // starts its display dwell again, in full.
                    displayDwell.activityResumed(activity)
                    onActivityAvailable()
                }
                override fun onActivityPaused(activity: android.app.Activity) {
                    if (currentActivity?.get() === activity) currentActivity = null
                    // The dwell stops while the screen is not in the foreground;
                    // a FINISHING screen takes its unseen message with it, which
                    // is then offered on the next screen instead.
                    displayDwell.activityPaused(activity)
                }
                override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
                override fun onActivityStarted(a: android.app.Activity) {}
                override fun onActivityStopped(a: android.app.Activity) {}
                override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
                override fun onActivityDestroyed(a: android.app.Activity) {
                    displayDwell.activityGone(a)
                }
            },
        )

        inAppMessagingManager.onMessageReady = { campaign -> routeReadyMessage(campaign) }
    }

    /**
     * An Activity just resumed. The process-level ON_START fires BEFORE the
     * first Activity's onResume, so the launch permission prompt asked there
     * found no Activity and was skipped for the whole process; a message that
     * was ready with no Activity was dropped until the next sync. Both are
     * retried here, where an Activity is guaranteed.
     */
    private fun onActivityAvailable() {
        if (!isInitialized) return
        try {
            maybeRequestPushPermissionAtLaunch()
        } catch (t: Throwable) {
            logger.warn("Launch permission prompt failed: ${t.message}")
        }
        val held = pendingCampaign ?: return
        pendingCampaign = null
        if (!hostHandlesDisplay && canSend()) displayWithPresenter(held)
        else inAppMessagingManager.releaseClaim(held.id)
    }

    private fun displayWithPresenter(campaign: InAppCampaign) {
        // A host callback wins; the SDK must not double-render.
        if (hostHandlesDisplay) return
        // Sending stopped since the message was chosen (contract item 43).
        if (!canSend()) {
            inAppMessagingManager.releaseClaim(campaign.id)
            return
        }
        val presenter = inAppPresenter
        val activity = currentActivity?.get()
        when {
            presenter == null -> {
                inAppMessagingManager.releaseClaim(campaign.id)
                logger.debug("No in-app presenter; not displaying ${campaign.id}")
            }
            activity == null || !isStableForInApp(activity) -> holdForNextActivity(campaign)
            else -> activity.runOnUiThread {
                // Re-checked on the UI thread: the screen may have started
                // closing between the check above and now.
                if (!isStableForInApp(activity)) {
                    holdForNextActivity(campaign)
                    return@runOnUiThread
                }
                // Drawn now, COUNTED later: `displayed` is reported only after
                // the message has stayed on this resumed screen for
                // IN_APP_DISPLAY_DWELL_MS (or the person interacted with it).
                // A screen that closes first - a sign-in redirect, a logout -
                // reports nothing and spends nothing, and the message is offered
                // on the next screen.
                var gapStamp = 0L
                var gapBefore = 0L
                val presentation = displayDwell.begin(
                    campaign.id,
                    activity,
                    onConfirm = { reportInAppImpression(campaign.id, "displayed", null, displayedFirst = false) },
                    onAbandon = { screenGone ->
                        if (gapStamp != 0L) inAppMessagingManager.undoDisplayed(gapStamp, gapBefore)
                        onDisplayAbandoned(campaign, screenGone)
                    },
                )
                // Stamp the gap only AFTER the presenter says it drew.
                //
                // This used to call noteDisplayed() first and discard
                // present()'s Boolean. Both DefaultInAppMessagePresenter and the
                // renderer return false when they decline (null content, type ==
                // CUSTOM, HTML without opt-in, a Throwable).
                //
                // Reported from a production integration, 2026-08-23.
                val drew = try {
                    presenter.present(activity, campaign) { action, meta ->
                        onPresenterEvent(presentation, activity, campaign, action, meta)
                    }
                } catch (t: Throwable) {
                    logger.error("In-app presenter failed: ${t.message}", t)
                    false
                }
                if (drew) {
                    // Stamped on draw so a second message cannot land on top of
                    // this one during its dwell; taken back if it ends unseen.
                    gapBefore = inAppMessagingManager.lastDisplayAt()
                    gapStamp = inAppMessagingManager.noteDisplayed()
                } else {
                    // Nothing was drawn: nothing to wait for, and the claim goes.
                    displayDwell.confirmNow(presentation)
                    inAppMessagingManager.releaseClaim(campaign.id)
                    // Deliberately leaves the gap alone: the next sync retries.
                    logger.debug("Presenter declined to draw ${campaign.id}; gap not stamped")
                }
            }
        }
    }

    /**
     * Whether [activity] is a screen an in-app message can be shown on and
     * seen: the resumed one, not finishing, not destroyed and not being
     * recreated (a rotation). A message drawn on a screen in the middle of
     * closing vanishes with it.
     */
    private fun isStableForInApp(activity: android.app.Activity): Boolean =
        currentActivity?.get() === activity &&
            !activity.isFinishing &&
            !activity.isDestroyed &&
            !activity.isChangingConfigurations

    /**
     * No screen to show [campaign] on right now: common during a cold start
     * (sync finishes before the first Activity is resumed) and during a screen
     * change. HELD for the next resume instead of dropped. Deliberately does
     * NOT stamp the cross-campaign gap (see noteDisplayed) - a message nobody
     * saw must not spend the budget.
     */
    private fun holdForNextActivity(campaign: InAppCampaign) {
        logger.debug("No stable foreground Activity; holding ${campaign.id} for the next one")
        pendingCampaign?.takeIf { it.id != campaign.id }?.let { inAppMessagingManager.releaseClaim(it.id) }
        pendingCampaign = campaign
    }

    /**
     * A message the SDK drew ended before it counted as displayed. Nothing was
     * reported and nothing spent. When its SCREEN went away (finished,
     * destroyed) it is offered on the next one, holding its claim; when it was
     * removed or the person changed, the claim is released.
     */
    private fun onDisplayAbandoned(campaign: InAppCampaign, screenGone: Boolean) {
        logger.debug("In-app message ${campaign.id} closed before ${io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS} ms on screen; not counted as displayed")
        if (!screenGone || hostHandlesDisplay || !canSend()) {
            inAppMessagingManager.releaseClaim(campaign.id)
            return
        }
        val next = currentActivity?.get()
        if (next != null && isStableForInApp(next)) {
            onMainThread { displayWithPresenter(campaign) }
        } else {
            holdForNextActivity(campaign)
        }
    }

    /**
     * What the presenter reports for a message the SDK drew, run through the
     * display dwell before it reaches [handleInAppMessageEvent].
     */
    private fun onPresenterEvent(
        presentation: io.joryio.sdk.messaging.InAppDisplayDwell.Presentation,
        activity: android.app.Activity,
        campaign: InAppCampaign,
        action: String,
        meta: Map<String, Any?>,
    ) {
        when (action) {
            // On screen: the dwell starts (now, or when the screen resumes).
            "displayed" -> {
                displayDwell.shown(presentation, foreground = isStableForInApp(activity))
                return
            }
            // Removed without the person acting on it (replaced by another
            // message, closed by the app): before the dwell, it was not seen.
            InAppMessagePresenter.EVENT_HIDDEN -> {
                displayDwell.abandon(presentation, screenGone = false)
                return
            }
        }
        val interaction = action in SEEN_BY_INTERACTION ||
            io.joryio.sdk.messaging.canonicalInAppAction(action) in setOf("clicked", "dismissed", "converted")
        if (interaction && presentation.state == io.joryio.sdk.messaging.InAppDisplayDwell.State.ABANDONED) {
            // Ended unseen (the person changed, sending stopped): the slot was
            // released then, and nothing about it is reported now.
            logger.debug("In-app message ${campaign.id} no longer counts; '$action' not reported")
            return
        }
        // A click or a dismissal before the dwell: the person saw it.
        // `displayed` is reported first, then the interaction.
        val displayedFirst = interaction && displayDwell.confirmNow(presentation)
        handleInAppMessageEvent(activity, campaign, action, meta, displayedFirst)
    }

    /**
     * Pull in-app campaigns now.
     *
     * Public for parity with iOS's `syncInAppCampaigns()`, and because a silent
     * push nudge needs a way to say "sync now" from outside the SDK. Without it
     * the only sync points were init and foreground, so a queued message could
     * not appear until the app was reopened.
     */
    fun syncInAppCampaigns() {
        scope.launch {
            inAppMessagingManager.sync()
        }
    }

    // ── Placements (docs/PLACEMENTS_PLAN.md, D444) ──────────────────────

    /**
     * What a placement request may carry (plan 3.9): null = nothing may be
     * sent; `granted` = the person is named and their interactions reported;
     * `pending` / `denied` (opted out included) = an anonymous request for
     * content meant for everyone, nothing reported.
     */
    private fun placementConsent(): String? = when {
        !isInitialized -> null
        canSend() -> "granted"
        !isOptedOut && consent == TrackingConsent.PENDING -> "pending"
        else -> "denied"
    }

    /**
     * The placements for [placementKeys], to draw with your own UI; [callback]
     * runs on the main thread. Report what the person did with
     * `item.markDisplayed()` (once at least half of it was on screen for
     * [io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS]), `item.markClicked()`
     * and `item.markDismissed()`; for a held-out person (`isControl`),
     * `placement.markDisplayed()` when the empty spot was on screen.
     */
    fun getPlacements(placementKeys: List<String>, callback: (Map<String, io.joryio.sdk.placements.Placement>) -> Unit) =
        placementManager.getPlacements(placementKeys, callback)

    /**
     * What the placements request says this app can draw (BACKLOG D586):
     * `placements`, `content.native`, `content.data`; `content.html` with
     * [JoryioConfig.allowHtmlJsInAppMessages]; and with it `placements.game`
     * when the renderer plays game blocks - PlacementView does (it runs the
     * item's HTML with JavaScript and the shared game runtime), unless the
     * app declared otherwise with [setPlacementCapabilities]; and with
     * [JoryioConfig.allowCustomScriptsInAppMessages] too, `placements.script`
     * (BACKLOG D590): PlacementView runs a custom-code item's own scripts,
     * unless the app declared a renderer that does not.
     */
    internal fun placementCapabilities(): List<String> {
        if (!allowHtmlJsInAppMessages) return listOf("placements", "content.native", "content.data")
        val caps = mutableListOf("placements", "content.native", "content.data", "content.html")
        if (placementsPlayGames()) caps += "placements.game"
        if (allowCustomScriptsInAppMessages && placementsRunScripts()) caps += "placements.script"
        return caps
    }

    /** Declared by the app (null = not declared: PlacementView's own answer). */
    @Volatile
    private var placementHostCapabilities: List<String>? = null

    private fun placementsPlayGames(): Boolean =
        placementHostCapabilities?.contains("placements.game") ?: true

    private fun placementsRunScripts(): Boolean =
        placementHostCapabilities?.contains("placements.script") ?: true

    /**
     * Whether Joryio's placement views run an HTML item's script - the game
     * runtime and its bridge, never the author's script (the CSP allows only
     * the SDK's bootstrap). On with [JoryioConfig.allowHtmlJsInAppMessages],
     * the same switch as HTML in-app messages. For Joryio's own views.
     */
    val placementViewsRunScript: Boolean get() = allowHtmlJsInAppMessages

    /**
     * Whether Joryio's placement views run a custom-code item's OWN scripts
     * (BACKLOG D590): an item the server marked `customCode`, with both
     * [JoryioConfig.allowHtmlJsInAppMessages] and
     * [JoryioConfig.allowCustomScriptsInAppMessages] on. Such an item renders
     * under the custom-code policy (the same as an in-app message's), with
     * third-party cookies off and the per-document bridge key. Anything else
     * keeps the strict policy (embeds only).
     */
    val placementViewsRunCustomCode: Boolean get() = allowHtmlJsInAppMessages && allowCustomScriptsInAppMessages

    /**
     * Declare what YOUR placement renderer can draw, when you draw items
     * from [getPlacements] yourself (BACKLOG D586): `listOf("content.native",
     * "placements.game")` when it plays game blocks through
     * [io.joryio.sdk.placements.PlacementItem.playGame], `listOf("content.native")`
     * when it does not. The server serves an item with a game only to a
     * request that says `placements.game`, so declare it only if you play.
     * Add `placements.script` only if your renderer runs a custom-code item's
     * own scripts (BACKLOG D590); it is sent only with both
     * [JoryioConfig.allowHtmlJsInAppMessages] and
     * [JoryioConfig.allowCustomScriptsInAppMessages] on.
     * Null or empty = not declared: the SDK describes its own PlacementView,
     * which plays games whenever [JoryioConfig.allowHtmlJsInAppMessages] is on.
     * A game item is HTML, so `placements.game` is sent only with that switch
     * on. One answer for the whole app (one placements request serves every
     * spot), so a PlacementView on screen follows it too. A change asks again
     * for the placements on screen.
     */
    fun setPlacementCapabilities(capabilities: List<String>?) {
        val declared = capabilities?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() }
        val before = placementCapabilities()
        placementHostCapabilities = declared
        if (placementCapabilities() != before) placementManager.invalidate()
    }

    /** [getPlacements] for coroutines. */
    suspend fun getPlacements(placementKeys: List<String>): Map<String, io.joryio.sdk.placements.Placement> =
        placementManager.getPlacements(placementKeys)

    /**
     * Ask the server again for [placementKeys] (null = every placement on
     * screen or cached). At most once per key per
     * [io.joryio.sdk.placements.PLACEMENT_MIN_REFRESH_SECONDS]; extra calls
     * coalesce into one.
     */
    @JvmOverloads
    fun refreshPlacements(placementKeys: List<String>? = null) = placementManager.refreshPlacements(placementKeys)

    /** Called on the main thread with the placements whose content changed. Close the result to stop. */
    fun onPlacementsUpdated(listener: (Map<String, io.joryio.sdk.placements.Placement>) -> Unit): JoryioSubscription =
        placementManager.onPlacementsUpdated(listener)

    /** For Joryio's own placement views (PlacementView, the React Native view). */
    fun attachPlacementHost(host: io.joryio.sdk.placements.PlacementHost) = placementManager.attach(host)

    /** For Joryio's own placement views. */
    fun detachPlacementHost(host: io.joryio.sdk.placements.PlacementHost) = placementManager.detach(host)

    // ── Content cards (docs/PLACEMENTS_PLAN.md section 11, D444) ────────

    /**
     * The person's card feed - pinned first, newest first - with the unread
     * count for a badge. Served from the cache for
     * [io.joryio.sdk.cards.CARD_FEED_TTL_SECONDS]; [callback] runs on the
     * main thread. Draw it with `CardFeedView` / `JoryioCardFeed()`, or
     * yourself and report with [markCardViewed], [markCardRead],
     * [markCardClicked] and [dismissCard].
     */
    fun getCards(callback: (io.joryio.sdk.cards.CardFeed) -> Unit) = cardManager.getCards(null, callback)

    /** The page after [cursor] (a feed's `nextCursor`); it is added to the cached feed. */
    fun getCards(cursor: String?, callback: (io.joryio.sdk.cards.CardFeed) -> Unit) = cardManager.getCards(cursor, callback)

    /** [getCards] for coroutines; [cursor] = a feed's `nextCursor` for the next page. */
    suspend fun getCards(cursor: String? = null): io.joryio.sdk.cards.CardFeed = cardManager.getCards(cursor)

    /** Unread cards, from the cache (never a network call): the badge. */
    fun getUnreadCardCount(): Int = cardManager.getUnreadCardCount()

    /** The card was on screen (`viewed`). Once per card; the feed views do it themselves. */
    fun markCardViewed(card: io.joryio.sdk.cards.Card) = cardManager.markCardViewed(card)

    fun markCardViewed(cardId: String) = cardManager.markCardViewed(cardId)

    /** The person read the card (`read`): it stops counting as unread at once. */
    fun markCardRead(card: io.joryio.sdk.cards.Card) = cardManager.markCardRead(card)

    fun markCardRead(cardId: String) = cardManager.markCardRead(cardId)

    /** The person tapped the card or its button (`clicked`, which also marks it read). Open its url yourself. */
    fun markCardClicked(card: io.joryio.sdk.cards.Card) = cardManager.markCardClicked(card)

    fun markCardClicked(cardId: String) = cardManager.markCardClicked(cardId)

    /** The person removed the card (`dismissed`): it leaves the feed at once and never comes back. */
    fun dismissCard(card: io.joryio.sdk.cards.Card) = cardManager.dismissCard(card)

    fun dismissCard(cardId: String) = cardManager.dismissCard(cardId)

    /**
     * Ask the server for the feed again. At most once per
     * [io.joryio.sdk.cards.CARD_MIN_REFRESH_SECONDS]; extra calls coalesce
     * into one at the end of that window.
     */
    fun refreshCards() = cardManager.refreshCards()

    /** Called on the main thread with the whole feed whenever it changes. Close the result to stop. */
    fun onCardsUpdated(listener: (io.joryio.sdk.cards.CardFeed) -> Unit): JoryioSubscription =
        cardManager.onCardsUpdated(listener)

    // ── Feature flags (BACKLOG D446) ─────────────────────────────────────

    /** Device context sent with every flags request; matched by attribute rules. */
    private fun flagsContext(): Map<String, Any?> = buildMap {
        put("platform", "android")
        put("locale", java.util.Locale.getDefault().toLanguageTag())
        flagsAppVersion?.let { put("appVersion", it) }
    }

    /**
     * A flag's value for this person, or [defaultValue] before the first
     * answer, for a flag Joryio did not send, or without tracking consent.
     * Never waits for the network. The first read of a value in a session logs
     * an exposure. Numbers read as Double, JSON objects as Map, arrays as List.
     */
    fun getFlag(key: String, defaultValue: Any?): Any? =
        if (isInitialized) flagsManager.getFlag(key, defaultValue) else defaultValue

    /** A boolean flag, or [defaultValue] (also for a flag of another type). */
    fun getBoolFlag(key: String, defaultValue: Boolean): Boolean =
        if (isInitialized) flagsManager.getBoolFlag(key, defaultValue) else defaultValue

    /** A string flag, or [defaultValue]. */
    fun getStringFlag(key: String, defaultValue: String): String =
        if (isInitialized) flagsManager.getStringFlag(key, defaultValue) else defaultValue

    /** A number flag, or [defaultValue]. */
    fun getNumberFlag(key: String, defaultValue: Double): Double =
        if (isInitialized) flagsManager.getNumberFlag(key, defaultValue) else defaultValue

    /** A JSON flag (Map, List or scalar), or [defaultValue]. */
    fun getJsonFlag(key: String, defaultValue: Any?): Any? =
        if (isInitialized) flagsManager.getJsonFlag(key, defaultValue) else defaultValue

    /** A JSON flag decoded into [type] with Gson, or [defaultValue] when it is missing or does not decode. */
    fun <T> getJsonFlag(key: String, type: Class<T>, defaultValue: T): T =
        if (isInitialized) flagsManager.getJsonFlag(key, type, defaultValue) else defaultValue

    /** Every flag held for this person, key -> value. Logs no exposure. */
    fun getAllFlags(): Map<String, Any?> =
        if (isInitialized) flagsManager.getAllFlags() else emptyMap()

    /** Fetch the flags now; returns when the answer is in (or the request failed: the held flags stay). */
    suspend fun refreshFlags() {
        if (isInitialized) flagsManager.refreshFlags()
    }

    /** [refreshFlags] with a callback, called on the main thread. */
    fun refreshFlags(callback: (() -> Unit)?) {
        scope.launch {
            refreshFlags()
            callback?.invoke()
        }
    }

    /** Called on the main thread with the keys whose value changed. Close the result to stop. */
    fun onFlagsUpdated(listener: (List<String>) -> Unit): JoryioSubscription =
        flagsManager.onFlagsUpdated(listener)

    /** The silent push `jry_sync: "flags"`: refresh now. */
    internal fun onFlagsSyncPush() {
        scope.launch { refreshFlags() }
    }

    /**
     * Track in-app message impression
     */
    /**
     * What a displayed message reports back (BACKLOG C23, 2026-09-26). The
     * impression actions (displayed / clicked / dismissed / converted) go to
     * the tracker as before; the rest are the bridge methods the SDK's
     * bootstrap calls for a message's buttons and forms, which used to be
     * silent no-ops on Android:
     * `joryioBridge.logCustomEvent`, `setCustomUserAttribute`, `changeUser`,
     * `requestPushPermission`, `logConversion` and `submitForm`. Kept in the
     * base SDK so joryio-ui stays free of a compile-time dependency on it.
     */
    private fun handleInAppMessageEvent(
        activity: android.app.Activity,
        campaign: io.joryio.sdk.models.InAppCampaign,
        action: String,
        meta: Map<String, Any?>,
        displayedFirst: Boolean = false,
    ) {
        // An interaction that is not itself an impression (a form, the push
        // prompt) still proves the message was seen: `displayed` goes first.
        if (displayedFirst && action in SEEN_BY_INTERACTION) {
            reportInAppImpression(campaign.id, "displayed", null, displayedFirst = false)
        }
        when (action) {
            "custom_event" -> {
                val name = meta["name"] as? String ?: return
                @Suppress("UNCHECKED_CAST")
                track(name, (meta["properties"] as? Map<String, Any?>) ?: emptyMap())
            }
            "set_attribute" -> {
                val key = meta["key"] as? String ?: return
                val value = meta["value"] ?: return
                setAttribute(key, value)
            }
            "change_user" -> {
                val userId = meta["userId"] as? String ?: return
                if (userId.isNotBlank()) identify(userId)
            }
            "push_permission" -> requestPushPermission(activity)
            "form_submit" -> {
                @Suppress("UNCHECKED_CAST")
                val values = (meta["values"] as? Map<String, Any?>) ?: emptyMap()
                @Suppress("UNCHECKED_CAST")
                val respond = meta["respond"] as? (String) -> Unit
                submitInAppFormWithToken(campaign.id, values, campaign.formToken) { json -> respond?.invoke(json) }
            }
            "game_play" -> {
                @Suppress("UNCHECKED_CAST")
                val respond = meta["respond"] as? (String) -> Unit
                playInAppGameWithToken(campaign.id, meta["gameId"] as? String, meta["playId"] as? String, campaign.deliveryToken) { json -> respond?.invoke(json) }
            }
            // A click keeps the name the message gave it (data-action, logClick, a
            // native button id); it used to be dropped here with the whole meta map.
            "clicked" -> reportInAppImpression(campaign.id, action, meta["action"] as? String, displayedFirst)
            else -> reportInAppImpression(campaign.id, action, null, displayedFirst && action !in SEEN_BY_INTERACTION)
        }
    }

    /**
     * Submit a form shown inside an in-app message. The backend validates
     * against the form the campaign carries and writes the person; the JSON
     * answer is what the message runtime shows. Never fails loudly: an error -
     * or an opted-out / not-yet-consented user, for whom this write is refused -
     * becomes an `ok: false` answer.
     */
    fun submitInAppForm(campaignId: String?, values: Map<String, Any?>?, onResult: ((String) -> Unit)?) =
        submitInAppFormWithToken(campaignId, values, null, onResult)

    /**
     * [formToken]: the one the displayed campaign carries; null looks it up by
     * campaign id (a host-rendered message, Unity, React Native). Sent so the
     * server can take campaign, variant and form from it (BACKLOG D371 item 4).
     */
    internal fun submitInAppFormWithToken(campaignId: String?, values: Map<String, Any?>?, formToken: String?, onResult: ((String) -> Unit)?) {
        val gson = io.joryio.sdk.network.WireJson.gson
        val fallback = gson.toJson(io.joryio.sdk.models.InAppFormSubmitResponse(ok = false, message = "Something went wrong. Please try again."))
        if (campaignId.isNullOrBlank() || !canSend()) {
            try {
                onResult?.invoke(fallback)
            } catch (t: Throwable) {
                logger.error("Form result callback threw: ${t.message}", t)
            }
            return
        }
        // Identity captured at call time, like every other write.
        val request = io.joryio.sdk.models.InAppFormSubmitRequest(
            campaignId = campaignId,
            userId = identityManager.getUserId(),
            anonymousId = identityManager.getAnonymousId(),
            formToken = formToken ?: inAppMessagingManager.formTokenFor(campaignId),
            values = values ?: emptyMap(),
        )
        scope.launch {
            val json = when (val result = networkClient.submitInAppForm(request)) {
                is NetworkResult.Success -> gson.toJson(result.data)
                is NetworkResult.Error -> {
                    logger.warn("In-app form submit failed: ${result.message}")
                    fallback
                }
            }
            try {
                onResult?.invoke(json)
            } catch (t: Throwable) {
                logger.error("Form result callback threw: ${t.message}", t)
            }
        }
    }

    /**
     * Play a game block inside an in-app message (BACKLOG D586): the server
     * draws the prize - the message never does - and [onResult] gets its
     * answer as JSON (`{ ok, playId, prizeId, segment, win, code? }` or
     * `{ ok: false, reason }`), the shape the message's runtime animates to.
     * [playId] is the message's id for this play (8-64 of letters, digits,
     * `-`, `_`): a retry with the same one answers the same prize. For a
     * host-rendered message (React Native, Unity); the SDK's own renderer
     * calls it for you. Never fails loudly: an error is an `ok: false` answer.
     */
    fun playInAppGame(campaignId: String?, gameId: String?, playId: String?, onResult: ((String) -> Unit)?) =
        playInAppGameWithToken(campaignId, gameId, playId, null, onResult)

    internal fun playInAppGameWithToken(campaignId: String?, gameId: String?, playId: String?, deliveryToken: String?, onResult: ((String) -> Unit)?) {
        val gson = io.joryio.sdk.network.WireJson.gson
        fun answer(json: String) {
            try {
                onResult?.invoke(json)
            } catch (t: Throwable) {
                logger.error("Game result callback threw: ${t.message}", t)
            }
        }
        val token = if (campaignId.isNullOrBlank()) null else deliveryToken ?: inAppMessagingManager.deliveryTokenFor(campaignId)
        if (campaignId.isNullOrBlank() || gameId.isNullOrBlank() || playId.isNullOrBlank() || token == null || !canSend()) {
            answer(gson.toJson(io.joryio.sdk.models.InAppGamePlayResponse(ok = false, reason = "unavailable")))
            return
        }
        postGamePlay(token, gameId, playId, campaignId) { json -> answer(json) }
    }

    /**
     * POST /v1/in-app/game-play (BACKLOG D586), for an in-app message's game
     * and a placement item's (which sends no [campaignId]). Answers the
     * server's JSON, or `{ ok: false, reason: "network" }`.
     */
    private fun postGamePlay(deliveryToken: String, gameId: String, playId: String, campaignId: String?, onResult: (String) -> Unit) {
        val gson = io.joryio.sdk.network.WireJson.gson
        if (!canSend()) {
            onResult(gson.toJson(io.joryio.sdk.models.InAppGamePlayResponse(ok = false, reason = "unavailable")))
            return
        }
        val request = io.joryio.sdk.models.InAppGamePlayRequest(
            deliveryToken = deliveryToken,
            gameId = gameId,
            playId = playId,
            campaignId = campaignId,
            userId = identityManager.getUserId(),
            anonymousId = identityManager.getAnonymousId(),
        )
        scope.launch {
            val json = when (val result = networkClient.playInAppGame(request)) {
                is NetworkResult.Success -> gson.toJson(result.data)
                is NetworkResult.Error -> {
                    logger.warn("Game play failed: ${result.message}")
                    gson.toJson(io.joryio.sdk.models.InAppGamePlayResponse(ok = false, reason = "network"))
                }
            }
            try {
                onResult(json)
            } catch (t: Throwable) {
                logger.error("Game result callback threw: ${t.message}", t)
            }
        }
    }

    /**
     * Report what happened to a message the HOST rendered.
     *
     * @param action displayed, clicked, dismissed or converted (the backend's
     *   vocabulary; synonyms such as `impression` or `click` are accepted and
     *   sent as the canonical word). Only `displayed` counts toward frequency
     *   caps: report it once the message has been visible for
     *   [io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS], or just before a
     *   click or dismissal that comes sooner.
     * @param elementId for a click, which button or link (wire field `elementId`, max 128).
     */
    // @JvmOverloads keeps the two-argument form for Java callers (the Unity
    // bridge is Java); the click NAME was added 2026-09-26 with a Kotlin
    // default, which Java cannot see.
    @JvmOverloads
    fun trackInAppImpression(campaignId: String?, action: String?, elementId: String? = null) =
        reportInAppImpression(campaignId, action, elementId, displayedFirst = false)

    /**
     * [trackInAppImpression], optionally preceded by `displayed` for the same
     * message IN ONE coroutine - so the server receives the display before
     * the click or dismissal that proved it (the dwell rule: an interaction
     * before [io.joryio.sdk.messaging.IN_APP_DISPLAY_DWELL_MS] counts as seen).
     */
    private fun reportInAppImpression(campaignId: String?, action: String?, elementId: String?, displayedFirst: Boolean) {
        // A dismissed message frees its display claim even when nothing may
        // be SENT (contract item 43; scan 4, M3). The release sat behind the
        // send gate, so a message closed while consent was pending or after
        // an opt-out kept its campaign claimed and it could not show again.
        if (!campaignId.isNullOrBlank() && io.joryio.sdk.messaging.canonicalInAppAction(action) == "dismissed") {
            inAppMessagingManager.releaseClaim(campaignId)
        }
        if (!isInitialized) {
            logger.warn("SDK not initialized, cannot track in-app impression")
            return
        }
        // A write path like any other (shared SDK contract item 5).
        if (blocked()) {
            logger.debug("User opted out or consent denied, skipping trackInAppImpression")
            return
        }
        if (campaignId.isNullOrBlank() || action.isNullOrBlank()) {
            logger.warn("trackInAppImpression() needs a campaign id and an action; ignored")
            return
        }
        inAppReported++
        scope.launch {
            if (displayedFirst) inAppMessagingManager.trackImpression(campaignId, "displayed")
            inAppMessagingManager.trackImpression(campaignId, action, elementId)
        }
    }

    /**
     * Warn once when a host takes in-app messages and reports none of them.
     *
     * Threshold of 3 rather than 1: a host may legitimately decline to show a
     * particular message (mid-cutscene, mid-transaction), and one unreported
     * handoff proves nothing. Three in a row is an integration that has not
     * wired reporting at all.
     *
     * Logged rather than thrown, and once rather than per message, because this
     * is a correctness hint for a developer, not a runtime fault - a message
     * that failed to report is still better delivered than not delivered.
     */
    private fun warnIfInAppNeverReported() {
        if (warnedAboutUnreportedInApp || inAppReported > 0) return
        if (inAppHandedOff < 3) return
        warnedAboutUnreportedInApp = true
        logger.warn(
            "$inAppHandedOff in-app messages were handed to your callback and none were reported. " +
                "Call Joryio.trackInAppImpression(campaignId, \"displayed\"|\"clicked\"|\"dismissed\") " +
                "when you render one, or campaign analytics will show zero displays while these " +
                "messages still consume the frequency budget.",
        )
    }

    /**
     * Forget which in-app campaigns have already been shown.
     *
     * A TESTING affordance, matching iOS: frequency state is held locally (that
     * is what lets a trigger fire instantly and offline), so without this the
     * only way to re-test a campaign on Android was to uninstall the app.
     * Changing the campaign server-side does not help, because the client half
     * of the state still suppresses the repeat.
     */
    fun resetDisplayedCampaigns() {
        if (!requireDebug("resetDisplayedCampaigns")) return
        inAppMessagingManager.resetDisplayedCampaigns()
    }

    /**
     * Re-evaluate the campaigns already synced, without going to the network.
     *
     * Matches iOS. Useful after changing attributes locally, when you want the
     * decision re-made against what the SDK already holds rather than waiting
     * for the next sync.
     */
    fun evaluateInAppCampaigns() {
        if (!requireDebug("evaluateInAppCampaigns")) return
        inAppMessagingManager.evaluateNow()
    }

    /**
     * Gate for the QA-only calls that CHANGE behaviour.
     *
     * Only the mutating ones are gated. `resetDisplayedCampaigns` wipes real
     * frequency caps and `evaluateInAppCampaigns` can force a message on screen -
     * called in production (a stray line, or a snippet copied from a QA guide)
     * they corrupt capping and reporting for real users.
     *
     * The read-only diagnostics (getQueueSize, getSessionInfo, getIdentity,
     * getDeviceToken, currentApiEndpoint, lastTransportError) are deliberately
     * NOT gated: they cannot damage anything, and a support screen wants them
     * most in production - where gating would also force verbose logging on just
     * to read a session id.
     */
    private fun requireDebug(method: String): Boolean {
        if (debugEnabled) return true
        logger.warn(
            "$method is a testing API and is ignored unless enableDebug is on. " +
                "It changes live state (frequency caps / message display), so it must not run " +
                "in a production build.",
        )
        return false
    }

    /**
     * The push token this device is registered with, or null if none yet.
     *
     * Matches iOS's getDeviceToken(). Diagnostic: it answers "is this device
     * actually reachable by push?" without needing the dashboard.
     */
    fun getDeviceToken(): String? = storage.getDeviceToken()

    /** Current session id, when it started, and how long it has been running. */
    fun getSessionInfo(): SessionInfo =
        // No session after a refused initialize(): "" and now, as iOS answers (D619).
        if (keyRefused) Date().let { now -> SessionInfo(sessionId = "", sessionStart = now, lastActivity = now) }
        else sessionManager.getSession()

    /** The identifiers this device is currently reporting under. */
    fun getIdentity(): Pair<String?, String> =
        if (keyRefused) null to "" else identityManager.getUserId() to identityManager.getAnonymousId()

    /**
     * How many events are waiting to be sent.
     *
     * A plain call, matching iOS and web. The queue is a Room table, so this
     * reads a count the queue keeps up to date after every write rather than
     * running a query on the caller's thread - it used to be `suspend` for that
     * reason, while every doc showed a plain call (audit 2026-09-26, A21).
     */
    fun getQueueSize(): Int = queueManager.getQueueSize()

    // MARK: - Push Notifications

    /**
     * Register push notification token.
     *
     * Also refreshes `push_permission`, because ARRIVING HERE IS EVIDENCE. The
     * OS does not hand out a token without permission, so a token in hand
     * settles the question no matter what was last reported.
     *
     * Why that matters: the attribute is otherwise refreshed on init and on
     * foreground, and a host app that grants permission after init and
     * registers its own token - every React Native integration using Firebase
     * Messaging, for instance - could sit on a stale `not_determined` until the
     * next foreground. A production integration reported exactly that: token
     * stored correctly, attribute still not_determined.
     *
     * That is the common path, not an edge case: the OS prompt is deliberately
     * deferred until after sign-up in most apps, and init always runs first. A
     * segment filtering on push_permission = granted then excludes real,
     * reachable users - it shrinks the audience silently, which is the failure
     * mode nobody notices.
     */
    /**
     * @param onResult called once with the registration outcome. Optional, and
     *   omitting it is exactly the previous behaviour.
     *
     *   Without it this was fire-and-forget: the only sign of a rejection was
     *   a logger.error gated behind enableDebug, so a release build could fail
     *   on every launch and never say so. Matches iOS's
     *   `registerPushToken(_:onResult:)`.
     *
     *   Invoked on a background coroutine, not the main thread - post to the
     *   main looper before touching UI.
     */
    @JvmOverloads
    fun registerPushToken(
        token: String?,
        onResult: ((PushRegistrationResult) -> Unit)? = null,
    ) {
        // Host code: a throwing callback must not stop the SDK's own
        // bookkeeping around it (contract item 34).
        val safeResult: ((PushRegistrationResult) -> Unit)? = onResult?.let { cb ->
            { r: PushRegistrationResult ->
                try {
                    cb(r)
                } catch (t: Throwable) {
                    logger.error("Your registerPushToken callback threw: ${t.message}", t)
                }
            }
        }
        // Stored and sent trimmed (contract v6 69): a token with a trailing
        // newline from a bridge or a copy was registered as a different token.
        val trimmed = token?.trim()
        if (trimmed.isNullOrEmpty()) {
            safeResult?.invoke(PushRegistrationResult(success = false, message = "No token"))
            return
        }
        // Opt-out covers push registration too (shared SDK contract item 5).
        // The token is still kept, so opting back in registers it.
        if (blocked()) {
            storage.setDeviceToken(trimmed)
            storage.setPushUnregistered(false)
            safeResult?.invoke(PushRegistrationResult(success = false, message = "User opted out of tracking or consent denied"))
            return
        }
        pushManager?.registerToken(trimmed, onResult = safeResult, explicit = true)
            ?: safeResult?.invoke(
                // No push manager: firebase-messaging is not on the classpath.
                // Silence here would look identical to a successful registration.
                PushRegistrationResult(success = false, message = "Push is not available (firebase-messaging missing)")
            )
        reportPushPermissionIfChanged()
    }

    /**
     * Turn push off for this device. Durable: the request is kept until the
     * server confirms it, and the SDK does not register a token on its own
     * again - not at the next launch, not when FCM rotates the token - until
     * [registerPushToken] is called or the user grants permission through
     * [requestPushPermission].
     */
    fun unregisterPush() {
        pushManager?.unregisterToken()
    }

    /**
     * Report that a push arrived on this device.
     *
     * Called by JoryioFirebaseMessagingService the moment a Joryio message is
     * received. Public because a host app running its OWN messaging service -
     * which most apps with an existing push stack do - never routes through
     * ours, and would otherwise report no deliveries at all. Those apps already
     * call registerPushToken(); this is the matching half.
     *
     * @param trackingId the `trackingId` from the message's data payload.
     */
    fun reportPushDelivered(trackingId: String?) {
        if (trackingId.isNullOrBlank()) return
        if (!canSend()) return
        scope.launch {
            try {
                networkClient.reportPushDelivered(trackingId)
            } catch (e: Exception) {
                // Telemetry never surfaces to the host app: the notification
                // has already been shown, and a receipt is not worth a crash.
                logger.debug("Delivery receipt failed: ${e.message}")
            }
        }
    }

    /**
     * Check if push is enabled
     */
    fun isPushEnabled(): Boolean {
        return pushManager?.isPushEnabled() ?: false
    }

    /**
     * Where the user stands on notifications, without asking them anything.
     *
     * Check this BEFORE showing a primer. `NOT_DETERMINED` is the only state in
     * which the system prompt can still appear - on Android 13+ a denial is
     * permanent short of a trip to Settings - so a primer shown to an already
     * denied user spends their goodwill on a prompt that can never be displayed.
     */
    fun getPushPermissionStatus(): PushPermissionStatus = PushPermission.status(appContext)

    /**
     * Report the notification-permission state as a user attribute, but ONLY when
     * it has changed since we last reported it.
     *
     * This is what makes a push primer measurable: without it a marketer cannot
     * target "has never been asked" (the only audience for whom a primer is even
     * possible), nor tell whether primers are moving opt-in. Reserved key
     * `push_permission`, values matching PushPermissionStatus lowercased.
     *
     * No `$` prefix: contact attributes are written to Mongo as
     * `attributes.<key>` dotted paths, and a key starting with `$` breaks there.
     *
     * Change-detection is not an optimisation. Attributes are not deduplicated
     * server-side, so reporting unconditionally would spend a request on every
     * launch and every foreground to restate a value that changes maybe twice in
     * the lifetime of an install.
     */
    /**
     * Opt-in auto-prompt (JoryioConfig.requestPushPermissionAtLaunch).
     *
     * Runs at the first foreground because the system prompt needs an Activity,
     * and only ONCE per process: re-firing it every foreground would do nothing
     * on Android (the prompt is spent) while looking like it might.
     */
    private fun maybeRequestPushPermissionAtLaunch() {
        if (!requestPushPermissionAtLaunch || launchPromptAttempted) return
        val activity = currentActivity?.get() ?: return
        launchPromptAttempted = true
        logger.info("requestPushPermissionAtLaunch is on; asking now")
        requestPushPermission(activity)
    }

    private fun reportPushPermissionIfChanged() {
        if (!isInitialized || blocked()) return
        try {
            val current = PushPermission.status(appContext).name.lowercase()
            if (storage.getReportedPushPermission() == current) return
            // Already on its way: not queued twice.
            if (identityManager.pending.pending()[PUSH_PERMISSION_ATTRIBUTE] == current) return
            // Remembered as reported only when the server confirms it
            // (noteAttributesStored), not here (scan 4, M6).
            logger.debug("Push permission changed to $current; reporting")
            setAttribute(PUSH_PERMISSION_ATTRIBUTE, current)
        } catch (t: Throwable) {
            logger.warn("Could not report push permission: ${t.message}")
        }
    }

    /**
     * Show the system notification prompt, reporting the outcome on the main thread.
     *
     * The SDK never calls this for you. The prompt is one-shot, and neither
     * `initialize()` nor a dashboard toggle can know when your app has earned the
     * right to ask - so the moment is yours to choose. Ask after a booking, a
     * purchase, or from a notifications settings screen; not on first launch.
     *
     * On a grant, the FCM token is registered automatically, so a caller does not
     * have to remember to follow up with [registerPushToken].
     *
     * Below API 33 there is no runtime permission: the callback reports whether
     * notifications are enabled in Settings, without showing anything.
     */
    @JvmOverloads
    fun requestPushPermission(
        activity: android.app.Activity?,
        callback: ((PushPermissionStatus) -> Unit)? = null,
    ) {
        // Null (Unity before its Activity exists) or a finishing Activity
        // cannot host a dialog: answer with the current state, never crash.
        val host = activity?.takeUnless { it.isFinishing } ?: currentActivity?.get()
        if (host == null) {
            logger.warn("requestPushPermission() needs a foreground Activity; reporting the current state")
            val status = PushPermission.status(appContext)
            postToMain {
                try {
                    callback?.invoke(status)
                } catch (t: Throwable) {
                    logger.error("Push permission callback threw: ${t.message}", t)
                }
            }
            return
        }
        PushPermission.request(host) { status ->
            logger.info("Push permission result: $status")
            reportPushPermissionIfChanged()
            if (status == PushPermissionStatus.GRANTED) {
                // The token may have been withheld while permission was missing.
                try {
                    // The user just said yes to notifications: that lifts an
                    // earlier unregisterPush(), like registerPushToken() does.
                    storage.setPushUnregistered(false)
                    pushManager?.bootstrapToken()
                } catch (t: Throwable) {
                    logger.warn("Token bootstrap after permission grant failed: ${t.message}")
                }
            }
            try {
                callback?.invoke(status)
            } catch (t: Throwable) {
                logger.error("Push permission callback threw: ${t.message}", t)
            }
        }
    }

    /**
     * Track push notification click
     */
    fun trackPushClick(trackingId: String?) {
        if (trackingId.isNullOrBlank()) return
        if (!isInitialized || blocked()) return
        if (!canSend()) {
            // Consent PENDING: held like an event, sent on GRANTED, dropped
            // on DENIED or an opt-out (scan 6, Android NICE 5). The tap is
            // already marked as handled on its Intent, so returning here lost
            // it for good.
            synchronized(heldPushClicks) {
                if (heldPushClicks.size >= MAX_HELD_PUSH_CLICKS) heldPushClicks.removeFirst()
                heldPushClicks.addLast(trackingId)
            }
            logger.debug("Consent pending: push click held until a decision")
            return
        }
        sendPushClick(trackingId)
    }

    private fun releaseHeldPushClicks() {
        val clicks = synchronized(heldPushClicks) { heldPushClicks.toList().also { heldPushClicks.clear() } }
        clicks.forEach { sendPushClick(it) }
    }

    private fun sendPushClick(trackingId: String) {
        scope.launch {
            try {
                // The answer counts: "tracked successfully" used to be logged
                // for an HTTP error too.
                when (val result = networkClient.trackPushClick(trackingId)) {
                    is io.joryio.sdk.network.NetworkResult.Success -> logger.info("Push click tracked successfully")
                    is io.joryio.sdk.network.NetworkResult.Error -> logger.error("Push click not tracked: ${result.message}")
                }

                // Show anything triggered by the tap. Waits for a sync that
                // starts AFTER the tap - a sync already in flight is followed
                // by a fresh one rather than counted (it used to be, and the
                // tap then evaluated a campaign list from before it).
                inAppMessagingManager.onPushTapped()
                logger.debug("Triggered in-app sync after push click")
            } catch (e: Exception) {
                logger.error("Failed to track push click: ${e.message}", e)
            }
        }
    }

    // MARK: - Click-link identity

    /**
     * Recognise the person who clicked a tracked link in a Joryio message.
     *
     * Pass the URL that opened the app (an app link / deep link: the
     * Activity's `intent.data` in onCreate and onNewIntent). When it carries
     * the `jr_t` token the click redirect added, this app's events are
     * attributed to the contact the message was sent to. Attribution only: the
     * person is not identified and this profile is never merged into the
     * contact (only identify() does that). Fire-and-forget; a URL without a
     * well-formed `jr_t` does nothing.
     *
     * - Already identified (identify() / a userId): nothing - a link never
     *   overrides a stronger identity (the server enforces this too).
     * - Opted out or consent DENIED: the token is dropped.
     * - Consent PENDING: held in memory only and sent on GRANTED.
     * - The same token twice in one process: sent once.
     *
     * The token is never persisted, and never logged above debug.
     */
    fun identifyFromLink(url: String?) {
        val token = ClickIdentity.tokenFrom(url) ?: return
        if (!isInitialized) {
            // The static Joryio.identifyFromLink() holds a pre-init call until
            // initialize(); an instance in no-send mode never sends.
            logger.debug("SDK not initialized: click-link token ignored")
            return
        }
        if (blocked()) {
            logger.debug("Opted out or consent denied: click-link token dropped")
            return
        }
        if (identityManager.getUserId() != null) {
            logger.debug("Already identified: click-link token ignored")
            return
        }
        val sendNow = synchronized(acceptedLinkTokens) {
            if (!acceptedLinkTokens.add(token)) {
                logger.debug("Click-link token already handled in this process")
                return
            }
            if (canSend()) {
                true
            } else {
                // Consent PENDING: memory only, released on GRANTED.
                if (heldLinkTokens.size >= ClickIdentity.MAX_HELD_TOKENS) heldLinkTokens.removeFirst()
                heldLinkTokens.addLast(token)
                false
            }
        }
        if (sendNow) {
            sendLinkToken(token)
        } else {
            logger.debug("Consent pending: click-link token held in memory until a decision")
        }
    }

    /** [identifyFromLink] for an [android.net.Uri] - the Activity's `intent.data`. */
    fun identifyFromLink(uri: android.net.Uri?) = identifyFromLink(uri?.toString())

    private fun releaseHeldLinkTokens() {
        val tokens = synchronized(acceptedLinkTokens) { heldLinkTokens.toList().also { heldLinkTokens.clear() } }
        if (tokens.isEmpty()) return
        // Identified while consent was pending: the stronger identity wins.
        if (!canSend() || identityManager.getUserId() != null) return
        tokens.forEach { sendLinkToken(it) }
    }

    private fun sendLinkToken(token: String) {
        val request = io.joryio.sdk.network.IdentifyLinkRequest(
            token = token,
            anonymousId = identityManager.getAnonymousId(),
        )
        scope.launch {
            try {
                // Best-effort: a 4xx is final, a 5xx / network error gets the
                // client's normal retry and is then dropped. Nothing in the
                // answer changes what the SDK does ("ok" and "ignored" alike).
                when (val result = networkClient.identifyLink(request)) {
                    is NetworkResult.Success -> logger.debug("Click-link identity sent")
                    is NetworkResult.Error -> logger.debug("Click-link identity not sent: ${result.message}")
                }
            } catch (e: Exception) {
                logger.debug("Click-link identity failed: ${e.message}")
            }
        }
    }

    // MARK: - SDK Authentication

    /**
     * Set/replace the customer-minted JWT used for SDK Authentication. Attached as
     * `X-Joryio-Auth` on every subsequent ingest request. Thread-safe; typically
     * called after login and from within the auth-error handler to supply a fresh
     * token. Supplying a token opts the feature in even if it was left disabled in
     * [JoryioConfig].
     */
    fun setSdkAuthenticationToken(token: String?) {
        if (token.isNullOrBlank()) {
            logger.warn("setSdkAuthenticationToken() needs a token; ignored")
            return
        }
        networkClient.setSdkAuthenticationToken(token)
    }

    /**
     * Register a handler invoked when an ingest request is rejected with HTTP 401
     * `sdk_authentication_error`. Mint a fresh JWT and call
     * [setSdkAuthenticationToken] from the handler; doing so synchronously lets the
     * SDK retry the rejected request once. The handler runs on the SDK's network
     * thread — dispatch any heavy work elsewhere.
     */
    fun setSdkAuthenticationErrorHandler(handler: ((SdkAuthError) -> Unit)?) {
        networkClient.setSdkAuthenticationErrorHandler { error ->
            try {
                handler?.invoke(error)
            } catch (t: Throwable) {
                logger.error("SDK authentication error handler threw: ${t.message}", t)
            }
        }
    }

    // MARK: - Utilities

    /**
     * E-commerce tracking helper - the standard product / cart / checkout /
     * purchase events, with a default currency applied to each.
     *
     * This accessor is what the e-commerce documentation has always shown
     * (`Joryio.getInstance().ecommerce(...)`), but it did not exist:
     * [EcommerceTracker] was public and constructible, and nothing on this class
     * returned one, so every documented Kotlin snippet failed to compile.
     *
     * Pass [config] to change the currency; omit it to
     * reuse the existing tracker.
     *
     * ```kotlin
     * val ecommerce = Joryio.getInstance().ecommerce(EcommerceConfig(currency = "USD"))
     * ecommerce.viewProduct(EcommerceProduct(productId = "SKU123", name = "Blue Shirt", price = 29.99))
     * ```
     */
    @JvmOverloads
    fun ecommerce(config: EcommerceConfig? = null): EcommerceTracker {
        // Deliberately usable before initialize(): the tracker only forwards to
        // track(), which already queues and warns when uninitialised. Failing
        // here would punish an app that builds its tracker in a field
        // initialiser - a very ordinary thing to do.
        config?.let {
            val tracker = EcommerceTracker(this, it)
            ecommerceTracker = tracker
            return tracker
        }
        return ecommerceTracker ?: EcommerceTracker(this).also { ecommerceTracker = it }
    }

    /**
     * Flush event queue immediately
     */
    fun flush() {
        scope.launch {
            // Explicit: skips the backoff wait. Still sends nothing while
            // consent is pending or the user opted out.
            queueManager.flush(force = true)
        }
    }

    /**
     * Get anonymous ID. "" after a refused initialize() (wrong key, no key or
     * no host), as on iOS: nothing is generated or stored then (D619).
     */
    fun getAnonymousId(): String {
        if (keyRefused) return ""
        return identityManager.getAnonymousId()
    }

    /**
     * Get user ID. null after a refused initialize(), as on iOS (D619).
     */
    fun getUserId(): String? {
        if (keyRefused) return null
        return identityManager.getUserId()
    }

    /**
     * Get session ID. "" after a refused initialize(), as on iOS (D619).
     */
    fun getSessionId(): String {
        if (keyRefused) return ""
        return sessionManager.getSessionId()
    }

    /**
     * A refused instance replaced by a valid initialize() (D619): stop the
     * little it runs. It registered no lifecycle observer or callbacks, has
     * no push manager, and its storage and queue live in memory.
     */
    private fun retireRefused() {
        if (!keyRefused) return
        queueManager.stopAutoFlush()
        scope.cancel()
    }

    /** The API base URL actually in use. Diagnostics only. */
    val currentApiEndpoint: String
        get() = networkClient.currentApiEndpoint

    /**
     * The most recent transport failure, or null if the last call succeeded.
     *
     * "Initialized" and "the server accepts us" are different claims. Without
     * this, a wrong SDK key looks identical to a healthy integration: the SDK
     * reports itself up while every request is rejected 401. Mirrors iOS.
     */
    val lastTransportError: JoryioTransportError?
        get() = networkClient.lastTransportError

    // MARK: - Static Methods

    companion object {
        /** Coalescing window for attribute writes; see scheduleAttributeFlush(). */
        private const val ATTRIBUTE_FLUSH_DEBOUNCE_MS = 800L
        private const val ATTRIBUTE_RETRY_BASE_MS = 2_000L

        /**
         * Most messages holdInAppMessagesForHandler parks before the callback
         * is set. The SDK offers one per sync and one per trigger, so a few
         * cover any real start-up; beyond it the oldest is released unspent.
         */
        private const val MAX_HELD_FOR_HANDLER = 5

        /** A held message older than a claim's lifetime is stale: dropped, not delivered. */
        private const val HELD_FOR_HANDLER_TTL_MS = io.joryio.sdk.messaging.CLAIM_TTL_MS

        /** The opt-out record on the profile. NO `$` prefix: the backend drops `$` keys (contract item 14). */
        const val TRACKING_OPTED_OUT_ATTRIBUTE = "tracking_opted_out"

        private const val SESSION_START_EVENT = "Session Start"

        /** Outbox kind of attribute ops; reset() drops these with the pending writes. */
        private const val KIND_ATTRIBUTES = "attributes"

        /**
         * Outbox kind of the `tracking_opted_out` marker: kept through an
         * opt-out's discard and a reset(), sent while opted out.
         */
        private const val KIND_OPT_OUT_MARKER = "opt_out_marker"

        /**
         * A flag exposures batch the server did not take at once (1.4.0-beta.13):
         * the request body as sent, retried as it is; discarded with the other
         * writes on an opt-out, a denied consent and wipeData().
         */
        private const val KIND_FLAG_EXPOSURES = "flag_exposures"

        /** A subscribe / opt-in: held and discarded with the other writes. */
        private const val KIND_SUBSCRIPTION = "subscription"

        /**
         * A channel `unsubscribed` or a group `unsubscribe`: a withdrawal,
         * always kept and delivered, like the opt-out marker (contract item 36).
         */
        private const val KIND_UNSUBSCRIBE = "unsubscribe"

        /** Reserved attribute carrying the notification-permission state. */
        const val PUSH_PERMISSION_ATTRIBUTE = "push_permission"

        /**
         * This SDK's version - the same constant the User-Agent and the
         * `X-Joryio-SDK-Version` header carry, pinned by the backend's
         * sdk-version-parity spec.
         */
        const val SDK_VERSION: String = Logger.SDK_VERSION

        /**
         * An ANDROID app's key (contract item 60; scan 5, Unity S2). The
         * backend mints `jry_sdk_<platform>_<random>` (app.entity.ts), and
         * this used to accept any `jry_sdk_` key: an app that shipped its iOS
         * or web key in the Android build ran, filed every Android profile,
         * event and FCM token under the other app, and push then failed
         * against that app's credentials in silence. iOS already refused any
         * key but `jry_sdk_ios_`.
         */
        private const val SDK_KEY_PREFIX = "jry_sdk_android_"

        /** Push clicks held while consent is PENDING; the oldest goes first. */
        private const val MAX_HELD_PUSH_CLICKS = 50

        @Volatile
        private var instance: Joryio? = null

        /**
         * The instance, unless initialize() refused it (D619). A refused
         * instance is what getInstance() returns, so a host calling it never
         * crashes, but for everything decided before initialize() - the
         * buffer, the consent and auth token taken by the constructor, the
         * pre-init getters - the SDK has not started yet, as on iOS.
         */
        private val liveInstance: Joryio? get() = instance?.takeUnless { it.keyRefused }

        /**
         * Initialize the SDK.
         *
         * [context] may be an Activity - pass the current one when initializing
         * after the app's first screen is already showing (a bridge, a late
         * init): the SDK then has an Activity for in-app messages and the
         * permission prompt immediately. Only the application context is kept.
         *
         * Buffered calls made before this (through the static methods or
         * [whenReady]) run here, in the order they were made, before any call
         * made after it.
         *
         * A null or empty [sdkKey] / [apiHost] from a Java caller does not
         * throw: the SDK starts in no-send mode and says why.
         */
        @JvmStatic
        @JvmOverloads
        fun initialize(
            context: Context,
            sdkKey: String?,
            apiHost: String?,
            config: JoryioConfig? = JoryioConfig()
        ): Joryio {
            val key = sdkKey?.trim().orEmpty()
            val host = apiHost?.trim().takeUnless { it.isNullOrEmpty() } ?: run {
                android.util.Log.e("Joryio", "initialize() needs an apiHost; the SDK will NOT send any data.")
                NO_HOST
            }
            // Re-initialisation is NOT supported: managers, timers, the queue
            // and the session are all built here, and swapping the endpoint
            // underneath them would leave half the SDK talking to the old host.
            //
            // But say so LOUDLY when the caller asked for something different.
            // This used to return the existing instance in SILENCE - not even
            // a log line - so an app that changed its API host kept sending to
            // the previous one with no explanation anywhere. iOS had the same
            // bug and at least printed.
            val effectiveKey = if (host == NO_HOST) "" else key
            val refused = !effectiveKey.startsWith(SDK_KEY_PREFIX)
            // A refused instance (D619) gives way to a valid key: the SDK then
            // starts exactly as a first initialize() would. iOS likewise
            // stays unstarted after a refused key and accepts a later one.
            instance?.takeUnless { it.keyRefused && !refused }?.let { existing ->
                if (existing.apiHost != host || existing.sdkKey != key) {
                    android.util.Log.e(
                        "Joryio",
                        "initialize() called again with a DIFFERENT configuration, which is " +
                            "ignored: still sending to ${existing.apiHost}, not $host. " +
                            "Restart the app to apply new settings.",
                    )
                }
                return existing
            }

            val sdk = synchronized(this) {
                instance?.takeUnless { it.keyRefused && !refused } ?: Joryio(
                    context = context.applicationContext,
                    sdkKey = effectiveKey,
                    apiHost = host,
                    config = config ?: JoryioConfig(),
                    seedActivity = context as? android.app.Activity,
                ).also { created ->
                    instance?.retireRefused()
                    instance = created
                }
            }
            if (sdk.keyRefused) {
                // The buffered calls wait for a valid initialize(); only those
                // whose caller awaits an answer are answered now, so no bridge
                // promise hangs (as iOS settleBufferedCallsAfterFailedInit).
                settleBufferedCallsAfterRefusedInit()
                return sdk
            }
            // Calls buffered before readiness run NOW - with synchronous
            // initialize() too. They used to be replayed only by
            // initializeAsync(), so a track() made before a plain initialize()
            // sat in the buffer for the life of the process.
            drainPending(sdk)
            return sdk
        }

        /** Placeholder host for a missing apiHost: valid for Retrofit, never contacted. */
        private const val NO_HOST = "https://invalid.invalid"

        /**
         * Get SDK instance
         */
        @JvmStatic
        fun getInstance(): Joryio {
            return instance ?: throw IllegalStateException(
                "Joryio SDK not initialized. Call Joryio.initialize() first."
            )
        }

        /**
         * Check if SDK is initialized
         */
        @JvmStatic
        fun isInitialized(): Boolean {
            return instance != null
        }

        /**
         * For Joryio's own React Native and Unity bridges - an app never calls
         * this. Names the bridge on every request (`X-Joryio-SDK-Wrapper` and
         * `X-Joryio-SDK-Wrapper-Version`, D427) so the dashboard can show the
         * version of the package the app installed. Call before [initialize].
         * Returns false, and changes nothing, for a name or version that is not
         * header-safe.
         */
        @JvmStatic
        fun setSdkWrapper(name: String?, version: String?): Boolean = SdkIdentity.setWrapper(name, version)

        // ── Static forwarders the React Native bridge calls ─────────────
        // JoryioModule.kt calls these on the Joryio TYPE. They were
        // instance-only here, so the bridge did not compile without a local
        // patch on the consumer's side - five pulls in a row (Teamder,
        // 2026-09-28). The parity tripwire now parses this companion object
        // for every name the bridge calls statically; a grep of the sources
        // cannot tell an instance method from a static one, which is how the
        // gap survived. The void calls queue until initialize() like the rest
        // of the pre-initialization API; the query answers false before then.
        //
        // Deliberately NOT @JvmStatic: that would emit a static method on the
        // outer class with the same JVM signature as the instance method and
        // the compiler rejects the clash. Kotlin callers reach these as
        // Joryio.optOut(); Java callers use Joryio.Companion.optOut() or the
        // instance.

        // Before initialize() these four are RECORDED - in memory and, when
        // androidx.startup gave the SDK a Context, on disk (PreInitStore) -
        // and applied by the constructor before any init side effect
        // (contract item 25). The two switches stay independent (item 24).

        fun optOut() {
            if (recordPreInit { preInitOptOut = true }) {
                purgeBufferedDataCalls()
                return
            }
            withSdk { it.optOut() }
        }

        fun optIn() {
            if (recordPreInit { preInitOptOut = false }) return
            withSdk { it.optIn() }
        }

        fun updateConsent(consent: TrackingConsent?) {
            if (consent == null) {
                android.util.Log.w("Joryio", "updateConsent() needs a value; ignored")
                return
            }
            // "Undecided" does not reopen a denial made before it - in this
            // process, or stored by an earlier launch (contract item 45).
            if (recordPreInit {
                    val denied = preInitConsentValue == TrackingConsent.DENIED ||
                        (preInitConsentValue == null && storedConsentDenied())
                    if (!(consent == TrackingConsent.PENDING && denied)) {
                        preInitConsentValue = consent
                    }
                }
            ) {
                if (consent == TrackingConsent.DENIED) purgeBufferedDataCalls()
                return
            }
            withSdk { it.updateConsent(consent) }
        }

        /**
         * Erase this SDK's data on the device (see the instance method).
         * Before initialize() the erasure happens inside init, before the
         * Session Start, in-app sync and push registration would run.
         */
        fun wipeData() {
            if (recordPreInit { preInitWipe = true; preInitIdentityCalled = true }) {
                // What was buffered before the wipe is erased with everything
                // else - except its withdrawals, run before the wipe at init.
                // The SDK-auth token and handler are configuration, not data:
                // kept (scan 6, Android NICE 4), so the withdrawals replayed
                // before the wipe go out with the token set for them.
                val dropped = synchronized(pendingActions) {
                    val gone = pendingActions.filter { !it.withdrawal && !it.keepThroughWipe }
                    pendingActions.removeAll { !it.withdrawal && !it.keepThroughWipe }
                    preWipeActionCount = pendingActions.size
                    gone
                }
                settleDropped(dropped)
                return
            }
            withSdk { it.wipeData() }
        }

        fun clearInAppMessageCallback() = withSdk { it.clearInAppMessageCallback() }

        /** See the instance [Joryio.setLinkHandler]; the handler is app-wide, so this works before initialize(). */
        fun setLinkHandler(handler: io.joryio.sdk.core.JoryioLinkHandler?) {
            io.joryio.sdk.core.LinkRouter.handler = handler
        }

        /** See the instance [Joryio.clearLinkHandler]. */
        fun clearLinkHandler() {
            io.joryio.sdk.core.LinkRouter.handler = null
        }

        /**
         * The opt-out switch. Before initialize() it reflects an optOut() /
         * optIn() already made, and otherwise the opt-out an earlier launch
         * stored (contract item 44) - never a default `false` over a stored
         * decision.
         */
        fun isUserOptedOut(): Boolean =
            liveInstance?.isUserOptedOut()
                ?: synchronized(preInitLock) { preInitOptOut }
                ?: PreInitStore.load()?.optOut
                ?: StoredDecisions.get(PreInitStore.appContext, StoredDecisions.OPTED_OUT)
                ?: false

        /**
         * The consent switch. Before initialize(): the consent decided so far
         * - a call made before init, or a denial an earlier launch stored
         * (contract item 44) - and GRANTED when nothing is decided or stored,
         * the state an unset `trackingConsent` behaves as (contract item 24).
         * The same answer as iOS (contract v6 65): this returned null there,
         * so the same JavaScript call read `null` on Android and `granted` on
         * iOS. Never null; the nullable type is kept for existing callers.
         */
        fun getTrackingConsent(): TrackingConsent? {
            liveInstance?.let { return it.getTrackingConsent() }
            val decided = synchronized(preInitLock) { preInitConsentValue } ?: PreInitStore.load()?.consent
            // PENDING never reopens a stored denial (contract items 24, 45).
            return when (decided) {
                TrackingConsent.GRANTED, TrackingConsent.DENIED -> decided
                TrackingConsent.PENDING -> if (storedConsentDenied()) TrackingConsent.DENIED else TrackingConsent.PENDING
                null -> if (storedConsentDenied()) TrackingConsent.DENIED else TrackingConsent.GRANTED
            }
        }

        private fun storedConsentDenied(): Boolean =
            StoredDecisions.get(PreInitStore.appContext, StoredDecisions.CONSENT_DENIED) == true

        fun syncInAppCampaigns() = withSdk { it.syncInAppCampaigns() }

        /** Queued until initialize(), like the rest of the pre-initialization API. */
        @JvmOverloads
        fun refreshPlacements(placementKeys: List<String>? = null) = withSdk { it.refreshPlacements(placementKeys) }

        /** Queued until initialize(), like the rest of the pre-initialization API. */
        fun refreshCards() = withSdk { it.refreshCards() }

        /** Answers once the SDK is initialized (queued before). */
        fun getCards(callback: (io.joryio.sdk.cards.CardFeed) -> Unit) = withSdk { it.getCards(callback) }

        /** The page after [cursor] (a feed's `nextCursor`). Answers once the SDK is initialized (queued before). */
        fun getCards(cursor: String?, callback: (io.joryio.sdk.cards.CardFeed) -> Unit) = withSdk { it.getCards(cursor, callback) }

        /** Unread cards from the cache (never a network call); 0 before initialize(). */
        fun getUnreadCardCount(): Int = instance?.getUnreadCardCount() ?: 0

        // The card reports on the shared instance, like iOS's Joryio.shared and
        // the web / React Native / Unity data API (BACKLOG D444): queued until
        // initialize() as data calls (dropped while opted out or denied).

        /** See the instance [Joryio.markCardViewed]. */
        fun markCardViewed(card: io.joryio.sdk.cards.Card) = withData { it.markCardViewed(card) }

        /** See the instance [Joryio.markCardViewed]. */
        fun markCardViewed(cardId: String) = withData { it.markCardViewed(cardId) }

        /** See the instance [Joryio.markCardRead]. */
        fun markCardRead(card: io.joryio.sdk.cards.Card) = withData { it.markCardRead(card) }

        /** See the instance [Joryio.markCardRead]. */
        fun markCardRead(cardId: String) = withData { it.markCardRead(cardId) }

        /** See the instance [Joryio.markCardClicked]. */
        fun markCardClicked(card: io.joryio.sdk.cards.Card) = withData { it.markCardClicked(card) }

        /** See the instance [Joryio.markCardClicked]. */
        fun markCardClicked(cardId: String) = withData { it.markCardClicked(cardId) }

        /** See the instance [Joryio.dismissCard]. */
        fun dismissCard(card: io.joryio.sdk.cards.Card) = withData { it.dismissCard(card) }

        /** See the instance [Joryio.dismissCard]. */
        fun dismissCard(cardId: String) = withData { it.dismissCard(cardId) }

        /**
         * Registers [listener] once the SDK is initialized (queued before).
         * Cancelling the result before then cancels the registration.
         */
        fun onCardsUpdated(listener: (io.joryio.sdk.cards.CardFeed) -> Unit): JoryioSubscription =
            JoryioSubscription.deferred({ withSdk(action = it) }) { it.onCardsUpdated(listener) }

        /**
         * Registers [listener] once the SDK is initialized (queued before).
         * Cancelling the result before then cancels the registration.
         */
        fun onPlacementsUpdated(listener: (Map<String, io.joryio.sdk.placements.Placement>) -> Unit): JoryioSubscription =
            JoryioSubscription.deferred({ withSdk(action = it) }) { it.onPlacementsUpdated(listener) }

        /** Answers once the SDK is initialized (queued before). */
        fun getPlacements(placementKeys: List<String>, callback: (Map<String, io.joryio.sdk.placements.Placement>) -> Unit) =
            withSdk { it.getPlacements(placementKeys, callback) }

        // Feature flags on the shared instance (the React Native and Unity
        // bridges call these). Before initialize() the getters answer the
        // in-code default; refreshFlags and onFlagsUpdated are queued.

        fun getFlag(key: String, defaultValue: Any?): Any? = instance?.getFlag(key, defaultValue) ?: defaultValue

        fun getBoolFlag(key: String, defaultValue: Boolean): Boolean = instance?.getBoolFlag(key, defaultValue) ?: defaultValue

        fun getStringFlag(key: String, defaultValue: String): String = instance?.getStringFlag(key, defaultValue) ?: defaultValue

        fun getNumberFlag(key: String, defaultValue: Double): Double = instance?.getNumberFlag(key, defaultValue) ?: defaultValue

        fun getJsonFlag(key: String, defaultValue: Any?): Any? = instance?.getJsonFlag(key, defaultValue) ?: defaultValue

        fun getAllFlags(): Map<String, Any?> = instance?.getAllFlags() ?: emptyMap()

        /** Answers once the SDK is initialized (queued before); null callback = fire and forget. */
        fun refreshFlags(callback: (() -> Unit)?) = withSdk(onDropped = callback) { it.refreshFlags(callback) }

        /**
         * Registers [listener] once the SDK is initialized (queued before).
         * Cancelling the result before then cancels the registration.
         */
        fun onFlagsUpdated(listener: (List<String>) -> Unit): JoryioSubscription =
            JoryioSubscription.deferred({ withSdk(action = it) }) { it.onFlagsUpdated(listener) }

        fun resetDisplayedCampaigns() = withSdk { it.resetDisplayedCampaigns() }

        /**
         * Initialize WITHOUT blocking the calling thread.
         *
         * [initialize] builds the whole SDK inline, and the expensive part is
         * Android Keystore setup for the encrypted stores — measured at ~200ms
         * on a healthy emulator, and more on a first run, where the master key
         * must actually be generated. A native app calls initialize() from
         * Application.onCreate(), i.e. on the MAIN thread, so that cost is added
         * directly to app startup before the first frame.
         *
         * This variant does the same work on a background thread and hands the
         * instance back on the main thread. Nothing is dropped in the meantime:
         * calls made through the convenience methods before the SDK is ready are
         * buffered and replayed in order (see [withSdk]).
         *
         * Prefer this from Application.onCreate(). [initialize] remains for
         * callers that genuinely need the instance synchronously.
         */
        @JvmStatic
        @JvmOverloads
        fun initializeAsync(
            context: Context,
            sdkKey: String?,
            apiHost: String?,
            config: JoryioConfig? = JoryioConfig(),
            onReady: ((Joryio) -> Unit)? = null,
        ) {
            // Host code (contract item 56): a throwing onReady is logged, never
            // rethrown on the main looper, where it crashed the app.
            val ready: ((Joryio) -> Unit)? = onReady?.let { cb ->
                { sdk: Joryio ->
                    try {
                        cb(sdk)
                    } catch (t: Throwable) {
                        android.util.Log.e("Joryio", "Your initializeAsync onReady callback threw", t)
                    }
                }
            }
            // A refused instance (D619) does not answer for a new initialize():
            // that call may carry the valid key, and initialize() decides.
            liveInstance?.let { existing ->
                ready?.let { cb -> mainHandler.post { cb(existing) } }
                return
            }
            // The Activity, if one was passed, is handed to the init thread
            // only as a weak reference.
            val activityRef = (context as? android.app.Activity)?.let { java.lang.ref.WeakReference(it) }
            val appContext = context.applicationContext
            Thread({
                val sdk = try {
                    initialize(activityRef?.get() ?: appContext, sdkKey, apiHost, config)
                } catch (t: Throwable) {
                    // Never surface an init failure as a crash on a thread the
                    // host app cannot catch on.
                    android.util.Log.e("Joryio", "Asynchronous initialize failed", t)
                    null
                }
                // initialize() already drained the buffer (on the main thread,
                // see drainPending), so this runs after every buffered call.
                if (sdk != null && ready != null) mainHandler.post { ready(sdk) }
            }, "joryio-init").apply { isDaemon = true }.start()
        }

        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        /**
         * Actions issued before the SDK finished initializing.
         *
         * Bounded: a host app that never completes initialization must not grow
         * this without limit. Oldest-first drop matches QueueManager.
         */
        private val pendingActions = ArrayDeque<PendingAction>()

        /**
         * A buffered call. [withdrawal] marks an unsubscribe, a group leave
         * or a push unregister: the cap drops the oldest OTHER call first
         * (contract item 51; scan 5) - a withdrawal is the one message that
         * must always get through, and it used to be dropped like a track().
         */
        private class PendingAction(
            val withdrawal: Boolean,
            val run: (Joryio) -> Unit,
            /** Configuration, not data: kept through a pre-init wipeData() (the SDK-auth token and handler). */
            val keepThroughWipe: Boolean = false,
            /** A buffered unregisterPush() (see [hasBufferedUnregisterPush]). */
            val unregistersPush: Boolean = false,
            /** A call that COLLECTS (see [withData]): a later pre-init optOut() or denial drops it. */
            val data: Boolean = false,
            /**
             * Answers a caller-visible callback when the call is discarded
             * before it runs (resetTo: `false`), so an awaiting host never
             * hangs. Called outside the buffer lock, at most once.
             */
            val onDropped: (() -> Unit)? = null,
        )

        /**
         * After a refused initialize() (D619): the buffered calls that answer
         * a callback are answered now (their `onDropped`), the rest stay
         * buffered for a valid initialize().
         */
        private fun settleBufferedCallsAfterRefusedInit() {
            val settled = mutableListOf<PendingAction>()
            synchronized(pendingActions) {
                var index = 0
                var removedBeforeWipe = 0
                val iterator = pendingActions.iterator()
                while (iterator.hasNext()) {
                    val action = iterator.next()
                    if (action.onDropped != null) {
                        if (index < preWipeActionCount) removedBeforeWipe++
                        iterator.remove()
                        settled.add(action)
                    }
                    index++
                }
                preWipeActionCount -= removedBeforeWipe
            }
            settleDropped(settled)
        }

        /** Tell each discarded call (outside any lock). */
        private fun settleDropped(dropped: List<PendingAction>) {
            dropped.forEach { action ->
                try {
                    action.onDropped?.invoke()
                } catch (t: Throwable) {
                    android.util.Log.w("Joryio", "A dropped call's callback threw: ${t.message}")
                }
            }
        }

        /**
         * A pre-init optOut() / updateConsent(DENIED): the data calls buffered
         * BEFORE it collected what the person has now refused, so they go
         * (contract v8 83; scan 8, Android S2) - as a live optOut() discards
         * what is queued, and as iOS purgeCollectingPreInitCalls() does.
         * They used to stay in the buffer, and a later pre-init optIn() or
         * grant sent them at init. Withdrawals, identify / reset, the token
         * and every other control call are kept.
         */
        private fun purgeBufferedDataCalls() {
            val dropped = mutableListOf<PendingAction>()
            synchronized(pendingActions) {
                var index = 0
                var removedBeforeWipe = 0
                val iterator = pendingActions.iterator()
                while (iterator.hasNext()) {
                    val action = iterator.next()
                    if (action.data) {
                        if (index < preWipeActionCount) removedBeforeWipe++
                        iterator.remove()
                        dropped.add(action)
                    }
                    index++
                }
                preWipeActionCount -= removedBeforeWipe
            }
            settleDropped(dropped)
        }

        /**
         * A pre-init unregisterPush() is waiting in the buffer: init must not
         * register the FCM token automatically first (contract v6 69). The
         * token fetched at init used to race it - registered on the server
         * while the replayed unregister found no stored token to remove, so the
         * user's "push off" was undone by an automatic token, not by the user.
         * An explicit registerPushToken() replayed after it still lifts it.
         */
        internal fun hasBufferedUnregisterPush(): Boolean =
            synchronized(pendingActions) { pendingActions.any { it.unregistersPush } }

        /**
         * How many buffered calls were made BEFORE a wipeData() made before
         * initialize(). The wipe drops the buffered calls that collect, so
         * these are the withdrawals of the identity being erased: they run
         * inside initialize() right before the wipe, under that identity, and
         * the outbox keeps them through it (contract v4 36; Unity scan 5, N4).
         * They used to replay after the wipe, under the new anonymous id - and
         * a track() buffered before the wipe survived it.
         */
        private var preWipeActionCount = 0

        /** The same bound on every SDK (shared SDK contract item 20); oldest dropped. */
        internal const val MAX_PENDING_ACTIONS = 1000

        // ── Consent decided before initialize() ──────────────────────────
        //
        // Applied by the constructor rather than replayed after it: a
        // replayed optOut() ran after init had started the in-app sync and
        // the push registration it was meant to prevent. Kept in memory AND
        // on disk (PreInitStore, scan 3 finding 11): a decision made in a
        // process that died before initialize() used to be lost, and the next
        // launch tracked a user who had said no.

        private class PreInitConsent(
            val optOut: Boolean?,
            val consent: TrackingConsent?,
            val wipe: Boolean,
            val authToken: String? = null,
            val authHandler: ((SdkAuthError) -> Unit)? = null,
        )

        private val preInitLock = Any()
        private var preInitOptOut: Boolean? = null
        private var preInitConsentValue: TrackingConsent? = null
        private var preInitWipe = false

        /**
         * The SDK-auth token and handler set before initialize(), for the
         * constructor (memory only: a credential is never written to the
         * plain pre-init file). The token only while no identify(), reset()
         * or wipeData() came before it ([preInitIdentityCalled]).
         */
        private var preInitAuthToken: String? = null
        private var preInitAuthHandler: ((SdkAuthError) -> Unit)? = null
        private var preInitIdentityCalled = false

        /** Set once a constructor has read the values; later calls go through the buffer. */
        private var preInitConsumed = false

        private fun takePreInitConsent(context: Context): PreInitConsent = synchronized(preInitLock) {
            if (PreInitStore.appContext == null) PreInitStore.appContext = context.applicationContext
            preInitConsumed = true
            // Memory first: it is this process's latest word. The disk copy
            // covers a process that died before initialize().
            val stored = PreInitStore.load()
            PreInitConsent(
                optOut = preInitOptOut ?: stored?.optOut,
                consent = preInitConsentValue ?: stored?.consent,
                wipe = preInitWipe || stored?.wipe == true,
                authToken = preInitAuthToken,
                authHandler = preInitAuthHandler,
            ).also {
                PreInitStore.clear()
                preInitOptOut = null
                preInitConsentValue = null
                preInitWipe = false
                preInitAuthToken = null
                preInitAuthHandler = null
                preInitIdentityCalled = false
            }
        }

        /** Record [apply] for the constructor; false when an SDK already exists. */
        private fun recordPreInit(apply: () -> Unit): Boolean = synchronized(preInitLock) {
            if (preInitConsumed || liveInstance != null) return false
            // Merge with what an earlier process left on disk, so recording
            // one decision does not erase another.
            if (preInitOptOut == null && preInitConsentValue == null && !preInitWipe) {
                PreInitStore.load()?.let { stored ->
                    preInitOptOut = stored.optOut
                    preInitConsentValue = stored.consent
                    preInitWipe = stored.wipe
                }
            }
            apply()
            PreInitStore.save(preInitOptOut, preInitConsentValue, preInitWipe)
            true
        }

        /**
         * True once the buffer has been replayed. Until then every call is
         * buffered EVEN IF the instance already exists, so a call made while
         * the replay is running cannot overtake older buffered ones. Checking
         * `instance != null` alone was a race: a track() landing between the
         * instance being set and the replay ran first.
         */
        private var drained = false

        /**
         * Run [action] against the SDK as soon as it is ready.
         *
         * The public form of [withSdk], for callers that hold no instance and
         * must not care whether initialization has finished — the React Native
         * bridge above all, where a throw inside a @ReactMethod surfaces as a red
         * box in development and an unhandled JS error in production.
         *
         * Use this instead of getInstance() for anything fire-and-forget.
         * getInstance() still throws by design: a caller that genuinely needs the
         * instance now should hear about it.
         *
         * Not for the SDK-auth token and handler: use the static
         * [setSdkAuthenticationToken] / [setSdkAuthenticationErrorHandler].
         * Only those are taken by the constructor ahead of its first request
         * and kept through a wipeData() made before initialize() (contract v8
         * 84; scan 8, Android S1) - an action here is neither.
         */
        @JvmStatic
        fun whenReady(action: ((Joryio) -> Unit)?) {
            if (action == null) return
            withSdk(action = action)
        }

        private fun withSdk(
            withdrawal: Boolean = false,
            keepThroughWipe: Boolean = false,
            unregistersPush: Boolean = false,
            data: Boolean = false,
            onDropped: (() -> Unit)? = null,
            action: (Joryio) -> Unit,
        ) {
            var evicted: PendingAction? = null
            val sdk = synchronized(pendingActions) {
                val ready = liveInstance
                if (ready == null || !drained) {
                    if (pendingActions.size >= MAX_PENDING_ACTIONS) {
                        val victim = pendingActions.firstOrNull { !it.withdrawal } ?: pendingActions.first()
                        if (pendingActions.indexOf(victim) < preWipeActionCount) preWipeActionCount--
                        pendingActions.remove(victim)
                        evicted = victim
                        android.util.Log.w(
                            "Joryio",
                            "Dropping the oldest pre-initialization call: more than " +
                                "$MAX_PENDING_ACTIONS were made before initialize() completed.",
                        )
                    }
                    pendingActions.addLast(PendingAction(withdrawal, action, keepThroughWipe, unregistersPush, data, onDropped))
                    null
                } else {
                    ready
                }
            }
            evicted?.let { settleDropped(listOf(it)) }
            if (sdk == null) return
            try {
                action(sdk)
            } catch (t: Throwable) {
                // Contract item 12: a public call never throws into host code.
                android.util.Log.w("Joryio", "SDK call failed: ${t.message}")
            }
        }

        /**
         * Replay everything buffered before readiness, in the order it was
         * called - on the MAIN thread, where the buffered calls would have run
         * had the SDK been ready (several drive Activity state). Calls arriving
         * during the replay are appended and replayed in turn; only an empty
         * buffer marks the SDK drained.
         */
        private fun drainPending(sdk: Joryio) {
            if (!Looper.getMainLooper().isCurrentThread) {
                mainHandler.post { drainPending(sdk) }
                return
            }
            while (true) {
                val batch = synchronized(pendingActions) {
                    if (pendingActions.isEmpty()) {
                        drained = true
                        return
                    }
                    val copy = pendingActions.toList()
                    pendingActions.clear()
                    copy
                }
                batch.forEach { action ->
                    try {
                        action.run(sdk)
                    } catch (t: Throwable) {
                        android.util.Log.w("Joryio", "A buffered SDK call failed: ${t.message}")
                    }
                }
            }
        }

        /** Run the calls made before a pre-init wipeData() (see [preWipeActionCount]). */
        private fun runActionsMadeBeforeTheWipe(sdk: Joryio) {
            val batch = synchronized(pendingActions) {
                val count = minOf(preWipeActionCount, pendingActions.size)
                preWipeActionCount = 0
                List(count) { pendingActions.removeFirst() }
            }
            batch.forEach { action ->
                try {
                    action.run(sdk)
                } catch (t: Throwable) {
                    android.util.Log.w("Joryio", "A buffered SDK call failed: ${t.message}")
                }
            }
        }

        /** Test seam: called at the very end of init {} - see the foreground-handler properties. */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var endOfInitForTesting: ((Joryio) -> Unit)? = null

        /** Test seam: forget the singleton and the buffer. */
        @androidx.annotation.VisibleForTesting
        internal fun resetForTesting() {
            endOfInitForTesting = null
            SdkIdentity.resetForTest()
            val dropped = synchronized(pendingActions) { pendingActions.toList() }
            settleDropped(dropped)
            synchronized(pendingActions) {
                pendingActions.clear()
                preWipeActionCount = 0
                drained = false
            }
            synchronized(preInitLock) {
                preInitConsumed = false
                preInitOptOut = null
                preInitConsentValue = null
                preInitWipe = false
                preInitAuthToken = null
                preInitAuthHandler = null
                preInitIdentityCalled = false
            }
            instance = null
            io.joryio.sdk.queue.JoryioDatabase.clearInstance()
        }

        /**
         * A data call (an event, an attribute write, an alias, a subscribe)
         * made before initialize() while the person is opted out or consent
         * is DENIED - decided in this process before init, or stored by an
         * earlier launch - is DROPPED now (contract v7 73; RN scan 7, S1). It
         * used to wait in the buffer and be judged against the state at
         * replay, so `optOut(); track("x"); optIn(); initialize()` sent x,
         * collected while the person had said no. Withdrawals, identity and
         * control calls are not data calls and are never dropped here.
         */
        private fun refusedBeforeInit(): Boolean = synchronized(preInitLock) {
            if (preInitConsumed || liveInstance != null) return false
            val refused = isUserOptedOut() || getTrackingConsent() == TrackingConsent.DENIED
            if (refused) android.util.Log.d("Joryio", "Opted out or consent denied: a call made before initialize() is dropped")
            refused
        }

        /** [withSdk] for a data call: dropped while refused before init (see [refusedBeforeInit]). */
        private fun withData(action: (Joryio) -> Unit) {
            if (refusedBeforeInit()) return
            withSdk(data = true, action = action)
        }

        /** An identity call before initialize(): a later token is no longer taken early (see [preInitAuthToken]). */
        private fun notePreInitIdentityCall() {
            synchronized(preInitLock) {
                if (!preInitConsumed && liveInstance == null) preInitIdentityCalled = true
            }
        }

        // MARK: - Convenience Methods

        fun track(eventName: String?, properties: Map<String, Any?>? = emptyMap()) {
            withData { it.track(eventName, properties) }
        }

        fun trackScreen(screenName: String?, properties: Map<String, Any?>? = emptyMap()) {
            withData { it.trackScreen(screenName, properties) }
        }

        fun identify(userId: String?) {
            notePreInitIdentityCall()
            withSdk { it.identify(userId) }
        }

        fun addAlias(label: String?, name: String?) {
            withData { it.addAlias(label, name) }
        }

        /**
         * [Joryio.identifyFromLink] on the shared instance. Before
         * initialize() a URL carrying a well-formed `jr_t` is held in memory
         * (the pre-init buffer, never on disk) and handled at init; dropped if
         * the person opts out or consent is denied first, like other data calls.
         */
        fun identifyFromLink(url: String?) {
            if (ClickIdentity.tokenFrom(url) == null) return
            withData { it.identifyFromLink(url) }
        }

        /** [identifyFromLink] for an [android.net.Uri] - the Activity's `intent.data`. */
        fun identifyFromLink(uri: android.net.Uri?) = identifyFromLink(uri?.toString())

        fun reset() {
            notePreInitIdentityCall()
            withSdk { it.reset() }
        }

        /** [Joryio.resetTo] on the shared instance; held until initialize() like [reset]. */
        fun resetTo(anonymousId: String?, onResult: ((Boolean) -> Unit)? = null) {
            notePreInitIdentityCall()
            // Exactly once: the run answers true / false, a discarded held call false.
            val answered = java.util.concurrent.atomic.AtomicBoolean(false)
            val once: ((Boolean) -> Unit)? = onResult?.let { cb -> { v: Boolean -> if (answered.compareAndSet(false, true)) cb(v) } }
            withSdk(onDropped = once?.let { { it(false) } }) { it.resetTo(anonymousId, once) }
        }

        fun setAttribute(key: String?, value: Any?) {
            withData { it.setAttribute(key, value) }
        }

        fun setAttributes(attributes: Map<String, Any?>?) {
            withData { it.setAttributes(attributes) }
        }

        fun incrementAttribute(key: String?, by: Number? = 1) {
            withData { it.incrementAttribute(key, by) }
        }

        fun unsetAttribute(key: String?) {
            withData { it.unsetAttribute(key) }
        }

        fun flush() {
            withSdk { it.flush() }
        }

        // Marketing subscription - NOT optIn/optOut, which is tracking consent.
        fun setSubscription(channel: String?, status: String?) {
            if (status == "unsubscribed") {
                withSdk(withdrawal = true) { it.setSubscription(channel, status) }
            } else {
                withData { it.setSubscription(channel, status) }
            }
        }

        fun addToSubscriptionGroup(groupId: String?, channel: String?) {
            withData { it.addToSubscriptionGroup(groupId, channel) }
        }

        fun removeFromSubscriptionGroup(groupId: String?, channel: String?) {
            withSdk(withdrawal = true) { it.removeFromSubscriptionGroup(groupId, channel) }
        }

        /**
         * Turn push off for this device (see the instance method). Before
         * initialize() it is buffered as a withdrawal - kept ahead of every
         * other buffered call by the cap - and runs at init.
         */
        fun unregisterPush() {
            withSdk(withdrawal = true, unregistersPush = true) { it.unregisterPush() }
        }

        fun setSdkAuthenticationToken(token: String?) {
            // Before initialize(), also taken by the constructor ahead of its
            // first requests (see [preInitAuthToken]).
            synchronized(preInitLock) {
                if (!preInitConsumed && liveInstance == null && !preInitIdentityCalled && !token.isNullOrBlank()) {
                    preInitAuthToken = token
                }
            }
            withSdk(keepThroughWipe = true) { it.setSdkAuthenticationToken(token) }
        }

        fun setSdkAuthenticationErrorHandler(handler: ((SdkAuthError) -> Unit)?) {
            synchronized(preInitLock) {
                if (!preInitConsumed && liveInstance == null) preInitAuthHandler = handler
            }
            withSdk(keepThroughWipe = true) { it.setSdkAuthenticationErrorHandler(handler) }
        }
    }
}

/**
 * Presenter events that are not impressions but prove the person saw the
 * message (a form submitted, the push prompt asked for): before the display
 * dwell they report `displayed` first, like a click or a dismissal.
 */
private val SEEN_BY_INTERACTION = setOf("form_submit", "game_play", "push_permission")
