package com.ideasdeveloper.bms.server.auth.application

import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-account lock of company sign-ins, whatever the address (SECURITY_FIXES.md F5): the per-address throttle
 * (10 failures in 5 minutes per login and client) does not stop a guesser that spreads over many addresses.
 *
 * After [maxFailures] failures of one account (company + login; for a business owner, its PostgreSQL role, shared
 * by all its companies) within [window], the account is locked for [firstLock]; each new lock within [forgetAfter]
 * of the previous one doubles, up to [longestLock]. One address group adds at most [maxPerAddress] failures per
 * window, so locking an account takes at least [maxFailures] / [maxPerAddress] addresses (3 with the defaults):
 * one address alone cannot keep the owner out. An address group that used up its [maxPerAddress] is refused for
 * this account (only for it, only for that group) until the window ends, so it never gets more than
 * [maxPerAddress] guesses per window either. The window is fixed: it starts at the first failure after the
 * previous one ended (or at a lock) and failures never move it, so a guesser can neither stretch it nor restart
 * it early. While locked, attempts are refused without checking the password,
 * with the same work and the same answer as a wrong password (the caller does that), so nobody learns that the
 * account exists or is locked; they do not extend the lock. A success does not clear the lock (the guesser is still
 * out there): it only remembers the client's address group for [knownFor], and from such an address the account is
 * never locked. That is the compromise: a guesser cannot keep the owner out of the addresses they already use, and
 * with [firstLock]..[longestLock] they get at most [maxFailures] guesses per lock; someone signing in from a new
 * address may have to wait up to [longestLock]. Only existing accounts are counted, in memory: past [MaxEntries]
 * the entries that only remember addresses go first (the oldest); an account that is failing is always counted
 * (their number is bounded by the accounts that exist), and the log warns once per hour.
 */
