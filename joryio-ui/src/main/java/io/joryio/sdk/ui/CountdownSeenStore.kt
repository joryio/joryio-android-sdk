package io.joryio.sdk.ui

import android.content.Context
import android.content.SharedPreferences

/**
 * When this device first saw each evergreen countdown block (BACKLOG D613:
 * "ends N minutes after the person first sees it").
 *
 * Who: this app on this device (the web SDK keeps the same in the site's
 * localStorage, `jry-cd:<block id>`). How long: until the app's data is
 * cleared, or the entry is pushed out - at most [MAX_ENTRIES] blocks are
 * kept, the oldest first-seen going first. A message document has no storage
 * of its own (it loads without an origin), so the bootstrap asks the bridge
 * (`countdownSeen`), and the answer is the same every time the block shows.
 */
class CountdownSeenStore internal constructor(private val prefs: SharedPreferencesLike) {

    /** The stored first-seen time of [key] (epoch ms), else [now] stored and returned. An invalid key is never stored. */
    @Synchronized
    fun firstSeen(key: String, now: Long): Long {
        if (!KEY.matches(key)) return now
        val stored = prefs.getLong(PREFIX + key)
        if (stored != null && stored > 0L) return stored
        prefs.putLong(PREFIX + key, now)
        prune()
        return now
    }

    private fun prune() {
        val all = prefs.entries().filterKeys { it.startsWith(PREFIX) }
        if (all.size <= MAX_ENTRIES) return
        all.entries.sortedBy { it.value }.take(all.size - MAX_ENTRIES).forEach { prefs.remove(it.key) }
    }

    /** The slice of SharedPreferences the store uses, so a JVM test can run it without Android. */
    interface SharedPreferencesLike {
        fun getLong(key: String): Long?
        fun putLong(key: String, value: Long)
        fun remove(key: String)
        fun entries(): Map<String, Long>
    }

    companion object {
        internal const val PREFS_NAME = "io.joryio.sdk.countdown"
        internal const val PREFIX = "seen:"
        /** The most blocks remembered on one device. */
        const val MAX_ENTRIES = 200
        /** A block id as the editor writes it. */
        private val KEY = Regex("^[A-Za-z0-9_-]{1,64}$")

        @Volatile private var instance: CountdownSeenStore? = null

        fun get(context: Context): CountdownSeenStore =
            instance ?: synchronized(this) {
                instance ?: CountdownSeenStore(AndroidPrefs(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))).also { instance = it }
            }
    }

    private class AndroidPrefs(private val p: SharedPreferences) : SharedPreferencesLike {
        override fun getLong(key: String): Long? = if (p.contains(key)) p.getLong(key, 0L) else null
        override fun putLong(key: String, value: Long) { p.edit().putLong(key, value).apply() }
        override fun remove(key: String) { p.edit().remove(key).apply() }
        override fun entries(): Map<String, Long> = p.all.mapNotNull { (k, v) -> (v as? Long)?.let { k to it } }.toMap()
    }
}
