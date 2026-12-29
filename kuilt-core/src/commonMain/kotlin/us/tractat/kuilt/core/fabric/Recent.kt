package us.tractat.kuilt.core.fabric

/** The last [cap] entries written. Not thread-safe. */
internal class Recent<K, V>(private val cap: Int) {
    private val entries = LinkedHashMap<K, V>()

    operator fun get(key: K): V? = entries[key]

    operator fun set(key: K, value: V) {
        entries.remove(key)
        entries[key] = value
        if (entries.size > cap) entries.remove(entries.keys.first())
    }
}