class AccountLockout(
    private val maxFailures: Int = AccountLockMaxFailures,
    private val window: Duration = AccountLockWindow,
    private val firstLock: Duration = AccountLockFirst,
    private val longestLock: Duration = AccountLockLongest,
    private val forgetAfter: Duration = Duration.ofHours(24),
    private val knownFor: Duration = Duration.ofDays(30),
    private val maxPerAddress: Int = AccountLockMaxPerAddress,
    private val clock: () -> Instant = Instant::now,
) {
    private class Entry(var windowStart: Instant) {
        var failures = 0
        // Failures of this window per address group (at most maxFailures entries: the lock clears them).
        val perAddress = HashMap<String, Int>()
        var lockedUntil: Instant? = null
        var locks = 0
        var lastLock: Instant? = null
        // Address groups that signed in to this account, with when (at most MaxKnownAddresses).
        val known = LinkedHashMap<String, Instant>()
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private val log = LoggerFactory.getLogger(AccountLockout::class.java)
    // Size at which the next clean-up runs: never a scan of every entry on each call.
    @Volatile private var nextSweepAt = MaxEntries
    @Volatile private var lastWarning: Instant? = null

    companion object {
        const val MaxEntries = 10_000
        const val MaxKnownAddresses = 5
    }

    /**
     * Whether [key] is locked for a client of [addressGroup] now: the account is locked, or this address group used up
     * its [maxPerAddress] failures of the current window. Never for an address group that signed in to it.
     */
    fun isLocked(key: String, addressGroup: String): Boolean {
        val entry = entries[key] ?: return false
        val now = clock()
        synchronized(entry) {
            if (entry.known[addressGroup]?.plus(knownFor)?.isAfter(now) == true) return false
            if (entry.lockedUntil?.isAfter(now) == true) return true
            return entry.windowStart.plus(window).isAfter(now) && (entry.perAddress[addressGroup] ?: 0) >= maxPerAddress
        }
    }

    /** A wrong password for [key] from [addressGroup] (not called while it is locked). */
    fun recordFailure(key: String, addressGroup: String) {
        val now = clock()
        val entry = entry(key, now)
        synchronized(entry) {
            if (entry.lockedUntil?.isAfter(now) == true) return
            // A new window starts at the first failure (an entry made by a sign-in has no window running yet).
            if (entry.failures == 0 || !entry.windowStart.plus(window).isAfter(now)) {
                entry.windowStart = now
                entry.failures = 0
                entry.perAddress.clear()
            }
            // One address adds at most maxPerAddress failures per window.
            val fromAddress = entry.perAddress[addressGroup] ?: 0
            if (fromAddress >= maxPerAddress) return
            entry.perAddress[addressGroup] = fromAddress + 1
            entry.failures++
            if (entry.failures < maxFailures) return
            val previous = entry.lastLock
            entry.locks = if (previous != null && previous.plus(forgetAfter).isAfter(now)) entry.locks + 1 else 1
            val doubled = (1 until entry.locks).fold(firstLock) { lock, _ -> if (lock >= longestLock) lock else lock.multipliedBy(2) }
            entry.lockedUntil = now.plus(if (doubled > longestLock) longestLock else doubled)
            entry.lastLock = now
            entry.failures = 0
            entry.perAddress.clear()
            entry.windowStart = now
        }
    }

    /** The right password for [key] from [addressGroup]: that address may sign in even while the account is locked. */
    fun succeeded(key: String, addressGroup: String) {
        // An unknown address (no client address) is never remembered.
        if (addressGroup.isBlank()) return
        val now = clock()
        val entry = entry(key, now)
        synchronized(entry) {
            entry.known.remove(addressGroup)
            entry.known[addressGroup] = now
            entry.known.entries.removeIf { !it.value.plus(knownFor).isAfter(now) }
            while (entry.known.size > MaxKnownAddresses) entry.known.remove(entry.known.keys.first())
        }
    }

    /** Whether [key] is locked for addresses it does not know (for tests and the log). */
    fun lockedUntil(key: String): Instant? = entries[key]?.let { entry -> synchronized(entry) { entry.lockedUntil?.takeIf { it.isAfter(clock()) } } }

    /** How many accounts are counted now (for tests). */
    internal val size: Int get() = entries.size

    private fun entry(key: String, now: Instant): Entry {
        entries[key]?.let { return it }
        if (entries.size >= nextSweepAt) sweep(now)
        return entries.computeIfAbsent(key) { Entry(now) }
    }

    /**
     * Makes room once the map is full: forgets what is stale, then the entries that only remember addresses (no
     * failures in the window, no lock that still counts), the oldest first, down to 90% of [MaxEntries]. What is
     * left is never refused; the next clean-up waits until a tenth more entries arrived, so a map full of failing
     * accounts is not scanned on every call.
     */
    @Synchronized
    private fun sweep(now: Instant) {
        if (entries.size < nextSweepAt) return
        entries.entries.removeIf { (_, entry) -> synchronized(entry) { stale(entry, now) } }
        val target = MaxEntries - MaxEntries / 10
        if (entries.size > target) {
            entries.entries
                .mapNotNull { (key, entry) -> synchronized(entry) { if (onlyKnown(entry, now)) key to (entry.known.values.maxOrNull() ?: entry.windowStart) else null } }
                .sortedBy { it.second }
                .take(entries.size - target)
                .forEach { (key, _) -> entries.computeIfPresent(key) { _, entry -> synchronized(entry) { if (onlyKnown(entry, now)) null else entry } } }
        }
        nextSweepAt = maxOf(MaxEntries, entries.size + MaxEntries / 10)
        if (entries.size >= MaxEntries && lastWarning?.plus(Duration.ofHours(1))?.isAfter(now) != true) {
            lastWarning = now
            log.warn("The per-account sign-in lock counts {} accounts (more than {}): many accounts are failing at once", entries.size, MaxEntries)
        }
    }

    private fun failing(entry: Entry, now: Instant): Boolean =
        (entry.failures > 0 && entry.windowStart.plus(window).isAfter(now)) || entry.lockedUntil?.isAfter(now) == true ||
            entry.lastLock?.plus(forgetAfter)?.isAfter(now) == true

    private fun onlyKnown(entry: Entry, now: Instant): Boolean = !failing(entry, now)

    private fun stale(entry: Entry, now: Instant): Boolean =
        !failing(entry, now) && entry.known.values.none { it.plus(knownFor).isAfter(now) }
}

/** Failures of one company account from any address within [AccountLockWindow] that lock it (3x the per-address limit). */
const val AccountLockMaxFailures = 30
/** Failures one address group adds to the per-account count per window: locking takes at least 3 addresses. */
const val AccountLockMaxPerAddress = 10
val AccountLockWindow: Duration = Duration.ofMinutes(15)
/** First lock; each further lock within a day doubles it, up to [AccountLockLongest]. */
val AccountLockFirst: Duration = Duration.ofMinutes(15)
val AccountLockLongest: Duration = Duration.ofHours(2)

/**
 * Re-authentication of sensitive changes (LoginDatabases.verifyPassword): its own lock per account, fed only by sessions
 * of that account, so a guesser elsewhere cannot block it. [ReauthLockMaxFailures] failures in [AccountLockWindow] lock
 * it for [AccountLockFirst], doubling up to [AccountLockLongest]; no address is exempt (all count as [ReauthAddressGroup])
 * and a right password does not lift an active lock.
 */
const val ReauthLockMaxFailures = 10
const val ReauthAddressGroup = "reauth"

/** The lock of re-authentications: [ReauthLockMaxFailures] from the one address group of re-authentications. */
fun reauthenticationLockout(clock: () -> Instant = Instant::now): AccountLockout =
    AccountLockout(maxFailures = ReauthLockMaxFailures, maxPerAddress = ReauthLockMaxFailures, clock = clock)
