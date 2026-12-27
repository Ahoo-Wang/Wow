/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.subscription.LeaseStore
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The key a node seals the cursors of its listings with, which every node of the service opens ([ListingKeys]): its
 * [id], which a cursor names in the clear, and a secret of 256 bits. No text of it tells the secret.
 */
@InternalWowApi
class ListingKey(val id: Long, secret: ByteArray) {
    private val bytes: ByteArray = secret.copyOf()

    /** The secret, a copy, for a cipher alone: whoever has it reads and writes every cursor of the key. */
    fun secret(): ByteArray = bytes.copyOf()

    override fun toString(): String = "ListingKey(id=$id)"
}

/**
 * The keys of a service's listing cursors. A listing that leaves out what its caller may not read has to say where it
 * stopped without saying it to the caller, and any node may be asked for the next page: so a cursor is sealed, and the
 * nodes tell each other what they seal with.
 *
 * Each process draws one key at random. It records it, when it first seals a cursor and then at most every [RENEW]
 * while it seals more, as its record of a membership of its own ([MEMBERSHIP]) in each lease store of the node, which
 * the other nodes read when a cursor names a key they do not know. Nothing is configured, and no loop runs. A node
 * that stops does not take its record back: it expires on its own, [TTL] after it was last written, so a cursor is
 * opened for at least [TTL] less [RENEW] after it was sealed, whatever became of the node that sealed it. The record is
 * the key's, not the node's (`<node>/<id>`): a node started again under the same id (`wow.node.id`) writes another.
 *
 * The keys are secrets, in a store that holds the entries they hide: this class logs nothing.
 */
