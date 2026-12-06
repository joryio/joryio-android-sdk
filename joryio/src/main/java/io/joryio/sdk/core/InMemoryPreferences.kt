package io.joryio.sdk.core

import android.content.SharedPreferences

/**
 * A [SharedPreferences] that lives in memory only and never touches disk.
 *
 * The store of an SDK whose initialize() was REFUSED (a key for another
 * platform, a missing key or host - BACKLOG D619): that instance must generate
 * and persist nothing, as on iOS, where a refused initialize() leaves the SDK
 * unstarted. Its StorageManager used to open a real, key-scoped file, so
 * getAnonymousId() generated an id and wrote it there, and the consent copies
 * read before initialize() were overwritten from that empty file.
 */
internal class InMemoryPreferences : SharedPreferences {
    private val values = HashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = synchronized(values) { HashMap(values) }
    override fun getString(key: String?, defValue: String?): String? = read(key) as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (read(key) as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = read(key) as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = read(key) as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = read(key) as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = read(key) as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = synchronized(values) { values.containsKey(key) }
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    private fun read(key: String?): Any? = synchronized(values) { values[key] }

    private inner class Editor : SharedPreferences.Editor {
        private val puts = HashMap<String, Any?>()
        private val removes = HashSet<String>()
        private var clear = false

        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, value: MutableSet<String>?) = put(key, value?.toSet())
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun remove(key: String): SharedPreferences.Editor = apply { removes += key; puts.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { clear = true }
        override fun commit(): Boolean {
            synchronized(values) {
                if (clear) values.clear()
                removes.forEach { values.remove(it) }
                // A null put is a remove, as in the platform implementation.
                puts.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
            }
            return true
        }
        override fun apply() {
            commit()
        }

        private fun put(key: String, value: Any?): SharedPreferences.Editor = apply {
            puts[key] = value
            removes.remove(key)
        }
    }
}
