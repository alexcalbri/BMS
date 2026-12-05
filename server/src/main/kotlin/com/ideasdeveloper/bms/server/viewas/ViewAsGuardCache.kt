package com.ideasdeveloper.bms.server.viewas

/**
 * Tokens the guard already knows are NOT observations (VER_COMO_DISENO.md §3): a bounded LRU with a short life. An observation token
 * is new when it is returned, so a token that was plain a moment ago never becomes one; the short life only bounds what the memory keeps.
 * When it is full the least recently used entry goes (never the whole cache at once, which let a flood of random tokens empty it).
 * Only plain tokens are stored: a live observation is read from the control database on every request, so ending it is immediate.
 */
internal class PlainTokenCache(
    private val capacity: Int = 50_000,
    private val ttlMillis: Long = 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val entries = object : LinkedHashMap<String, Long>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>): Boolean = size > capacity
    }

    /** Whether [hash] was found plain less than the life ago (and counts as a use). */
    @Synchronized
    fun isPlain(hash: String): Boolean {
        val until = entries[hash] ?: return false
        if (until > clock()) return true
        entries.remove(hash)
        return false
    }

    @Synchronized
    fun markPlain(hash: String) {
        entries[hash] = clock() + ttlMillis
    }

    @Synchronized
    fun forget(hash: String) {
        entries.remove(hash)
    }

    val size: Int @Synchronized get() = entries.size
}

/**
 * A limit per client address on the reads of the control database that the guard makes for a token it does not know yet: the guard runs
 * before the routing, so the rate limits of the routes have not been applied when it asks. [limit] reads per [windowMillis] and key; past
 * [maxKeys] keys the oldest windows are dropped. A token already known as plain never counts.
 */
internal class ViewAsLookupLimiter(
    private val limit: Int = 600,
    private val windowMillis: Long = 60_000,
    private val maxKeys: Int = 10_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Window(val start: Long, var count: Int)
    private val windows = LinkedHashMap<String, Window>()

    /** True when one more lookup of [key] is allowed now (and counts it). */
    @Synchronized
    fun tryAcquire(key: String): Boolean {
        val now = clock()
        val current = windows[key]?.takeIf { now - it.start < windowMillis }
            ?: Window(now, 0).also {
                windows.remove(key)
                if (windows.size >= maxKeys) windows.entries.iterator().let { oldest -> oldest.next(); oldest.remove() }
                windows[key] = it
            }
        if (current.count >= limit) return false
        current.count++
        return true
    }
}