@InternalWowApi
class ListingKeys(
    private val service: String,
    private val node: String,
    /** The node's internal address, read when its key is recorded: a node may learn it once its port is bound. */
    private val address: () -> String,
    /** The node's distinct lease stores: none for a listing that no other node continues ([local]). */
    private val leases: () -> Collection<LeaseStore>,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    private val mine: ListingKey = SecureRandom().let { random ->
        ListingKey(random.nextLong(), ByteArray(SECRET_BYTES).also(random::nextBytes))
    }

    private val writing = Mutex()

    /** When the last record of [mine] that every store took was sent. */
    @Volatile
    private var recorded: TimeMark? = null

    private val reading = Mutex()

    /** The other nodes' keys as read, each believed for [RENEW]: its record may have expired by then. */
    @Volatile
    private var others: Map<Long, Found> = emptyMap()

    /** The number of the last read begun; written under [reading]. */
    @Volatile
    private var begun: Long = 0

    /** The number of the last read that ended, when it began and why a store did not answer it; under [reading]. */
    private var ended: Long = 0
    private var readAt: TimeMark? = null
    private var outage: StorageUnavailableException? = null

    /**
     * This node's key, to seal a cursor with: recorded in every lease store of the node, there for at least [TTL] less
     * [RENEW] more. A store that does not take it fails the call ([StorageUnavailableException]), so no cursor is
     * sealed that another node could not open; the next call records it again.
     */
    suspend fun own(): ListingKey {
        if (!isRecorded()) {
            writing.withLock {
                if (!isRecorded()) {
                    record()
                }
            }
        }
        return mine
    }

    /**
     * The live key [id] names, null when there is none: it expired, or never was.
     *
     * A key this node does not know is looked for in the lease stores, at most once every [READ_EVERY] whoever asks:
     * who comes sooner waits for the next read, which answers all that wait. So an id made up costs the stores no more
     * than one read a second, however many there are, and a key recorded a moment ago is found all the same. Fails with
     * [StorageUnavailableException] when the key is not found and a store did not answer, which may hold it.
     */
    suspend fun find(id: Long): ListingKey? {
        if (id == mine.id) {
            return mine
        }
        if (leases().isEmpty()) {
            return null
        }
        return held(id) ?: lookUp(id)
    }

    private suspend fun lookUp(id: Long): ListingKey? {
        // Only a read begun after this one was asked for is sure to see a key recorded before.
        val asked = begun
        return reading.withLock {
            if (held(id) == null && ended <= asked) {
                read()
            }
            val key = held(id)
            if (key == null) {
                outage?.let { throw StorageUnavailableException(UNREACHED, it) }
            }
            key
        }
    }

    private fun isRecorded(): Boolean = recorded?.let { it.elapsedNow() < RENEW } == true

    private fun held(id: Long): ListingKey? = others[id]?.takeIf { it.isBelieved() }?.key

    private suspend fun record() {
        val sent = time.markNow()
        val at = address()
        val name = "$node/${idOf(mine)}"
        val groups = setOf(textOf(mine))
        leases().forEach { store ->
            reached { store.heartbeat(service, name, at, TTL, groups, MEMBERSHIP) }
        }
        recorded = sent
    }

    private suspend fun read() {
        readAt?.let { delay(READ_EVERY - it.elapsedNow()) }
        val now = time.markNow()
        val number = begun + 1
        readAt = now
        begun = number
        val found = HashMap<Long, Found>()
        var failure: StorageUnavailableException? = null
        leases().forEach { store ->
            try {
                reached { store.members(service, MEMBERSHIP) }.flatMap { it.groups }.mapNotNull(::keyOf)
                    .forEach { found[it.id] = Found(it, now) }
            } catch (unavailable: StorageUnavailableException) {
                // Another store may hold the key: it matters only when none does.
                failure = unavailable
            }
        }
        others = others.filterValues { it.isBelieved() } + found
        outage = failure
        ended = number
    }

    /** What [call] of a lease store answers; whatever fails it is an outage, which the caller answers as one. */
    @Suppress("TooGenericExceptionCaught") // A lease store's call fails on any exception, as the ownership takes it.
    private suspend fun <T> reached(call: suspend () -> T): T = try {
        call()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw StorageUnavailableException(UNREACHED, failure)
    }

    /** Another node's [key], read [at]. */
    private class Found(val key: ListingKey, val at: TimeMark) {
        fun isBelieved(): Boolean = at.elapsedNow() < RENEW
    }

    @InternalWowApi
    companion object {
        /** The membership of the nodes that sealed a cursor lately, the one group of each its key. */
        const val MEMBERSHIP: String = "#listing-keys"

        /** How long a key's record lives after it was last written. */
        val TTL: Duration = 1.hours

        /** How old a node's record gets before the next cursor it seals writes it again. */
        val RENEW: Duration = 30.minutes

        /** The least time between two reads of the other nodes' keys. */
        val READ_EVERY: Duration = 1.seconds

        private const val SECRET_BYTES = 32
        private const val RADIX = 16
        private const val SEPARATOR = '.'
        private const val UNREACHED = "A lease store did not answer, where the keys of the listings' cursors are."

        /** Keys no other node knows, for routes built without a node: a listing goes on where it began. */
        fun local(): ListingKeys = ListingKeys("", "", { "" }, { emptyList() })

        private fun idOf(key: ListingKey): String = key.id.toULong().toString(RADIX)

        /** [key] as its record lists it: `<id>.<secret>`, in hexadecimal and in URL-safe Base64. */
        private fun textOf(key: ListingKey): String =
            idOf(key) + SEPARATOR + Base64.getUrlEncoder().withoutPadding().encodeToString(key.secret())

        /** The key [text] writes as [textOf] does; null for any other text. */
        private fun keyOf(text: String): ListingKey? {
            val id = text.substringBefore(SEPARATOR, "").toULongOrNull(RADIX) ?: return null
            val secret = try {
                Base64.getUrlDecoder().decode(text.substringAfter(SEPARATOR))
            } catch (_: IllegalArgumentException) {
                return null
            }
            return ListingKey(id.toLong(), secret).takeIf { secret.size == SECRET_BYTES }
        }
    }
}
